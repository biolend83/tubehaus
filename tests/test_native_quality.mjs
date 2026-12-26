// node tests/test_native_quality.mjs
// iPhone and iPad, the device's own player: the menu lists the H.264 qualities, and picking one opens the video in it
// where it was.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";

const src = readFileSync(new URL("../web/y/player.js", import.meta.url), "utf8");
const V = (size, fps, type = 'video/mp4; codecs="avc1.640028"') => ({ size, fps, type });
function player({ formats, IPAD = true, opens = true, max = 4320 } = {}) {
  const settings = { quality: "auto" }, log = [];
  const Player = runInNewContext("(" + src.slice(src.indexOf("class Player {")) + ")", {
    IPAD, IPHONE: false, SERVER_MAX_H: max, settings, icon: () => "", esc: String, $t: (s) => s, Q: (t) => t.height || 0 });
  Player.prototype.build = () => {};
  const p = new Player();
  const cls = new Set();
  Object.assign(p, {
    root: { classList: { add: (c) => cls.add(c), remove: (c) => cls.delete(c) } }, native: true, live: false, keptFile: null, cls,
    info: { videoId: "a", adaptiveFormats: formats || [V("1920x1080", 30), V("1920x1080", 60), V("1280x720", 30), V("640x360", 30),
      V("3840x2160", 30, 'video/webm; codecs="vp9"'), { type: 'audio/mp4; codecs="mp4a.40.2"' }] },
    video: { currentTime: 95, paused: false, playbackRate: 1.5, videoWidth: 1920, videoHeight: 1080 },
    on: { reload: (...a) => log.push(["reload", ...a]) }, curAudio: () => ({ key: "n|1" }), pickAudio: (k) => log.push(["sound", k]), play: () => log.push(["play"]),
    loadNative: async (info, t) => { log.push(["open", p.nativePick.h, t]); p.video.playbackRate = 1; return opens; },
  });
  return { p, settings, log };
}
let { p, settings, log } = player();
assert.deepEqual([...p.nativeHeights().map((x) => x.label)], ["1080p60", "720p", "360p"]);     // no VP9: it doesn't play there
assert.match(p.menuHtml("quality"), /class="mo sel" data-a="quality" data-v="1080"/);
await p.setNativeQuality(720);
assert.deepEqual(log, [["open", 720, 95], ["sound", "n|1"], ["play"]]);
assert.equal(p.video.playbackRate, 1.5);
assert.equal(settings.quality, "720");                                    // the next videos keep it
p.video.videoWidth = 1280; p.video.videoHeight = 720;
await p.setNativeQuality(1080);
assert.equal(settings.quality, "auto");                                   // the best again: no cap
log.length = 0; p.video.videoWidth = 1920; p.video.videoHeight = 1080;
await p.setNativeQuality(1080);
assert.deepEqual(log, []);                                                // the one that plays

({ p, log } = player()); p.video.paused = true;
await p.setNativeQuality(360);
assert.ok(!log.some((e) => e[0] === "play") && !p.cls.has("buffering"));  // paused stays paused
({ p, log, settings } = player({ opens: false }));
await p.setNativeQuality(360);
assert.deepEqual([log.at(-1), p.nativePick, settings.quality], [["reload", "a", 95], undefined, "auto"]);
({ p, log } = player());
p.loadNative = async () => { p.info = { videoId: "b" }; return true; };   // another video meanwhile
await p.setNativeQuality(360);
assert.deepEqual(log, []);
({ p } = player({ formats: [V("1080x1920", 30), V("720x1280", 30)] }));     // portrait
assert.deepEqual([...p.nativeHeights().map((x) => [x.label, x.h].join())], ["1080p,1920", "720p,1280"]);
assert.deepEqual([...player({ max: 720 }).p.nativeHeights().map((x) => x.q)], [720, 360]);
for (const why of [{ live: true }, { keptFile: "/x" }, { native: false }]) { ({ p } = player()); Object.assign(p, why); assert.equal(p.nativeHeights().length, 0); }
assert.equal(player({ IPAD: false }).p.nativeHeights().length, 0);        // TVs: as before
