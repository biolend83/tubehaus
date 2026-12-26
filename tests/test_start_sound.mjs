// node tests/test_start_sound.mjs
// The player must pick the sound Shaka was told to start with: a change of codec just after the start opens the
// MediaSource again, and some videos then stayed at 0:00.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";

const src = readFileSync(new URL("../web/y/player.js", import.meta.url), "utf8");
const consts = src.slice(src.indexOf("const Q = "), src.indexOf("\n", src.indexOf("const soundRank")));
const Player = runInNewContext(consts.replace(/^import .*$/gm, "") + "\n(" + src.slice(src.indexOf("class Player {")) + ")", {});
const p = Object.create(Player.prototype);
p.badCodec = new Set();
p.smooth = new Map();
const pick = (...ts) => { p.tracks = () => ts; return p.pickHeight(1080).id; };
const t = (id, audioCodec, bandwidth, videoCodec = "vp9") => ({ id, audioCodec, bandwidth, videoCodec, width: 1920, height: 1080, frameRate: 30 });
assert.equal(pick(t(1, "mp4a.40.2", 5130), t(2, "opus", 5134)), 2);
assert.equal(pick(t(1, "mp4a.40.2", 5130), t(2, "opus", 5110)), 2, "Opus also when AAC has the higher bitrate");
assert.equal(pick(t(1, "opus", 5054), t(2, "opus", 5134)), 2, "the best of the same codec");
assert.equal(pick(t(1, "mp4a.40.5", 5050), t(2, "mp4a.40.2", 5130)), 2, "only AAC");
assert.equal(pick(t(1, "opus", 5134), t(2, "ec-3", 5384)), 2, "surround where the device plays it");
p.smooth = new Map([[1, 4], [2, 1]]);
assert.equal(pick(t(1, "mp4a.40.2", 5130, "avc1"), t(2, "opus", 5134)), 1, "a picture the device plays smoothly comes first");
assert.match(src, /configure\("preferredAudioCodecs", SOUND\)/);
