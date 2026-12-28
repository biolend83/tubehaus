// Music: the apps' Music tab on the web. Albums and artists from YouTube Music, songs from YouTube,
// lyrics from LRCLIB, all through this server (/api/p/yt/music/*). Sound only: an <audio> element with
// Shaka leaving the video streams out, so a song plays like in a music app and keeps going on a locked phone.
import { $, $$, esc, icon, api, lib, local, toast, thumb, fmtTime, el, IPHONE, siteName, modeReady, settings, incognito, MUSIC_LIKES_MAX } from "./util.js";
import { player, navigate, popup, mi, videoInfoFast, state } from "./core.js";
import { sound } from "./sound.js";
import { loadShaka } from "./player.js";
import { $t, LANG, REGION, ready } from "./i18n.js";
import { topicShelves } from "./pages.js";

// ---------------------------------------------------------------- server
const M = "/api/p/yt/music/";
const get = (what, p = {}, ttl = 600000) => api(`${M}${what}?${new URLSearchParams({ ...p, hl: LANG, region: REGION })}`, { ttl });
const img = (u) => `${M}img?u=${encodeURIComponent(u)}`;
// a song's picture: the album cover when YouTube Music gave one, else the video's thumbnail (cropped square by CSS)
const cover = (s) => (s.art ? img(s.art) : thumb(s.id, "mqdefault"));
const bigCover = (s) => (s.art ? img(s.art) : thumb(s.id, "maxresdefault"));
const imgTag = (s, big = false) => `<img loading="lazy" alt="" src="${esc(big ? bigCover(s) : cover(s))}"${!s.art && big
  ? ` onerror="this.onerror=null;this.src='${thumb(s.id, "hqdefault")}'" onload="if(this.naturalWidth<=120)this.src='${thumb(s.id, "hqdefault")}'"` : ""}>`;
const slim = (s) => ({ id: s.id, title: s.title || "", artist: s.artist || "", artistId: s.artistId || "", len: s.len || 0, art: s.art || "", album: s.album || "", albumId: s.albumId || "" });

// ---------------------------------------------------------------- what this browser remembers (only here)
// kept in this browser, and on the server too when it keeps a library (not a public instance), so the
// apps and other browsers share it: each change goes up, the server's lists come down when Music opens
const MLISTS = ["recent", "likes", "opened", "searches"];
const mstate = (body) => modeReady.then((pub) => pub ? null : api("/api/p/yt/mstate", body ? { method: "POST", body, quiet: true } : { quiet: true })).catch(() => null);
const store = {
  get: (k) => { const v = local.get("music." + k, []); return Array.isArray(v) ? v : []; },
  set: (k, v) => local.set("music." + k, v),
  push(k, item, max) { const l = [item, ...store.get(k).filter((x) => x.id !== item.id)].slice(0, max); store.set(k, l); mstate({ k, item }); return l; },
  drop(k, id) { store.set(k, store.get(k).filter((x) => x.id !== id)); mstate({ k, drop: id }); },
};
let mSynced = false;
// the server's lists replace these; the first time, what only this browser had goes up first
async function pullMusic() {
  if (!mSynced) {
    mSynced = true;
    const lists = Object.fromEntries(MLISTS.map((k) => [k, store.get(k)]));
    if (MLISTS.some((k) => lists[k].length)) await mstate({ lists });
  }
  const m = await mstate();
  if (!m) return false;
  let changed = false;
  for (const k of MLISTS) if (Array.isArray(m[k]) && JSON.stringify(m[k]) !== JSON.stringify(store.get(k))) { store.set(k, m[k]); changed = true; }
  return changed;
}
const liked = (id) => store.get("likes").some((x) => x.id === id);
function toggleLike(s) {
  if (!s) return;
  if (liked(s.id)) { store.drop("likes", s.id); toast($t("좋아요를 취소했어요")); }
  else { store.push("likes", slim(s), MUSIC_LIKES_MAX); toast($t("좋아요 표시한 곡에 추가했어요")); }
  paint();
}

// ---------------------------------------------------------------- the player
const audio = new Audio();
audio.preload = "auto";
const MP = { queue: [], i: -1, orig: null, shuffle: false, repeat: local.get("music.repeat", "off"), sp: null, from: "",
  radioFor: "", lyrics: null, lyricsFor: "", tab: local.get("music.tab", "queue"), open: false };
const cur = () => MP.queue[MP.i];
let seq = 0;
// "listen together" (party.js): the hooks of the room this player is in, or null
let room = null;
// the sound: this song's loudness, the effects, and a level for fading (between songs, the sleep timer)
const snd = sound(audio, "music");
const FX = { speed: +local.get("music.speed", 1) || 1, pitch: local.get("music.pitch", true) !== false, fade: +local.get("music.fade", 0) || 0,
  sleepAt: 0, sleepEnd: false, inFrom: 0, inNext: false };
// (in a room everyone at the same speed, or they drift apart)
const speed = () => (room ? 1 : FX.speed);
function rate() {
  audio.defaultPlaybackRate = audio.playbackRate = speed();
  audio.preservesPitch = audio.webkitPreservesPitch = FX.pitch;
}
rate();
const SLEEP_FADE = 10000;
// ten times a second while playing: how loud, from the fades
function fadeTick() {
  const now = Date.now(), d = dur(), t = audio.currentTime;
  let v = 1;
  const fs_ = FX.fade || (FX.sleepEnd ? 6 : 0);
  if (FX.fade && FX.inFrom) v = Math.min(v, (now - FX.inFrom) / (FX.fade * 1000));
  // the end of a song, unless it plays again right away
  if (fs_ && d > fs_ * 3 && MP.repeat !== "one" && (FX.sleepEnd || MP.i + 1 < MP.queue.length || MP.repeat === "all")) v = Math.min(v, (d - t) / FX.speed / fs_);
  if (FX.sleepAt) {
    const left = FX.sleepAt - now;
    if (left <= 0) { sleepNow(); return; }
    if (left < SLEEP_FADE) v = Math.min(v, left / SLEEP_FADE);
  }
  snd.fade(v);
}
let ticker = 0;
audio.addEventListener("playing", () => {
  if (FX.inNext) { FX.inNext = false; FX.inFrom = Date.now(); }
  clearInterval(ticker); ticker = setInterval(fadeTick, 100); fadeTick(); });
audio.addEventListener("pause", () => { clearInterval(ticker); ticker = 0; });
// the song's length: the browser's own when it agrees with the listing; iPhone browsers read some streamed
// m4a files at about twice their length, so there the listing's goes (#432)
function dur() {
  const a = audio.duration, l = cur()?.len;
  if (Number.isFinite(a) && a > 0 && (!l || Math.abs(a - l) < 3)) return a;
  return l || (Number.isFinite(a) ? a : 0);
}
function sleepNow() {
  FX.sleepAt = 0; FX.sleepEnd = false;
  room?.away();      // the others in the room listen on
  audio.pause();
  snd.fade(1);
  toast($t("수면 타이머로 멈췄어요"));
}
const musicFx = {
  speed: () => FX.speed,
  setSpeed(x) { FX.speed = x; local.set("music.speed", x); rate(); },
  pitch: () => FX.pitch,
  setPitch(on) { FX.pitch = on; local.set("music.pitch", on); rate(); },
  fade: () => FX.fade,
  setFade(x) { FX.fade = x; local.set("music.fade", x); if (!x) { FX.inFrom = 0; snd.fade(1); } },
  setSleep(min) {
    FX.sleepEnd = min === -1;
    FX.sleepAt = min > 0 ? Date.now() + min * 60000 : 0;
    if (!min) snd.fade(1);
  },
  sleepLeft: () => (FX.sleepEnd ? -1 : FX.sleepAt ? FX.sleepAt - Date.now() : null),
};
async function openSound() { (await import("./soundui.js")).soundDialog(musicFx); }
// an iPad says it is a Mac; its touch screen gives it away
const APPLE_TOUCH = IPHONE || /iPad/.test(navigator.userAgent) || (navigator.platform === "MacIntel" && navigator.maxTouchPoints > 1);

async function engine() {
  if (MP.sp) return MP.sp;
  await loadShaka();
  shaka.polyfill.installAll();
  const sp = new shaka.Player();
  await sp.attach(audio);
  sp.configure({
    manifest: { disableVideo: true, retryParameters: { maxAttempts: 4, baseDelay: 500, backoffFactor: 2, timeout: 20000 } },
    streaming: { bufferingGoal: 90, rebufferingGoal: 1, bufferBehind: 30,
      retryParameters: { maxAttempts: 8, baseDelay: 300, backoffFactor: 1.5, timeout: 30000, stallTimeout: 10000, connectionTimeout: 10000 } },
    abr: { enabled: false, defaultBandwidthEstimate: 1e9 },
  });
  // a stream that breaks while playing: the plain file from where it stopped
  sp.addEventListener("error", (e) => { const s = cur(); if (e.detail?.severity === 2 && s && MP.loaded === s.id && MP.direct !== s.id) direct(s, audio.currentTime); });
  return (MP.sp = sp);
}
// a browser may not let a song begin without a tap (someone who came in by a room's link)
const begin = () => audio.play().catch((e) => { if (e?.name === "NotAllowedError") room?.blocked(); });
// the plain way: the m4a sound track as a file (iPhone without MSE, or when the manifest fails)
async function direct(s, at = 0) {
  if (!s || MP.direct === s.id) { if (s) failed(s); return; }
  MP.direct = s.id;
  await dropEngine();
  if (cur() !== s) return;
  audio.src = `/latest_version?id=${encodeURIComponent(s.id)}&itag=140&local=true`;
  if (at) audio.addEventListener("loadedmetadata", () => { audio.currentTime = at; }, { once: true });
  if (mine) begin();
}
// a song that won't play: the same song again, from where it was, with longer waits (at most 30 s), for as long as
// it is the one on; told once, the bar shows it waiting meanwhile
function failed(s) {
  if (cur() !== s) return;
  const n = MP.retryId === s.id ? ++MP.retries : ((MP.retryId = s.id), (MP.retries = 1));
  if (n === 1) toast($t("이 곡은 재생할 수 없어요") + " · " + $t("다시 시도"));
  const at = audio.currentTime || MP.retryAt || 0;
  MP.retryAt = at;
  $("#mbar")?.classList.add("wait");
  clearTimeout(MP.retryT);
  MP.retryT = setTimeout(() => { if (cur() === s && mine) start(MP.i, { at, told: true }); }, Math.min(30000, 1000 * 2 ** Math.min(n, 5)));
}

// Shaka lets go of the <audio> element (it would keep its own MediaSource on it)
async function dropEngine() {
  const sp = MP.sp;
  MP.sp = null;
  MP.loaded = "";
  if (sp) try { await sp.destroy(); } catch { }
}
// ---------------------------------------------------------------- a music video -> the song's own recording
// Lyrics are timed for the song; a music video adds an intro, a scene, an ending, so they would run early.
// Like YouTube Music, a music video plays as the song (its album track), found once and kept here.
const VIDEOISH = /\b(M\/?V|music video|official (video|audio)|lyrics?( video)?|visuali[sz]er|audio)\b|뮤직비디오|뮤비|[‘’'"“”\[\]|]/i;
const songOfs = () => { const o = local.get("music.songof", {}); return o && typeof o === "object" ? o : {}; };
const asked = new Map();
function songOf(s) {
  if (!s || s.albumId || s.mv || / - Topic$/.test(s.artist) || !VIDEOISH.test(s.title)) return Promise.resolve(null);
  const known = songOfs()[s.id];
  if (known !== undefined) return Promise.resolve(known || null);
  if (!asked.has(s.id)) {
    asked.set(s.id, get("song", { v: s.id, title: s.title, artist: s.artist, len: s.len || 0 }, 21600000)
      .then((d) => {
        const r = d?.song?.id ? slim(d.song) : null;
        const o = songOfs();
        o[s.id] = r || 0;
        const ks = Object.keys(o);
        if (ks.length > 600) for (const k of ks.slice(0, ks.length - 600)) delete o[k];
        local.set("music.songof", o);
        return r;
      }, () => null));        // not now (YouTube didn't answer): the video, and ask again next time
  }
  return asked.get(s.id);
}
const within = (p, ms) => Promise.race([p, new Promise((ok) => setTimeout(() => ok(null), ms))]);
// the same sound already (a few seconds of rounding): keep what was chosen
const swapTo = (s, r) => r && r.id !== s.id && !(s.len && r.len && Math.abs(s.len - r.len) <= 2);

// "Music in this video" doesn't say how long a song is: its own answer does
const lenOf = (s) => (s.len ? Promise.resolve() : videoInfoFast(s.id).then((d) => { if (!s.len) s.len = d?.lengthSeconds || 0; }, () => { }));

async function start(i, { at = 0, auto = false, told = false } = {}) {
  let s = MP.queue[i];
  if (!s) return;
  MP.i = i;
  MP.held = null;
  MP.direct = "";
  MP.loaded = "";
  const my = ++seq;
  snd.level(NaN);
  FX.inFrom = 0;
  FX.inNext = !!FX.fade && !at;
  snd.fade(FX.inNext ? 0 : 1);
  if (player.video && !player.video.paused) player.video.pause();
  show();
  paint();
  take(true);
  keep();
  // (in a room the list's next song is everyone's: the same one, not each its own recording of it)
  const r = room && auto ? null : await within(songOf(s), 4000);
  if (my !== seq) return;
  if (swapTo(s, r)) {
    s = MP.queue[MP.i] = { ...r, mv: s.id, auto: s.auto };   // MP.i: fillIn may have moved it since
    if (MP.orig) MP.orig = MP.orig.map((x) => (x.id === s.mv ? s : x));
    at = 0;
    paint();
    paintQueue();
  }
  if (!auto && !told) room?.chose(at);
  // the next one, while this one plays
  setTimeout(() => songOf(MP.queue[MP.i + 1]), 3000);
  if (!incognito.on) store.push("recent", slim(s), 80);
  if (MP.tab === "lyrics" && MP.open) loadLyrics();
  // how loud YouTube says it is (the server has it from the same answer as the streams)
  if (settings.soundNorm !== false) {
    const id = s.id;
    videoInfoFast(id).then((d) => { if (cur()?.id === id && d && !d.error) snd.level(d.loudnessDb); }, () => { });
  }
  lenOf(s);
  // iPhone and iPad: the plain file. Their MediaSource stops taking pieces when the screen is off or the app is
  // in the background, and then the song never ends: no next song, and the time runs on past its length in silence
  const plain = APPLE_TOUCH || !(window.MediaSource || window.ManagedMediaSource);
  if (plain) { MP.direct = ""; return direct(s, at); }
  try {
    const sp = await engine();
    if (my !== seq) return;
    await sp.load(`/api/manifest/dash/id/${encodeURIComponent(s.id)}?local=true`, at || 0);
    if (my !== seq) return;
    MP.loaded = s.id;
    if (mine) begin();   // not when the video was started meanwhile
  } catch (e) {
    if (my !== seq || e?.code === 7000) return;
    direct(s, at);
  }
  // near the end of the list: carry on with songs like the last one (as music apps do)
  if (MP.repeat === "off" && MP.i >= MP.queue.length - 2) extend();
}
async function extend() {
  const s = MP.queue[MP.queue.length - 1];
  if (!s || MP.radioFor === s.id || (room && !room.lead())) return;   // in a room one member adds them for all
  MP.radioFor = s.id;
  try {
    const d = await get("mix", { list: "RDAMVM" + s.id, v: s.id });
    const have = new Set(MP.queue.map((x) => x.id));
    const add = (d.songs || []).filter((x) => !have.has(x.id)).map((x) => ({ ...slim(x), auto: true }));
    if (add.length) { MP.queue.push(...add); if (MP.orig) MP.orig.push(...add); paintQueue(); }
  } catch { MP.radioFor = ""; }
}
// the listener chose music: a video still loading stays paused, the countdown to the next one stops, and a song still
// being looked up (playVideoMusic) is dropped
const chose = () => { picked++; player.yielded = true; if (player.ended) player.hideEnd(); };
function next(auto = false) {
  const go = (i) => { if (!auto) chose(); return start(i, { auto }); };
  if (auto && FX.sleepEnd) { sleepNow(); return; }
  if (auto && MP.repeat === "one") { audio.currentTime = 0; room?.moved(); audio.play().catch(() => { }); return; }
  if (MP.i + 1 < MP.queue.length) return go(MP.i + 1);
  if (MP.repeat === "all" && MP.queue.length) return go(0);
  if (auto) paint();
}
function prev() {
  const back = pos() > 3 || MP.i <= 0;
  if (!back || !audio.paused) chose();
  if (back) { seekTo(0); return; }
  start(MP.i - 1);
}
const toggle = () => {
  if (!cur()) return;
  // a song kept from before a reload: loaded now, from where it was (#491)
  if (MP.held) { chose(); return start(MP.i, { at: MP.held.at }); }
  if (audio.paused) { chose(); if (player.video && !player.video.paused) player.video.pause(); audio.play().catch(() => { }); } else audio.pause();
};
function shuffleArr(a) { for (let k = a.length - 1; k > 0; k--) { const j = Math.floor(Math.random() * (k + 1)); [a[k], a[j]] = [a[j], a[k]]; } return a; }
function setShuffle(on) {
  const c = cur();
  if (on && !MP.shuffle) {
    MP.orig = MP.queue.slice();
    const rest = shuffleArr(MP.queue.filter((_, k) => k !== MP.i));
    MP.queue = c ? [c, ...rest] : rest;
    MP.i = c ? 0 : -1;
  } else if (!on && MP.shuffle && MP.orig) {
    MP.queue = MP.orig;
    MP.i = Math.max(0, MP.queue.indexOf(c));
    MP.orig = null;
  }
  MP.shuffle = on;
  paint();
  paintQueue();
}
function setRepeat() {
  MP.repeat = { off: "all", all: "one", one: "off" }[MP.repeat] || "off";
  local.set("music.repeat", MP.repeat);
  toast({ off: $t("반복 안 함"), all: $t("전체 반복"), one: $t("한 곡 반복") }[MP.repeat]);
  paint();
  room?.changed();
}
/** play these songs from song i (shuffled, or followed by a radio when the list runs out) */
export function playList(songs, i = 0, { shuffle = false, from = "" } = {}) {
  songs = (songs || []).filter((s) => s && s.id);
  if (!songs.length) return;
  MP.queue = songs.map((s) => (s.mv ? { ...slim(s), mv: s.mv } : slim(s)));
  MP.orig = null;
  MP.shuffle = false;
  MP.radioFor = "";
  MP.from = from;
  chose();
  MP.i = shuffle ? Math.floor(Math.random() * songs.length) : Math.max(0, Math.min(i, songs.length - 1));
  if (shuffle) setShuffle(true);
  start(MP.i);
}
/** a song and then the songs like it. The song that is on goes on from where it is: only what comes after it changes (#687) */
export async function playRadio(s, from = "") {
  const c = cur();
  from = from || $t("{0} 라디오", s.title);
  if (c && mine && !MP.held && !audio.ended && (c.id === s.id || c.mv === s.id)) {
    MP.queue = [c];
    MP.i = 0;
    MP.orig = null;
    MP.shuffle = false;
    MP.from = from;
    if (audio.paused && audio.readyState) toggle();
    paint();
    paintQueue();
    keep();
  } else playList([s], 0, { from });
  MP.radioFor = "";
  extend();
}
let picked = 0;
/** "Music in this video" (the songs YouTube names for video v): song i, then the others. A song without a video of its
    own is mostly v itself, a music video: its recording, as songOf finds it, else v's own sound. Not v either (a vlog):
    the search, for the listener to choose */
export async function playVideoMusic(list, i, v) {
  const was = mine && player.yielded;   // an earlier song plays already: its claim stays when this one isn't found
  chose();
  const my = picked, at = location.href, m = list[i];
  const norm = (x) => x.toLowerCase().replace(/\(.*?\)|[^\p{L}\p{N}]/gu, "");
  const self = list.length === 1 && norm(m.song) && norm(v.title).includes(norm(m.song));
  const song = (x, id) => ({ id, title: x.song, artist: x.artist, album: x.album, art: x.cover, mv: id });   // mv: the right one already, songOf needn't look
  // its recording, which is no longer than v only when v is that song
  const find = (x) => get("song", { v: v.id, title: x.song, artist: x.artist, len: (self && v.len) || 0 }, 21600000).then((d) => (d?.song?.id ? d.song : null), () => null);
  const songs = list.map((x) => (x.videoId ? song(x, x.videoId) : null));
  if (!songs[i]) {
    songs[i] = await within(find(m), 4000);
    if (my !== picked) return;                                                  // something else was played since
    if (at !== location.href) { player.yielded &&= was; return; }               // another video has cleared it
    if (!songs[i] && self) songs[i] = { ...song(m, v.id), len: v.len };
    if (!songs[i]) { player.yielded = was; return navigate(`/feed/music/search?q=${encodeURIComponent(`${m.song} ${m.artist}`.trim())}`); }
  }
  const play = songs.filter(Boolean);
  playList(play, play.indexOf(songs[i]), { from: v.title });
  fillIn(list, songs, find);
}
// the video's other songs without a video of their own: looked up one by one while the first plays, each to its place
async function fillIn(list, songs, find) {
  const q = MP.queue;
  for (let k = 0; k < list.length; k++) {
    if (songs[k]) continue;
    const s = await find(list[k]);
    if (MP.queue !== q) return;   // another list since, or shuffled
    if (!s || songs.some((x) => x?.id === s.id)) continue;   // not found, or named twice
    songs[k] = s;
    const at = q.findIndex((x) => x.id === s.id);
    if (at >= 0 && !(q[at].auto && at > MP.i)) continue;   // there already
    if (at >= 0) q.splice(at, 1);                          // further on, among the songs like these
    const before = songs.slice(0, k).filter(Boolean).pop();
    const n = before ? q.findIndex((x) => x.id === before.id) + 1 : 0;
    q.splice(n, 0, slim(s));
    if (n <= MP.i) MP.i++;
    paintQueue();
  }
}
async function playMix(list, opts = {}) {
  try {
    const d = await get("mix", { list });
    if (!d.songs?.length) throw 0;
    playList(d.songs, 0, opts);
  } catch { toast($t("불러오지 못했어요")); }
}
function playNext(s) {
  if (!cur()) return playList([s]);
  MP.queue.splice(MP.i + 1, 0, slim(s));
  if (MP.orig) MP.orig.push(slim(s));
  paintQueue();
  toast($t("다음에 재생해요"));
}
function addQueue(s) {
  if (!cur()) return playList([s]);
  MP.queue.push(slim(s));
  if (MP.orig) MP.orig.push(slim(s));
  paintQueue();
  toast($t("대기열에 추가했어요"));
}
function stop() {
  room?.left();
  seq++;
  audio.pause();
  dropEngine().then(() => { if (!cur()) { audio.removeAttribute("src"); audio.load(); } });
  MP.queue = []; MP.i = -1; MP.orig = null; MP.shuffle = false; MP.held = null;
  keptSig = "";
  if (!incognito.on) { local.set("music.queue", null); local.set("music.at", null); }   // an incognito tab leaves the kept queue alone
  picked++;   // a song still being looked up (playVideoMusic) doesn't bring it back
  closeFull();
  $("#mbar")?.setAttribute("hidden", "");
  document.body.classList.remove("has-mbar");
  if (!mine) return;
  if (navigator.mediaSession) navigator.mediaSession.metadata = null;
  take(false);
}
// where the song is: a kept song not loaded yet has its place in MP.held (#491)
const pos = () => (MP.held ? MP.held.at : audio.currentTime);
function seekTo(t) {
  if (!MP.held) { audio.currentTime = t; room?.moved(); return; }
  MP.held.at = t;
  paintPos(t);
  if (MP.open && MP.tab === "lyrics") followLyrics(t, true);
  keepAt();
}

// ---------------------------------------------------------------- the queue, kept across reloads (#491)
// Only in this browser, like the other music.* keys. The list goes in when it changes, where the song is every 10 s,
// on pause and when the page goes; not in an incognito tab. Closing the player forgets it. At most 500 songs around
// the current one (liked songs can be 5,000). The radio needs nothing kept: it asks again for the last song.
const KEEP = 500;
let keptSig = "", keptAt = -99;
const keepSong = (s) => ({ ...slim(s), ...(s.mv ? { mv: s.mv } : {}), ...(s.auto ? { auto: true } : {}) });
function keep() {
  if (!MP.queue.length || incognito.on) return;
  const sig = `${MP.i}|${MP.shuffle}|${MP.from}|${MP.queue.map((x) => x.id + (x.auto ? "+" : "")).join(",")}`;
  if (sig === keptSig) return;
  keptSig = sig;
  const a = Math.max(0, Math.min(MP.i - 100, MP.queue.length - KEEP));
  const q = MP.queue.slice(a, a + KEEP);
  const ids = new Set(q.map((x) => x.id));
  local.set("music.queue", { songs: q.map(keepSong), i: MP.i - a, from: MP.from, shuffle: MP.shuffle,
    orig: MP.orig ? MP.orig.map((x) => x.id).filter((id) => ids.has(id)) : null });
}
function keepAt() {
  const s = cur();
  if (!s || incognito.on) return;
  keptAt = pos();
  local.set("music.at", [s.id, Math.floor(keptAt)]);
}
audio.addEventListener("pause", keepAt);
addEventListener("pagehide", keepAt);
// the kept queue in the bar, paused: a browser doesn't play by itself after a reload, and the listener may not want it.
// Not in an incognito tab (#416), nor with the Music tab hidden
function restore() {
  if (incognito.on || settings.hideMusic) return;
  const k = local.get("music.queue", null);
  const q = (Array.isArray(k?.songs) ? k.songs : []).filter((s) => s && typeof s.id === "string" && s.id).map(keepSong);
  if (!q.length || cur()) return;
  MP.queue = q;
  MP.i = Math.max(0, Math.min(+k.i || 0, q.length - 1));
  MP.from = typeof k.from === "string" ? k.from : "";
  if (k.shuffle && Array.isArray(k.orig)) {
    const left = q.slice();
    MP.orig = k.orig.map((id) => { const j = left.findIndex((x) => x?.id === id); return j < 0 ? null : left.splice(j, 1, null)[0]; }).filter(Boolean);
    MP.orig.push(...left.filter(Boolean));
    MP.shuffle = true;
  }
  const at = local.get("music.at", null);
  MP.held = { at: Array.isArray(at) && at[0] === cur().id ? Math.max(0, +at[1] || 0) : 0 };
  keptSig = "";
  show();
  paint();
  paintPos(MP.held.at);
}
ready.then(restore, restore);

// ---------------------------------------------------------------- listen together: what party.js needs of this player
const songsSig = () => MP.repeat + "|" + MP.queue.map((x) => x.id).join(",");
export const together = {
  el: audio, pos, dur, begin: () => toggle(),
  id: () => cur()?.id || "",
  title: () => cur()?.title || "",
  sig: songsSig,
  /** the song on is loaded here (not one still on its way, or kept from before a reload), and it is the music that plays */
  ready: () => { const s = cur(); return !!s && mine && !MP.held && (MP.loaded === s.id || MP.direct === s.id); },
  mine: () => mine,
  next: () => next(),
  busy: () => !!player.video && !player.video.paused,
  /** the list for the others: at most 200 songs around this one, and which of them it is */
  songs() {
    const a = Math.max(0, Math.min(MP.i - 50, MP.queue.length - 200));
    return { i: MP.i - a, queue: { songs: MP.queue.slice(a, a + 200).map(keepSong), rep: MP.repeat } };
  },
  /** the room's list; the song that is on goes on. mv: these are the songs the others hear, not looked up again */
  setSongs(q, v, i) {
    const songs = q.songs.map((s) => ({ ...slim(s), mv: s.id, ...(s.auto ? { auto: true } : {}) }));
    if (!songs.length) return;
    MP.queue = songs; MP.orig = null; MP.shuffle = false; MP.repeat = q.rep || "off"; MP.from = $t("같이 듣기"); MP.radioFor = "";
    MP.i = songs[i]?.id === v ? i : Math.max(0, songs.findIndex((s) => s.id === v));
    paint(); paintQueue();
  },
  /** the room's song from this moment, playing or waiting there */
  play(v, i, at, playing) {
    const k = MP.queue[i]?.id === v ? i : MP.queue.findIndex((s) => s.id === v);
    if (k < 0) MP.queue.push({ ...slim({ id: v }), mv: v });
    const to = k < 0 ? MP.queue.length - 1 : k;
    chose();
    if (playing) return start(to, { at, told: true });
    seq++;
    audio.pause();
    MP.i = to; MP.held = { at }; MP.loaded = ""; MP.direct = "";
    show(); take(true); paint(); paintQueue(); paintPos(at);
  },
  /** the song after this one, as the list goes on by itself */
  next: () => (MP.repeat === "one" ? cur() : MP.queue[MP.i + 1] || (MP.repeat === "all" ? MP.queue[0] : null))?.id || "",
  more() { if (MP.repeat === "off" && cur() && MP.i >= MP.queue.length - 2) extend(); },
  /** into a room (its hooks) or out of it (null) */
  join(hooks) {
    room = hooks;
    if (!hooks) MP.repeat = local.get("music.repeat", "off");
    rate();
    paint();
  },
};
// a link into a listening room, or a reload while in one
modeReady.then((pub) => {
  if (pub) return;
  const q = new URLSearchParams(location.search), code = location.pathname.startsWith("/feed/music") ? q.get("party") : "";
  let was = null;
  try { was = JSON.parse(sessionStorage.getItem("party") || "null"); } catch { }
  if (code) { q.delete("party"); history.replaceState(history.state, "", location.pathname + (String(q) ? "?" + q : "")); }
  if (code || was?.kind === "music") return ready.then(() => import("./party.js")).then((m) => m.join(String(code || was.code).toUpperCase()));
}).catch(() => { });

// a video starting stops the music, and the other way round (start() pauses the video). The one that played last has
// the media keys, and on a video's page the bar is there only while that is the music
let mine = false;
function take(on) {
  mine = player.musicOn = on;
  document.body.classList.toggle("mbar-on", on);
  if (on) { lastPos = -9; session(); } else player.mediaSession();
}
audio.addEventListener("play", () => { if (!mine) take(true); });
if (player.video) player.video.addEventListener("play", () => { picked++; player.yielded = false; if (!audio.paused) audio.pause(); if (mine) take(false); });

// lock screen / headphone buttons
function session() {
  const ms = navigator.mediaSession, s = cur();
  if (!ms || !s || typeof MediaMetadata === "undefined") return;
  const src = new URL(s.art ? img(s.art) : thumb(s.id, "hqdefault"), location.href).href;
  ms.metadata = new MediaMetadata({ title: s.title, artist: s.artist, album: s.album || "", artwork: [{ src, sizes: "544x544", type: "image/jpeg" }] });
  const on = (a, f) => { try { ms.setActionHandler(a, f); } catch { } };
  on("play", () => toggle());
  on("pause", () => audio.pause());
  on("previoustrack", () => prev());
  on("nexttrack", () => next());
  on("seekto", (d) => { if (d.seekTime != null) seekTo(d.seekTime); });
  on("seekbackward", (d) => { seekTo(Math.max(0, pos() - (d.seekOffset || 10))); });
  on("seekforward", (d) => { seekTo(Math.min(dur(), pos() + (d.seekOffset || 10))); });
}

// ---------------------------------------------------------------- the bar at the bottom and the full screen
const eq = `<span class="m-eq" aria-hidden="true"><i></i><i></i><i></i></span>`;
function show() {
  if (!$("#mbar")) build();
  $("#mbar").removeAttribute("hidden");
  document.body.classList.add("has-mbar");
}
function build() {
  const bar = el(`<div id="mbar" hidden role="region" aria-label="${$t("음악 플레이어")}">
    <div class="mb-prog"><i></i></div>
    <button class="mb-info" data-mb="full" aria-label="${$t("재생 화면 열기")}"><span class="mb-art"></span><span class="mb-tx"><b dir="auto"></b><span dir="auto"></span></span></button>
    <div class="mb-ctl">
      <button class="ib mb-prev" data-mb="prev" aria-label="${$t("이전 곡")}">${icon("prev")}</button>
      <button class="ib mb-play" data-mb="play" aria-label="${$t("재생")}">${icon("play")}</button>
      <button class="ib mb-next" data-mb="next" aria-label="${$t("다음 곡")}">${icon("next")}</button>
      <button class="ib mb-x" data-mb="close" aria-label="${$t("음악 닫기")}">${icon("close")}</button>
    </div>
    <div class="mb-end">
      <span class="mb-time"></span>
      <input class="mb-vol" type="range" min="0" max="1" step="0.01" aria-label="${$t("볼륨")}" title="${$t("볼륨")}">
      <button class="ib mb-like" data-mb="like" aria-label="${$t("좋아요")}">${icon("heart")}</button>
      <button class="ib" data-mb="lyrics" aria-label="${$t("가사")}">${icon("lyrics")}</button>
      <button class="ib" data-mb="queue" aria-label="${$t("다음 곡 목록")}">${icon("qmusic")}</button>
      <button class="ib" data-mb="close" aria-label="${$t("음악 닫기")}">${icon("close")}</button>
    </div></div>`);
  document.body.append(bar);
  bar.addEventListener("click", (e) => {
    const b = e.target.closest("[data-mb]");
    if (!b) return;
    const a = b.dataset.mb;
    if (a === "full") openFull();
    else if (a === "play") toggle();
    else if (a === "prev") prev();
    else if (a === "next") next();
    else if (a === "like") toggleLike(cur());
    else if (a === "lyrics" || a === "queue") openFull(a);
    else if (a === "close") stop();
  });
  // the volume (#536): kept in the settings; the mouse wheel over it moves it too
  const vol = $(".mb-vol", bar);
  const showVol = () => { const v = +settings.musicVolume >= 0 ? +settings.musicVolume : 1; vol.value = v; vol.style.setProperty("--p", v * 100 + "%"); };
  showVol();
  vol.addEventListener("input", () => { settings.musicVolume = +vol.value; showVol(); });
  vol.addEventListener("wheel", (e) => { e.preventDefault(); settings.musicVolume = Math.max(0, Math.min(1, Math.round((+vol.value + (e.deltaY < 0 ? 0.05 : -0.05)) * 100) / 100)); showVol(); }, { passive: false });
  // tap / drag on the thin line seeks
  const pr = $(".mb-prog", bar);
  pr.addEventListener("click", (e) => { const r = pr.getBoundingClientRect(); if (dur()) seekTo(((e.clientX - r.left) / r.width) * dur()); });

  const full = el(`<div id="mfull" hidden role="dialog" aria-label="${$t("재생 중")}">
    <div class="mf-bg"></div>
    <div class="mf-top">
      <button class="ib mf-down" data-mf="close" aria-label="${$t("닫기")}">${icon("down")}</button>
      <div class="mf-from"><small>${$t("재생 중")}</small><b></b></div>
      <span class="mf-tr"><button class="ib mf-party" data-mf="party" hidden aria-label="${$t("친구와 같이 듣기")}" title="${$t("친구와 같이 듣기")}">${icon("person")}</button><button class="ib" data-mf="sound" aria-label="${$t("소리")}">${icon("eq")}</button><button class="ib" data-mf="more" aria-label="${$t("작업 메뉴")}">${icon("more")}</button></span>
    </div>
    <div class="mf-body">
      <div class="mf-main">
        <div class="mf-cover"></div>
        <div class="mf-meta">
          <div class="mf-tx"><b class="mf-t" dir="auto"></b><a class="mf-a" dir="auto" data-nav></a></div>
          <button class="ib mf-like" data-mf="like" aria-label="${$t("좋아요")}">${icon("heart")}</button>
        </div>
        <div class="mf-seek"><input type="range" min="0" max="1000" value="0" step="1" aria-label="${$t("재생 위치")}"><div class="mf-times"><span>0:00</span><span>0:00</span></div></div>
        <div class="mf-ctl">
          <button class="ib mf-sh" data-mf="shuffle" aria-label="${$t("셔플")}">${icon("shuffle")}</button>
          <button class="ib mf-pv" data-mf="prev" aria-label="${$t("이전 곡")}">${icon("prev")}</button>
          <button class="mf-play" data-mf="play" aria-label="${$t("재생")}">${icon("play")}</button>
          <button class="ib mf-nx" data-mf="next" aria-label="${$t("다음 곡")}">${icon("next")}</button>
          <button class="ib mf-rp" data-mf="repeat" aria-label="${$t("반복")}">${icon("loop")}</button>
        </div>
      </div>
      <div class="mf-side">
        <div class="mf-tabs" role="tablist">
          <button role="tab" data-tab="queue">${$t("다음 곡")}</button>
          <button role="tab" data-tab="lyrics">${$t("가사")}</button>
        </div>
        <div class="mf-panel mf-queue"></div>
        <div class="mf-panel mf-lyrics" hidden></div>
      </div>
    </div></div>`);
  document.body.append(full);
  full.addEventListener("click", (e) => {
    const t = e.target.closest("[data-tab]");
    if (t) return setTab(t.dataset.tab, true);
    const q = e.target.closest(".mf-queue .m-row");
    if (q && !e.target.closest("[data-mmore]")) { const k = +q.dataset.k; if (k === MP.i) toggle(); else { chose(); start(k); } return; }
    const ly = e.target.closest(".ly-line[data-ms]");
    if (ly && MP.lyrics?.synced && MP.lySync) { if (!MP.held) setLyOff(Math.round(audio.currentTime * 1000) - +ly.dataset.ms, true); return; }
    if (ly && MP.lyrics?.synced) { seekTo(Math.max(0, (+ly.dataset.ms + lyOff()) / 1000 + 0.01)); if (audio.paused) toggle(); return; }
    const lo = e.target.closest("[data-lyoff]");
    if (lo) { const v = lo.dataset.lyoff; if (v === "sync") { MP.lySync = !MP.lySync; paintLySync(); } else setLyOff(v === "0" ? 0 : lyOff() + +v); return; }
    const al = e.target.closest(".mf-a[href]");
    if (al) { e.preventDefault(); e.stopPropagation(); const h = al.getAttribute("href"); closeFull(() => navigate(h)); return; }
    const b = e.target.closest("[data-mf]");
    if (!b) return;
    const a = b.dataset.mf;
    if (a === "close") closeFull();
    else if (a === "play") toggle();
    else if (a === "prev") prev();
    else if (a === "next") next();
    else if (a === "shuffle") setShuffle(!MP.shuffle);
    else if (a === "repeat") setRepeat();
    else if (a === "like") toggleLike(cur());
    else if (a === "more" && cur()) songMenu(b, cur(), { playing: true });
    else if (a === "sound") openSound();
    else if (a === "party") import("./party.js").then((m) => m.partyMenu(b, "music")).catch(() => { });
  });
  modeReady.then((pub) => { if (!pub) $(".mf-party", full).hidden = false; }).catch(() => { });
  const range = $(".mf-seek input", full);
  range.addEventListener("input", () => { MP.seeking = true; $(".mf-times span", full).textContent = fmtTime((range.value / 1000) * dur()); paintRange(); });
  range.addEventListener("change", () => { if (dur()) seekTo((range.value / 1000) * dur()); MP.seeking = false; });
  // reading the lyrics by hand: stop following the song for a moment
  const lyr = $(".mf-lyrics", full);
  for (const ev of ["wheel", "touchmove"]) lyr.addEventListener(ev, () => { MP.handScroll = Date.now(); }, { passive: true });
  // swipe the cover down to close (phones)
  let y0 = null;
  $(".mf-top", full).addEventListener("touchstart", (e) => { y0 = e.touches[0].clientY; }, { passive: true });
  full.addEventListener("touchend", (e) => { if (y0 != null && e.changedTouches[0].clientY - y0 > 90) closeFull(); y0 = null; }, { passive: true });
}
function openFull(tab) {
  if (!cur()) return;
  show();
  const f = $("#mfull");
  MP.open = true;
  f.removeAttribute("hidden");
  requestAnimationFrame(() => f.classList.add("in"));
  document.documentElement.classList.add("mfull-open");
  // phones: the lyrics or the list take the cover's place only when asked for
  f.classList.toggle("panel", !!tab);
  setTab(tab || MP.tab);
  paint();
  if (MP.held) paintPos(MP.held.at);
  if (!history.state?.mfull) history.pushState({ ...(history.state || {}), mfull: 1 }, "", location.href);
}
function hideFull() {
  const f = $("#mfull");
  if (!f || !MP.open) return false;
  MP.open = false;
  f.classList.remove("in");
  document.documentElement.classList.remove("mfull-open");
  setTimeout(() => { if (!MP.open) f.setAttribute("hidden", ""); }, 260);
  return true;
}
/** close the full screen, then (after its history entry is gone) do `then`, e.g. open a page */
function closeFull(then) {
  const was = hideFull();
  if (was && history.state?.mfull) { MP.after = typeof then === "function" ? then : null; MP.backing = true; history.back(); }
  else if (typeof then === "function") then();
}
// the back button (and a phone's back gesture) closes the full screen first; the capture phase runs before the router's
addEventListener("popstate", (e) => {
  if (MP.backing) {
    MP.backing = false;
    e.stopImmediatePropagation();
    const f = MP.after;
    MP.after = null;
    if (f) f();
  } else if (MP.open) { e.stopImmediatePropagation(); hideFull(); }
}, true);
addEventListener("keydown", (e) => {
  if (!MP.open) return;
  if (e.key === "Escape") { e.preventDefault(); closeFull(); }
  else if (e.key === " " && !e.target.closest("input, textarea, button, a")) { e.preventDefault(); e.stopPropagation(); toggle(); }
  else if (e.key === "ArrowRight" && !e.target.closest("input")) { e.stopPropagation(); seekTo(Math.min(dur(), pos() + 5)); }
  else if (e.key === "ArrowLeft" && !e.target.closest("input")) { e.stopPropagation(); seekTo(Math.max(0, pos() - 5)); }
}, true);
function setTab(t, tapped = false) {
  const was = MP.tab;
  MP.tab = t === "lyrics" ? "lyrics" : "queue";
  local.set("music.tab", MP.tab);
  const f = $("#mfull");
  if (!f) return;
  // phones: tapping a tab opens its panel over the cover; tapping the open one again closes it
  if (tapped) f.classList.toggle("panel", !(was === MP.tab && f.classList.contains("panel")));
  $$(".mf-tabs [data-tab]", f).forEach((b) => { b.classList.toggle("on", b.dataset.tab === MP.tab); b.setAttribute("aria-selected", b.dataset.tab === MP.tab); });
  $(".mf-queue", f).hidden = MP.tab !== "queue";
  $(".mf-lyrics", f).hidden = MP.tab !== "lyrics";
  f.classList.toggle("lyr", MP.tab === "lyrics");
  if (MP.tab === "lyrics") loadLyrics(); else paintQueue(true);
}

function paint() {
  const s = cur();
  const bar = $("#mbar"), f = $("#mfull");
  if (!s || !bar) return;
  const playing = !audio.paused;
  const pic = imgTag(s);
  if (bar.dataset.id !== s.id) {
    bar.dataset.id = s.id;
    $(".mb-art", bar).innerHTML = pic;
    $(".mb-tx b", bar).textContent = s.title;
    $(".mb-tx span", bar).textContent = s.artist;
  }
  $(".mb-play", bar).innerHTML = icon(playing ? "pause" : "play");
  $(".mb-play", bar).setAttribute("aria-label", playing ? $t("일시정지") : $t("재생"));
  $(".mb-like", bar).innerHTML = icon("heart", liked(s.id) ? "fill" : "");
  $(".mb-like", bar).classList.toggle("on", liked(s.id));
  bar.classList.toggle("playing", playing);
  if (f) {
    if (f.dataset.id !== s.id) {
      f.dataset.id = s.id;
      $(".mf-cover", f).innerHTML = imgTag(s, true);
      $(".mf-bg", f).style.backgroundImage = `url("${s.art ? img(s.art) : thumb(s.id, "hqdefault")}")`;
      $(".mf-t", f).textContent = s.title;
      const a = $(".mf-a", f);
      a.textContent = s.artist;
      if (s.artistId && /^UC/.test(s.artistId)) a.setAttribute("href", `/feed/music/artist/${s.artistId}`); else a.removeAttribute("href");
    }
    $(".mf-from b", f).textContent = MP.from || s.album || s.artist || "";
    $(".mf-play", f).innerHTML = icon(playing ? "pause" : "play");
    $(".mf-like", f).innerHTML = icon("heart", liked(s.id) ? "fill" : "");
    $(".mf-like", f).classList.toggle("on", liked(s.id));
    $(".mf-party", f).classList.toggle("on", !!room);
    $(".mf-sh", f).classList.toggle("on", MP.shuffle);
    $(".mf-rp", f).classList.toggle("on", MP.repeat !== "off");
    $(".mf-rp", f).innerHTML = icon(MP.repeat === "one" ? "loop1" : "loop");
    f.classList.toggle("playing", playing);
    if (MP.open) paintQueue();
  }
  // the lists on the page: which song is playing
  $$(".m-row[data-id]").forEach((r) => {
    const on = r.dataset.id === s.id && (!r.closest(".mf-queue") || +r.dataset.k === MP.i);
    r.classList.toggle("on", on);
    r.classList.toggle("playing", on && playing);
  });
}
let queueSig = "";
function paintQueue(force = false) {
  keep();
  room?.changed();
  const f = $("#mfull");
  if (!f || !MP.open || MP.tab !== "queue") return;
  const box = $(".mf-queue", f);
  const sig = MP.i + "|" + MP.queue.map((x) => x.id).join(",");
  if (!force && sig === queueSig) return;
  queueSig = sig;
  const up = MP.queue.slice(MP.i + 1);
  const firstAuto = up.findIndex((x) => x.auto);
  box.innerHTML = (cur() ? `<div class="mq-h">${$t("재생 중")}</div>${row(cur(), MP.i, { queue: true })}` : "")
    + (up.length ? `<div class="mq-h">${$t("다음 곡")}${MP.shuffle ? ` · ${$t("셔플")}` : ""}</div>` : `<div class="mq-empty">${$t("다음 곡이 없어요")}</div>`)
    + up.map((s, k) => (k === firstAuto ? `<div class="mq-h mq-auto">${icon("radio")}${$t("비슷한 곡 자동 재생")}</div>` : "") + row(s, MP.i + 1 + k, { queue: true })).join("");
}

// progress
let lastPos = 0;
audio.addEventListener("timeupdate", () => {
  const d = dur(), t = audio.currentTime;
  // past the song's own length and still going (a stream that never says it ended): the next song, once
  const len = cur()?.len || 0;
  if (len > 0 && t > len + 8 && MP.overran !== cur()?.id + MP.i) { MP.overran = cur()?.id + MP.i; next(true); return; }
  paintPos(t);
  if (Math.abs(t - keptAt) >= 10) keepAt();
  if (MP.open && MP.tab === "lyrics") followLyrics(t);
  const ms = navigator.mediaSession;
  if (ms?.setPositionState && d && Math.abs(t - lastPos) > 4) {
    lastPos = t;
    try { ms.setPositionState({ duration: d, position: Math.min(t, d), playbackRate: audio.playbackRate || 1 }); } catch { }
  }
});
// the line and the time in the bar and the full screen; also for a kept song not loaded yet (#491)
function paintPos(t) {
  const d = dur();
  const bar = $("#mbar");
  if (bar) {
    $(".mb-prog i", bar).style.width = d ? (t / d) * 100 + "%" : "0";
    $(".mb-time", bar).textContent = `${fmtTime(t)} / ${fmtTime(d)}`;
  }
  const f = $("#mfull");
  if (f && MP.open && !MP.seeking) {
    $(".mf-seek input", f).value = d ? Math.round((t / d) * 1000) : 0;
    const sp = $$(".mf-times span", f);
    sp[0].textContent = fmtTime(t);
    sp[1].textContent = fmtTime(d);
    paintRange();
  }
}
function paintRange() {
  const r = $("#mfull .mf-seek input");
  if (r) r.style.setProperty("--p", r.value / 10 + "%");
}
for (const ev of ["play", "pause", "playing"]) audio.addEventListener(ev, () => paint());
audio.addEventListener("loadedmetadata", () => { if (audio.playbackRate !== speed()) rate(); });
audio.addEventListener("waiting", () => $("#mbar")?.classList.add("wait"));
audio.addEventListener("playing", () => { $("#mbar")?.classList.remove("wait"); MP.retryId = ""; MP.retryAt = 0; });
audio.addEventListener("ended", () => next(true));
audio.addEventListener("error", () => { const s = cur(); if (s && MP.direct === s.id) failed(s); });

// ---------------------------------------------------------------- lyrics (LRCLIB, asked only when opened)
async function loadLyrics() {
  const s = cur();
  const box = $("#mfull .mf-lyrics");
  if (!s || !box) return;
  if (MP.lyricsFor === s.id) return;
  MP.lyricsFor = s.id;
  MP.lyrics = null;
  MP.lySync = false;
  box.innerHTML = `<div class="ly-wait"><span class="spin"></span>${$t("가사를 찾는 중")}</div>`;
  try {
    await lenOf(s);
    if (cur() !== s) return;
    const d = await get("lyrics", { v: s.id, title: s.title, artist: s.artist, len: s.len || 0 }, 3600000);
    if (cur() !== s) return;
    MP.lyrics = d;
    if (!d.lines?.length) {
      box.innerHTML = `<div class="ly-none">${icon("lyrics")}<p>${$t("이 곡의 가사를 찾지 못했어요")}</p></div>`;
      return;
    }
    // each line in its own direction, set here rather than found by the browser, so the sung part fills from where
    // the line starts and the line grows from that side: an Arabic song under any interface, an English one under Arabic
    // (by the first letter: a digit before it, Arabic-Indic or not, says nothing about the line)
    const dir = (w) => (/[\u0590-\u08ff\ufb1d-\ufdff\ufe70-\ufeff]/u.test(w.match(/\p{L}/u)?.[0] || "") ? "rtl" : "ltr");
    box.innerHTML = `<div class="ly ${d.synced ? "synced" : ""}">${d.synced ? '<div class="ly-pad"></div>' : ""}${d.lines.map(([ms, w]) =>
      w ? `<p class="ly-line" dir="${dir(w)}"${d.synced ? ` data-ms="${ms}"` : ""}><span>${esc(w)}</span></p>` : `<p class="ly-gap">${d.synced ? "♪" : ""}</p>`).join("")}${d.synced ? '<div class="ly-pad"></div>' : ""}
      <div class="ly-src">${$t("가사 제공: {0}", "LRCLIB")}</div></div>`;
    MP.lyLine = -1;
    paintLySync();
    followLyrics(pos(), true);
  } catch {
    if (cur() !== s) return;
    MP.lyricsFor = "";
    box.innerHTML = `<div class="ly-none">${icon("info")}<p>${$t("가사를 불러오지 못했어요")}</p><button class="pill" onclick="this.closest('.mf-lyrics').dispatchEvent(new Event('retry'))">${$t("다시 시도")}</button></div>`;
    box.addEventListener("retry", loadLyrics, { once: true });
  }
}
// the listener's nudge for a song's lyrics (ms; more = later), kept in this browser for the next time
const lyOffs = () => { const o = local.get("music.lyoff", {}); return o && typeof o === "object" ? o : {}; };
function lyOff() { const s = cur(); return (s && lyOffs()[s.id]) || 0; }
function setLyOff(v, done) {
  const s = cur();
  if (!s) return;
  const o = lyOffs();
  v = Math.max(-120000, Math.min(120000, Math.round(v / 50) * 50));
  delete o[s.id];
  if (v) o[s.id] = v;
  const ks = Object.keys(o);
  if (ks.length > 400) for (const k of ks.slice(0, ks.length - 400)) delete o[k];
  local.set("music.lyoff", o);
  if (done) MP.lySync = false;
  paintLySync();
  followLyrics(pos(), true);
}
function paintLySync() {
  const bar = $("#mfull .ly-sync");
  if (!bar) return;
  const v = lyOff();
  $("output", bar).textContent = v ? (v > 0 ? "+" : "−") + (Math.abs(v) / 1000).toFixed(1) + $t("초") : "0";
  bar.classList.toggle("tap", !!MP.lySync);
  $(".mf-lyrics", $("#mfull"))?.classList.toggle("ly-tapping", !!MP.lySync);
  $(".ly-sync-tap", bar).textContent = MP.lySync ? $t("지금 부르는 줄을 눌러 주세요") : $t("지금 부르는 줄 누르기");
}
// the line being sung fills from left to right (a wrapped line row after row), as far as the song is
// between its start and the next line's; one animation frame at a time while it plays
let lyRaf = 0;
function lyFill() {
  if (lyRaf) return;
  const step = () => {
    lyRaf = 0;
    const d = MP.lyrics, k = MP.lyLine;
    const box = $("#mfull .mf-lyrics");
    if (!d?.synced || !box || !MP.open || MP.tab !== "lyrics" || k < 0) return;
    const p = $$(".ly > p", box)[k];
    if (!p) return;
    const ms = audio.currentTime * 1000 + 100 - lyOff();
    const from = d.lines[k][0];
    const to = Math.min(d.lines[k + 1]?.[0] ?? from + 5000, from + 12000);
    p.style.setProperty("--p", Math.max(0, Math.min(1, (ms - from) / Math.max(1, to - from))).toFixed(4));
    if (!audio.paused) lyRaf = requestAnimationFrame(step);
  };
  lyRaf = requestAnimationFrame(step);
}
function followLyrics(t, jump = false) {
  const d = MP.lyrics;
  if (!d?.synced) return;
  const ms = t * 1000 + 100 - lyOff();
  let k = -1;
  for (let j = 0; j < d.lines.length; j++) { if (d.lines[j][0] <= ms) k = j; else break; }
  if (k === MP.lyLine && !jump) { lyFill(); return; }
  MP.lyLine = k;
  const box = $("#mfull .mf-lyrics");
  const ps = $$(".ly > p", box);
  ps.forEach((p, j) => { p.classList.toggle("on", j === k); p.classList.toggle("past", j < k); });
  const p = ps[k];
  lyFill();
  if (p && Date.now() - (MP.handScroll || 0) > 3500) {
    // the line being sung in the middle of the box
    const at = box.scrollTop + p.getBoundingClientRect().top - box.getBoundingClientRect().top;
    box.scrollTo({ top: at - (box.clientHeight - p.offsetHeight) / 2, behavior: jump ? "auto" : "smooth" });
  }
}

// ---------------------------------------------------------------- song rows, cards, menus
const LISTS = new Map();
let listKey = 0;
function reg(songs, mode) { LISTS.set(++listKey, { songs, mode }); if (LISTS.size > 80) LISTS.delete(LISTS.keys().next().value); return listKey; }
function row(s, k, { num = false, album = true, queue = false } = {}) {
  const sub = [s.artist, album && s.album ? s.album : ""].filter(Boolean).join(" · ");
  return `<div class="m-row${num ? " num" : ""}" data-k="${k}" data-id="${esc(s.id)}" tabindex="0">
    ${num ? `<span class="m-num"><i>${k + 1}</i>${eq}</span>` : `<span class="m-art">${imgTag(s)}${eq}<span class="m-hov">${icon("play")}</span></span>`}
    <span class="m-tx"><b dir="auto">${esc(s.title)}</b>${sub ? `<span dir="auto">${esc(sub)}</span>` : ""}</span>
    ${s.len ? `<span class="m-len">${fmtTime(s.len)}</span>` : ""}
    <button class="ib m-more" data-mmore aria-label="${$t("작업 메뉴")}">${icon("more")}</button></div>`;
}
/** a list of songs: "list" plays them from the one clicked, "radio" plays the one clicked and songs like it */
function songList(songs, { mode = "list", cls = "", num = false, album = true, limit = 0 } = {}) {
  const k = reg(songs, mode);
  const rows = songs.map((s, i) => row(s, i, { num, album }).replace(/^<div class="m-row/, limit && i >= limit ? '<div hidden class="m-row' : '<div class="m-row')).join("");
  return `<div class="m-list ${cls}" data-ml="${k}">${rows}</div>${limit && songs.length > limit ? `<button class="pill ghost m-morebtn" data-mexpand>${$t("{0}곡 더보기", songs.length - limit)}</button>` : ""}`;
}
const hrefOf = (c) => (c.kind === "artist" ? `/feed/music/artist/${c.id}` : c.kind === "album" ? `/feed/music/album/${c.id}`
  : c.kind === "playlist" ? `/playlist?list=${c.id.replace(/^VL/, "")}` : "");
const CARDS = new Map();
function mcard(c) {
  const href = hrefOf(c);
  if (!href) return "";
  CARDS.set(c.kind + ":" + c.id, c);
  return `<a class="m-card ${esc(c.kind)}" href="${esc(href)}" data-nav data-mc="${esc(c.kind)}:${esc(c.id)}">
    <span class="m-cv">${c.art ? `<img loading="lazy" alt="" src="${esc(img(c.art))}">` : icon(c.kind === "artist" ? "person" : "album")}
      <button class="m-cplay" data-mcplay aria-label="${$t("재생")}">${icon("play")}</button></span>
    <b dir="auto">${esc(c.title)}</b>${c.sub ? `<span dir="auto">${esc(c.sub)}</span>` : ""}</a>`;
}
const cardRow = (cards) => `<div class="m-hrow">${cards.map(mcard).join("")}</div>`;
async function playCard(c) {
  try {
    if (c.kind === "album") { const a = await get("album", { id: c.id }); playList(a.songs, 0, { from: a.title }); }
    else if (c.kind === "artist") {
      const a = await get("artist", { id: c.id });
      if (a.shuffleId) playMix(a.shuffleId, { from: a.name });
      else playList(a.songs, 0, { shuffle: true, from: a.name });
    } else if (c.kind === "playlist" && /^HP[0-9a-f]{16}$/.test(c.id)) {
      // one of this library's own playlists: its videos as songs, in order
      const p = await lib(`pl?id=${c.id}`);
      const songs = (p.items || []).map((v) => ({ id: v.id, title: v.title, artist: v.author || "", len: v.len || 0 }));
      if (!songs.length) throw new Error("empty");
      playList(songs, 0, { from: c.title });
    } else if (c.kind === "playlist") playMix(c.id.replace(/^VL/, ""), { from: c.title });
  } catch { toast($t("불러오지 못했어요")); }
}
function songMenu(anchor, s, { playing = false } = {}) {
  const items = [
    playing ? "" : mi("next", "next", $t("다음에 재생")),
    playing ? "" : mi("queue", "save", $t("대기열에 추가")),
    mi("radio", "radio", $t("비슷한 곡 라디오")),
    mi("like", "heart", liked(s.id) ? $t("좋아요 취소") : $t("좋아요")),
    s.albumId ? mi("album", "album", $t("앨범으로 이동")) : "",
    s.artistId && /^UC/.test(s.artistId) ? mi("artist", "person", $t("아티스트로 이동")) : "",
    mi("video", "movie", $t("동영상으로 보기")),
    mi("share", "share", $t("공유")),
    playing ? mi("sound", "eq", $t("소리 · 이퀄라이저")) : "",
    playing ? mi("stop", "close", $t("음악 닫기")) : "",
  ].join("");
  popup(anchor, items, (a) => {
    if (a === "next") playNext(s);
    else if (a === "queue") addQueue(s);
    else if (a === "radio") playRadio(s);
    else if (a === "like") toggleLike(s);
    else if (a === "album") closeFull(() => navigate(`/feed/music/album/${s.albumId}`));
    else if (a === "artist") closeFull(() => navigate(`/feed/music/artist/${s.artistId}`));
    else if (a === "video") { audio.pause(); closeFull(() => navigate(`/watch?v=${s.id}`)); }
    else if (a === "stop") stop();
    else if (a === "sound") openSound();
    else if (a === "share") {
      const u = `https://www.youtube.com/watch?v=${s.id}`;
      if (navigator.share) navigator.share({ title: s.title, url: u }).catch(() => { });
      else navigator.clipboard?.writeText(u).then(() => toast($t("링크를 복사했어요")), () => { });
    }
  });
}

// clicks anywhere in the music pages (capture: before the router turns a card into a page change)
document.addEventListener("click", (e) => {
  const t = e.target;
  const more = t.closest("[data-mmore]");
  if (more) {
    e.preventDefault(); e.stopPropagation();
    const r = more.closest(".m-row");
    const inQueue = r.closest(".mf-queue");
    const s = inQueue ? MP.queue[+r.dataset.k] : LISTS.get(+r.closest("[data-ml]")?.dataset.ml)?.songs[+r.dataset.k];
    if (s) songMenu(more, s, { playing: inQueue && +r.dataset.k === MP.i });
    return;
  }
  const cp = t.closest("[data-mcplay]");
  if (cp) {
    e.preventDefault(); e.stopPropagation();
    const c = CARDS.get(cp.closest("[data-mc]").dataset.mc);
    if (c) playCard(c);
    return;
  }
  const ex = t.closest("[data-mexpand]");
  if (ex) {
    const list = ex.previousElementSibling;
    const open = ex.classList.toggle("open");
    $$(".m-row", list).forEach((r, i) => { if (i >= 5) r.hidden = !open; });
    ex.textContent = open ? $t("간략히 보기") : $t("{0}곡 더보기", $$(".m-row", list).length - 5);
    return;
  }
  const r = t.closest("[data-ml] .m-row");
  if (r && !t.closest("a")) {
    const L = LISTS.get(+r.closest("[data-ml]").dataset.ml);
    if (!L) return;
    const k = +r.dataset.k, s = L.songs[k];
    if (cur()?.id === s.id) { toggle(); return; }
    if (L.mode === "radio") playRadio(s); else playList(L.songs, k, { from: L.from || "" });
  }
}, true);
document.addEventListener("keydown", (e) => {
  if ((e.key === "Enter" || e.key === " ") && e.target.matches?.(".m-row")) { e.preventDefault(); e.target.click(); }
});

// ---------------------------------------------------------------- pages
const searchBox = (q = "") => `<form class="m-search" role="search">${icon("search")}
  <input name="q" type="search" enterkeyhint="search" autocomplete="off" placeholder="${$t("노래, 앨범, 아티스트 검색")}" value="${esc(q)}" aria-label="${$t("음악 검색")}">
  ${q ? `<a class="ib m-sclear" href="/feed/music" data-nav aria-label="${$t("지우기")}">${icon("close")}</a>` : ""}</form>`;
function bindSearch(page) {
  const f = $(".m-search", page);
  f.addEventListener("submit", (e) => {
    e.preventDefault();
    const q = f.q.value.trim();
    if (q) navigate(`/feed/music/search?q=${encodeURIComponent(q)}`);
  });
}
const sec = (title, body, extra = "") => `<section class="m-sec"><div class="m-h"><h2>${title}</h2>${extra}</div>${body}</section>`;
const loading = (n = 6) => `<div class="m-skel">${'<div class="m-skrow"><i></i><span><b></b><b></b></span></div>'.repeat(n)}</div>`;
const playAll = (key, label = $t("모두 재생")) => `<button class="pill m-pall" data-mplayall="${key}">${icon("play")}${label}</button>`;
function bindPlayAll(page, lists) {
  page.addEventListener("click", (e) => {
    const b = e.target.closest("[data-mplayall]");
    if (!b) return;
    const [k, how] = b.dataset.mplayall.split(":");
    const L = lists[k];
    if (L) playList(L.songs, 0, { shuffle: how === "shuffle", from: L.from });
  });
}
// the page re-marks the playing song when it is drawn
const marked = (page) => { paint(); return page; };

export async function musicHome(page, m, alive) {
  document.title = $t("음악") + " - " + siteName();
  // the other devices' songs: drawn again once they arrive
  pullMusic().then((changed) => { if (changed && (!alive || alive()) && page.isConnected) musicHome(page, m, alive); });
  const recent = store.get("recent"), likes = store.get("likes"), opened = store.get("opened"), searches = store.get("searches");
  const hour = new Date().getHours();
  const hello = hour < 5 ? $t("늦은 밤의 음악") : hour < 12 ? $t("좋은 아침이에요") : hour < 18 ? $t("오후의 음악") : $t("오늘 저녁의 음악");
  const lists = {};
  page.innerHTML = `<div class="mpage">
    <div class="m-hello"><div><small>${$t("음악")}</small><h1>${hello}</h1></div>${searchBox()}</div>
    ${searches.length ? `<div class="m-chips">${searches.slice(0, 10).map((q) => `<a class="chip" href="/feed/music/search?q=${encodeURIComponent(q.id)}" data-nav>${icon("history", "sm")}${esc(q.id)}</a>`).join("")}</div>` : ""}
    <div class="m-quickbox"></div>
    <div class="m-rest"></div>
    <div class="m-yt"><div class="m-ytbox"></div></div></div>`;
  bindSearch(page);
  bindPlayAll(page, lists);
  const rest = $(".m-rest", page);
  let html = "";
  if (recent.length) {
    lists.recent = { songs: recent, from: $t("다시 듣기") };
    html += sec($t("다시 듣기"), songList(recent.slice(0, 20), { mode: "radio", cls: "m-quick" }), playAll("recent"));
  }
  if (likes.length) {
    lists.likes = { songs: likes, from: $t("좋아요 표시한 곡") };
    html += sec(`${$t("좋아요 표시한 곡")} <span class="m-count">${likes.length}</span>`, songList(likes.slice(0, 20), { cls: "m-quick" }),
      `<div class="m-hb">${playAll("likes")}${playAll("likes:shuffle", $t("셔플"))}<a class="pill" href="/feed/music/liked" data-nav>${$t("모두 보기")}</a></div>`);
  }
  // the playlists made in an app's Music tab (#463): open as a playlist, the button plays them as songs
  const mine = Object.entries(state.lib?.playlists || {}).filter(([, p]) => p.music && p.count)
    .sort((a, b) => (b[1].updated || 0) - (a[1].updated || 0))
    .map(([id, p]) => ({ kind: "playlist", id, title: p.title, sub: $t("{0}곡", p.count), art: p.first ? `https://i.ytimg.com/vi/${p.first}/mqdefault.jpg` : "" }));
  if (mine.length) html += sec($t("내 음악 재생목록"), cardRow(mine));
  if (opened.length) html += sec($t("최근에 본 앨범·아티스트"), cardRow(opened));
  if (!recent.length && !likes.length) {
    html += `<div class="m-welcome">${icon("music", "fill")}<h2>${$t("듣고 싶은 노래를 찾아보세요")}</h2>
      <p>${$t("앨범과 아티스트는 YouTube Music에서, 노래는 소리만 재생해요. 가사도 함께 보여 드려요.")}</p></div>`;
  }
  rest.innerHTML = html;
  marked(page);
  // quick picks: the songs like the one heard last
  if (recent.length) {
    const base = recent[0];
    const qb = $(".m-quickbox", page);
    qb.innerHTML = sec($t("빠른 선곡"), loading(4), "");
    try {
      const d = await get("mix", { list: "RDAMVM" + base.id, v: base.id });
      if (!alive()) return;
      const songs = (d.songs || []).filter((s) => s.id !== base.id).slice(0, 20);
      if (songs.length) {
        lists.quick = { songs, from: $t("빠른 선곡") };
        qb.innerHTML = sec(`${$t("빠른 선곡")}<small class="m-based">${esc($t("‘{0}’ 기반", base.title))}</small>`, songList(songs, { cls: "m-quick", mode: "radio" }), playAll("quick"));
        marked(page);
      } else qb.innerHTML = "";
    } catch { qb.innerHTML = ""; }
  }
  // YouTube's own music shelves (videos), below
  if (!alive()) return;
  const yb = $(".m-ytbox", page);
  const ok = await topicShelves(yb, "music", alive);
  if (ok && alive()) $(".m-yt", page).insertAdjacentHTML("afterbegin", `<div class="m-h m-yth"><h2>${$t("YouTube의 음악 동영상")}</h2></div>`);
}

export async function musicSearch(page, m, alive) {
  const q = (new URLSearchParams(location.search).get("q") || "").trim();
  if (!q) return navigate("/feed/music", { replace: true });
  document.title = q + " - " + $t("음악");
  if (!incognito.on) store.push("searches", { id: q }, 15);
  page.innerHTML = `<div class="mpage"><div class="m-hello m-hello-s">${searchBox(q)}</div><div class="m-res">${loading(8)}</div></div>`;
  bindSearch(page);
  let d;
  try { d = await get("search", { q }); } catch (e) {
    if (!alive()) return;
    $(".m-res", page).innerHTML = `<div class="empty">${icon("info")}<p>${esc(e.message || $t("불러오지 못했어요"))}</p><button class="pill" onclick="location.reload()">${$t("다시 시도")}</button></div>`;
    return;
  }
  if (!alive()) return;
  const lists = { songs: { songs: d.songs, from: q } };
  bindPlayAll(page, lists);
  if (!d.songs.length && !d.albums.length && !d.artists.length) {
    $(".m-res", page).innerHTML = `<div class="empty">${icon("search")}<p>${$t("검색 결과가 없어요")}</p></div>`;
    return;
  }
  $(".m-res", page).innerHTML = `
    <div class="m-topgrid">
      ${d.songs.length ? sec($t("노래"), songList(d.songs, { mode: "radio", limit: 5 }), playAll("songs")) : ""}
    </div>
    ${d.albums.length ? sec($t("앨범"), cardRow(d.albums)) : ""}
    ${d.artists.length ? sec($t("아티스트"), cardRow(d.artists)) : ""}`;
  marked(page);
}

function head(kind, d, art, round = false) {
  return `<section class="m-head ${kind}" style="--cover:url('${esc(art)}')">
    <div class="m-hcv${round ? " round" : ""}">${art ? `<img alt="" src="${esc(art)}">` : icon(round ? "person" : "album")}</div>
    <div class="m-htx">${d.kind ? `<span class="m-kind">${esc(d.kind)}</span>` : ""}<h1 dir="auto">${esc(d.title)}</h1>
      ${d.by || ""}${d.info ? `<span class="m-info">${esc(d.info)}</span>` : ""}
      <div class="m-btns">${d.btns}</div></div></section>`;
}

export async function musicAlbum(page, m, alive) {
  page.innerHTML = `<div class="mpage"><div class="m-head skel"><div class="m-hcv"></div><div class="m-htx"><b></b><b></b></div></div>${loading(8)}</div>`;
  let a;
  try { a = await get("album", { id: m[1] }); } catch (e) {
    if (alive()) page.innerHTML = `<div class="empty">${icon("info")}<p>${esc(e.message || $t("불러오지 못했어요"))}</p></div>`;
    return;
  }
  if (!alive()) return;
  if (!a || (!a.title && !(a.songs || []).length)) { page.innerHTML = `<div class="empty">${icon("info")}<p>${$t("불러오지 못했어요")}</p></div>`; return; }
  document.title = a.title + " - " + $t("음악");
  store.push("opened", { id: m[1], title: a.title, sub: [a.sub.split(" • ")[0], a.artist].filter(Boolean).join(" • "), art: a.art, kind: "album" }, 20);
  const lists = { album: { songs: a.songs, from: a.title } };
  page.innerHTML = `<div class="mpage">${head("album", {
    kind: a.sub, title: a.title, info: a.info,
    by: a.artist ? (a.artistId ? `<a class="m-by" href="/feed/music/artist/${esc(a.artistId)}" data-nav>${esc(a.artist)}</a>` : `<span class="m-by">${esc(a.artist)}</span>`) : "",
    btns: `<button class="pill white" data-mplayall="album">${icon("play")}${$t("재생")}</button>
      <button class="pill" data-mplayall="album:shuffle">${icon("shuffle")}${$t("셔플")}</button>
      ${a.songs[0] ? `<button class="pill" data-mradio>${icon("radio")}${$t("라디오")}</button>` : ""}
      ${a.songs[0] ? `<button class="pill" data-mlikeall></button>` : ""}`,
  }, a.art ? img(a.art) : "")}
    ${songList(a.songs, { num: true, album: false, cls: "m-tracks" })}</div>`;
  bindPlayAll(page, lists);
  page.querySelector("[data-mradio]")?.addEventListener("click", () => playRadio(a.songs[0], $t("{0} 라디오", a.title)));
  // the whole album to the liked songs, or out of them again (#427)
  const all = page.querySelector("[data-mlikeall]");
  const allLiked = () => a.songs.every((s) => liked(s.id));
  const drawAll = () => { if (all) all.innerHTML = icon("heart", allLiked() ? "fill" : "") + (allLiked() ? $t("좋아요 취소") : $t("좋아요")); };
  drawAll();
  all?.addEventListener("click", () => {
    if (allLiked()) { for (const s of a.songs) store.drop("likes", s.id); toast($t("좋아요를 취소했어요")); }
    else { for (const s of [...a.songs].reverse()) if (!liked(s.id)) store.push("likes", slim(s), MUSIC_LIKES_MAX); toast($t("좋아요 표시한 곡에 추가했어요")); }
    drawAll(); paint();
  });
  marked(page);
}

// every liked song on a page of its own, top to bottom (#428)
export async function musicLiked(page) {
  const likes = store.get("likes");
  document.title = $t("좋아요 표시한 곡") + " - " + $t("음악");
  const lists = { likes: { songs: likes, from: $t("좋아요 표시한 곡") } };
  page.innerHTML = `<div class="mpage">${sec(`${$t("좋아요 표시한 곡")} <span class="m-count">${likes.length}</span>`,
    likes.length ? songList(likes, { cls: "m-tracks" }) : `<div class="empty">${icon("heart")}</div>`,
    likes.length ? `<div class="m-hb">${playAll("likes")}${playAll("likes:shuffle", $t("셔플"))}</div>` : "")}</div>`;
  bindPlayAll(page, lists);
  marked(page);
}

export async function musicArtist(page, m, alive) {
  page.innerHTML = `<div class="mpage"><div class="m-head artist skel"><div class="m-hcv round"></div><div class="m-htx"><b></b><b></b></div></div>${loading(5)}</div>`;
  let a;
  try { a = await get("artist", { id: m[1] }); } catch (e) {
    if (alive()) page.innerHTML = `<div class="empty">${icon("info")}<p>${esc(e.message || $t("불러오지 못했어요"))}</p></div>`;
    return;
  }
  if (!alive()) return;
  if (!a || (!a.name && !(a.songs || []).length)) { page.innerHTML = `<div class="empty">${icon("info")}<p>${$t("불러오지 못했어요")}</p></div>`; return; }
  document.title = a.name + " - " + $t("음악");
  store.push("opened", { id: m[1], title: a.name, sub: $t("아티스트"), art: a.art, kind: "artist" }, 20);
  const lists = { top: { songs: a.songs, from: a.name } };
  const art = a.art ? img(a.art) : "";
  page.innerHTML = `<div class="mpage">${head("artist", {
    kind: $t("아티스트"), title: a.name, info: a.audience,
    btns: `${a.shuffleId || a.songs.length ? `<button class="pill white" data-ma="shuffle">${icon("shuffle")}${$t("셔플")}</button>` : ""}
      ${a.radioId ? `<button class="pill" data-ma="radio">${icon("radio")}${$t("라디오")}</button>` : ""}
      <a class="pill" href="/channel/${esc(m[1])}" data-nav>${icon("movie")}${$t("채널")}</a>`,
  }, art, true)}
    ${a.songs.length ? sec($t("인기 곡"), songList(a.songs, { limit: 5 }), playAll("top")) : ""}
    ${a.shelves.map((s) => sec(esc(s.title), cardRow(s.items))).join("")}
    ${a.about ? sec($t("소개"), `<div class="m-about"><p>${esc(a.about)}</p><button class="pill ghost" onclick="this.parentNode.classList.toggle('open')">${$t("더보기")}</button></div>`) : ""}</div>`;
  bindPlayAll(page, lists);
  page.addEventListener("click", (e) => {
    const b = e.target.closest("[data-ma]");
    if (!b) return;
    if (b.dataset.ma === "shuffle") { if (a.shuffleId) playMix(a.shuffleId, { from: a.name }); else playList(a.songs, 0, { shuffle: true, from: a.name }); }
    else if (b.dataset.ma === "radio") playMix(a.radioId, { from: $t("{0} 라디오", a.name) });
  });
  marked(page);
}
