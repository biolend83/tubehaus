// node --expose-gc tests/test_sabr_stops.mjs [another sabr.mjs]
// A SABR fetch ends when its player is gone, also when YouTube keeps answering without a piece the file can use:
// the real fetchFrom, ensure, until and sweep with a stand-in stream that answers for ever.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const src = readFileSync(process.argv[2] || new URL("../server/sabr/sabr.mjs", import.meta.url), "utf8").replace(/\r\n/g, "\n");
const cut = (a, b) => { const i = src.indexOf(a); assert.ok(i >= 0, a); return src.slice(i, src.indexOf(b, i)); };
const code = cut("function onDisk(t, n)", "\n") + "\n" + cut("function addRange(", "\n}\n") + "\n}\n"
  + cut("async function fetchFrom(", "\nasync function sweep()") + "\n" + cut("async function sweep()", "\n}\n") + "\n}\n"
  + cut("const PART = 2e6", "\nsetInterval(() => { for (const [id, r] of readers)");

const PIECE = 1e6;
let streams = [];
let mode = "none";      // none: answers with nothing for this file; same: one piece again and again; good: piece after piece; quiet: nothing at all
class SabrStream {
  constructor(o) {
    const kind = () => { const k = {}; k.stream = new ReadableStream({ start: (c) => { k.controller = c; } }); return { output: k }; };
    this.trackCollection = { video: kind(), audio: kind() };
    this.segmentBuffer = { pendingSegments: new Map(), finalizeSegment: () => this.trackCollection.video.output.controller.enqueue(new Uint8Array(PIECE)) };
    Object.assign(this, { o, dead: false, asked: 0, on() { } });
    streams.push(this);
  }
  start(o) {
    if (mode !== "quiet") this.run(Math.round(o.startTimeMs / 1000));
    return { videoStream: this.trackCollection.video.output.stream, audioStream: this.trackCollection.audio.output.stream };
  }
  async run(n) {
    while (!this.dead) {
      try { await this.o.fetchFunction("x"); this.asked++; } catch { /* tried again, as the library does */ }
      await new Promise((r) => setTimeout(r, 5));
      if (this.dead) break;
      if (mode === "none") { this.trackCollection.audio.output.controller.enqueue(new Uint8Array(10)); continue; }
      this.segmentBuffer.pendingSegments.set(1, { mediaHeader: { segmentByteRangeStart: 1000 + n * PIECE, segmentNum: n + 1, startMs: n * 1000 } });
      this.segmentBuffer.finalizeSegment(1);
      if (mode === "good") n++;
    }
  }
  async abort() { this.dead = true; for (const k of ["video", "audio"]) try { this.trackCollection[k].output.controller.error(new Error("Stream aborted")); } catch { } }
}
const build = new Function("resumable", "SabrStream", "buildSabrFormat", "prepare", "fetch", "Deno", "tracks", "sessions", "forbidden", "fkey", "log", "wake", "timeOf", "learnIndex",
  "getMinter", "turnedDown", "reloaded", "minter", "UA", "DIR", "AHEAD", "NEAR", "OPEN_IDLE_MS", "IDLE_MS", "DISK_MAX", "SESSION_MS", "SESSION_IDLE_MS", "setInterval", "lives", "liveSweep", "asks",
  code + "\nreturn { ensure, until, sweep, track, want, onDisk, where, readers, room: (n) => { DISK_MAX = n; } };");
let asked = null;       // the format the questions to where() are about
const tracks = new Map(), logs = [];
const written = [];      // (what was written to the disk, and whether anything still holds it)
const fh = { seek: async () => { }, write: async (b) => { written.push(new WeakRef(b.buffer)); return b.length; }, close() { } };
const wake = (t) => { const w = t.waiters; t.waiters = []; for (const f of w) f(); };
const S = build((s) => s, SabrStream, (f) => ({ ...f, hasAudio: false }), async () => ({ formats: new Map([["1", { itag: 1, mimeType: "video/mp4" }]]), sabrUrl: "", ustreamer: "", ver: "1" }),
  async () => ({ status: 200 }), { open: async () => fh, SeekMode: { Start: 0 }, remove: async () => { } }, tracks, new Map(), new Map(), (f) => String(f.itag),
  (...a) => logs.push(a.join(" ")), wake, (t, n) => Math.max(0, (n - 1000) / PIECE) * 1000, () => { },
  async () => null, () => { }, async () => ({}), null, "", "", 24e6, 6e6, 20 * 60e3, 2 * 60e3, 3e9, 4 * 3600e3, 6 * 60e3, () => { }, new Map(), () => { }, async (_, u) => ({ t: asked, start: 0, end: 4e7 - 1, length: 4e7, mime: "video/mp4", m: null }));
const pause = (ms) => new Promise((r) => setTimeout(r, ms));
const running = () => streams.filter((s) => !s.dead).length;
const fresh = (vid) => { streams = []; const t = S.track(vid, { itag: 1, mimeType: "video/mp4", contentLength: 1e9 }); t.headEnd = 1000; return t; };

// 1. only answers without a piece for this file: the fetch gives up by itself
for (const m of ["none", "same"]) {
  mode = m;
  const t = fresh("a-" + m);
  S.ensure(t, 5e8, 1);
  await pause(600);
  assert.equal(running(), 0, m + ": still downloading after " + streams[0].asked + " answers");
  assert.ok(streams[0].asked <= 25, m + ": " + streams[0].asked);
  assert.equal(t.fails, 1, m);
  t.dead = true;
}
// a player that reads on gets its pieces; one that pauses for long doesn't lose the fetch
{
  mode = "good";
  const t = fresh("good");
  S.want(t, 1000, 1); t.want = 1000;
  await S.until(t, 1000 + 15 * PIECE, 1);
  await pause(900);                                    // far more answers than BARREN while it waits
  assert.ok(streams[0].asked > 40, "asked " + streams[0].asked);
  assert.equal(running(), 1, "a waiting fetch was stopped");
  S.want(t, 1000 + 30 * PIECE, 2);
  await S.until(t, 1000 + 40 * PIECE, 2);
  assert.deepEqual([streams.length, t.fails], [1, 0]);
  // what was read is on the disk, not in memory as well (3.1.0 kept all of it until the fetch ended)
  for (let n = 41; n <= 260; n += 4) { S.want(t, 1000 + n * PIECE, n); await S.until(t, 1000 + n * PIECE, n); }
  assert.equal(streams.length, 1);
  assert.ok(globalThis.gc, "run with --expose-gc");
  await pause(50);
  gc();
  await pause(0);
  gc();
  const held = written.filter((x) => x.deref()).length;
  assert.ok(written.length > 250 && held < 10, held + " of " + written.length + " pieces still in memory");
  // more on the disk than there is room for: what was watched long ago goes, the video plays on
  {
    const held = () => t.ranges.reduce((a, [x, y]) => a + y - x, 0), had = held(), first = t.ranges[0][0];
    for (const k of t.blocks.keys()) t.blocks.set(k, Date.now() - 60e3);
    S.room(100e6);
    await S.sweep();
    S.room(3e9);
    assert.ok(had > 200e6 && held() <= 100e6, had + " -> " + held());
    assert.equal(t.dead, false);
    assert.equal(running(), 1);
    assert.equal(t.ranges[0][0], first, "the file's beginning went");
    assert.ok(S.onDisk(t, 1000 + 257 * PIECE), "what is being watched went");
    // back to a part that went: fetched again
    assert.equal(S.onDisk(t, 1000 + 40 * PIECE), 0);
    S.want(t, 1000 + 40 * PIECE, 999); await S.until(t, 1000 + 40 * PIECE, 999);
    assert.ok(S.onDisk(t, 1000 + 40 * PIECE));
  }
  t.used = 0;
  await S.sweep();
  await pause(50);
  assert.equal(running(), 0);
  assert.equal(t.blocks.size, 0);
}
// 2. the format is swept while its fetch waits for a piece that never comes
mode = "quiet";
{
  const t = fresh("b");
  S.ensure(t, 5e8, 1);
  await pause(50);
  assert.equal(running(), 1);
  t.used = 0;
  await S.sweep();
  await pause(50);
  assert.equal(running(), 0, "a swept format's fetch goes on");
}
// a stream worker's viewer who left: gone after two minutes, but not while a player still has the file open
{
  const t = fresh("left"), u = fresh("open");
  t.used = u.used = Date.now() - 3 * 60e3;
  u.open = 1;
  await S.sweep();
  assert.deepEqual([t.dead, u.dead], [true, false]);
  u.open = 0;
  await S.sweep();
  assert.equal(u.dead, true);
}
// 3. taken over by a request for another place: the old one ends, and says nothing about the format
{
  const t = fresh("c");
  S.ensure(t, 5e8, 1);
  await pause(50);
  S.ensure(t, 1e8, 2);
  await pause(3300);
  assert.deepEqual(streams.map((s) => s.dead), [true, false], "a fetch taken over goes on");
  assert.equal(t.fails, 0);
  t.used = 0;
  await S.sweep();
  await pause(50);
  assert.equal(running(), 0);
}
// 4. prepare() keeps a failed session for FAILED_SESSION_MS, unless asked for a fresh one after a new WARP address (#727)
{
  const prepCode = cut("const prepFailed = new Map();", "\nasync function answer(");
  let calls = 0;
  const fakeFetch = async () => {
    calls++;
    const payload = calls === 1
      ? { playabilityStatus: { status: "LOGIN_REQUIRED", reason: "Sign in to confirm you're not a bot" } }
      : {
          playabilityStatus: { status: "OK" },
          streamingData: { serverAbrStreamingUrl: "https://x.googlevideo.com/videoplayback", adaptiveFormats: [{ itag: 140 }] },
          playerConfig: { mediaCommonConfig: { mediaUstreamerRequestConfig: { videoPlaybackUstreamerConfig: "cfg" } } },
        };
    return { status: 200, text: async () => `var ytInitialPlayerResponse = ${JSON.stringify(payload)};var x=1;` };
  };
  const buildPrep = new Function("sessions", "preparing", "fkey", "playerApi", "solveN", "forbidden", "fetch", "UA", "log", "SESSION_MS",
    prepCode + "\nreturn { prepare };");
  const prepSessions = new Map();
  const { prepare } = buildPrep(prepSessions, new Map(), (f) => String(f.itag), async () => null, async (u) => u, new Map(), fakeFetch, "UA", () => {}, 4 * 3600e3);
  const s1 = await prepare("dQw4w9WgXcQ", "en", "US", true, false);
  assert.equal(s1.failed, true);
  assert.equal(calls, 1);
  // normal repeat keeps the cached failed session
  const s2 = await prepare("dQw4w9WgXcQ", "en", "US", true, false);
  assert.equal(s2.failed, true);
  assert.equal(calls, 1);
  // fresh=true bypasses the cached failed session and replaces it with the playable one
  const s3 = await prepare("dQw4w9WgXcQ", "en", "US", true, true);
  assert.ok(!s3.failed);
  assert.equal(calls, 2);
  // once playable, fresh=true still reuses the good cached session
  const s4 = await prepare("dQw4w9WgXcQ", "en", "US", true, true);
  assert.equal(s4, s3);
  assert.equal(calls, 2);
}
// where a byte lies, for the server that sends the file itself: by whole parts, over the ends of the files, and while a
// reader is known the format stays although it is asked for seldom (a player that paused)
{
  mode = "good";
  const t = asked = fresh("where"), ask = async (at, r = "a", rq = "") => await S.where({ headers: new Headers() }, new URL("http://x/where?r=" + r + "&at=" + at + rq));
  S.onDisk(t, 0) || t.ranges.push([0, 1000]);
  const one = await (await ask(1000)).json();
  assert.deepEqual([one.off, one.path.endsWith(".0"), one.length, one.type], [1000, true, 4e7, "video/mp4"]);
  assert.ok(one.n > 0 && one.n <= 2e6);
  let at = 1000, parts = 0;
  while (at < 3.4e7) {
    const j = await (await ask(at, "a", "&rq=" + one.rq)).json();
    assert.ok(j.n > 0 && Math.floor(at / 16e6) === Math.floor((at + j.n - 1) / 16e6), "a part never goes over the end of a file");
    assert.equal(j.off, at % 16e6);
    at += j.n; parts++;
  }
  assert.ok(parts < 40);
  assert.equal((await ask(4e7)).status, 400);
  assert.equal((await ask(5, "not ok")).status, 400);
  t.run?.stop("dead");
  await pause(50);
  t.used = Date.now() - 5 * 60e3;
  await S.sweep();
  assert.ok(tracks.has(t.id), "a reader that paused keeps the format");
  S.readers.clear();
  await S.sweep();
  assert.ok(!tracks.has(t.id), "and without one it goes");
}
console.log("SABR fetches stop: ok");
process.exit(0);
