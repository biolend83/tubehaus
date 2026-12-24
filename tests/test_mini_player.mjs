// node tests/test_mini_player.mjs
// Click through the real initMini handler: buttons on the video keep their own click, the rest opens the watch page.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";

const src = readFileSync(new URL("../web/y/watch.js", import.meta.url), "utf8").replace(/\r\n/g, "\n");
const start = src.indexOf("export function initMini()");
const initMini = src.slice(start, src.indexOf("\n}\n", start) + 2).replace("export ", "");

let onVideo, expanded = 0;
const video = { addEventListener: (_, fn, capture) => { assert.equal(capture, true); onVideo = fn; } };
runInNewContext(`(${initMini})`, {
  mini: () => ({ querySelector: (s) => (s === ".mp-video" ? video : {}) }),
  expandMini: () => { expanded++; },
})();

function click(cls) {
  let stopped = false;
  expanded = 0;
  onVideo({ target: { closest: (s) => s.split(",").includes(cls) }, stopPropagation: () => { stopped = true; } });
  return { stopped, expanded };
}

for (const cls of [".ytp-skipbtn", ".ytp-unmute", ".ytp-bottom"]) assert.deepEqual(click(cls), { stopped: false, expanded: 0 }, cls);
assert.deepEqual(click(".ytp-video"), { stopped: true, expanded: 1 });
console.log("Mini player: ok");
