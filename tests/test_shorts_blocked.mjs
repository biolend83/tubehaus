// node tests/test_shorts_blocked.mjs
// Run the Shorts view with a simulated viewport and player. Only observed slides can start.
import { matchesLanguage } from "../web/y/recommendation-language.js";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { setImmediate as tick } from "node:timers/promises";

const source = readFileSync(new URL("../web/y/watch.js", import.meta.url), "utf8");
const view = source.slice(source.indexOf("export async function shorts(")).replace("export ", "");
const core = readFileSync(new URL("../web/y/core.js", import.meta.url), "utf8");
const start = core.indexOf("function atrack(");
const atrack = runInNewContext("(" + core.slice(start, core.indexOf("\n}", start) + 2) + ")", {
  URL, location: { href: "https://example.org/" },
});
const audio = (lang, original) => ({
  type: "audio/mp4", url: "/stream", audioTrack: { id: lang + ".0", isDefault: original },
});
const hidden = { id: "hidden", authorId: "UC1" };
const visible = { id: "visible", authorId: "UC2" };
const noop = () => {};

async function feed({ settings = { recLanguages: [] }, source = "", first = hidden.id, automatic = false, ids = ["hidden", "visible"], cached = [], next = [], fallback = [], pending, fast, loading, blocked = true, channel = null } = {}) {
  const known = new Map(), slides = new Map(), played = [], stopped = [], errors = [], urls = [];
  const state = { blockedCh: blocked ? { UC1: "Hidden channel" } : {} };
  const remember = (items) => { for (const v of items) known.set(v.id, v); return items; };
  remember(cached);
  let observe;
  class Observer {
    constructor(fn) { observe = fn; }
    observe(s) { slides.set(s.dataset.id, s); }
    unobserve(s) { slides.delete(s.dataset.id); }
  }
  function el(html = "") {
    const children = new Map();
    return {
      dataset: { id: html.match(/data-id="([^"]+)"/)?.[1] },
      style: { setProperty: noop }, classList: { add: noop, remove: noop, toggle: noop },
      append: noop, prepend: noop, remove: noop, addEventListener: noop,
      querySelector(key) {
        if (!children.has(key)) children.set(key, el());
        return children.get(key);
      },
    };
  }
  const player = {
    root: el(), video: el(), on: {}, q: () => el(), mediaSession: noop,
    load: async (v) => {
      if (loading && v.id === visible.id) await loading.promise;
      player.info = { videoId: v.id };
      played.push(v.id);
    },
    stop: () => { stopped.push(player.info?.videoId); player.info = null; },
    audioOpts: () => [], preloadShort: noop, showErr: (message) => errors.push(message) };
  player.video.pause = () => stopped.push("pause:" + player.info.videoId);
  const shorts = runInNewContext(view + "\nshorts", {
    settings, matchesLanguage, atrack, state, known, remember, player, el, W: {}, pageCleanup: [], incognito: { on: true },
    $: (selector) => selector === "#popup.show" ? null : el(), esc: String, icon: noop, thumb: noop, $t: String, REGION: "US",
    sessionStorage: { getItem: (k) => (k === "yt.shortsCh" ? channel : k === "yt.shortsSource" ? source : JSON.stringify(ids)) },
    history: { replaceState: (_, __, url) => urls.push(url) }, IntersectionObserver: Observer, addEventListener: noop,
    lib: async () => ({ items: next }), api: typeof fallback === "function" ? fallback : async () => fallback, norm: remember, normVideo: (v) => v,
    videoInfoFast: async (id) => fast ? { id, partial: true, ...fast } : id === visible.id && pending ? pending.promise : { id, partial: true },
    videoInfo: async (id) => {
      const item = cached.find((v) => v.id === id);
      await tick();
      if (id === visible.id) return pending?.promise || visible;
      return item || hidden;
    },
    prefetch: noop, flushRecSig: noop, stopPlayer: () => player.stop(), hasPos: () => true,
    pickThumb: noop, avatar: noop, subBtn: noop, inList: noop,
    videoMenu: (_, v, ctx) => { state.blockedCh[v.authorId] = "Blocked"; ctx.onBlock(v.authorId); },
  });
  await shorts(el(), first, () => true, automatic);
  await tick();
  const enter = async (id) => {
    observe([{ target: slides.get(id), isIntersecting: true, intersectionRatio: 1 }]);
    await tick();
    await tick();
  };
  return { slides, played, enter, stopped, errors, known, urls };
}

// The saved queue has IDs only. The fast response lacks a channel ID.
const queue = await feed();
await queue.enter(hidden.id);
assert.deepEqual(queue.played, []);
assert(!queue.slides.has(hidden.id));
assert.deepEqual(queue.urls, []);
await queue.enter(visible.id);
assert.deepEqual(queue.played, [visible.id]);

// Known channels, newly recommended items and the search fallback.
const another = { ...hidden, id: "another" };
for (const options of [{ cached: [hidden] }, { next: [another] }, { fallback: [another] }]) {
  const { slides } = await feed(options);
  assert(!slides.has(options.cached ? hidden.id : another.id));
}

// Filtering a page down to a single slide must not send us back to page one.
const pages = [];
const paged = await feed({ ids: ["hidden"], cached: [hidden], fallback: (url) => {
  const page = Number(new URL(url, "https://example.org").searchParams.get("page"));
  pages.push(page);
  return page === 1 ? [another, visible] : [another, visible, { ...visible, id: "later" }];
} });
await paged.enter(visible.id);
assert.deepEqual(pages, [1, 2]);
assert.deepEqual([...paged.slides.keys()], [visible.id, "later"]);

// A page without any usable slides cannot trigger a scroll to request the next one.
const filtered = await feed({ ids: ["hidden"], cached: [hidden], fallback: (url) =>
  url.endsWith("page=1") ? [another] : [visible] });
assert.deepEqual([...filtered.slides.keys()], [visible.id]);

const open = await feed({ blocked: false, next: [another] });
await open.enter(hidden.id);
assert.deepEqual(open.played, [hidden.id]);
open.slides.get(hidden.id).querySelector(".more").onclick({});
assert.deepEqual([...open.slides.keys()], [visible.id]);
// A swipe moves the player before the next Short's metadata is available.
for (const fails of [false, true]) {
  const pending = Promise.withResolvers();
  const swipe = await feed({ blocked: false, pending });
  await swipe.enter(hidden.id);
  await swipe.enter(visible.id);
  swipe.slides.get(hidden.id).querySelector(".more").onclick({});
  assert.deepEqual(swipe.stopped, [hidden.id]);
  assert(swipe.slides.has(visible.id));
  if (fails) pending.reject(new Error("offline"));
  else pending.resolve(visible);
  await tick();
  assert.deepEqual(swipe.played, fails ? [hidden.id] : [hidden.id, visible.id]);
  assert.deepEqual(swipe.errors, fails ? ["offline"] : []);
}

// A menu opened on the old slide must not block or cancel the replacement load.
const loading = Promise.withResolvers();
const switching = await feed({ blocked: false, loading });
await switching.enter(hidden.id);
await switching.enter(visible.id);
switching.slides.get(hidden.id).querySelector(".more").onclick({});
assert.deepEqual(switching.stopped, ["pause:hidden"]);
assert.deepEqual([...switching.slides.keys()], [visible.id]);
loading.resolve();
await tick();
assert.deepEqual(switching.played, [hidden.id, visible.id]);

// A successful full response can still have no channel ID.
for (const [blocked, cached, playable] of [[true, [], false], [true, [visible], true], [false, [], true]]) {
  const feedWithMissingId = await feed({ blocked, cached, pending: { promise: Promise.resolve({ id: visible.id, authorId: "" }) } });
  await feedWithMissingId.enter(visible.id);
  assert.deepEqual(feedWithMissingId.played, playable ? [visible.id] : []);
  if (cached.length) assert.equal(feedWithMissingId.known.get(visible.id).authorId, visible.authorId);
}

// Opened on purpose: from the hidden channel's own page, or by a link. What comes after a link is still filtered.
const own = await feed({ cached: [hidden], channel: "UC1" });
await own.enter(hidden.id);
assert.deepEqual(own.played, [hidden.id]);
own.slides.get(hidden.id).querySelector(".more").onclick({});
assert(!own.slides.has(hidden.id));
const link = await feed({ ids: ["visible"], cached: [hidden], next: [another] });
await link.enter(hidden.id);
assert.deepEqual(link.played, [hidden.id]);
assert(!link.slides.has("another"));
// Language filters apply to recommended slides, never the explicit link or subscription queue.
const settings = { recLanguages: ["en"], hideUnknownLanguage: true };
const french = { id: "fr", title: "Comment faire une vidéo" };
const english = { ...visible, title: "How to make a video" };
const languages = await feed({ settings, ids: [], blocked: false, next: [{ ...french, defaultAudioLanguage: "fr" }], fallback: [english] });
assert(!languages.slides.has(french.id));
assert(languages.slides.has(english.id));
await languages.enter(hidden.id);
await languages.enter(english.id);
assert.deepEqual(languages.played, [hidden.id, english.id]);
const sub = await feed({ settings, cached: [french], ids: ["hidden", "fr"], blocked: false });
await sub.enter("fr");
assert.deepEqual(sub.played, ["fr"]);
const stale = await feed({ settings, source: "recommended", cached: [french], ids: ["hidden", "fr"], blocked: false });
await stale.enter("fr");
assert.deepEqual(stale.played, []);
const pending = {
  promise: Promise.resolve({ ...english, adaptiveFormats: [audio("en", false), audio("fr", true)] }),
};
const dubbed = await feed({ settings, ids: [], next: [english], pending });
await dubbed.enter(english.id);
assert.deepEqual(dubbed.played, []);
// A foreign title cannot veto matching original audio in either recommendation pool.
const titled = { ...visible, title: french.title };
for (const pool of [{ next: [titled] }, { fallback: [titled] }]) {
  const original = { type: "audio/mp4", url: "/stream?xtags=acont%3Doriginal%3Alang%3Den" };
  const full = { ...titled, adaptiveFormats: [audio("fr", false), original] };
  const result = await feed({ settings, ids: [], ...pool, pending: { promise: Promise.resolve(full) } });
  assert(result.slides.has(titled.id));
  await result.enter(titled.id);
  assert.deepEqual(result.played, [titled.id]);
}
// ID-only sequence neighbors wait for details. An upload title must not beat
// the full title, and an unapproved ID must never become a reloadable link.
for (const [fastTitle, details, accepted] of [
  [english.title, { title: french.title }, false],
  [french.title, { title: english.title }, true],
  ["", { adaptiveFormats: [audio("en", true)] }, true],
  ["", {}, false],
]) {
  const full = Promise.withResolvers();
  const sequence = await feed({ settings, ids: [], next: [{ id: visible.id }], pending: full,
    fast: { title: fastTitle, authorId: visible.authorId } });
  assert(sequence.slides.has(visible.id));
  await sequence.enter(visible.id);
  assert.deepEqual(sequence.played, []);
  assert.deepEqual(sequence.urls, []);
  full.resolve({ ...visible, ...details });
  await tick();
  assert.deepEqual(sequence.played, accepted ? [visible.id] : []);
  assert.deepEqual(sequence.urls, accepted ? ["/shorts/visible"] : []);
  assert.equal(sequence.slides.has(visible.id), accepted);
}
// The same ID is filtered on automatic tab entry but plays when explicitly opened.
for (const automatic of [true, false]) {
  const tab = await feed({ settings, first: english.id, automatic, source: "recommended",
    cached: [english], ids: [english.id], pending });
  await tab.enter(english.id);
  assert.deepEqual(tab.played, automatic ? [] : [english.id]);
}
// Run the actual tab route. Its fallback subscription queue is exempt, while
// recommendations appended to that queue are still checked against original audio.
const main = readFileSync(new URL("../web/y/main.js", import.meta.url), "utf8");
const tabStart = main.indexOf("async (page, m, alive) =>", main.indexOf('name: "shorts"'));
const route = main.slice(tabStart, main.indexOf(', { name: "shorts" }', tabStart));
for (const subscriptions of [false, true]) {
  const queue = {};
  const tab = runInNewContext("(" + route + ")", {
    settings, matchesLanguage, REGION: "US",
    lib: async (path) => ({ items: path === "feed" ? [{ ...french, short: true }, english] : subscriptions ? [] : [titled] }),
    remember: (items) => (queue.cached = items),
    P: { shortsQueue: (ids, source) => Object.assign(queue, { ids, source }) },
    shorts: (_, first, alive, automatic) => feed({ settings, ...queue, first, automatic, blocked: false,
      next: subscriptions ? [english] : [], pending }),
  });
  const result = await tab({}, [], () => true);
  assert.equal(queue.source, subscriptions ? "subscriptions" : "recommended");
  assert.deepEqual(Array.from(queue.ids), [subscriptions ? french.id : titled.id]);
  if (subscriptions) await result.enter(french.id);
  await result.enter(english.id);
  assert.deepEqual(result.played, subscriptions ? [french.id] : []);
}
console.log("Shorts hidden channels and languages: ok");
