// node tests/test_shorts_blocked.mjs
// Run the Shorts view with a simulated viewport and player. Only observed slides can start.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { setImmediate as tick } from "node:timers/promises";

const source = readFileSync(new URL("../web/y/watch.js", import.meta.url), "utf8");
const view = source.slice(source.indexOf("export async function shorts(")).replace("export ", "");
const hidden = { id: "hidden", authorId: "UC1" };
const visible = { id: "visible", authorId: "UC2" };
const noop = () => {};

async function feed({ ids = ["hidden", "visible"], cached = [], next = [], fallback = [], blocked = true } = {}) {
  const known = new Map(), slides = new Map(), played = [];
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
  const player = { root: el(), video: el(), on: {}, load: async (v) => played.push(v.id),
    audioOpts: () => [], preloadShort: noop, showErr: assert.fail };
  const shorts = runInNewContext(view + "\nshorts", {
    state, known, remember, player, el, W: {}, pageCleanup: [], incognito: { on: true },
    $: () => el(), esc: String, icon: noop, thumb: noop, $t: String, REGION: "US",
    sessionStorage: { getItem: () => JSON.stringify(ids) },
    history: { replaceState: noop }, IntersectionObserver: Observer, addEventListener: noop,
    lib: async () => ({ items: next }), api: typeof fallback === "function" ? fallback : async () => fallback, norm: remember, normVideo: (v) => v,
    videoInfoFast: async (id) => ({ id, partial: true }),
    videoInfo: async (id) => { await tick(); return id === hidden.id ? hidden : visible; },
    prefetch: noop, flushRecSig: noop, stopPlayer: noop, hasPos: () => true,
    pickThumb: noop, avatar: noop, subBtn: noop, inList: noop,
    videoMenu: (_, v, ctx) => { state.blockedCh[v.authorId] = "Blocked"; ctx.onBlock(v.authorId); },
  });
  await shorts(el(), [null, hidden.id], () => true);
  await tick();
  const enter = async (id) => {
    observe([{ target: slides.get(id), isIntersecting: true, intersectionRatio: 1 }]);
    await tick();
    await tick();
  };
  return { slides, played, enter };
}

// The saved queue has IDs only. The fast response lacks a channel ID.
const queue = await feed();
await queue.enter(hidden.id);
assert.deepEqual(queue.played, []);
assert(!queue.slides.has(hidden.id));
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
console.log("Shorts hidden channels: ok");
