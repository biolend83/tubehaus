// node tests/test_chapter_keys.mjs
// Ctrl + left/right go by chapters; without chapters, or with other keys held, the key stays the browser's.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";

const src = readFileSync(new URL("../web/y/player.js", import.meta.url), "utf8");
for (const [platform, mod] of [["Win32", "ctrlKey"], ["MacIntel", "altKey"]]) {
  const Player = runInNewContext("(" + src.slice(src.indexOf("class Player {")) + ")", { navigator: { platform } });
  const p = Object.create(Player.prototype);
  p.video = { currentTime: 70 };
  p.chapters = [0, 60, 120].map((start) => ({ start, title: "at " + start }));
  p.seek = (t) => { p.video.currentTime = t; };
  p.flash = () => {};
  const press = (key, more = {}) => p.key({ key, [mod]: true, ...more });
  assert.equal(press("ArrowLeft"), true);
  assert.equal(p.video.currentTime, 60);
  press("ArrowLeft");
  assert.equal(p.video.currentTime, 0);
  press("ArrowRight");
  press("ArrowRight");
  press("ArrowRight");
  assert.equal(p.video.currentTime, 120);
  assert.equal(press("ArrowLeft", { shiftKey: true }), false);
  assert.equal(press("k"), false);
  p.chapters = [];
  assert.equal(press("ArrowLeft"), false);
}
