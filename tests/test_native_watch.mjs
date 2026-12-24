// node tests/test_native_watch.mjs
// An LG TV's own player that stands still is opened again where it was (#684).
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";

const src = readFileSync(new URL("../web/y/player.js", import.meta.url), "utf8");
function player(LG_TV, opens = true) {
  let tick = null;
  const Player = runInNewContext("(" + src.slice(src.indexOf("class Player {")) + ")", {
    LG_TV, setInterval: (f) => { tick = f; return f; }, clearInterval: (f) => { if (f && f === tick) tick = null; },
  });
  Player.prototype.build = () => {};
  const p = new Player(), log = [];
  Object.assign(p, {
    info: { videoId: "a" }, native: true, live: false, on: { reload: (id, t) => log.push(["reload", id, t]) },
    video: { currentTime: 50, duration: 600, paused: false, seeking: false, ended: false, error: null },
    loadNative: async (info, t) => { log.push(["open", t]); return opens; }, play: () => log.push(["play"]),
  });
  p.dropWatch();
  return { p, log, run: async (n, step = 0) => { for (let i = 0; i < n; i++) { p.video.currentTime += step; await tick?.(); } }, on: () => !!tick };
}

let x = player(true);
await x.run(40, 4);                                        // plays: left alone
assert.deepEqual(x.log, []);
await x.run(6);
assert.deepEqual(x.log, [["open", 210], ["play"]]);        // 24 s without moving
await x.run(40);
assert.equal(x.log.filter((e) => e[0] === "open").length, 2);   // twice at most
await x.run(31, 4); await x.run(7);
assert.equal(x.log.filter((e) => e[0] === "open").length, 3);   // it played for 2 minutes since

for (const why of [{ paused: true }, { seeking: true }, { currentTime: 598 }]) {
  x = player(true); Object.assign(x.p.video, why); await x.run(20);
  assert.deepEqual(x.log, [], JSON.stringify(why));
}
x = player(true, false); await x.run(7);                   // its player won't open it any more: the whole load, which goes on to Shaka
assert.deepEqual(x.log, [["open", 50], ["reload", "a", 50]]);
x = player(true); x.p.info = { videoId: "b" }; await x.run(1);
assert.equal(x.on(), false);                               // another video
x = player(false); await x.run(20);                        // not an LG TV
assert.deepEqual(x.log, []);
console.log("Native watch: ok");
