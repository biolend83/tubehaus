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
  sizeMini() {},
})();

function click(cls) {
  let stopped = false;
  expanded = 0;
  onVideo({ target: { closest: (s) => s.split(",").includes(cls) }, stopPropagation: () => { stopped = true; } });
  return { stopped, expanded };
}

for (const cls of [".ytp-skipbtn", ".ytp-unmute", ".ytp-bottom"]) assert.deepEqual(click(cls), { stopped: false, expanded: 0 }, cls);
assert.deepEqual(click(".ytp-video"), { stopped: true, expanded: 1 });

// its size: the corner, a touchpad's two fingers, two fingers on a screen; never larger than the window, and kept
const at = src.indexOf("const MINI = 400;"), sizeMini = src.slice(at, src.indexOf("\n}\n", at) + 2);
const make = () => ({ on: {}, addEventListener(n, f) { this.on[n] = f; }, removeEventListener(n, f) { if (this.on[n] === f) delete this.on[n]; }, setPointerCapture() {} });
const grip = make(), store = {};
const m = { ...make(), append() {}, w: 0, style: { setProperty: (_, v) => { m.w = parseInt(v); } } };
Object.defineProperty(m, "offsetWidth", { get: () => m.w });
runInNewContext(`${sizeMini}\nsizeMini(m)`, { m, el: () => grip, $t: (s) => s, innerWidth: 1400, innerHeight: 860, addEventListener() {}, getComputedStyle: () => ({ display: "block" }),
  document: { documentElement: { dir: "ltr" } }, setTimeout: (f) => f(), clearTimeout() {}, local: { get: (k, d) => store[k] ?? d, set: (k, v) => { store[k] = v; } } });
const ev = (o) => ({ preventDefault() { this.stopped = true; }, stopPropagation() {}, ...o });
assert.equal(m.w, 400);
grip.on.pointerdown(ev({ button: 0, clientX: 900, pointerId: 1 })); grip.on.pointermove({ clientX: 800 }); grip.on.pointerup({});
assert.equal(m.w, 500); assert.equal(store.miniW, 500); assert.equal(grip.on.pointermove, undefined);
const wheel = ev({ ctrlKey: true, deltaY: -20 }); m.on.wheel(wheel);
assert.ok(m.w > 500 && wheel.stopped);
const scroll = ev({ ctrlKey: false, deltaY: -20 }), before = m.w; m.on.wheel(scroll);
assert.ok(m.w === before && !scroll.stopped);
grip.on.dblclick(); assert.equal(m.w, 400);
const two = (d) => ev({ touches: [{ clientX: 0, clientY: 0 }, { clientX: d, clientY: 0 }] });
m.on.touchstart(two(100)); m.on.touchmove(two(150)); m.on.touchend(); assert.equal(m.w, 600);
m.on.touchstart(two(10)); m.on.touchmove(two(900)); assert.equal(m.w, Math.round(710 * 16 / 9));
m.on.touchmove(two(1)); assert.equal(m.w, 240);
console.log("Mini player: ok");
