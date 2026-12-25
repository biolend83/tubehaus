// Takes the comments and the layout out of the web app's scripts and styles, for a copy that is only served (the web
// image, Dockerfile.web): a quarter less to load. Names stay, so an error someone reports still says where it was.
//   node scripts/minify-web.mjs <copy of web/>      changes the files in place: never run it on the checkout itself
// Needs esbuild (npm i --no-save esbuild@0.25.12).
import { readdirSync, readFileSync, writeFileSync, statSync } from "node:fs";
import { join } from "node:path";
import { transformSync } from "esbuild";

const dir = process.argv[2];
if (!dir) { console.error("node scripts/minify-web.mjs <copy of web/>"); process.exit(2); }
let before = 0, after = 0, n = 0;
(function walk(d) {
  for (const name of readdirSync(d)) {
    const p = join(d, name);
    if (statSync(p).isDirectory()) { if (name !== "lib") walk(p); continue; }   // lib/: Shaka comes minified
    const loader = name.endsWith(".js") ? "js" : name.endsWith(".css") ? "css" : "";
    if (!loader) continue;
    const src = readFileSync(p, "utf8");
    const { code } = transformSync(src, { loader, minifyWhitespace: true, charset: "utf8", legalComments: "inline" });
    if (code.length < src.length) writeFileSync(p, code);
    before += src.length; after += Math.min(code.length, src.length); n++;
  }
})(dir);
console.log(`${n} files, ${Math.round(before / 1024)} -> ${Math.round(after / 1024)} KB`);
