import assert from "node:assert/strict";
import { createDecodingInfo } from "../web/y/dash-capabilities.js";

const audio = { contentType: 'audio/mp4; codecs="mp4a.40.2"', channels: 2, bitrate: 128000, samplerate: 48000 };
const video = { contentType: 'video/mp4; codecs="avc1.640028"', width: 1920, height: 1080, bitrate: 3000000, framerate: 30 };
const config = { type: "media-source", audio, video };
const yes = { supported: true, smooth: true, powerEfficient: true };
let calls = [];
const query = createDecodingInfo(async (c) => { calls.push(c); return { ...yes, powerEfficient: !c.video }; });
const [first, second] = await Promise.all([query(config), query(structuredClone(config))]);
assert.equal(calls.length, 2, "coalesce in-flight queries for identical tracks");
assert.equal(first.configuration, config);
assert.deepEqual(first, second);
assert.equal(first.supported, true);
assert.equal(first.powerEfficient, false);
await query({ ...config, audio: { ...audio, bitrate: 96000 } });
assert.equal(calls.length, 3, "new dub reuses video, but checks its exact audio configuration");
await query({ ...config, video: { ...video, height: 2160, transferFunction: "pq" } });
assert.equal(calls.length, 4, "resolution/HDR differences must not share results");

const unsupported = createDecodingInfo(async (c) => c.audio ? { ...yes, supported: false } : yes);
assert.deepEqual(await unsupported(config), {
  supported: false, smooth: false, powerEfficient: false, keySystemAccess: null, configuration: config,
});

const passthrough = [];
const bypass = createDecodingInfo(async (c) => { passthrough.push(c); return yes; });
for (const c of [{ ...config, keySystemConfiguration: {} }, { ...config, type: "file" },
  { type: "media-source", video }, { ...config, futureOption: true }, null]) {
  assert.equal(await bypass(c), yes);
  assert.equal(passthrough.at(-1), c, "DRM, unknown options and single tracks pass through intact");
}
assert.equal(passthrough.length, 5);

let fail = true, attempts = 0;
const retry = createDecodingInfo(async (c) => {
  if (c.video) { attempts++; if (fail) throw new TypeError("decoder failed"); }
  return yes;
});
await assert.rejects(retry(config), /decoder failed/);
fail = false;
assert.equal((await retry(config)).supported, true);
assert.equal(attempts, 2, "rejected queries must not poison the cache");

let boundedCalls = 0;
const bounded = createDecodingInfo(async () => { boundedCalls++; return yes; }, 2);
await bounded(config);
await bounded({ ...config, audio: { ...audio, bitrate: 96000 } });
await bounded(config);
assert.ok(boundedCalls > 3, "cache eviction allows old entries to be queried again");
console.log("dash capabilities: PASS (coalescing, exact keys, negative results, bypass, retry, bounds)");
