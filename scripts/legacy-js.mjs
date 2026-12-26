// The web app's scripts for older TV browsers (#578): LG webOS 5/6 (Chrome 68-79) and other Chromium before 85 stop
// at the first ?. or ??= and show nothing. Every script under web/ (and the scripts inside its pages) is written
// again for Chrome 64 into web/old/, which Caddy serves to those browsers instead (deploy/Caddyfile.docker).
//   node scripts/legacy-js.mjs           write web/old/
//   node scripts/legacy-js.mjs --check   fail when web/old/ isn't what the scripts give now (CI)
// Needs esbuild (npm i --no-save esbuild@0.25.12).
import { readdirSync, readFileSync, writeFileSync, mkdirSync, rmSync, existsSync, statSync } from "node:fs";
import { join, dirname, relative } from "node:path";
import { fileURLToPath } from "node:url";
import { transformSync } from "esbuild";

const root = join(dirname(fileURLToPath(import.meta.url)), "..", "web");
const outDir = join(root, "old");
const check = process.argv.includes("--check");
const TARGET = "chrome64";

function walk(d, out = []) {
  for (const n of readdirSync(d)) {
    const p = join(d, n);
    if (p === outDir) continue;
    if (statSync(p).isDirectory()) walk(p, out);
    else if (/\.(m?js|html)$/.test(n)) out.push(p);
  }
  return out;
}

const js = (code, module) => transformSync(code, { loader: "js", target: TARGET, format: module ? "esm" : undefined, legalComments: "inline", charset: "utf8" }).code;

// Shaka is a plain script: written as a module it ended in an "export", which stops it in a plain <script>
const isModule = (code) => /^\s*(import|export)\b/m.test(code);

function html(text) {
  return text.replace(/<script\b([^>]*)>([\s\S]*?)<\/script\b[^>]*>/gi, (all, attrs, body) => {
    if (!body.trim() || /type\s*=\s*["']?(application\/(ld\+)?json|importmap|text\/template)/i.test(attrs)) return all;
    const module = /type\s*=\s*["']?module/i.test(attrs);
    // a script's own text can't hold </script>; esbuild keeps it out
    return `<script${attrs}>${js(body, module).trim()}</script>`;
  });
}

const want = new Map();
for (const f of walk(root)) {
  const rel = relative(root, f);
  const src = readFileSync(f, "utf8");
  try {
    want.set(rel, f.endsWith(".html") ? html(src) : js(src, isModule(src)));
  } catch (e) {
    console.error(`${rel}: ${e.message}`);
    process.exit(1);
  }
}

if (check) {
  const stale = [];
  for (const [rel, code] of want) {
    const p = join(outDir, rel);
    if (!existsSync(p) || readFileSync(p, "utf8") !== code) stale.push(rel);
  }
  const extra = existsSync(outDir) ? walk(outDir).map((p) => relative(outDir, p)).filter((r) => !want.has(r)) : [];
  if (stale.length || extra.length) {
    console.error("web/old/ is out of date; run: node scripts/legacy-js.mjs\n  " + [...stale, ...extra].join("\n  "));
    process.exit(1);
  }
  console.log(`web/old/: ${want.size} files up to date`);
} else {
  rmSync(outDir, { recursive: true, force: true });
  for (const [rel, code] of want) {
    const p = join(outDir, rel);
    mkdirSync(dirname(p), { recursive: true });
    writeFileSync(p, code);
  }
  console.log(`web/old/: ${want.size} files for ${TARGET}`);
}
