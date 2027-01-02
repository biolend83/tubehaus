// node tests/test_sound.mjs
// Sound graph wiring and AudioContext resume cleanup in web/y/sound.js.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const src = readFileSync(new URL("../web/y/sound.js", import.meta.url), "utf8")
  .replace(/\r\n/g, "\n")
  .replace(/^import .*$/gm, "")
  .replace(/^export /gm, "");

function makeNode(name) {
  const out = new Set();
  return {
    name,
    out,
    gain: { value: 1, setTargetAtTime(v) { this.value = v; } },
    frequency: { value: 0 },
    Q: { value: 0 },
    pan: { value: 0 },
    threshold: { value: 0 },
    knee: { value: 0 },
    ratio: { value: 0 },
    attack: { value: 0 },
    release: { value: 0 },
    connect(target) { out.add(target); return target; },
    disconnect() { out.clear(); },
  };
}

function chainFrom(start) {
  const seen = new Set();
  const names = [];
  const walk = (n) => {
    if (!n || seen.has(n)) return;
    seen.add(n);
    names.push(n.name);
    for (const next of n.out || []) walk(next);
  };
  walk(start);
  return names;
}

function loadSound({ initialState = "running", resumeSucceeds = true } = {}) {
  const settings = { fx: null, soundNorm: true, soundVideo: true, musicVolume: 1 };
  const listeners = new Map();
  let ctx = null;

  class FakeAudioContext {
    constructor() {
      this.state = initialState;
      this.currentTime = 0;
      this.destination = { name: "destination", out: new Set() };
      this.resumeCalls = 0;
      this._band = 0;
      ctx = this;
    }
    resume() {
      this.resumeCalls++;
      if (resumeSucceeds) this.state = "running";
      return Promise.resolve();
    }
    createMediaElementSource() { return makeNode("src"); }
    createGain() { return makeNode("gain"); }
    createBiquadFilter() { return makeNode(`band${this._band++}`); }
    createChannelSplitter() { return makeNode("split"); }
    createChannelMerger() { return makeNode("merge"); }
    createStereoPanner() { return makeNode("pan"); }
    createDynamicsCompressor() { return makeNode("comp"); }
  }

  const addEventListener = (ev, fn, cap) => {
    if (!listeners.has(ev)) listeners.set(ev, new Set());
    listeners.get(ev).add(fn);
  };
  const removeEventListener = (ev, fn, cap) => {
    listeners.get(ev)?.delete(fn);
  };
  const fire = (ev, detail) => {
    for (const fn of [...(listeners.get(ev) || [])]) fn({ detail });
  };

  const win = { AudioContext: FakeAudioContext };
  const mod = new Function(
    "settings", "IPHONE", "IPAD", "window", "addEventListener", "removeEventListener",
    src + "\nreturn { BANDS, PRESETS, fx, setFx, effectsOn, sound };",
  )(settings, false, false, win, addEventListener, removeEventListener);

  return {
    mod,
    settings,
    listeners,
    fire,
    getCtx: () => ctx,
    gestureListenerCount: () =>
      ["pointerdown", "keydown", "touchend"].reduce((n, ev) => n + (listeners.get(ev)?.size || 0), 0),
  };
}

function fakeMedia() {
  return { volume: 1, addEventListener() {} };
}

// 1. Turning on Equalizer while preset is "flat" (all gains 0) and then picking a non-flat
//    preset or moving a slider must wire the EQ bands and preamp into the audio graph.
{
  const env = loadSound({ initialState: "running" });
  const h = env.mod.sound(fakeMedia(), "music");
  env.mod.setFx({ night: true });
  assert.ok(h.g, "graph attached when night mode is enabled");
  assert.ok(!chainFrom(h.g.level).includes("band0"), "EQ bands bypassed while EQ is off");

  // User turns Equalizer toggle ON (default preset is flat: all 0 dB).
  env.mod.setFx({ eq: true });
  assert.ok(!chainFrom(h.g.level).includes("band0"), "flat EQ still bypasses filter chain");

  // User now picks the Bass preset: bands and pre-gain must be wired into the chain.
  env.mod.setFx({ preset: "bass", gains: env.mod.PRESETS.bass, eq: true });
  const withBass = chainFrom(h.g.level);
  assert.ok(withBass.includes("band0"), "EQ bands connected once a non-zero preset is chosen");
  assert.ok(withBass.includes("band9"), "all 10 EQ bands connected");
  assert.ok(withBass.includes("destination"), "chain still reaches destination");
  assert.equal(h.g.bands[0].gain.value, 6);
  assert.ok(h.g.pre.gain.value < 1, "headroom gain applied for boosted bands");

  // Returning to flat should bypass the EQ filter chain again cleanly.
  env.mod.setFx({ preset: "flat", gains: env.mod.PRESETS.flat, eq: true });
  const backFlat = chainFrom(h.g.level);
  assert.ok(!backFlat.includes("band0"), "returning to flat bypasses EQ bands again");
  assert.ok(backFlat.includes("destination"), "chain still reaches destination after returning to flat");
}

// 2. Same scenario on a video player already attached by loudness normalization (db > 0).
{
  const env = loadSound({ initialState: "running" });
  const h = env.mod.sound(fakeMedia(), "video");
  h.level(6); // loud video attaches Web Audio for loudness matching
  assert.ok(h.g, "loud video attaches Web Audio");
  env.mod.setFx({ eq: true }); // flat
  env.mod.setFx({ preset: "vocal", gains: env.mod.PRESETS.vocal, eq: true });
  assert.ok(chainFrom(h.g.level).includes("band0"), "EQ bands connect on video player after flat -> vocal");
}

// 3. When AudioContext starts suspended and initial resume() succeeds, gesture listeners are removed.
{
  const env = loadSound({ initialState: "suspended", resumeSucceeds: true });
  const h = env.mod.sound(fakeMedia(), "music");
  env.mod.setFx({ night: true });
  await Promise.resolve();
  await Promise.resolve();
  assert.ok(h.g, "handle attached after initial resume() succeeded");
  assert.equal(env.gestureListenerCount(), 0, "global gesture listeners cleaned up after immediate resume");
}

// 4. When initial resume() stays suspended (autoplay blocked), a later gesture attaches and cleans up.
{
  const env = loadSound({ initialState: "suspended", resumeSucceeds: false });
  const h = env.mod.sound(fakeMedia(), "music");
  env.mod.setFx({ night: true });
  await Promise.resolve();
  assert.equal(h.g, null, "not attached while AudioContext stays suspended");
  assert.equal(env.gestureListenerCount(), 3, "gesture listeners waiting for user interaction");

  // Simulate user interaction unlocking AudioContext.
  const ctx = env.getCtx();
  ctx.resume = () => { ctx.state = "running"; return Promise.resolve(); };
  env.fire("pointerdown");
  await Promise.resolve();
  await Promise.resolve();
  assert.ok(h.g, "handle attached once user gesture resumes AudioContext");
  assert.equal(env.gestureListenerCount(), 0, "gesture listeners removed after deferred resume");
}

console.log("sound: ok");
