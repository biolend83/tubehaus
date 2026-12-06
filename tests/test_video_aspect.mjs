// node tests/test_video_aspect.mjs
import assert from "node:assert/strict";
import { WIDE, videoAspect } from "../web/y/video-aspect.js";

const fmt = (size) => ({ type: "video/mp4", size });

// nothing known yet: 16:9
assert.equal(videoAspect(null), WIDE);
assert.equal(videoAspect({}), WIDE);
assert.equal(videoAspect({ adaptiveFormats: [] }), WIDE);
// audio only, or sizes the engine couldn't fill ("NonexNone"): skipped
assert.equal(videoAspect({ adaptiveFormats: [{ type: "audio/mp4" }, fmt("NonexNone"), fmt("0x0"), fmt("1920x0")] }), WIDE);

// wide films fill the box: 2.39:1 and 2:1
assert.equal(videoAspect({ adaptiveFormats: [fmt("1920x804")] }), 1920 / 804);
assert.equal(videoAspect({ adaptiveFormats: [fmt("3840x1920")] }), 2);
// 16:9 stays 16:9
assert.equal(videoAspect({ adaptiveFormats: [fmt("1920x1080")] }), WIDE);
// upright and 4:3: never taller than 16:9
assert.equal(videoAspect({ adaptiveFormats: [fmt("1080x1920")] }), WIDE);
assert.equal(videoAspect({ adaptiveFormats: [fmt("640x480")] }), WIDE);

// the first format with a size counts; muxed ones when there are no adaptive ones
assert.equal(videoAspect({ adaptiveFormats: [{ type: "audio/webm" }, fmt("2560x1080"), fmt("1920x1080")] }), 2560 / 1080);
assert.equal(videoAspect({ adaptiveFormats: [], formatStreams: [fmt("640x268")] }), 640 / 268);

console.log("video aspect OK");
