// node tests/test_watched.mjs
import assert from "node:assert/strict";
import {
  WATCHED_RATIO,
  isWatchedPos,
  watchedIdsFromLib,
  resolveWatchedLength,
  mergeHistoryMeta,
  isVideoWatched,
  progressFraction,
} from "../web/y/watched.js";
import { libGet, libQuery, libPost } from "../web/y/locallib.js";

// ---------------------------------------------------------------- pure helper tests
assert.equal(WATCHED_RATIO, 0.93);

assert.equal(isWatchedPos(null), false);
assert.equal(isWatchedPos([0, 0]), false);
assert.equal(isWatchedPos([120, 600]), false);
assert.equal(isWatchedPos([557, 600]), false);
assert.equal(isWatchedPos([558, 600]), true);
assert.equal(isWatchedPos([580, 600]), true);
assert.equal(isWatchedPos([600, 600]), true);
assert.equal(isWatchedPos([1, 1]), true);

const derived = watchedIdsFromLib({
  hist: [
    { id: "aaaaaaaaaaa" }, // history-only imported item -> watched
    { id: "bbbbbbbbbbb" }, // partial progress -> NOT watched
    { id: "ccccccccccc" }, // near-end progress -> watched
    { id: "ddddddddddd" }, // zero-length pos -> watched
    { id: "aaaaaaaaaaa" }, // duplicate in hist
    { id: "bad-id" },
  ],
  pos: {
    bbbbbbbbbbb: [120, 600, 10],
    ccccccccccc: [580, 600, 20],
    ddddddddddd: [5, 0, 30],
    eeeeeeeeeee: [1, 1, 40], // pos-only watched outside hist
    fffffffffff: [60, 600, 50], // pos-only partial outside hist
  },
});
assert.deepEqual(derived, ["aaaaaaaaaaa", "ccccccccccc", "ddddddddddd", "eeeeeeeeeee"]);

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

// Partial pos overrides watchedSet; null/undefined/zero-len pos falls back to watchedSet
const watchedSet = new Set(["histOnly111", "partial1111"]);
assert.equal(isVideoWatched("histOnly111", undefined, watchedSet), true);
assert.equal(isVideoWatched("histOnly111", null, watchedSet), true);
assert.equal(isVideoWatched("partial1111", [120, 600], watchedSet), false);
assert.equal(isVideoWatched("nearEnd1111", [580, 600], new Set()), true);
assert.equal(isVideoWatched("unwatched11", null, watchedSet), false);

assert.equal(progressFraction(null, true), 1);
assert.equal(progressFraction([120, 600], false), 0.2);
assert.equal(progressFraction([560, 600], false), 1);
assert.equal(progressFraction(null, false), 0);

// ---------------------------------------------------------------- locallib integration tests
const storage = new Map();
globalThis.localStorage = {
  getItem: (k) => (storage.has(k) ? storage.get(k) : null),
  setItem: (k, v) => storage.set(k, String(v)),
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

// 1) Mark unwatched video as watched (known length)
assert.equal(libGet().watched.includes(VID_WL), false);
const markKnown = libPost("watched", { id: VID_WL, watched: true, meta: { id: VID_WL, title: "WL", len: 600 } });
assert.deepEqual(markKnown, { ok: true, watched: true, pos: [600, 600] });
assert.equal(libGet().watched.includes(VID_WL), true);
assert.deepEqual(libQuery("pos", new URLSearchParams("ids=" + VID_WL)), { [VID_WL]: [600, 600] });
assert.equal(libQuery("hist", new URLSearchParams("")).items[0].id, VID_WL);
assert.deepEqual(snapNonWatch(), baseline);

// "Reload": re-read from localStorage
assert.equal(libGet().watched.includes(VID_WL), true);

// 2) Mark watched video as not watched -> clears hist + pos, preserves non-watch lists
const unmarkKnown = libPost("watched", { id: VID_WL, watched: false });
assert.deepEqual(unmarkKnown, { ok: true, watched: false, pos: null });
assert.equal(libGet().watched.includes(VID_WL), false);
assert.deepEqual(libQuery("pos", new URLSearchParams("ids=" + VID_WL)), {});
assert.equal(libQuery("hist", new URLSearchParams("")).items.some((x) => x.id === VID_WL), false);
assert.deepEqual(snapNonWatch(), baseline);

// 3) Unknown length video (len=0) -> [1, 1] in pos, 0 in hist, cleanly cleared on unmark
const markUnknown = libPost("watched", { id: VID_SHORT, watched: true, meta: { id: VID_SHORT, title: "Short", len: 0 } });
assert.deepEqual(markUnknown, { ok: true, watched: true, pos: [1, 1] });
assert.equal(libGet().watched.includes(VID_SHORT), true);
assert.equal(libQuery("hist", new URLSearchParams("")).items[0].len, 0);
libPost("watched", { id: VID_SHORT, watched: false });
assert.equal(libGet().watched.includes(VID_SHORT), false);
assert.deepEqual(libQuery("pos", new URLSearchParams("ids=" + VID_SHORT)), {});

// 4) Partially watched (<93%) upgrades cleanly without losing metadata
libPost("pos", { id: VID_PART, t: 120, len: 600, meta: { id: VID_PART, title: "Part", len: 600 } });
assert.equal(libGet().watched.includes(VID_PART), false);
const markPart = libPost("watched", { id: VID_PART, watched: true, meta: { id: VID_PART, title: "", len: 0 } });
assert.deepEqual(markPart, { ok: true, watched: true, pos: [600, 600] });
assert.equal(libGet().watched.includes(VID_PART), true);
const partHist = libQuery("hist", new URLSearchParams("")).items.filter((x) => x.id === VID_PART);
assert.equal(partHist.length, 1);
assert.equal(partHist[0].title, "Part");
assert.equal(partHist[0].len, 600);

// 5) Near-end resume progress (>=93%) clears completely on unmark
libPost("pos", { id: VID_NEAR, t: 580, len: 600, meta: { id: VID_NEAR, title: "Near", len: 600 } });
assert.equal(libGet().watched.includes(VID_NEAR), true);
libPost("watched", { id: VID_NEAR, watched: false });
assert.equal(libGet().watched.includes(VID_NEAR), false);
assert.deepEqual(libQuery("pos", new URLSearchParams("ids=" + VID_NEAR)), {});
assert.equal(libQuery("hist", new URLSearchParams("")).items.some((x) => x.id === VID_NEAR), false);

// 6) History-only imported item clears cleanly on unmark
const rawLib = JSON.parse(storage.get("yt.library"));
rawLib.hist.unshift({ id: VID_IMP, title: "Imported", author: "", authorId: "", len: 0, published: 0, views: 0, at: 50 });
storage.set("yt.library", JSON.stringify(rawLib));
assert.equal(libGet().watched.includes(VID_IMP), true);
libPost("watched", { id: VID_IMP, watched: false });
assert.equal(libGet().watched.includes(VID_IMP), false);
assert.equal(libQuery("hist", new URLSearchParams("")).items.some((x) => x.id === VID_IMP), false);
assert.deepEqual(snapNonWatch(), baseline);
assert.ok(plCreated.id.startsWith("HP"));

// 7) Validation checks
for (const badId of ["", "bad", "../escape"]) {
  assert.throws(() => libPost("watched", { id: badId, watched: true }), (e) => e.status === 400);
}
for (const badFlag of [null, "true", 1, 0]) {
  assert.throws(() => libPost("watched", { id: VID_WL, watched: badFlag }), (e) => e.status === 400);
}

console.log("watched state: ok");
