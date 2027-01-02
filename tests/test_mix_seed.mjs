// node tests/test_mix_seed.mjs
// loadPlaylist (web/y/pages.js) for a mix: which seed it asks the server for. pages.js runs on its own here,
// next to stand-ins for the modules it imports.
import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, writeFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { pathToFileURL } from "node:url";

const src = readFileSync(new URL("../web/y/pages.js", import.meta.url), "utf8");
const dir = mkdtempSync(join(tmpdir(), "mixseed-"));
const asked = [];
const kept = new Map();
globalThis.sessionStorage = { getItem: (k) => kept.get(k) ?? null, setItem: (k, v) => kept.set(k, String(v)) };
globalThis.__api = (url) => { asked.push(url); return Promise.resolve({ title: "Mix", videos: [] }); };
const known = { api: "(u) => globalThis.__api(u)", $t: "(s) => s", norm: "(x) => x", remember: "(x) => x", state: "{ lib: { subs: {} } }" };
try {
  for (const [, names, mod] of src.matchAll(/^import \{([^}]*)\} from "\.\/([\w-]+\.js)";$/gm))
    writeFileSync(join(dir, mod), names.split(",").map((n) => n.trim()).filter(Boolean)
      .map((n) => `export const ${n} = ${known[n] || "() => {}"};`).join("\n"));
  writeFileSync(join(dir, "pages.js"), src);
  const pages = pathToFileURL(join(dir, "pages.js")).href;
  const { loadPlaylist } = await import(pages);
  const seedOf = async (id, seed) => { await loadPlaylist(id, seed); return new URL(asked.at(-1), "http://x").searchParams.get("seed"); };

  const mix = "RDGMEMQ1dJ7wXfLlqCjwV0xfSNbA";
  assert.equal(await seedOf(mix, "S1aaaaaaaaa"), "S1aaaaaaaaa");   // opened from a related list under video A
  assert.equal(await seedOf(mix, ""), "S1aaaaaaaaa");              // its later videos (&index=): the same mix
  assert.equal(await seedOf(mix, "S2bbbbbbbbb"), "S2bbbbbbbbb");   // the same mix opened again under video B starts at B
  assert.equal(await seedOf(mix, ""), "S2bbbbbbbbb");              // and goes on from there
  const again = await import(pages + "?reload");      // the page loaded again (same tab)
  await again.loadPlaylist(mix, "");
  assert.equal(new URL(asked.at(-1), "http://x").searchParams.get("seed"), "S2bbbbbbbbb");   // still the same mix
  assert.equal(await seedOf("RDEMENjbpvgLdYbcoTJt9iqLKg", ""), null);   // never opened with a seed: the server's fallback
  console.log("mix seed: ok");
} finally {
  rmSync(dir, { recursive: true, force: true });
}
