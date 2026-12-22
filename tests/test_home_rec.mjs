// node tests/test_home_rec.mjs
import { matchesLanguage, recommendationPager } from "../web/y/recommendation-language.js";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import assert from "node:assert/strict";
import { isMusic, musicChannels, musicFilter, homeMusicFilter, withTimeout, serverHomeUsable, recOn, recTick, recRestart, recDoneOnHide } from "../web/y/homerec.js";

const v = (id, authorId, title, author = "Someone") => ({ id, authorId, author, title });

// songs: a "- Topic" or VEVO channel, or a title that says it is one
assert.equal(isMusic(v("a", "UCx", "Song", "Band - Topic")), true);
assert.equal(isMusic(v("a", "UCx", "Song", "BandVEVO")), true);
assert.equal(isMusic(v("a", "UCvevo", "Song")), true);
assert.equal(isMusic(v("a", "UCx", "Band - Song (Official Music Video)")), true);
assert.equal(isMusic(v("a", "UCx", "Song [Lyrics]")), true);
assert.equal(isMusic(v("a", "UCx", "How to fix a bike")), false);

// a channel with 3+ recent uploads, 60 % or more of them songs, is a music channel
const sample = [
  v("1", "UCm", "One (Official Video)"), v("2", "UCm", "Two (Official Audio)"), v("3", "UCm", "Behind the scenes"),
  v("4", "UCt", "Tour vlog"), v("5", "UCt", "Three (lyrics)"), v("6", "UCt", "Q&A"),
  v("7", "UCs", "Four (Official Video)"), v("8", "UCs", "Five (Official Video)"),
];
assert.deepEqual([...musicChannels(sample)], ["UCm"]);
assert.deepEqual([...musicChannels([])], []);
const list = [v("a", "UCm", "Behind the scenes 2"), v("b", "UCt", "Tour vlog 2"), v("c", "UCt", "Six (Lyric Video)"), v("d", "UCo", "Cooking")];
assert.deepEqual(musicFilter(list, sample).map((x) => x.id), ["b", "d"]);
assert.deepEqual(musicFilter(list, []).map((x) => x.id), ["a", "b", "d"]);
assert.equal(list.length, 4);   // the list itself is left alone

// the server's Home holds a few of a channel's uploads: it is judged by the feed's (about 15 each), as without it
const feed = Array.from({ length: 15 }, (_, i) => v(`f${i}`, "UCb", i < 10 ? `Song ${i} (Official Music Video)` : `Song ${i}`));
const home = [feed[0], feed[10], feed[11], v("x", "UCo", "Cooking")];
assert.deepEqual(homeMusicFilter(home, feed).map((x) => x.id), ["x"]);
assert.deepEqual(homeMusicFilter(home, null).map((x) => x.id), ["f10", "f11", "x"]);    // no feed: Home itself
assert.deepEqual(homeMusicFilter(home, []).map((x) => x.id), ["f10", "f11", "x"]);

// a slow or failed answer becomes null, so Home falls back to its own mix
const later = (ms, x) => new Promise((r) => setTimeout(() => r(x), ms));
assert.equal(await withTimeout(later(200, { items: [1] }), 20), null);
assert.equal(await withTimeout(Promise.reject(new Error("409")), 1000), null);
assert.deepEqual(await withTimeout(later(5, { items: [1] }), 1000), { items: [1] });
assert.equal(await withTimeout(Promise.resolve(0), 50), 0);

assert.equal(serverHomeUsable(null), false);
assert.equal(serverHomeUsable(undefined), false);
assert.equal(serverHomeUsable({}), false);
assert.equal(serverHomeUsable({ items: [] }), false);
assert.equal(serverHomeUsable({ items: "x" }), false);
assert.equal(serverHomeUsable({ error: "off" }), false);
assert.equal(serverHomeUsable({ items: [{ id: "aaaaaaaaaaa" }], personal: false }), true);

// a regular video's viewing: only time watched with both switches on counts
assert.equal(recOn(undefined), false);
assert.equal(recOn({ learn: true, home: false }), false);
assert.equal(recOn({ learn: false, home: true }), false);
assert.equal(recOn({ learn: true, home: true }), true);
const w = { sigT: 0, sigAt: 1000, sigSent: false, sigOn: false };
for (let i = 0; i < 1200; i++) recTick(w, false, 1, 2000);     // 20 minutes with "Personal recommendations" off
assert.equal(w.sigT, 0);
recTick(w, true, 1, 5000);                                     // switched on while it plays: a new viewing from now
assert.deepEqual(w, { sigT: 0, sigAt: 5000, sigSent: false, sigOn: true });
for (let i = 0; i < 60; i++) recTick(w, true, 1, 6000);
recTick(w, true, 30, 6000);                                    // a seek isn't watching
assert.equal(w.sigT, 60);
assert.equal(w.sigAt, 5000);
w.sigSent = true;
recTick(w, false, 1, 7000);                                    // switched off: nothing of it is sent any more
assert.deepEqual(w, { sigT: 0, sigAt: 7000, sigSent: false, sigOn: false });
// resetting what was learned starts it anew too: only what is watched after the reset counts
const r = { sigT: 300, sigAt: 1000, sigSent: true, sigOn: true };
recRestart(r, 9000);
assert.deepEqual(r, { sigT: 0, sigAt: 9000, sigSent: false, sigOn: true });

// hiding the tab with the video paused doesn't end the viewing: it may be watched to the end later
assert.equal(recDoneOnHide({ paused: true, ended: false }), false);
assert.equal(recDoneOnHide({ paused: false, ended: false }), false);
assert.equal(recDoneOnHide({ paused: true, ended: true }), true);
assert.equal(recDoneOnHide(null), false);

console.log("home recommendations: ok");

// Recommendation languages are independent of the UI. No selection disables both filters.
const prefs = { lang: "fr", recLanguages: ["en", "ru"], hideUnknownLanguage: true };
const en = { id: "en", title: "How to build a PC" };
const ru = { id: "ru", title: "Как собрать компьютер" };
const es = { id: "es", title: "Cómo hacer un vídeo" };
for (const item of [en, ru, es, {}]) assert(matchesLanguage(item, { recLanguages: [], hideUnknownLanguage: true }));
for (const item of [en, ru, { ...es, defaultAudioLanguage: "EN-us" }, { title: "42", desc: ru.title }]) {
  assert(matchesLanguage(item, prefs));
}
for (const item of [es, { ...en, defaultAudioLanguage: "de-DE" }, { title: "Як зробити відео" }]) {
  assert(!matchesLanguage(item, { ...prefs, hideUnknownLanguage: false }));
}
for (const title of ["", "AI", "2026 🔥 #shorts", "Minecraft", "Hello Привет", "https://example.com/how-to"]) {
  assert(matchesLanguage({ title }, { ...prefs, hideUnknownLanguage: false }));
  assert(!matchesLanguage({ title }, prefs));
}
for (const [lang, title] of Object.entries({
  en: en.title, ru: ru.title, es: es.title, uk: "Як зробити відео", ja: "日本の旅と料理", zh: "中国美食教程",
  ko: "오늘의 새로운 영상", hi: "आज का वीडियो", bn: "আজকের খবর", ar: "طريقة عمل القهوة",
  fr: "Comment faire du pain", de: "Wie funktioniert das", id: "Cara membuat video", pt: "Como fazer um vídeo",
  vi: "Hướng dẫn làm bánh", tr: "Bu nasıl yapılır", pl: "Jak zrobić zdjęcie", it: "Come fare la pizza",
})) assert(matchesLanguage({ title }, { recLanguages: [lang], hideUnknownLanguage: true }), title);

const calls = [];
const nextPage = recommendationPager(async (n) => {
  calls.push(n);
  return [[es], [es, en], [ru], [ru]][n - 1];
}, prefs, 2);
assert.deepEqual(await nextPage(), [en, ru]);
assert.deepEqual(await nextPage(), []);
assert.deepEqual(await nextPage(), []);
assert.deepEqual(calls, [1, 2, 3, 4]);
let pages = 0;
const none = recommendationPager(async () => [{ ...es, id: ++pages }], prefs, 1);
assert.deepEqual(await none(), []);
assert.equal(pages, 3);
const plain = recommendationPager(async () => [es], {}, 10);
assert.deepEqual(await plain(), [es]);
// Retry the failed page, both with and without a filter. A partial batch
// is still usable and must not permanently stop the pager.
for (const options of [{}, prefs]) {
  const attempts = [];
  const retry = recommendationPager(async (page) => {
    attempts.push(page);
    if (attempts.length === 1) throw new Error("offline");
    return [en];
  }, options, 1);
  await assert.rejects(retry(), /offline/);
  assert.deepEqual(await retry(), [en]);
  assert.deepEqual(attempts, [1, 1]);
}
const attempts = [];
const partial = recommendationPager(async (page) => {
  attempts.push(page);
  if (attempts.length === 2) throw new Error("offline");
  return page === 1 ? [en] : page === 2 ? [ru] : [];
}, prefs, 2);
assert.deepEqual(await partial(), [en]);
assert.deepEqual(await partial(), [ru]);
assert.deepEqual(attempts, [1, 2, 2, 3]);

// The Shorts tab can check audio on activation. A Home shelf only has the list metadata.
const popular = recommendationPager(async () => [es, { ...en, defaultAudioLanguage: "fr" }], prefs, 1, { pendingDetails: true });
assert.deepEqual(await popular(), [es]);
assert(!matchesLanguage(es, prefs));

// A slow Home shelf must not replace the subscription queue after navigation.
const pageSource = readFileSync(new URL("../web/y/pages.js", import.meta.url), "utf8");
const shelf = pageSource.slice(pageSource.indexOf("async function shortsShelf("), pageSource.indexOf("const FILTERS ="));
for (const current of [true, false]) {
  const started = Promise.withResolvers(), delayed = Promise.withResolvers();
  let active = true, source = "subscriptions";
  const render = runInNewContext(shelf + "\nshortsShelf", {
    settings: prefs, matchesLanguage, REGION: "US", lib: async () => ({ items: [] }),
    norm: (x) => x, feedNorm: (x) => x, remember() {}, icon() {}, card() {}, fillProgress() {},
    popularShorts: () => { started.resolve(); return delayed.promise; },
    shortsQueue: (_, name) => { source = name; },
  });
  const box = { hidden: true };
  const done = render(box, () => active);
  await started.promise;
  active = current;
  delayed.resolve([en]);
  await done;
  assert.equal(box.hidden, !current);
  assert.equal(source, current ? "recommended" : "subscriptions");
}

// The mini player stays mounted across settings changes. Exercise its real Next selection
// and settings listener, including the fallback used when all candidates were watched.
const watch = readFileSync(new URL("../web/y/watch.js", import.meta.url), "utf8");
const selection = watch.slice(watch.indexOf("function nextItem()"), watch.indexOf("function prevItem()"));
const unknown = { id: "unknown", title: "AI" };
const W = { info: {}, id: "current", watchedSession: new Set(), related: [en, unknown, es] };
const settings = { ...prefs, autoplay: true };
const state = { hidden: new Set(), blockedCh: {}, route: "watch" };
const core = readFileSync(new URL("../web/y/core.js", import.meta.url), "utf8");
const visibility = core.slice(core.indexOf("function videoVisible("), core.indexOf("export function card("));
const videoVisible = runInNewContext(visibility + "\nvideoVisible", { state, settings });
const queued = [];
let change, queueChange, refreshed = 0;
const player = {
  mode: "mini", next: en,
  setIcons() { this.nextButton = this.next; },
  mediaSession() { this.nextTrack = this.next; },
  updateEndCard(next) { this.preview = next; },
};
const controls = {
  W, settings, matchesLanguage, videoVisible, player, queue: { get: () => queued }, normVideo: (v) => v,
  sessionStorage: { getItem: () => null }, syncMiniBtns: () => refreshed++,
  addEventListener: (name, fn) => {
    if (name === "settings") change = fn;
    if (name === "queuechange") queueChange = fn;
  },
};
const nextItem = runInNewContext(selection + "\nnextItem", controls);
assert.equal(nextItem().v, en);
settings.recLanguages = ["es"];
change({ detail: "recLanguages" });
assert.equal(player.next, es);
assert.equal(player.preview, es);
assert.equal(refreshed, 1);
W.watchedSession.add(es.id);
assert.equal(nextItem().v, es);
settings.hideUnknownLanguage = false;
change({ detail: "hideUnknownLanguage" });
assert.equal(player.next, unknown);
settings.recLanguages = ["de"];
settings.hideUnknownLanguage = true;
change({ detail: "hideUnknownLanguage" });
assert.equal(player.next, null);
assert.equal(player.preview, null);
assert.equal(nextItem(), null);
assert.equal(player.nextTrack, null);
settings.hideUnknownLanguage = false;
change({ detail: "hideUnknownLanguage" });
assert.equal(player.nextTrack, unknown);
settings.hideUnknownLanguage = true;
change({ detail: "hideUnknownLanguage" });
assert.equal(player.nextTrack, null);
queued.push(en);
assert.equal(nextItem().v, en);
W.pl = { id: "manual", videos: [ru, es] };
W.plIndex = 0;
assert.equal(nextItem().v, es);

// Playlist indices refer to raw video positions, even across filtered or repeated cards.
const rendering = watch.slice(watch.indexOf("function renderRelated("), watch.indexOf("function listCard("));
const mix = (playlistId, index) => ({ playlistId, index });
async function renderPages(langs, first, pages) {
  settings.recLanguages = langs;
  Object.assign(W, { related: first.recommendedVideos.slice(), lists: first.recommendedLists,
    relMore: "start", relSeq: 0, pl: null, watchedSession: new Set() });
  const box = {
    isConnected: true, parentElement: { querySelectorAll: () => [] }, querySelector: () => ({}),
    insertAdjacentHTML(_, html) { this.innerHTML += html; },
  };
  const rendered = () => [...box.innerHTML.matchAll(/\[([\w-]+)\]/g)].map((m) => m[1]);
  const { promise, resolve } = Promise.withResolvers();
  let i = 0;
  const render = runInNewContext(rendering + "\nrenderRelated", {
    ...controls, norm: (vs) => vs,
    $: () => box, $t: String,
    card: (v) => videoVisible(v) ? "[" + v.id + "]" : "", listCard: (p) => "[" + p.playlistId + "]",
    fillProgress() {}, infinite: (_, load) => resolve(load),
    api: async () => ({ ...pages[i++], continuation: "page-" + i }),
  });
  render({});
  const load = await promise;
  while (i < pages.length) await load();
  return rendered();
}
queued.length = 0;
const second = { ...en, id: "second" };
// An unwatched continuation replaces the live fallback during the countdown.
const live = { ...en, live: true };
player.next = player.preview = live;
await renderPages([], { recommendedVideos: [live], recommendedLists: [] }, [
  { recommendedVideos: [second] },
]);
assert.equal(player.next, second);
assert.equal(player.preview, second);
// "Play next" during the countdown changes both the card and the playback target.
runInNewContext(watch.slice(watch.indexOf('addEventListener("queuechange"'), watch.indexOf('addEventListener("plmore"')), controls);
player.info = { videoId: W.id };
queued.push(ru);
queueChange();
assert.equal(player.preview, ru);
assert.equal(nextItem().v, ru);
assert.equal(player.nextTrack, ru);
queued.length = 0;
queueChange();
assert.equal(player.preview, second);
assert.deepEqual(await renderPages([], { recommendedVideos: [en], recommendedLists: [] }, [
  { recommendedVideos: [en, second, second, ru], recommendedLists: [mix("P", 1)] },
]), ["en", "P", "second", "ru"]);
settings.recLanguages = ["ru"];
change({ detail: "recLanguages" });
assert.equal(player.next, ru);
const fr = { id: "fr", title: "Comment faire du pain" };
assert.deepEqual(await renderPages(["en"], { recommendedVideos: [es, en], recommendedLists: [mix("P", 1)] }, [
  { recommendedVideos: [en, second], recommendedLists: [mix("Q", 1)] },
  { recommendedVideos: [es, fr] },
  { recommendedVideos: [unknown] },
  { recommendedVideos: [ru] },
]), ["P", "en", "Q", "second"]);
assert.deepEqual(Array.from(W.related, (v) => v.id), ["es", "en", "second", "fr", "unknown", "ru"]);
for (const lang of ["fr", "ru"]) {
  settings.recLanguages = [lang];
  change({ detail: "recLanguages" });
  assert.equal(player.next.id, lang);
  assert.equal(nextItem().v.id, lang);
}

// A watched first page should fall through to a visible recommendation on a later page.
// The mini player may be over a channel page, where blocked channels' cards are allowed.
const blocked = { ...en, id: "blocked", authorId: "UC1" };
const hidden = { ...en, id: "hidden" };
const short = { ...en, id: "short", short: true };
state.route = "channel";
state.hidden.add(hidden.id);
state.blockedCh.UC1 = "Blocked";
assert(videoVisible(blocked, true));
assert(!videoVisible(hidden, true));
settings.hideShorts = true;
// With all languages enabled, the first usable video can arrive on a later page.
player.next = player.nextButton = player.nextTrack = null;
assert.deepEqual(await renderPages([], { recommendedVideos: [blocked, hidden], recommendedLists: [] }, [
  { recommendedVideos: [short, second] },
]), ["second"]);
assert.equal(player.next, second);
assert.equal(player.nextButton, second);
assert.equal(player.nextTrack, second);

await renderPages([], { recommendedVideos: [en], recommendedLists: [] }, [
  { recommendedVideos: [blocked, hidden, short, second] },
]);
W.watchedSession.add(en.id);
assert.equal(nextItem().v, second);
state.hidden.add(second.id);
assert.equal(nextItem().v, en);   // watched fallback
state.hidden.add(en.id);
assert.equal(nextItem(), null);
delete state.blockedCh.UC1;
assert.equal(nextItem().v, blocked);
state.blockedCh.UC1 = "Blocked";
state.hidden.delete(hidden.id);
assert.equal(nextItem().v, hidden);
state.hidden.add(hidden.id);
settings.hideShorts = false;
assert.equal(nextItem().v, short);
queued.push(blocked);
assert.equal(nextItem().v, blocked);
W.pl = { id: "manual", videos: [en, hidden] };
W.plIndex = 0;
assert.equal(nextItem().v, hidden);
console.log("Recommendation languages and visibility: ok");
