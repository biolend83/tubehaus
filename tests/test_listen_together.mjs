// node tests/test_listen_together.mjs
// Watching and listening together: the real party.js for two people, with a stand-in player each and a room between them.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const src = readFileSync(new URL("../web/y/party.js", import.meta.url), "utf8").replace(/\r\n/g, "\n")
  .replace(/^import .*$/gm, "").replace(/^export /gm, "").replace('(await import("./music.js")).together', "MUSIC");
const pause = (ms) => new Promise((r) => setTimeout(r, ms));
const room = { seq: 0, state: null, queue: null, queueAt: 0, lead: "", kind: "", sent: [], wait: [] };
const news = () => { for (const f of room.wait.splice(0)) f(); };

class Media {     // an <audio> or <video>: play and pause say so, time goes on while it plays
  constructor() { this.paused = true; this.ended = false; this.readyState = 4; this.on = {}; this.base = 0; this.at = Date.now(); }
  get currentTime() { return this.base + (this.paused ? 0 : (Date.now() - this.at) / 1000); }
  set currentTime(t) { this.base = t; this.at = Date.now(); this.fire("seeked"); }
  addEventListener(ev, f) { (this.on[ev] ||= []).push(f); }
  fire(ev) { setTimeout(() => (this.on[ev] || []).forEach((f) => f()), 0); }
  async play() { if (!this.paused) return; this.paused = false; this.at = Date.now(); this.fire("play"); this.fire("playing"); }
  pause() { if (this.paused) return; this.base = this.currentTime; this.paused = true; this.fire("pause"); }
}

function person(me) {
  const el = new Media(), video = new Media(), box = { style: {}, classList: { add() {}, remove() {}, toggle() {}, contains: () => false }, append() {}, remove() {} };
  const M = { q: [], i: 0, rep: "off", loaded: "", mine: true, load: 60, hooks: null };
  const T = {
    el, pos: () => el.currentTime, dur: () => 200, id: () => M.q[M.i] || "", title: () => M.q[M.i], sig: () => M.rep + "|" + M.q,
    begin: () => el.play(), ready: () => M.mine && M.loaded === T.id(), mine: () => M.mine, busy: () => !video.paused, more() {},
    songs: () => ({ i: M.i, queue: { songs: M.q.slice(), rep: M.rep } }), next: () => M.q[M.i + 1] || "",
    setSongs(q, v, i) { M.q = q.songs.slice(); M.rep = q.rep; M.i = i; M.hooks?.changed(); },
    play(v, i, at, playing) { M.i = i; el.pause(); M.loaded = ""; el.base = at; if (playing) M.start(at, true); else M.loaded = v; },
    join(h) { M.hooks = h; },
  };
  M.start = async (at = 0, told = false, auto = false) => {
    const v = T.id(); M.loaded = ""; el.pause(); M.mine = true;
    if (!told && !auto) M.hooks?.chose(at);
    await pause(M.load);
    if (T.id() !== v) return;
    M.loaded = v; el.base = at; el.play();
  };
  const W = { id: "" }, store = {}, went = [];
  const own = (d) => { if (!d) return d; const { from, ...rest } = d; return { ...rest, mine: from === me }; };   // as the server: no one's id but one's own
  const api = async (u, o) => {
    if (u.includes("/wait")) {
      const since = +u.match(/since=(\d+)/)[1];
      while (room.seq <= since) await new Promise((r) => room.wait.push(r));
      return { seq: room.seq, state: own(room.state), now: Date.now() / 1000, members: ["A", "B"], chat: [], lead: room.lead === me, kind: room.kind,
        ...(room.queueAt > since ? { queue: own(room.queue) } : {}) };
    }
    const b = o.body, what = u.split("/").pop();
    if (what === "create") room.kind = b.kind || "video";
    if (what !== "join" && !b.leave) {
      room.seq++; room.sent.push([me, b.v, !!b.playing]);
      room.state = { v: b.v, t: b.t, playing: b.playing, i: b.i, at: Date.now() / 1000, by: me, from: me }; room.lead = me;
      if (b.queue) { room.queue = { ...b.queue, from: me }; room.queueAt = room.seq; }
    }
    news();
    return { code: "ABCDEF", me, seq: room.seq, state: own(room.state), now: Date.now() / 1000, members: ["A", "B"], chat: [], lead: room.lead === me, kind: room.kind, queue: own(room.queue) };
  };
  const env = { $: () => ({ ...box, querySelector: () => box }), esc: String, icon: () => "", api, local: { get: () => me, set() {} }, toast() {}, el: () => box,
    player: { video, seek(t) { video.currentTime = t; } }, navigate: (u) => went.push(u), popup() {}, mi: () => "", GUEST: false, W, $t: (s) => s, MUSIC: T,
    sessionStorage: { getItem: (k) => store[k] || null, setItem: (k, v) => { store[k] = v; } }, location: { origin: "", href: "" }, document: { body: box }, navigator: {} };
  return { el, video, M, T, W, went, party: new Function(...Object.keys(env), src + "\nreturn { create, join, leave, onWatch, P, paint: () => {} };")(...Object.values(env)) };
}
const near = (a, b, what) => assert.ok(Math.abs(a - b) < 0.6, `${what}: ${a.toFixed(2)} and ${b.toFixed(2)}`);

const A = person("A"), B = person("B");
A.M.q = ["one", "two"]; await A.M.start();
await pause(20);
await A.party.create("music");
B.party.join("ABCDEF");
await pause(500);
assert.equal(B.T.id(), "one"); assert.equal(B.el.paused, false); near(A.el.currentTime, B.el.currentTime, "just in");

// one presses pause, the other plays from another moment
B.el.pause(); await pause(400); assert.ok(A.el.paused, "paused for both");
A.el.play(); await pause(400); assert.ok(!B.el.paused, "plays for both");
B.el.currentTime = 90; B.M.hooks.moved(); await pause(400); near(A.el.currentTime, B.el.currentTime, "moved");

// A chooses a list while B's goes on by itself at that very moment: A's choice stays, for both
A.M.load = 300; B.M.load = 30;
A.M.q = ["x", "y", "z"]; A.M.i = 1; A.M.start();
B.M.i = 1; B.M.start(0, false, true);
await pause(1200);
assert.deepEqual([A.T.id(), B.T.id(), String(A.M.q), String(B.M.q)], ["y", "y", "x,y,z", "x,y,z"]);
near(A.el.currentTime, B.el.currentTime, "the chosen song");

// the next song comes for both by itself, and one word about it is enough
let n = room.sent.length;
for (const p of [A, B]) { p.M.i = 2; p.M.start(0, false, true); }
await pause(1000);
assert.deepEqual([A.T.id(), B.T.id()], ["z", "z"]); near(A.el.currentTime, B.el.currentTime, "the next song");
assert.ok(room.sent.length - n <= 2, "little talk: " + (room.sent.length - n));

// B starts a video: A listens on, B is left alone, and comes back to where A is
n = room.sent.length;
B.video.play(); B.M.mine = false; B.el.pause(); await pause(400);
assert.ok(!A.el.paused); assert.equal(room.sent.length, n, "nothing is told");
A.M.i = 0; A.M.start(); await pause(700); assert.equal(B.T.id(), "z"); assert.ok(B.el.paused);
B.video.pause(); B.M.mine = true; B.el.play(); await pause(700);
assert.equal(B.T.id(), "x"); near(A.el.currentTime, B.el.currentTime, "back again");

// out of the room: each for itself
await B.party.leave(); B.el.pause(); await pause(400); assert.ok(!A.el.paused);
await A.party.leave(); news();

// a room for videos, as before: the same video and moment, and the music player isn't in it
Object.assign(room, { state: null, queue: null, queueAt: 0 });
const C = person("C"), D = person("D");
C.W.id = "vid1"; C.video.play(); await pause(20);
await C.party.create("video"); D.W.id = "vid1";
D.party.join("ABCDEF"); await pause(300);
assert.ok(!D.video.paused); near(C.video.currentTime, D.video.currentTime, "video"); assert.equal(D.M.hooks, null);
await pause(1200); C.video.pause(); await pause(500); assert.ok(D.video.paused, "the video is paused for both");
n = room.sent.length; D.el.play(); D.el.pause(); await pause(400); assert.equal(room.sent.length, n, "a song says nothing in a video room");
console.log("together: ok");
process.exit(0);
