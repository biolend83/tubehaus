// What people download, from what app/pack.mjs put together: node app/install.mjs <packed folder> <out folder>
// Windows: a setup (Inno Setup) and a zip. Mac: a disk image, and the zip an update is taken from. Linux: a .deb and a
// .tar.gz. src/update.rs looks for these names.
import { chmodSync, cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { execFileSync } from "node:child_process";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const app = dirname(fileURLToPath(import.meta.url));
const [from, out] = [process.argv[2], process.argv[3]].map((p) => p && resolve(p));
if (!from || !out || !existsSync(join(from, ".tubehaus-pack"))) throw new Error("node app/install.mjs <the folder app/pack.mjs made> <out folder>");
mkdirSync(out, { recursive: true });
const version = /^version = "([^"]+)"/m.exec(readFileSync(join(app, "Cargo.toml"), "utf8"))[1];
const name = (end) => `TubeHaus-desktop-${version}-${end}`, chip = process.arch === "arm64" ? "arm64" : "x64";
const run = (what, args, more = {}) => execFileSync(what, args, { stdio: "inherit", ...more });
const made = mkdtempSync(join(tmpdir(), "tubehaus-"));

if (process.platform === "win32") {
  const inno = [process.env["ProgramFiles(x86)"], process.env.ProgramFiles, process.env.LOCALAPPDATA && join(process.env.LOCALAPPDATA, "Programs")]
    .filter(Boolean).map((p) => join(p, "Inno Setup 6", "ISCC.exe")).find(existsSync);
  if (!inno) throw new Error("Inno Setup 6 isn't installed: https://jrsoftware.org/isdl.php");
  run(inno, ["/Q", join(app, "windows/setup.iss")], { env: { ...process.env, TUBEHAUS_VERSION: version, TUBEHAUS_FROM: join(from, "TubeHaus"), TUBEHAUS_OUT: out, TUBEHAUS_NAME: name(`win-${chip}-setup`) } });
  run(join(process.env.SystemRoot, "System32/tar.exe"), ["-a", "-c", "-f", join(out, name(`win-${chip}-portable.zip`)), "-C", from, "TubeHaus"]);
} else if (process.platform === "darwin") {
  // (ditto keeps the signature)
  run("ditto", ["-c", "-k", "--keepParent", join(from, "TubeHaus.app"), join(out, name(`mac-${chip}.zip`))]);
  run("ditto", [join(from, "TubeHaus.app"), join(made, "TubeHaus.app")]);
  symlinkSync("/Applications", join(made, "Applications"));
  run("hdiutil", ["create", "-volname", "TubeHaus", "-srcfolder", made, "-ov", "-format", "UDZO", join(out, name(`mac-${chip}.dmg`))]);
} else {
  run("tar", ["-C", from, "-czf", join(out, name(`linux-${chip}.tar.gz`)), "TubeHaus"]);
  const to = (p) => { const at = join(made, p); mkdirSync(dirname(at), { recursive: true }); return at; };
  const lib = "usr/lib/tubehaus-next";
  cpSync(join(from, "TubeHaus"), to(lib), { recursive: true });
  symlinkSync("../lib/tubehaus-next/tubehaus", to("usr/bin/tubehaus-next"));
  cpSync(join(from, "TubeHaus/tubehaus.png"), to("usr/share/icons/hicolor/512x512/apps/tubehaus-next.png"));
  writeFileSync(to("usr/share/applications/tubehaus-next.desktop"), readFileSync(join(from, "TubeHaus/tubehaus.desktop"), "utf8")
    .replace("Name=TubeHaus", "Name=TubeHaus Next").replace("Exec=tubehaus ", "Exec=tubehaus-next ").replace("Icon=tubehaus", "Icon=tubehaus-next"));
  cpSync(join(from, "TubeHaus/tubehaus-music.png"), to("usr/share/icons/hicolor/512x512/apps/tubehaus-music.png"));
  writeFileSync(to("usr/share/applications/tubehaus-music.desktop"), readFileSync(join(from, "TubeHaus/tubehaus-music.desktop"), "utf8").replace("Exec=tubehaus ", "Exec=tubehaus-next "));
  writeFileSync(to("DEBIAN/control"), `Package: tubehaus-next
Version: ${version.replace("-", "~")}
Architecture: ${chip === "x64" ? "amd64" : "arm64"}
Maintainer: TubeHaus <hello@tube.haus>
Section: video
Priority: optional
Homepage: https://github.com/biolend83/tubehaus
Depends: libssl3 | libssl3t64, libfontconfig1, libasound2 | libasound2t64, libxkbcommon0, libxkbcommon-x11-0
Recommends: libegl1, xdg-desktop-portal, libnotify-bin
Description: YouTube without ads or an account
`);
  // (whoever unpacks it: folders are to be read by everyone)
  const open = (d) => { chmodSync(d, 0o755); for (const e of readdirSync(d, { withFileTypes: true })) if (e.isDirectory()) open(join(d, e.name)); };
  open(made);
  run("dpkg-deb", ["--build", "--root-owner-group", made, join(out, name(`linux-${chip}.deb`))]);
}
rmSync(made, { recursive: true, force: true });
console.log(readdirSync(out).join("\n"));
