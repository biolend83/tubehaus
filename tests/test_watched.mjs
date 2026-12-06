// node tests/test_watched.mjs
import assert from "node:assert/strict";
import {
  WATCHED_RATIO,
  isWatchedPos,
  resolveWatchedLength,
  mergeHistoryMeta,
  isVideoWatched,
  progressFraction,
  createPosStore,
} from "../web/y/watched.js";
import { libGet, libQuery, libPost, libAll } from "../web/y/locallib.js";

// ---------------------------------------------------------------- pure helper tests (strict > 0.93 semantics)
assert.equal(WATCHED_RATIO, 0.93);

assert.equal(isWatchedPos(null), false);
assert.equal(isWatchedPos([0, 0]), false);
assert.equal(isWatchedPos([120, 600]), false);
assert.equal(isWatchedPos([93, 100]), false);
assert.equal(isWatchedPos([558, 600]), false);
assert.equal(isWatchedPos([94, 100]), true);
assert.equal(isWatchedPos([580, 600]), true);
assert.equal(isWatchedPos([600, 600]), true);
assert.equal(isWatchedPos([1, 1]), true);

assert.deepEqual(resolveWatchedLength({ len: 400 }, { len: 300 }, [10, 200]), { len: 400, posLen: 400 });
assert.deepEqual(resolveWatchedLength({ len: 0 }, { len: 300 }, [10, 200]), { len: 300, posLen: 300 });
assert.deepEqual(resolveWatchedLength(null, null, [10, 200]), { len: 200, posLen: 200 });
assert.deepEqual(resolveWatchedLength({ len: 0 }, null, [1, 1]), { len: 0, posLen: 1 });

const merged = mergeHistoryMeta(
  { id: "aaaaaaaaaaa", title: "Original", author: "Chan", authorId: "UC" + "a".repeat(22), len: 600, published: 100, views: 500, at: 1 },
  { id: "aaaaaaaaaaa", title: "", author: "", authorId: "", len: 0, published: 0, views: 0 },
  "aaaaaaaaaaa",
  999,
);
assert.equal(merged.title, "Original");
assert.equal(merged.author, "Chan");
assert.equal(merged.len, 600);
assert.equal(merged.published, 100);
assert.equal(merged.views, 500);
assert.equal(merged.at, 999);

// Partial pos overrides inHist; null/undefined/zero-len pos falls back to inHist
assert.equal(isVideoWatched(undefined, true), true);
assert.equal(isVideoWatched(null, true), true);
assert.equal(isVideoWatched([5, 0], true), true);
assert.equal(isVideoWatched([120, 600], true), false);
assert.equal(isVideoWatched([580, 600], false), true);
assert.equal(isVideoWatched(null, false), false);

assert.equal(progressFraction([120, 600]), 0.2);
assert.equal(progressFraction([93, 100]), 0.93);
assert.equal(progressFraction([558, 600]), 0.93);
assert.equal(progressFraction([560, 600]), 1);
assert.equal(progressFraction([1, 1]), 1);
assert.equal(progressFraction(null), 0);

// ---------------------------------------------------------------- createPosStore race tests
const store = createPosStore();
const vidRace = "rrrrrrrrrrr";

// 1) Late fillProgress response cannot overwrite a completed watched toggle
const tokBeforeMark = store.token(vidRace);
store.set(vidRace, [600, 600]);
assert.equal(store.applyFetched(vidRace, [120, 600], tokBeforeMark), false);
assert.deepEqual(store.get(vidRace), [600, 600]);

// 2) Late fillProgress response cannot resurrect state cleared per-video via clear(id) or drop(id)
const tokBeforeUnmark = store.token(vidRace);
store.clear(vidRace);
assert.equal(store.applyFetched(vidRace, [600, 600], tokBeforeUnmark), false);
assert.equal(store.get(vidRace), null);

const tokBeforeDrop = store.token(vidRace);
store.drop(vidRace);
assert.equal(store.applyFetched(vidRace, [580, 600], tokBeforeDrop), false);
assert.equal(store.get(vidRace), null);

// 3) Global clear() (Clear all watch history) rejects pre-clear requests while allowing post-clear requests
const vidOther = "ooooooooooo";
const tokPreGlobalClear = store.token(vidOther);
store.clear();
assert.equal(store.has(vidOther), false);
assert.equal(store.applyFetched(vidOther, [600, 600], tokPreGlobalClear), false);
assert.equal(store.has(vidOther), false);

const tokPostGlobalClear = store.token(vidOther);
assert.equal(store.applyFetched(vidOther, [600, 600], tokPostGlobalClear), true);
assert.deepEqual(store.get(vidOther), [600, 600]);

// 4) Unapplied failed batch leaves has(id) === false so next fillProgress retries (#221)
const vidRetry = "ttttttttttt";
assert.equal(store.has(vidRetry), false);

// ---------------------------------------------------------------- locallib integration tests
const storage = new Map();
let setItemHook = null;
globalThis.localStorage = {
  getItem: (k) => (storage.has(k) ? storage.get(k) : null),
  setItem: (k, v) => {
    if (setItemHook) setItemHook(k, v);
    storage.set(k, String(v));
  },
  removeItem: (k) => storage.delete(k),
};

const CH = "UC" + "k".repeat(22);
const VID_WL = "wwwwwwwwwww";
const VID_LIKE = "lllllllllll";
const VID_PL = "ppppppppppp";
const VID_SHORT = "sssssssssss";
const VID_NEAR = "nnnnnnnnnnn";
const VID_PART = "mmmmmmmmmmm";
const VID_IMP = "iiiiiiiiiii";

// Seed subscriptions, watch later, likes, dislikes, playlist, groups
libPost("sub", { id: CH, name: "Tech", on: true });
libPost("groups", { groups: [{ name: "Favs", channels: [CH] }] });
libPost("list", { list: "wl", on: true, video: { id: VID_WL, title: "WL", len: 600 } });
libPost("list", { list: "likes", on: true, video: { id: VID_LIKE, title: "Liked", len: 300 } });
libPost("list", { list: "dislikes", on: true, video: { id: "ddddddddddd", title: "Disliked" } });
const plCreated = libPost("pl/new", { title: "My Mix", video: { id: VID_PL, title: "Pl", len: 180 } });

const snapNonWatch = () => {
  const g = libGet();
  return { subs: g.subs, wl: g.wl, likes: g.likes, dislikes: g.dislikes, playlists: g.playlists, groups: g.groups };
};
const baseline = snapNonWatch();
assert.equal("watched" in libGet(), false);

// 1) Mark unwatched video as watched (known length)
const markKnown = libPost("watched", { id: VID_WL, watched: true, meta: { id: VID_WL, title: "WL", len: 600 } });
assert.deepEqual(markKnown, { ok: true, watched: true, pos: [600, 600] });
assert.equal("watched" in libGet(), false);
assert.deepEqual(libQuery("pos", new URLSearchParams("ids=" + VID_WL)), { [VID_WL]: [600, 600] });
assert.equal(libQuery("hist", new URLSearchParams("")).items[0].id, VID_WL);
assert.deepEqual(snapNonWatch(), baseline);

// "Reload": re-read from localStorage
assert.deepEqual(libQuery("pos", new URLSearchParams("ids=" + VID_WL)), { [VID_WL]: [600, 600] });

// 2) Mark watched video as not watched -> clears hist + pos, preserves non-watch lists
const unmarkKnown = libPost("watched", { id: VID_WL, watched: false });
assert.deepEqual(unmarkKnown, { ok: true, watched: false, pos: null });
assert.deepEqual(libQuery("pos", new URLSearchParams("ids=" + VID_WL)), {});
assert.equal(libQuery("hist", new URLSearchParams("")).items.some((x) => x.id === VID_WL), false);
assert.deepEqual(snapNonWatch(), baseline);

// 3) Unknown length video (len=0) -> [1, 1] in pos, 0 in hist, cleanly cleared on unmark
const markUnknown = libPost("watched", { id: VID_SHORT, watched: true, meta: { id: VID_SHORT, title: "Short", len: 0 } });
assert.deepEqual(markUnknown, { ok: true, watched: true, pos: [1, 1] });
assert.deepEqual(libQuery("pos", new URLSearchParams("ids=" + VID_SHORT)), { [VID_SHORT]: [1, 1] });
assert.equal(libQuery("hist", new URLSearchParams("")).items[0].len, 0);
libPost("watched", { id: VID_SHORT, watched: false });
assert.deepEqual(libQuery("pos", new URLSearchParams("ids=" + VID_SHORT)), {});
assert.equal(libQuery("hist", new URLSearchParams("")).items.some((x) => x.id === VID_SHORT), false);

// 4) Partially watched (<=93%) upgrades cleanly without losing metadata
libPost("pos", { id: VID_PART, t: 120, len: 600, meta: { id: VID_PART, title: "Part", len: 600 } });
const markPart = libPost("watched", { id: VID_PART, watched: true, meta: { id: VID_PART, title: "", len: 0 } });
assert.deepEqual(markPart, { ok: true, watched: true, pos: [600, 600] });
const partHist = libQuery("hist", new URLSearchParams("")).items.filter((x) => x.id === VID_PART);
assert.equal(partHist.length, 1);
assert.equal(partHist[0].title, "Part");
assert.equal(partHist[0].len, 600);

// 5) Near-end resume progress (>93%) clears completely on unmark
libPost("pos", { id: VID_NEAR, t: 580, len: 600, meta: { id: VID_NEAR, title: "Near", len: 600 } });
libPost("watched", { id: VID_NEAR, watched: false });
assert.deepEqual(libQuery("pos", new URLSearchParams("ids=" + VID_NEAR)), {});
assert.equal(libQuery("hist", new URLSearchParams("")).items.some((x) => x.id === VID_NEAR), false);

// 6) History-only imported item clears cleanly on unmark
const rawLib = JSON.parse(storage.get("yt.library"));
rawLib.hist.unshift({ id: VID_IMP, title: "Imported", author: "", authorId: "", len: 0, published: 0, views: 0, at: 50 });
storage.set("yt.library", JSON.stringify(rawLib));
libPost("watched", { id: VID_IMP, watched: false });
assert.equal(libQuery("hist", new URLSearchParams("")).items.some((x) => x.id === VID_IMP), false);
assert.deepEqual(snapNonWatch(), baseline);
assert.ok(plCreated.id.startsWith("HP"));

// 7) Storage retry & final write failure propagation
// Seed extra history items so trimming oldest half is observable
for (let k = 0; k < 4; k++) {
  libPost("pos", { id: `seed000000${k}`, t: 10, len: 100, meta: { id: `seed000000${k}`, title: `S${k}`, len: 100 } });
}
let failOnce = true;
setItemHook = () => {
  if (failOnce) {
    failOnce = false;
    const err = new Error("QuotaExceededError");
    err.name = "QuotaExceededError";
    throw err;
  }
};
const retryRes = libPost("watched", { id: VID_WL, watched: true, meta: { id: VID_WL, title: "WL", len: 600 } });
setItemHook = null;
assert.deepEqual(retryRes, { ok: true, watched: true, pos: [600, 600] });
assert.equal(libAll().hist[0].id, VID_WL);
assert.equal(libAll().hist.length, 3); // 5 items before save + 1 added -> halved from 6 to 3

const beforeFail = storage.get("yt.library");
setItemHook = () => {
  const err = new Error("QuotaExceededError");
  err.name = "QuotaExceededError";
  throw err;
};
assert.throws(
  () => libPost("watched", { id: VID_WL, watched: false }),
  (e) => e.name === "QuotaExceededError",
);
setItemHook = null;
assert.equal(storage.get("yt.library"), beforeFail);

// 8) Validation checks
for (const badId of ["", "bad", "../escape"]) {
  assert.throws(() => libPost("watched", { id: badId, watched: true }), (e) => e.status === 400);
}
for (const badFlag of [null, "true", 1, 0]) {
  assert.throws(() => libPost("watched", { id: VID_WL, watched: badFlag }), (e) => e.status === 400);
}

// 9) Recommendations learn on the server only: nothing is kept in the browser library (#267)
const beforeRec = storage.get("yt.library");
assert.deepEqual(libPost("rec/sig", { kind: "long", id: VID_WL, watched: 300, len: 600 }), { ok: true });
assert.deepEqual(libPost("rec/reset", {}), { ok: true });
assert.deepEqual(libPost("rec", { home: true }), { ok: true });
assert.equal(storage.get("yt.library"), beforeRec);
assert.deepEqual(libQuery("rec", new URLSearchParams()), {});
assert.equal("rec" in libGet(), false);

console.log("watched state: ok");
