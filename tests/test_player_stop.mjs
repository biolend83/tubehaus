// node tests/test_player_stop.mjs
// Exercise the real load/stop methods with controllable waits instead of a browser and Shaka.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";

const src = readFileSync(new URL("../web/y/player.js", import.meta.url), "utf8");
const noop = () => {};
for (const stage of ["kept", "init", "load", "rateTracks", "uninterrupted"]) {
  const waiting = Promise.withResolvers(), resume = Promise.withResolvers();
  const wait = async (step) => {
    if (stage === step) {
      waiting.resolve();
      await resume.promise;
    }
  };
  const Player = runInNewContext("(" + src.slice(src.indexOf("class Player {")) + ")", {
    modeReady: Promise.resolve(), kept: async () => { await wait("kept"); return {}; },
    settings: {}, IPHONE: false, IPAD: false, LG_TV: false, TV_DEVICE: false, parseChapters: noop,
    startRate: () => 1, sponsorSegments: async () => [],
  });
  Player.prototype.build = noop;
  const player = new Player();
  const plays = [];
  Object.assign(player, {
    root: { classList: { add: noop, remove: noop, toggle: noop } }, video: { pause: noop },
    sp: { configure: noop, unload: async () => {}, load: () => wait("load") },
    init: () => wait("init"), rateTracks: () => wait("rateTracks"), q: () => ({ style: {} }),
    hideEnd: noop, hideErr: noop, closeMenu: noop, pickStoryboard: noop, drawSegs: noop,
    capHeight: noop, startAudio: noop, applyDefaultQuality: noop, dropWatch: noop,
    setupCaptions: noop, syncQualityLabel: noop, mediaSession: noop,
    play: () => plays.push(player.info?.videoId),
  });
  const pending = player.load({ videoId: "short" });
  if (stage !== "uninterrupted") {
    await waiting.promise;
    player.stop();
    resume.resolve();
  }
  await pending;
  if (stage !== "uninterrupted") {
    assert.equal(player.info, null, stage);
    assert.deepEqual(plays, [], stage);
  } else {
    assert.deepEqual(plays, ["short"]);
  }
}
console.log("Player stop: ok");
