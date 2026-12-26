// node tests/test_legacy_engine.mjs
// player.js loads Shaka with a plain <script>: a copy with import/export in it stops there, and nothing plays (#578).
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { Script } from "node:vm";

for (const f of ["../web/y/lib/shaka-player.compiled.js", "../web/old/y/lib/shaka-player.compiled.js"])
  assert.doesNotThrow(() => new Script(readFileSync(new URL(f, import.meta.url), "utf8")), f);
console.log("Playback engine as a plain script: ok");
