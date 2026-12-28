// Puts the desktop app together after `cargo build --release`: node app/pack.mjs [out folder]
// The program, the web app's pages, the scripts the engine runs, and the licences. On a Mac as TubeHaus.app.
import { chmodSync, cpSync, existsSync, mkdirSync, readFileSync, readdirSync, rmSync, statSync, writeFileSync } from "node:fs";
import { execFileSync } from "node:child_process";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const app = dirname(fileURLToPath(import.meta.url)), root = dirname(app);
const out = resolve(process.argv[2] || join(app, "target/pack"));
const version = /^version = "([^"]+)"/m.exec(readFileSync(join(app, "Cargo.toml"), "utf8"))[1];
const mac = process.platform === "darwin", win = process.platform === "win32";
const exe = join(app, "target/release", win ? "tubehaus.exe" : "tubehaus");
if (!existsSync(exe)) throw new Error("Build it first: cargo build --release --manifest-path app/Cargo.toml");
// only what this made before is cleared away
if (existsSync(out) && readdirSync(out).length && !existsSync(join(out, ".tubehaus-pack"))) throw new Error(out + " has something else in it");
rmSync(out, { recursive: true, force: true });
mkdirSync(out, { recursive: true });
writeFileSync(join(out, ".tubehaus-pack"), "");

const contents = join(out, "TubeHaus.app/Contents");
const files = mac ? join(contents, "Resources") : join(out, "TubeHaus");
const bin = mac ? join(contents, "MacOS") : files;
for (const d of [files, bin]) mkdirSync(d, { recursive: true });
cpSync(exe, join(bin, win ? "TubeHaus.exe" : "tubehaus"));
if (!win) chmodSync(join(bin, "tubehaus"), 0o755);

// (web/old is written for TV browsers from 2019)
cpSync(join(root, "web"), join(files, "web"), { recursive: true, filter: (f) => f !== join(root, "web/old") });
for (const d of ["js", "desk"]) cpSync(join(app, d), join(files, d), { recursive: true });
cpSync(join(root, "server/ejs"), join(files, "server/ejs"), { recursive: true, filter: (f) => !f.endsWith("solve.js") });
cpSync(join(app, "THIRD-PARTY.md"), join(files, "THIRD-PARTY.md"));
cpSync(join(root, "LICENSE"), join(files, "LICENSE"));

// the pages' files are asked for by version, so an update isn't shown with an older one's
const page = join(files, "web/index.html");
writeFileSync(page, readFileSync(page, "utf8").replaceAll("__V__", version));

const icon = join(root, "web/y/icon-512.png");
if (mac) {
  const set = join(out, "icon.iconset");
  mkdirSync(set);
  for (const s of [16, 32, 128, 256]) for (const k of [1, 2]) execFileSync("sips", ["-z", s * k, s * k, icon, "--out", join(set, `icon_${s}x${s}${k > 1 ? "@2x" : ""}.png`)], { stdio: "ignore" });
  execFileSync("iconutil", ["-c", "icns", set, "-o", join(files, "icon.icns")]);
  rmSync(set, { recursive: true });
  const text = (k, v) => `  <key>${k}</key><string>${v}</string>\n`;
  writeFileSync(join(contents, "Info.plist"), `<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
${text("CFBundleName", "TubeHaus")}${text("CFBundleIdentifier", "io.github.biolend83.tubehaus.next")}${text("CFBundleExecutable", "tubehaus")}${text("CFBundleIconFile", "icon")}${text("CFBundlePackageType", "APPL")}${text("CFBundleShortVersionString", version.replace(/-.*/, ""))}${text("CFBundleVersion", version.replace(/-.*/, ""))}${text("LSMinimumSystemVersion", "12.0")}  <key>NSHighResolutionCapable</key><true/>
  <key>NSAppTransportSecurity</key><dict><key>NSAllowsLocalNetworking</key><true/></dict>
</dict></plist>
`);
  // (signed by nobody in particular: without any signature a Mac with Apple's chip won't start it)
  execFileSync("codesign", ["--force", "--deep", "--sign", "-", join(out, "TubeHaus.app")]);
} else if (!win) {
  cpSync(icon, join(files, "tubehaus.png"));
  writeFileSync(join(files, "tubehaus.desktop"), "[Desktop Entry]\nType=Application\nName=TubeHaus\nComment=YouTube without ads or an account\nExec=tubehaus %u\nIcon=tubehaus\nCategories=AudioVideo;Video;Network;\nMimeType=x-scheme-handler/tubehaus;\n");
}

const size = (d) => readdirSync(d, { withFileTypes: true }).reduce((n, e) => n + (e.isDirectory() ? size(join(d, e.name)) : statSync(join(d, e.name)).size), 0);
console.log(`TubeHaus ${version}: ${(size(out) / 1e6).toFixed(1)} MB in ${out}`);
