// Watch page, Shorts, mini player
import { $, $$, el, esc, icon, api, lib, settings, toast, fmtTime, fmtViews, fmtCount, ago, epoch, exactTime, thumb, normVideo, metaOf, pickThumb, fmtSubs, safeHtml, linkify, parseT, copy, PUBLIC, siteName, incognito, modeReady, GUEST } from "./util.js";
import { matchesLanguage } from "./recommendation-language.js";
import { atrack, videoInfo, videoInfoFast, prefetch, player, state, card, videoVisible, norm, remember, known, fillProgress, infinite, avatar, subBtn, navigate, videoMenu, shareDialog, saveDialog, downloadDialog, keysDialog, setList, inList, queue, setPosCache, hasPos, ensurePos, posToken, applyPosFetched, getPos, isWatched, setWatched, onWatchedChange, pageCleanup, popup, closePopup, syncWatchedMenuItem, mi } from "./core.js";
import { loadPlaylist, plFill, plTotal } from "./pages.js";
import { capText } from "./player.js";
import { $t, LANG, LOCALE, REGION } from "./i18n.js";
import { recOn, recTick, recDoneOnHide } from "./homerec.js";
import { videoAspect } from "./video-aspect.js";

const W = {
  id: null, info: null, v: null,        // now playing
  vote: "",                             // its like / dislike: "likes" | "dislikes" | ""
  pl: null, plIndex: 0, plWait: false,  // playlist context (plWait, plLink, plSeq, plEnded: placeInList)
  plLink: 0, plSeq: 0, plEnded: null,
  related: [],
  lists: [], relMore: null, relSeq: 0,  // mixes, albums and playlists beside the related videos; the token of their next page
  sentMeta: false,
  lastSave: 0,
  unwatchedAt: null,
  watchedLocked: false,
  watchedSession: new Set(),
  sigId: null, sigT: 0, sigAt: 0, sigSent: false, sigOn: false,   // this viewing, for the account's recommendations
};
export const watchState = W;
export { relatedCards, relatedMore };        // tvwatch.js

function applyActiveWatchedGuard(id, on) {
  if (!W.id || (id && W.id !== id)) return;
  W.sentMeta = false;
  W.watchedLocked = on;
  W.unwatchedAt = on ? null : Math.floor(player.video.currentTime || 0);
  if (on) W.watchedSession.add(W.id);
  else W.watchedSession.delete(W.id);
}
onWatchedChange(applyActiveWatchedGuard);

// ---------------------------------------------------------------- saving progress (resume + history)
function saveProgress(force) {
  const v = player.video;
  if (!W.id || !W.v || player.live || player.info?.videoId !== W.id || W.v.id !== W.id || incognito.on) return;
  const now = Date.now();
  if (!force && now - W.lastSave < 9000) return;
  const t = Math.floor(v.currentTime), len = Math.floor(v.duration || W.v.len || 0);
  if (W.watchedLocked) return;
  if (W.unwatchedAt != null) {
    if (force === "beacon" || Math.abs(t - W.unwatchedAt) < 3) return;
    W.unwatchedAt = null;
  }
  W.lastSave = now;
  if (t < 3 && !W.sentMeta) return;
  setPosCache(W.id, t, len);
  const body = { id: W.id, t, len };
  if (!W.sentMeta) { body.meta = metaOf(W.v); W.sentMeta = true; }
  const data = JSON.stringify(body);
  if (PUBLIC) return lib("pos", { method: "POST", body }).catch(() => { });   // public instance: saved in this browser
  if (force === "beacon" && navigator.sendBeacon) navigator.sendBeacon("/api/p/yt/pos", new Blob([data], { type: "application/json" }));
  else fetch("/api/p/yt/pos", { method: "POST", headers: { "Content-Type": "application/json" }, body: data, credentials: "same-origin", keepalive: true }).catch(() => { });
}
addEventListener("pagehide", () => saveProgress("beacon"));
document.addEventListener("visibilitychange", () => { if (document.hidden) saveProgress("beacon"); });
player.on.progress = (force) => saveProgress(force);

// ---------------------------------------------------------------- what a regular video tells the recommendations (#267)
// one signal per viewing, sent only when the account switched on "Personal recommendations" on this server.
// Nothing is taken from the saved positions; Shorts send their own (shorts())
let sigLast = 0;
player.video.addEventListener("timeupdate", () => {
  const t = player.video.currentTime, dt = t - sigLast;
  sigLast = t;
  if (player.mode === "shorts" || player.live || !W.sigId || player.info?.videoId !== W.sigId) return;
  recTick(W, recOn(state.lib.rec), dt, Date.now());
});
function flushRecSig(beacon) {
  const rec = state.lib.rec, id = W.id, info = W.info || {};
  if (PUBLIC || incognito.on || !recOn(rec) || !W.sigOn || W.sigSent || !id || W.sigId !== id || !/^[\w-]{11}$/.test(id)) return;
  if (info.liveNow || info.isUpcoming) return;
  const liked = inList("likes", id), disliked = inList("dislikes", id);
  if (W.sigT < 1 && !liked && !disliked) return;
  W.sigSent = true;
  const body = {
    kind: "long", ev: `${id}:${W.sigAt}`, at: Math.floor(W.sigAt / 1000), id, authorId: info.authorId || "", author: info.author || "", title: info.title || "",
    keywords: (Array.isArray(info.keywords) ? info.keywords : []).slice(0, 15), genre: info.genre || "", watched: Math.round(W.sigT),
    len: info.lengthSeconds || 0, liked, disliked,
  };
  if (beacon && navigator.sendBeacon) navigator.sendBeacon("/api/p/yt/rec/sig", new Blob([JSON.stringify(body)], { type: "application/json" }));
  else lib("rec/sig", { method: "POST", quiet: true, body }).catch(() => { });
}
addEventListener("pagehide", () => flushRecSig(true));
// a tab in the background may still be playing, and a paused one may be watched on later: only an ended video is
// done here. Otherwise pagehide, the end, the next video or closing the player send it (a discarded tab sends nothing)
document.addEventListener("visibilitychange", () => { if (document.hidden && recDoneOnHide(player.video)) flushRecSig(true); });

// ---------------------------------------------------------------- next / previous
function nextItem() {
  if (W.plWait) return null;    // not yet found in its list (placeInList): which one comes next isn't known yet
  let at = W.plIndex;
  if (W.pl?.id === "QUEUE") {   // "Play next" or "Add to queue" may have changed the queue while this video played
    W.pl.videos = queue.get().map(normVideo);
    const i = W.pl.videos.findIndex((x) => x.id === W.id);
    if (i >= 0) W.plIndex = at = i;
    else at = -1;               // this video isn't in the queue (any more): all of it is still to come
  }
  if (W.pl && W.pl.videos.length) {
    const shuffle = sessionStorage.getItem("yt.shuffle") === W.pl.id;
    const pn = W.pl.id === "QUEUE" ? sessionStorage.getItem("yt.queueNext") : null, p = pn ? W.pl.videos.findIndex((x) => x.id === pn) : -1;
    let i;
    if (shuffle && p >= 0 && p !== at) i = p;   // "Play next" plays next, shuffled or not
    else if (shuffle) { const left = W.pl.videos.map((_, k) => k).filter((k) => k !== at && !W.watchedSession.has(W.pl.videos[k].id)); i = left.length ? left[Math.floor(Math.random() * left.length)] : -1; }
    else i = at + 1;
    // repeat: back to the first one at the list's real end, not while a long playlist has pages more (player.on.ended waits)
    if (i >= W.pl.videos.length && sessionStorage.getItem("yt.plloop") === W.pl.id && !W.pl.next) i = 0;
    if (i >= 0 && i < W.pl.videos.length) return { v: W.pl.videos[i], href: `/watch?v=${W.pl.videos[i].id}&list=${encodeURIComponent(W.pl.id)}&index=${i + 1}` };
    return null;
  }
  const q = queue.get();
  if (q.length) {
    const i = q.findIndex((x) => x.id === W.id);
    if (i + 1 < q.length) return { v: normVideo(q[i + 1]), href: `/watch?v=${q[i + 1].id}&list=QUEUE&index=${i + 2}` };
  }
  if (settings.calm) return null;   // calm mode: nothing queues itself up after a video
  // Settings can change while this video is in the mini player.
  let v = null;
  for (const candidate of W.related) {
    if (!videoVisible(candidate) || !matchesLanguage(candidate, settings)) continue;
    if (!v) v = candidate;   // fallback if every match is live or already watched
    if (!candidate.live && !W.watchedSession.has(candidate.id) && candidate.id !== W.id) {
      v = candidate;
      break;
    }
  }
  return v ? { v, href: `/watch?v=${v.id}` } : null;
}

function refreshRecommendationNext() {
  if (!W.info || player.mode === "shorts" || W.pl || W.plWait) return;
  const next = nextItem()?.v || null;
  if (player.next?.id === next?.id) return;
  setNext(next);
}

function setNext(next) {
  player.updateEndCard(settings.autoplay ? next : null);
  player.next = next;
  player.setIcons();
  player.mediaSession();
  if (player.mode === "mini") syncMiniBtns();
}
addEventListener("settings", ({ detail }) => {
  if (detail === "recLanguages" || detail === "hideUnknownLanguage") refreshRecommendationNext();
});

function prevItem() {
  if (W.pl && W.plIndex > 0 && !W.plWait) { const i = W.plIndex - 1; return `/watch?v=${W.pl.videos[i].id}&list=${encodeURIComponent(W.pl.id)}&index=${i + 1}`; }
  return null;
}
player.on.next = () => { const n = nextItem(); if (n) goWatch(n.href); };
player.on.prev = () => {
  if (player.video.currentTime > 3) return player.seek(0);
  const p = prevItem();
  if (p) goWatch(p);
};
const stopsHere = () => !settings.autoplay && document.documentElement.classList.contains("tv");
player.on.ended = () => {
  W.watchedSession.add(W.id);
  saveProgress(true);
  flushRecSig();
  // on a TV off means off, in a playlist and the queue too: the video stays at its end (tvwatch.js)
  if (stopsHere()) {
    if (W.pl?.more && W.pl.next && !nextItem()) W.pl.more().catch(() => { });      // which one would be next is offered there
    return;
  }
  // its place in the list not found yet, or the next one's page still coming: on to it when it's there (placeInList)
  if (W.plWait || (W.pl?.more && W.pl.next && !nextItem())) {
    W.plEnded = W.id;
    if (!W.plWait) W.pl.more().catch(() => { });   // the next page again, in case it failed before ("plmore" goes on)
    return;
  }
  const n = nextItem();
  if (!n || player.yielded) return;   // yielded: a song from under the video is being looked up
  const inList = !!W.pl || (queue.get().length && queue.get().some((x) => x.id === W.id));
  if (inList) return goWatch(n.href);               // in a playlist: just the next item
  if (!settings.autoplay) return;
  // A video or channel can be hidden during the countdown. Select again before playing.
  player.showEnd(n.v, 8, player.on.next);
};
player.on.reload = async (id, t) => {
  if (!id) return;
  try {
    const info = await api(`/api/v1/videos/${id}`);
    await player.load(info, { start: t });
  } catch (e) { player.showErr(e.message, $t("다시 시도"), () => { player.yielded = false; player.on.reload(id, t); }); }
};
player.on.keys = () => keysDialog();
player.on.chapters = () => openPanel("chapters");
player.on.theater = () => {
  if (state.route !== "watch") return;
  settings.theater = !settings.theater;
  layoutWatch();
};
player.on.mini = () => {
  if (state.route === "watch") {
    if (!settings.miniplayer) settings.miniplayer = true;
    if (history.state?.k && history.state.k !== "first") history.back(); else navigate("/");
  }
  else if (player.mode === "mini") expandMini();
};
player.on.ambient = () => $("#ambient")?.classList.toggle("off", !settings.ambient);

// ---------------------------------------------------------------- like / dislike
// the buttons under the video and the ones in the player's bar (fullscreen, #329) both come here
const libVote = (id) => (inList("likes", id) ? "likes" : inList("dislikes", id) ? "dislikes" : "");
function showVote() {
  $(".w-info .like")?.classList.toggle("on", W.vote === "likes");
  $(".w-info .dislike")?.classList.toggle("on", W.vote === "dislikes");
  player.setVote(W.vote);
}
let voteN = 0;
export function vote(v, list) {
  const on = W.vote !== list, other = list === "likes" ? "dislikes" : "likes", n = ++voteN;
  if (on && W.vote === other) setList(other, v, false, true);
  W.vote = on ? list : "";
  showVote();
  // not saved (the toast says why): back to what the library has, unless another video or a newer click came since
  setList(list, v, on, list === "dislikes").then((ok) => {
    if (!ok && n === voteN && W.id === v.id) { W.vote = libVote(v.id); showVote(); }
  });
}
// the bar's buttons show W.vote, so they vote for W.v (the player may still be loading it)
player.on.vote = (list) => { if (W.v && player.mode !== "shorts") vote(W.v, list); };
function goWatch(href) {
  if (state.route !== "watch" && playMini(href)) return;   // next, previous and the end stay in the mini player (#688)
  // on a TV the one that just ended makes room for the next: Back leads to the page before them all
  navigate(href, { replace: state.route === "watch" && player.ended && document.documentElement.classList.contains("tv") });
}

// a video started in the mini player, the page under it left as it is: the watch page's own loading, drawn on a page
// nobody sees. False when there is no mini player, or it has that video already (then it opens as usual)
let miniSeq = 0;
export function playMini(href) {
  const id = new URL(href, location.origin).searchParams.get("v");
  if (player.mode !== "mini" || !W.id || !id || id === W.id) return false;
  const n = ++miniSeq;
  const m = mini(), v = known.get(id);
  m.querySelector(".mp-t").textContent = v?.title || "";
  m.querySelector(".mp-a").textContent = v?.author || "";
  watch(el("<div></div>"), null, () => n === miniSeq && player.mode === "mini" && W.id === id, href)
    .catch((e) => console.error(e));
  return true;
}
function miniText() {
  const m = mini();
  m.querySelector(".mp-t").textContent = W.info?.title || "";
  m.querySelector(".mp-a").textContent = W.pl ? plLine(W.pl) : W.info?.author || "";
  syncMiniBtns();
}

// ---------------------------------------------------------------- mini player
const mini = () => $("#mini");
export function dockMini() {
  // on a TV only what is playing goes on, and only beside a list: paused or at its end it was left for good, and the
  // next video (or a Short) fills the screen at once
  const over = document.documentElement.classList.contains("tv") && (player.video.paused || player.ended || /^\/(watch|shorts)/.test(location.pathname));
  if (!player.info || !W.id || !settings.miniplayer || over) { stopPlayer(); return; }
  const m = mini();
  player.mode = "mini";
  player.root.classList.add("mini");
  player.root.classList.remove("theater");
  m.querySelector(".mp-video").append(player.root);
  miniText();
  m.classList.add("show");
  player.setIcons();
}
function syncMiniBtns() {
  const m = mini();
  m.querySelector(".mp-play").innerHTML = icon(player.video.paused ? "play" : "pause");
  m.querySelector(".mp-next").style.display = nextItem() ? "" : "none";
}
player.video.addEventListener("play", syncMiniBtns);
player.video.addEventListener("pause", syncMiniBtns);
export function expandMini() {
  if (!W.id) return;
  const t = Math.floor(player.video.currentTime);
  const plq = W.pl ? `&list=${encodeURIComponent(W.pl.id)}&index=${(W.plWait ? W.plLink : W.plIndex) + 1}` : "";
  navigate(`/watch?v=${W.id}${plq}`);
}
export function stopPlayer() {
  saveProgress(true);
  flushRecSig();
  player.hideEnd();      // its countdown to the next video would still open that one
  player.stop();
  player.mode = "default";
  player.root.classList.remove("mini", "shorts");
  player.root.remove();
  mini().classList.remove("show");
  W.id = W.info = W.v = null;
  if ("mediaSession" in navigator && !player.musicOn) navigator.mediaSession.metadata = null;
}
export function initMini() {
  const m = mini();
  m.querySelector(".mp-play").onclick = () => player.toggle();
  m.querySelector(".mp-next").onclick = () => player.on.next();
  m.querySelector(".mp-close").onclick = () => stopPlayer();
  m.querySelector(".mp-exp").onclick = () => expandMini();
  m.querySelector(".mp-info").onclick = () => expandMini();
  m.querySelector(".mp-video").addEventListener("click", (e) => {
    if (e.target.closest(".ytp-bottom,.ytp-unmute,.ytp-skipbtn")) return;
    e.stopPropagation();   // only this: the click went on to the player, by then the watch page's, and paused it (#688)
    expandMini();
  }, true);
}

// ---------------------------------------------------------------- watch page
function layoutWatch() {
  const page = $(".watch");
  if (!page) return;
  // TVs: always large, even though they report a small width in CSS pixels
  const th = settings.theater && (innerWidth >= 1000 || document.documentElement.classList.contains("tv"));
  page.classList.toggle("theater", th);
  player.mode = th ? "theater" : "default";
  player.root.classList.toggle("theater", th);
  const slot = th ? $(".w-full", page) : $(".w-slot", page);
  if (player.root.parentElement !== slot) slot.append(player.root);
  $(".w-full", page).hidden = !th;
  player.setIcons();
}
addEventListener("resize", () => { if (state.route === "watch") layoutWatch(); });

// inMini: the address of a video to start in the mini player instead (playMini)
export async function watch(page, m, alive, inMini) {
  const sp = new URLSearchParams(typeof inMini === "string" ? new URL(inMini, location.origin).search : location.search);
  const id = sp.get("v");
  if (!id || !/^[\w-]{11}$/.test(id)) return navigate("/", { replace: true });
  const listId = sp.get("list");
  const index = Math.max(1, +sp.get("index") || 1) - 1;
  const seed = sp.has("index") ? "" : id;     // a mix opened from its first video (the related list's links)
  const tParam = sp.get("t") ? parseT(sp.get("t").replace(/s$/, "")) : null;
  if (!inMini) {
    mini().classList.remove("show");
    player.root.classList.remove("mini", "shorts");
  }
  player.video.loop = false;

  page.innerHTML = `<div class="watch">
    <div class="w-full" hidden></div>
    <div class="w-cols">
      <div class="w-primary">
        <div class="w-playerbox"><canvas id="ambient" width="64" height="36" class="${settings.ambient ? "" : "off"}"></canvas><div class="w-slot"></div></div>
        <div class="w-info"><div class="sk-title"></div></div><div class="w-glance"></div>
        <div class="w-comments"></div>
      </div>
      <div class="w-secondary"><div class="w-chat"></div><div class="w-panel"></div><div class="w-plpanel"></div><div class="w-related"></div></div>
    </div></div>`;
  if (!inMini) {
    layoutWatch();
    player.ambientTo($("#ambient", page));
  }

  // the same video is already playing (back from the mini player): do not reload it
  const same = W.id === id && player.info?.videoId === id;
  let info, full = null;
  if (same) info = W.info;
  else {
    saveProgress(true);
    flushRecSig();
    player.yielded = false;
    W.id = id; W.v = null; W.info = null; W.sentMeta = false; W.lastSave = 0; W.unwatchedAt = null; W.watchedLocked = false;
    W.plSeq++; W.plWait = false; W.plEnded = null;   // the last one's list placing (placeInList) no longer counts
    W.sigId = id; W.sigT = 0; W.sigAt = Date.now(); W.sigSent = false; W.sigOn = recOn(state.lib.rec);
    player.next = null; player.hasPrev = false;
    W.vote = ""; player.setVote(null);
    try {
      // the full answer when it is here already (prefetched); else the quick one, so the video starts about half
      // a second sooner, and the related videos and subscriber count are filled in when the full one arrives
      // both asked for at once: when the full one is kept (here or on the server) it is the one that wins
      full = videoInfo(id);
      info = await Promise.race([full, videoInfoFast(id).then((f) => (f && !f.error ? f : full), () => full)]);
    }
    catch (e) {
      if (!alive()) return;
      if (!inMini) W.id = null;   // (the mini player keeps it: a click opens the page, which says why)
      player.stop();
      // not started yet (upcoming live / premiere): Invidious says "This live event will begin in 7 hours."
      const up = /(?:begin|premieres?) in (\d+) (minute|hour|day)/i.exec(e.message || "");
      const soon = /begin in a few moments/i.test(e.message || "");
      const msg = up ? $t("예정된 라이브 방송이에요. {0} 시작해요", new Intl.RelativeTimeFormat(LOCALE).format(+up[1], up[2].toLowerCase()))
        : soon ? $t("곧 시작하는 라이브 방송이에요")
          : e.status === 500 || e.status === 502 ? $t("영상을 불러오지 못했어요. 잠시 뒤 다시 시도해 주세요.") : e.message;
      $(".w-info", page).innerHTML = "";
      // in a playlist (or the queue): one video that won't play (age-restricted, removed, private) doesn't stop the
      // rest; the next one starts after a moment (#138)
      if (listId && !up && !soon && e.status !== 500 && e.status !== 502) {      // not when the server or YouTube is down
        let pl = null;
        try { pl = listId === "QUEUE" ? { id: "QUEUE", videos: queue.get().map(normVideo) } : await loadPlaylist(listId, seed); } catch { }
        await placeInList(pl, id, index);   // a long playlist: up to this one and the next
        if (!alive()) return;
        const at = pl ? posIn(pl, id, index) : -1;
        const i = (at >= 0 ? at : index) + 1;
        if (pl && i < pl.videos.length) {
          const href = `/watch?v=${pl.videos[i].id}&list=${encodeURIComponent(pl.id)}&index=${i + 1}`;
          const timer = setTimeout(() => { if (alive() && (inMini || location.search.includes(`v=${id}`))) goWatch(href); }, 4000);
          player.showErr(`${msg} · ${$t("다음 영상으로 넘어가요")}`, $t("다음 영상"), () => { clearTimeout(timer); goWatch(href); });
          return;
        }
      }
      // age-restricted: YouTube plays those only to a signed-in account, so the button opens the video there
      if (/\bage\b/i.test(e.message || "")) {
        player.showErr(msg, $t("YouTube에서 보기"), () => window.open(`https://www.youtube.com/watch?v=${id}`, "_blank", "noopener"));
        return;
      }
      player.showErr(msg, $t("다시 시도"), () => (inMini ? navigate(inMini) : navigate(location.pathname + location.search, { replace: true })));
      return;
    }
    if (!alive()) return;
    if (info.error) { player.showErr(info.error); return; }
  }
  W.info = info;
  $(".watch", page).style.setProperty("--ar", videoAspect(info));   // a wide film: no black bars (#327)
  W.v = remember([normVideo(info)])[0];
  W.v.authorThumb = pickThumb(info.authorThumbnails, 88);
  W.related = norm(info.recommendedVideos || []);
  W.lists = info.recommendedLists || []; W.relMore = info.relatedContinuation;
  if (!inMini) document.title = info.title + " - " + siteName();

  // playlist context
  W.pl = null; W.plWait = false; W.plSeq++;
  if (!same || W.plEnded !== id) W.plEnded = null;   // the same one again (the mini player opened): its end still counts
  queue.started(W.v, listId === "QUEUE");
  if (listId) {
    try { W.pl = await loadPlaylist(listId, seed); } catch { }
    if (W.pl) {
      const pl = W.pl;
      let shown = pl.videos.length;
      const place = () => {
        const i = posIn(pl, id, index);
        W.plIndex = Math.max(0, i >= 0 ? i : Math.min(index, pl.videos.length - 1));
        return i;
      };
      // a long playlist (or a channel played as a list, #395): the video may be further in than the pages loaded, and the
      // next page is wanted before the end comes. The player doesn't wait for those: until the video is found, there's
      // no "next" or "previous"; then they and the panel follow, in the mini player too
      // not found yet, or the link's place not loaded yet (the video may be there again, further in)
      W.plWait = (place() < 0 || index >= pl.videos.length) && !!pl.more;
      W.plLink = index;
      const seq = W.plSeq;
      placeInList(pl, id, index, () => {
        if (W.plSeq !== seq || W.pl !== pl || W.id !== id) return;   // another video (or this one again) since
        const was = W.plIndex, waited = W.plWait;
        W.plWait = false;
        place();
        if (W.plEnded === id && player.ended && !player.yielded) {   // it ended while its place wasn't known (and wasn't replayed since): on to the next
          const n = nextItem();
          if (stopsHere()) { W.plEnded = null; player.next = n?.v || null; player.on.ended(); }      // switched off meanwhile
          else if (n) { W.plEnded = null; return goWatch(n.href); }
        }
        if (!waited && pl.videos.length === shown && W.plIndex === was) return;
        shown = pl.videos.length;
        player.next = nextItem()?.v || null; player.hasPrev = !!prevItem(); player.setIcons();
        const nx = player.next;
        if (waited && nx) setTimeout(() => prefetch(nx.id), 5000);
        if (player.info?.videoId === id) player.mediaSession();
        if (document.documentElement.classList.contains("tv")) dispatchEvent(new Event("watchlist"));   // its place there: tvwatch.js
        else if (alive() && !inMini) renderPlaylistPanel(page);
        else if ((inMini || !alive()) && player.mode === "mini") { mini().querySelector(".mp-a").textContent = plLine(pl); syncMiniBtns(); }
      });
    }
  }
  queue.otherList = !!W.pl && W.pl.id !== "QUEUE";   // a playlist plays its own order: no "Play next" (core.js)
  try { if (sessionStorage.getItem("yt.queueNext") === id) sessionStorage.removeItem("yt.queueNext"); } catch { }   // the "Play next" one has come
  if (!alive()) return;

  // start position: ?t= > resume point > beginning
  if (!same) {
    let start = tParam;
    if (start == null && settings.resume && !info.liveNow) {
      const tok = posToken(id);
      try {
        const p = (await lib("pos?ids=" + id, { quiet: true }))[id];
        applyPosFetched(id, p || null, tok);
        if (p && p[0] > 10 && p[0] < (p[1] || info.lengthSeconds) - 20) start = p[0];
      } catch { }
    }
    if (!alive()) return;
    player.next = nextItem()?.v || null;
    player.hasPrev = !!prevItem();
    player.load(info, { start: start || 0 });
  } else {
    player.next = nextItem()?.v || null;
    player.hasPrev = !!prevItem();
    if (tParam != null) player.seek(tParam);
  }
  player.setIcons();
  if (!info.liveNow && !hasPos(id)) ensurePos(id);

  // started on the quick answer: the rest when the full one comes
  if (info.partial && full) full.then((f) => {
    if (W.id !== id || !f || f.error) return;
    // kept also when the page was left for the mini player: coming back to it uses these, and the live chat with them
    W.info = f;
    W.related = norm(f.recommendedVideos || []);
    W.lists = f.recommendedLists || []; W.relMore = f.relatedContinuation;
    if (inMini && player.mode === "mini") { player.next = nextItem()?.v || null; player.setIcons(); miniText(); }
    if (!alive() || inMini) return;
    // the quick answer can come before the watch page, with the title the video was uploaded with; the full one has
    // it in the app's language (#384)
    if (f.title && f.title !== info.title) {
      W.v.title = f.title;
      document.title = f.title + " - " + siteName();
      if (player.info?.videoId === id) { player.info.title = f.title; player.mediaSession(); }
    }
    if (!W.v.authorThumb) W.v.authorThumb = pickThumb(f.authorThumbnails, 88);
    player.next = nextItem()?.v || null;
    player.setIcons();
    if (document.documentElement.classList.contains("tv")) { dispatchEvent(new Event("watchinfo")); return; }   // tvwatch.js
    renderInfo(page, f);
    renderRelated(page);
    // the live chat: the quick answer doesn't know it, so a live stream said it had none
    if (f.chatToken) {
      if (!$(".w-chat", page)?.firstChild) renderChat(page, f);
      if (f.liveNow) renderComments(page, f);
    }
    const nx = nextItem();
    if (nx) setTimeout(() => prefetch(nx.v.id), 5000);
  }).catch(() => { });
  // like / dislike as the library has it (it can still be on its way when the app opened on this video)
  await state.libReady;
  if (!alive()) return;
  info = W.info || info;   // the full answer, when it came during the waits above
  W.vote = libVote(id);
  player.setVote(W.vote);
  if (inMini) {
    miniText();
    const nx = nextItem();
    if (nx) setTimeout(() => prefetch(nx.v.id), 5000);
    return;
  }
  // a TV has the full-page player and shows the rest when it is asked for (tvwatch.js): less work for a weak TV
  if (document.documentElement.classList.contains("tv")) {
    const nx = nextItem();
    if (nx) setTimeout(() => prefetch(nx.v.id), 5000);
    return;
  }
  renderInfo(page, info);
  const gl = $(".w-glance", page);
  if (gl) { gl.innerHTML = ""; if (settings.smart !== false && !info.liveNow) import("./glance.js").then((m) => m.glance(gl, info)).catch(() => { }); }
  modeReady.then((pub) => {
    if (pub && !GUEST) return;
    import("./party.js").then((m) => m.onWatch(id, sp.get("party"))).catch(() => { });
  })
  renderRelated(page);
  renderPlaylistPanel(page);
  renderComments(page, info);
  // not when the full answer, come in the meantime, has started it already
  if (!$(".w-chat", page)?.firstChild) renderChat(page, info);
  const nx = nextItem();
  if (nx) setTimeout(() => prefetch(nx.v.id), 5000);
  const onKey = (e) => {
    if (e.target.closest("input,textarea,select,[contenteditable]")) return;
    if (e.key === "?") { keysDialog(); return; }
  };
  addEventListener("keydown", onKey);
  pageCleanup.push(() => removeEventListener("keydown", onKey));
}

// Invidious sometimes loses a video's channel picture and subscriber count (YouTube's newer page layout
// for some channels); the channel itself still has both
export async function fillOwner(box, info) {
  if (!/^UC[\w-]{22}$/.test(info.authorId || "")) return;
  let c;
  try { c = await api(`/api/v1/channels/${info.authorId}?fields=subCount,authorThumbnails`, { ttl: 3600000, quiet: true }); } catch { return; }
  const own = box.isConnected && $(".w-owner", box);
  if (!own || !c) return;
  const u = pickThumb(c.authorThumbnails, 88);
  const ph = $("a > .av.ph", own);
  if (u && ph) {
    ph.outerHTML = avatar(u, "md");
    const sb = $("[data-subbtn]", own);
    if (sb && !sb.dataset.thumb) sb.dataset.thumb = u;
    if (W.info === info && !W.v.authorThumb) W.v.authorThumb = u;
  }
  const s = $(".w-ch .s", own);
  if (s && !s.textContent.trim() && c.subCount != null) s.textContent = fmtSubs(+c.subCount);
}
function renderInfo(page, info) {
  const box = $(".w-info", page);
  const v = W.v;
  const av = pickThumb(info.authorThumbnails, 88);
  const liked = W.vote === "likes", disliked = W.vote === "dislikes";
  const pub = epoch(info.published) ? new Date(epoch(info.published) * 1000) : null;
  const hashtags = (info.keywords || []).slice(0, 3);
  box.innerHTML = `
    <div class="w-tags">${hashtags.map((k) => `<a href="/results?search_query=${encodeURIComponent(k)}" data-nav dir="auto">#${esc(k.replace(/\s+/g, ""))}</a>`).join(" ")}</div>
    <h1 class="w-title" dir="auto" data-da-vid="${esc(v.id)}">${esc(info.title)}</h1>
    <div class="w-row">
      <div class="w-owner">
        <a href="/channel/${esc(info.authorId)}" data-nav>${avatar(av, "md")}</a>
        <div class="w-ch"><a href="/channel/${esc(info.authorId)}" data-nav class="nm" dir="auto">${esc(info.author)}${info.authorVerified ? icon("verified", "vf") : ""}</a><div class="s">${esc(info.subCountText && info.subCountText !== "-" ? $t("구독자 {0}명", info.subCountText.replace(/subscribers?/i, "").trim()) : "")}</div></div>
        ${subBtn(info.authorId, info.author, av)}
      </div>
      <div class="w-actions">
        <div class="seg-btn"><button class="like ${liked ? "on" : ""}" title="${$t("좋아요")}">${icon("like")}<span>${info.likeCount ? fmtCount(info.likeCount) : ""}</span></button><button class="dislike ${disliked ? "on" : ""}" title="${$t("싫어요")}">${icon("dislike")}<span class="dc"></span></button></div>
        <button class="pill cast" title="${$t("TV로 보내기")}">${icon("tv")}<span>${$t("TV로")}</span></button>
        ${PUBLIC ? "" : `<button class="pill party" title="${$t("친구와 같이 보기")}">${icon("person")}<span>${$t("같이 보기")}</span></button>`}
        <button class="pill share">${icon("share")}<span>${$t("공유")}</span></button>
        ${info.liveNow ? "" : `<button class="pill dl">${icon("download")}<span>${$t("오프라인 저장")}</span></button>`}
        <button class="pill save">${icon("save")}<span>${$t("저장")}</span></button>
        <button class="pill round more">${icon("moreh")}</button>
      </div>
    </div>
    <div class="w-desc collapsed">
      <div class="w-dmeta"><b>${info.liveNow ? (info.viewCount ? `${$t("{0}명 시청 중", fmtCount(info.viewCount))}` : $t("실시간")) : fmtViews(info.viewCount)}</b> <b${pub ? ` title="${esc(exactTime(info.published))}"` : ""}>${pub ? (info.liveNow ? $t("실시간 스트리밍 시작: ") + ago(info.published) : ago(info.published)) : esc(info.publishedText || "")}</b>
        ${pub ? `<span class="full-date">${pub.toLocaleDateString(LOCALE)}</span>` : ""}<span class="w-watched" data-vid="${esc(v.id)}"${isWatched(v.id) ? "" : " hidden"}>${icon("check")}<span>${$t("시청함")}</span></span></div>
      <div class="w-dtext">${info.descriptionHtml ? safeHtml(info.descriptionHtml.replace(/\n/g, "<br>")) : linkify(info.description || "")}</div>
      ${player.chapters.length ? `<div class="w-dchap"><h4>${$t("챕터")}</h4><div class="chap-row">${player.chapters.map((c) => `<button data-seek="${c.start}"><span class="ct">${fmtTime(c.start)}</span><span dir="auto">${esc(c.title)}</span></button>`).join("")}</div></div>` : ""}
      ${info.music?.length ? `<div class="w-dchap w-dmusic"><h4>${$t("이 동영상의 음악")}</h4><div class="chap-row">${info.music.map((m, i) => `<button data-song="${i}"><span class="m-art">${m.cover ? `<img loading="lazy" alt="" src="/api/p/yt/music/img?u=${encodeURIComponent(m.cover)}">` : ""}</span><span class="m-tx"><b dir="auto">${esc(m.song)}</b><span dir="auto">${esc([m.artist, m.album].filter(Boolean).join(" · "))}</span></span></button>`).join("")}</div></div>` : ""}
      <div class="w-dbtns"><button class="pill ghost transcript">${$t("{0} 스크립트 표시", icon("notes"))}</button></div>
      <button class="w-dmore">${$t("더보기")}</button><button class="w-dless">${$t("간략히")}</button>
    </div>`;
  if (!av || !info.subCountText || info.subCountText === "-") fillOwner(box, info);
  const desc = $(".w-desc", box);
  desc.addEventListener("click", (e) => {
    const s = e.target.closest("[data-seek]");
    if (s) { e.preventDefault(); player.seek(+s.dataset.seek); scrollTo({ top: 0, behavior: "smooth" }); return; }
    const song = e.target.closest("[data-song]");
    if (song) {
      player.hideEnd();   // its countdown to the next video
      song.disabled = true;   // a song without a video of its own is looked up first
      import("./music.js").then((m) => m.playVideoMusic(info.music, +song.dataset.song, v)).catch(() => { }).then(() => { song.disabled = false; });
      return;
    }
    const a = e.target.closest("a[href]");
    if (a) {
      // time links inside this video's text (/watch?v=sameID&t=..)
      const u = new URL(a.href, location.origin);
      if (u.origin === location.origin && u.searchParams.get("v") === W.id && u.searchParams.get("t")) {
        e.preventDefault(); e.stopPropagation(); player.seek(parseT(u.searchParams.get("t").replace(/s$/, ""))); scrollTo({ top: 0, behavior: "smooth" }); return;
      }
      return;
    }
    if (e.target.closest(".w-dless")) { desc.classList.add("collapsed"); return; }
    if (e.target.closest(".transcript")) { openPanel("transcript"); return; }
    if (desc.classList.contains("collapsed")) desc.classList.remove("collapsed");
  });
  $(".like", box).onclick = () => vote(v, "likes");
  $(".dislike", box).onclick = () => vote(v, "dislikes");
  $(".share", box).onclick = () => shareDialog(v);
  $(".cast", box).onclick = (e) => { const btn = e.currentTarget; import("./cast.js").then((m) => m.castTo(v, btn)); };
  const pty = $(".party", box);
  if (pty) pty.onclick = (e) => { const btn = e.currentTarget; import("./party.js").then((m) => m.partyMenu(btn)); };
  $(".save", box).onclick = () => saveDialog(v);
  $(".dl", box)?.addEventListener("click", () => downloadDialog(v));
  $(".more", box).onclick = (e) => {
    let watched = isWatched(v.id);
    const seq = popup(e.currentTarget, [
      mi("queue", "playlists", $t("현재 재생목록에 추가")),
      mi("watched", watched ? "replay" : "check", watched ? $t("시청하지 않음으로 표시") : $t("시청함으로 표시")),
      mi("transcript", "notes", $t("스크립트 표시")),
      player.chapters.length ? mi("chapters", "sort", $t("챕터")) : "",
      mi("yt", "open", $t("YouTube 에서 열기")),
      mi("loop", "loop", player.video.loop ? $t("반복 재생 끄기") : $t("반복 재생")),
      mi("keys", "keyboard", $t("단축키")),
    ].join(""), async (a) => {
      if (a === "queue") queue.add(v);
      if (a === "watched") await setWatched(v, !watched);
      if (a === "transcript") openPanel("transcript");
      if (a === "chapters") openPanel("chapters");
      if (a === "yt") open(`https://www.youtube.com/watch?v=${v.id}`, "_blank", "noopener");
      if (a === "loop") { player.video.loop = !player.video.loop; toast(player.video.loop ? $t("반복 재생 켜짐") : $t("반복 재생 꺼짐")); }
      if (a === "keys") keysDialog();
    });
    if (!info.liveNow && !hasPos(v.id)) {
      ensurePos(v.id).then(() => {
        const next = isWatched(v.id);
        if (next !== watched && syncWatchedMenuItem(seq, next)) watched = next;
      });
    }
  };
  // dislike count (Return YouTube Dislike)
  if (settings.dislikes) {
    fetch(`https://returnyoutubedislikeapi.com/votes?videoId=${v.id}`, { referrerPolicy: "no-referrer" }).then((r) => r.json()).then((d) => {
      if (W.id !== v.id) return;
      $(".dc", box).textContent = d.dislikes != null ? fmtCount(d.dislikes) : "";
      if (!info.likeCount && d.likes) $(".like span", box).textContent = fmtCount(d.likes);
      const tot = (d.likes || 0) + (d.dislikes || 0);
      if (tot) $(".seg-btn", box).style.setProperty("--ratio", ((d.likes || 0) / tot) * 100 + "%");
    }).catch(() => { });
  }
}

function renderRelated(page) {
  const box = $(".w-related", page);
  if (settings.calm) { box.innerHTML = ""; return; }
  const seen = new Set();
  const first = relatedCards(W.related, W.lists, seen);
  W.related = first.candidates;
  box.innerHTML = `<div class="rel-auto"><b>${$t("다음 동영상")}</b><label class="autosw">${$t("자동재생")} <input type="checkbox" class="sw" ${settings.autoplay ? "checked" : ""}></label></div>` +
    first.html;
  box.querySelector(".autosw input").onchange = (e) => { settings.autoplay = e.target.checked; player.setIcons(); };
  fillProgress(box);
  relatedMore(box, seen, first.count);
}
// the next pages as the list scrolls into view (most mixes and playlists come there); autoplay keeps to the first
function relatedMore(box, seen, visible) {
  // Fill a sparse first page even when playlists keep the sentinel below the fold.
  const seq = ++W.relSeq, id = W.id;
  let tok = W.relMore, sparse = 0;
  box.parentElement.querySelectorAll(":scope > .sentinel").forEach((s) => s.remove());
  if (!tok) return;
  const current = () => seq === W.relSeq && id === W.id && box.isConnected;
  const load = async () => {
    if (!current()) return false;
    const r = await api(`/api/v1/videos/${id}/related?continuation=${encodeURIComponent(tok)}`, { ttl: 600000 });
    if (!current()) return false;
    const batch = relatedCards(norm(r.recommendedVideos || []), r.recommendedLists || [], seen);
    // Keep each video once, including languages that may be enabled later in the mini player.
    W.related.push(...batch.candidates);
    box.insertAdjacentHTML("beforeend", batch.html);
    fillProgress(box);
    if (batch.candidates.length) refreshRecommendationNext();
    if (settings.recLanguages.length) sparse = batch.count ? 0 : sparse + 1;
    visible += batch.count;
    tok = r.continuation !== tok && sparse < 3 ? r.continuation : null;
    return !!tok;
  };
  if (settings.recLanguages.length && visible < 6) {
    (async () => {
      for (let i = 0; i < 3 && visible < 6; i++) if (!await load()) return;
      if (current()) infinite(box, load);
    })().catch(console.warn);
  } else infinite(box, load);
}

// the related videos with the mixes, albums and playlists where YouTube puts them (index: after that many videos)
function relatedCards(videos, lists, seen = new Set()) {
  let html = "", i = 0, count = 0;
  const candidates = [];
  const addList = (p) => {
    if (seen.has(p.playlistId)) return;
    seen.add(p.playlistId);
    html += listCard(p);
  };
  videos.forEach((v, n) => {
    // Indices count every video on the raw page, including duplicates and hidden languages.
    while (i < lists.length && lists[i].index <= n) addList(lists[i++]);
    if (seen.has(v.id)) return;
    seen.add(v.id);
    candidates.push(v);
    if (!matchesLanguage(v, settings)) return;
    const item = card(v, "compact");
    if (item) count++;
    html += item;
  });
  while (i < lists.length) addList(lists[i++]);
  return { html, candidates, count };
}

// a mix plays from its first video with its list beside it; an album or a playlist opens on its page
function listCard(p) {
  const mix = p.kind === "mix";
  if (!p.playlistId || (mix && !/^[\w-]{11}$/.test(p.seed || ""))) return "";
  const href = mix ? `/watch?v=${p.seed}&list=${encodeURIComponent(p.playlistId)}` : `/playlist?list=${encodeURIComponent(p.playlistId)}`;
  const img = p.playlistThumbnail ? p.playlistThumbnail.replace(/^https?:\/\/[^/]+(?=\/vi\/)/, "") : mix ? thumb(p.seed) : "";
  const kind = mix ? $t("믹스") : p.kind === "album" ? $t("음반") : $t("플레이리스트");
  return `<div class="card compact pl" data-list="${esc(p.playlistId)}"><a href="${esc(href)}" data-nav class="th stack">${img ? `<img loading="lazy" src="${esc(img)}" alt="">` : ""}<span class="dur">${!mix && p.videoCount ? $t("{0}동영상 {1}개", icon("playlists"), +p.videoCount) : icon("playlists") + esc(kind)}</span></a>
    <div class="tx"><a href="${esc(href)}" data-nav class="t" dir="auto" title="${esc(p.title)}">${esc(p.title)}</a><span class="by" dir="auto">${esc([p.author, kind].filter(Boolean).join(" • "))}</span>${mix ? "" : `<a href="${esc(href)}" data-nav class="s">${$t("전체 재생목록 보기")}</a>`}</div></div>`;
}

// the queue changed (Play next, Add to queue): the next-video button, and the queue's panel when it's showing, follow it
addEventListener("queuechange", () => {
  if (!W.id || player.info?.videoId !== W.id || player.mode === "shorts") return;
  setNext(nextItem()?.v || null);
  if (W.pl?.id === "QUEUE" && $(".w-plpanel") && !document.documentElement.classList.contains("tv")) renderPlaylistPanel(document);
});

// a page more of the playing list, loaded here or as the playlist page is scrolled: on to the next one when this one
// ended waiting for it (player.on.ended)
addEventListener("plmore", (e) => {
  if (e.detail === W.pl && !W.plWait && !player.next && player.info?.videoId === W.id && document.documentElement.classList.contains("tv")) {
    setNext(nextItem()?.v || null);
    dispatchEvent(new Event("watchlist"));
  }
  if (!W.plEnded || e.detail !== W.pl || W.plEnded !== W.id || W.plWait || !player.ended || player.yielded) return;
  const n = nextItem();
  if (stopsHere()) { W.plEnded = null; player.on.ended(); } else if (n) { W.plEnded = null; goWatch(n.href); }
});

// "12/321" (the playing one's place, "–" before it's found), and the mini player's "list • 12/321"
const plPos = (pl) => `${W.plWait ? "–" : W.plIndex + 1}/${plTotal(pl)}`;
const plLine = (pl) => `${pl.title} • ${plPos(pl)}`;
// where a video is in a list: at the link's index when it's there (a list may have it twice), else where it first is
const posIn = (pl, id, index) => pl.videos[index]?.id === id ? index : pl.videos.findIndex((x) => x.id === id);
// a list's pages up to the video playing (by the link's index, else by its id among a YouTube playlist's first 500) and
// the one after it, then the next page when it's among the last 5 loaded. step(): called when it's found, and at the end
async function placeInList(pl, id, index, step = () => { }) {
  if (!pl?.more) return;
  while (pl.videos.length < index + 2 && await pl.more().catch(() => false));   // up to the link's place, and the one after it
  if (posIn(pl, id, index) < 0) await pl.ready;
  const at0 = posIn(pl, id, index);   // found by its id, last on a page: the one after it too
  if (at0 >= 0) while (pl.videos.length < at0 + 2 && await pl.more().catch(() => false));
  step();
  await pl.ready;
  const at = posIn(pl, id, index);
  await plFill(pl, (at >= 0 ? at : index) + 6);
  step();
}
export function renderPlaylistPanel(page) {
  const box = $(".w-plpanel", page);
  if (!W.pl) { box.innerHTML = ""; return; }
  // drawn again as more of it comes: folded stays folded, and the list stays where it was looked at
  const p = W.pl, folded = !!box.querySelector(".plp.folded"), was = box.querySelector(".plp-list");
  const keep = was && box.dataset.ix === String(W.plIndex) ? was.scrollTop : null;
  box.dataset.ix = W.plWait ? "" : W.plIndex;
  const cur = W.plWait ? -1 : W.plIndex;   // not found yet (placeInList): none marked
  const loopOn = sessionStorage.getItem("yt.plloop") === p.id, shufOn = sessionStorage.getItem("yt.shuffle") === p.id;
  box.innerHTML = `<div class="plp${folded ? " folded" : ""}">
    <div class="plp-h"><div><b dir="auto">${esc(p.title)}</b><div class="s">${esc(p.author || "")} - ${plPos(p)}</div></div>
      <div class="plp-btns"><button class="lp ${loopOn ? "on" : ""}" title="${$t("재생목록 반복")}">${icon("loop")}</button><button class="sf ${shufOn ? "on" : ""}" title="${$t("셔플")}">${icon("shuffle")}</button>
      <button class="cl" title="${$t("접기")}">${icon("expand")}</button></div></div>
    <div class="plp-list">${p.videos.map((v, i) => `<a class="plp-it ${i === cur ? "cur" : ""}" href="/watch?v=${esc(v.id)}&list=${encodeURIComponent(p.id)}&index=${i + 1}" data-nav>
      <span class="ix">${i === cur ? icon("play") : i + 1}</span><span class="th"><img loading="lazy" src="${thumb(v.id, "mqdefault")}" alt="">${v.len ? `<span class="dur">${fmtTime(v.len)}</span>` : ""}</span>
      <span class="tx"><span class="t" dir="auto">${esc(v.title)}</span><span class="s" dir="auto">${esc(v.author)}</span></span></a>`).join("")}</div></div>`;
  const on = box.querySelector(".plp-it.cur");
  if (keep != null) box.querySelector(".plp-list").scrollTop = keep;
  else if (on) on.parentElement.scrollTop = on.offsetTop - on.parentElement.offsetTop - 40;
  box.querySelector(".lp").onclick = (e) => { const on = sessionStorage.getItem("yt.plloop") !== p.id; on ? sessionStorage.setItem("yt.plloop", p.id) : sessionStorage.removeItem("yt.plloop"); e.currentTarget.classList.toggle("on", on); player.next = nextItem()?.v || null; player.setIcons(); };
  box.querySelector(".sf").onclick = (e) => { const on = sessionStorage.getItem("yt.shuffle") !== p.id; on ? sessionStorage.setItem("yt.shuffle", p.id) : sessionStorage.removeItem("yt.shuffle"); e.currentTarget.classList.toggle("on", on); };
  box.querySelector(".cl").onclick = () => box.querySelector(".plp").classList.toggle("folded");
}

// ---------------------------------------------------------------- side panel: transcript / chapters
// (the transcript's language picker and download came from Vildor Pierre's fork, micronlogivdev/tubehaus)
const vttSec = (s) => s.split(":").reduce((a, x) => a * 60 + parseFloat(x.replace(",", ".")), 0);
// a caption file -> transcript lines [{s, e, text}]. Automatic captions roll: each cue repeats the line before it,
// and between two cues comes a 10 ms one with the same words; both are kept once.
export function transcriptCues(txt) {
  const out = [];
  let last = "";
  for (const b of txt.replace(/\r/g, "").split(/\n{2,}/)) {
    const ls = b.split("\n"), i = ls.findIndex((l) => l.includes("-->"));
    if (i < 0) continue;
    const [s, e] = ls[i].split("-->").map((x) => vttSec(x.trim().split(/\s+/)[0]));
    if (!(e - s >= 0.05)) continue;
    // the cue's text as the browser reads it (tags gone, &amp; and the like decoded), then without the
    // word timings <00:01:01.809> of automatic captions, which aren't tags to the browser
    const lines = new DOMParser().parseFromString(ls.slice(i + 1).join("\n"), "text/html").body.textContent.split("\n")
      .map((l) => l.replace(/<\/?\d{1,2}:\d{2}(?::\d{2})?[.,]\d{1,3}>/g, "").replace(/\s{2,}/g, " ").trim()).filter(Boolean);
    while (lines.length && lines[0] === last) lines.shift();
    if (!lines.length) continue;
    last = lines[lines.length - 1];
    out.push({ s, e, text: lines.join(" ") });
  }
  return out;
}
const stamp = (t, sep) => {
  const ms = Math.max(0, Math.round(t * 1000));
  return [ms / 3600000, (ms / 60000) % 60, (ms / 1000) % 60].map((x) => String(Math.floor(x)).padStart(2, "0")).join(":") + sep + String(ms % 1000).padStart(3, "0");
};
// fmt: txt = the words only, tt = the words with [m:ss] in front, srt / vtt = subtitle files
function saveTranscript(cues, fmt, title, lang) {
  const body = fmt === "txt" ? cues.map((c) => c.text).join("\n")
    : fmt === "tt" ? cues.map((c) => `[${fmtTime(c.s)}] ${c.text}`).join("\n")
      : fmt === "srt" ? cues.map((c, i) => `${i + 1}\n${stamp(c.s, ",")} --> ${stamp(c.e, ",")}\n${c.text}\n`).join("\n")
        : "WEBVTT\n\n" + cues.map((c) => `${stamp(c.s, ".")} --> ${stamp(c.e, ".")}\n${c.text}\n`).join("\n");
  const name = String(title || "transcript").replace(/[\\/:*?"<>|\x00-\x1f]+/g, " ").replace(/\s+/g, " ").trim().slice(0, 120) || "transcript";
  const a = document.createElement("a");
  a.href = URL.createObjectURL(new Blob([body.trimEnd() + "\n"], { type: "text/plain;charset=utf-8" }));
  a.download = `${name} [${lang}]${fmt === "tt" ? " (timestamps)" : ""}.${fmt === "tt" ? "txt" : fmt}`;
  document.body.append(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(a.href), 10000);
}

/** the words of the video, each line a way to its moment; the one being said is marked and kept in sight */
export function transcriptInto(L, dl = document.createElement("button")) {
  const list = player.captionList().filter((c) => !c.liveCc);
  const tv = document.documentElement.classList.contains("tv");
  let pick = (player.capTrack && list.find((c) => c.url === player.capTrack.url)) || list.find((c) => c.lang.startsWith(LANG) && !/auto/i.test(c.label)) || list.find((c) => c.lang.startsWith(LANG)) || list[0];
  let cues = [], iv;
  const load = async (c) => {
    clearInterval(iv);
    pick = c;
    cues = [];
    dl.hidden = true;
    L.innerHTML = `<div class="spinner"></div>`;
    try {
      const got = transcriptCues(await capText(c, player.info?.videoId));
      if (pick !== c || !L.isConnected) return;      // another language was picked meanwhile
      cues = got;
      const langRow = tv && list.length > 1 ? `<button class="tr-pick" data-i>${icon("cc")}<span>${esc(c.label)}</span></button>` : list.length > 1
        ? `<label class="tr-lang">${esc($t("자막 언어"))} <select class="tr-sel">${list.map((x, i) => `<option value="${i}"${x === c ? " selected" : ""}>${esc(x.label)}</option>`).join("")}</select></label>`
        : `<div class="tr-lang">${esc(c.label)}</div>`;
      L.innerHTML = langRow + cues.map((x) => `<button class="pn-it tr-it" data-seek="${x.s}"><em>${fmtTime(x.s)}</em><span>${esc(x.text)}</span></button>`).join("");
      dl.hidden = !cues.length;
      const items = $$(".tr-it", L);
      iv = setInterval(() => {
        if (!L.isConnected) return clearInterval(iv);
        const t = player.video.currentTime;
        let cur = null;
        for (const it of items) { if (+it.dataset.seek <= t) cur = it; else break; }
        items.forEach((x) => x.classList.toggle("cur", x === cur));
        if (cur && !(tv ? L.contains(document.activeElement) : L.matches(":hover"))) L.scrollTop = cur.offsetTop - L.offsetTop - L.clientHeight / 3;
      }, 500);
    } catch { if (pick === c) L.innerHTML = `<p class='sub'>${esc($t("스크립트를 불러오지 못했어요"))}</p>`; }
  };
  L.addEventListener("change", (e) => { if (e.target.matches(".tr-sel")) load(list[+e.target.value]); });
  // a drop-down is no use to a remote: the languages as a menu
  if (tv) L.addEventListener("click", (e) => {
    const b = e.target.closest(".tr-pick");
    if (b) popup(b, list.map((x, i) => mi(i, x === pick ? "check" : "", esc(x.label))).join(""), (i) => load(list[+i]), { align: "left" });
  });
  dl.onclick = () => popup(dl, mi("txt", "notes", $t("텍스트 (.txt)")) + mi("tt", "notes", $t("타임스탬프 포함 텍스트 (.txt)")) +
    mi("srt", "download", "SubRip (.srt)") + mi("vtt", "download", "WebVTT (.vtt)"), (fmt) => { if (cues.length) saveTranscript(cues, fmt, W.info?.title || W.id, pick.lang); });
  if (!pick) L.innerHTML = `<p class='sub'>${esc($t("이 영상에는 자막이 없어요"))}</p>`;
  else load(pick);
}
async function openPanel(kind) {
  const box = $(".w-panel");
  if (!box) return;
  if (box.dataset.kind === kind) { box.dataset.kind = ""; box.innerHTML = ""; return; }
  box.dataset.kind = kind;
  const head = (t, extra = "") => `<div class="pn-h"><b>${t}</b><span class="pn-act">${extra}<button class="x">${icon("close")}</button></span></div>`;
  if (kind === "chapters") {
    box.innerHTML = `<div class="pn">${head($t("챕터"))}<div class="pn-list">${player.chapters.map((c) => {
      const f = player.sbFrame(c.start + 1);
      const img = f ? `<span class="cthumb" style="background-image:url('${f.url}');background-size:${(f.cols * f.w * 96) / f.w}px auto;background-position:-${(f.x * 96) / f.w}px -${(f.y * 96) / f.w}px;width:96px;height:${(f.h * 96) / f.w}px"></span>` : "";
      return `<button class="pn-it" data-seek="${c.start}">${img}<span><b dir="auto">${esc(c.title)}</b><em>${fmtTime(c.start)}</em></span></button>`;
    }).join("")}</div></div>`;
  } else {
    const dlLabel = esc($t("스크립트 다운로드"));
    box.innerHTML = `<div class="pn">${head($t("스크립트"), `<button class="tr-dl" title="${dlLabel}" aria-label="${dlLabel}" hidden>${icon("download")}</button>`)}<div class="pn-list tr"><div class="spinner"></div></div></div>`;
    transcriptInto(box.querySelector(".pn-list"), box.querySelector(".tr-dl"));
  }
  box.querySelector(".x").onclick = () => { box.dataset.kind = ""; box.innerHTML = ""; };
  box.addEventListener("click", (e) => { const s = e.target.closest("[data-seek]"); if (s) player.seek(+s.dataset.seek); });
  if (innerWidth < 1000) box.scrollIntoView({ behavior: "smooth", block: "start" });
}

// ---------------------------------------------------------------- live chat
// Live: the newest lines, asked again as YouTube says. A replay (a stream that ended): pieces a little ahead of the
// video, each line let out when the video reaches it; a jump back or far ahead starts again from there.
export function renderChat(page, info, target) {
  const box = target || $(".w-chat", page);
  if (!box || !info.chatToken) return;
  // Hide comments: the chat's messages are comments too (#460)
  if (settings.hideComments) return;
  const replay = !!info.chatReplay;
  box.innerHTML = `<details class="chat" open><summary>${icon("chat")} ${$t(replay ? "채팅 다시 보기" : "실시간 채팅")}</summary><div class="chat-list"><div class="spinner"></div></div></details>`;
  const list = $(".chat-list", box);
  let stop = false, timer = 0, next = info.chatToken, ahead = [], shown = [], cleared = true;
  pageCleanup.push(() => { stop = true; clearTimeout(timer); });
  const seen = new Set();
  const line = (m) => `<div class="chat-line">${m.photo ? `<img src="${esc(m.photo)}" alt="" loading="lazy">` : "<span></span>"}<div><b>${esc(m.author)}${m.paid ? ` <em>${esc(m.paid)}</em>` : ""}</b> ${esc(m.text)}</div></div>`;
  const add = (ms) => {
    if (!ms.length) return;
    if (cleared) { list.innerHTML = ""; cleared = false; }
    const atEnd = list.scrollTop + list.clientHeight >= list.scrollHeight - 40;
    list.insertAdjacentHTML("beforeend", ms.map(line).join(""));
    shown.push(...ms);
    while (list.children.length > 200) { list.firstElementChild.remove(); shown.shift(); }
    if (atEnd) list.scrollTop = list.scrollHeight;
  };
  const get = (t) => api(`/api/v1/chat?continuation=${encodeURIComponent(next)}${replay ? `&replay=1&t=${Math.floor(t)}` : ""}`);
  const gone = () => stop || !box.isConnected;
  const live = async () => {
    if (gone() || !next) return;
    let wait = 5000;
    try {
      const r = await get(0);
      add((r.items || []).filter((m) => !seen.has(m.id) && seen.add(m.id)));
      next = r.next; wait = r.waitMs || 5000;
    } catch { if (cleared) list.innerHTML = `<div class="muted">${$t("채팅을 불러오지 못했어요")}</div>`; }
    timer = setTimeout(live, wait);
  };
  let busy = false;
  const tick = async () => {
    if (gone()) return;
    const here = player.info?.videoId === info.videoId;
    const now = here ? (player.video.currentTime || 0) * 1000 : 0;
    const last = ahead.length ? ahead[ahead.length - 1].offsetMs : shown.length ? shown[shown.length - 1].offsetMs : -1;
    if (shown.length && (now < shown[0].offsetMs - 5000 || now > last + 60000)) {
      ahead = []; shown = []; seen.clear(); next = info.chatToken; list.innerHTML = ""; cleared = true;
    }
    if (here && next && !busy && (ahead.length ? ahead[ahead.length - 1].offsetMs : -1) < now + 15000) {
      busy = true;
      try {
        const r = await get(now);
        ahead = ahead.concat((r.items || []).filter((m) => !seen.has(m.id) && seen.add(m.id))).sort((a, b) => a.offsetMs - b.offsetMs);
        next = r.next;
      } catch { }
      busy = false;
    }
    const out = [];
    while (ahead.length && ahead[0].offsetMs <= now) out.push(ahead.shift());
    add(out);
    timer = setTimeout(tick, 500);
  };
  const start = () => (replay ? tick() : live());
  // calm mode: folded, as the comments are there, and asked for only once it's opened
  const fold = $("details", box);
  if (!settings.calm || target) return start();
  fold.open = false;
  let begun = false;
  fold.addEventListener("toggle", () => { if (fold.open && !begun) { begun = true; start(); } });
}

// ---------------------------------------------------------------- comments
export async function renderComments(page, info, sortBy = "top", target) {
  const box = target || $(".w-comments", page);
  // first: a live stream's note that it has no chat is about comments too (#460)
  if (settings.hideComments && !target) { box.replaceChildren(); return; }
  if (info.liveNow) { box.innerHTML = info.chatToken ? "" : `<div class="cm-h"><b>${$t("실시간 채팅은 지원하지 않아요")}</b></div>`; return; }
  if (settings.calm && !target && !box.dataset.open) {
    // calm mode: comments stay folded until you ask for them
    box.innerHTML = `<button class="pill ghost cm-open">${$t("{0} 댓글 보기", icon("chat"))}</button>`;
    $(".cm-open", box).onclick = () => { box.dataset.open = "1"; renderComments(page, info, sortBy); };
    return;
  }
  if (!target && innerWidth < 1000) {
    box.classList.add("teaser");
    box.addEventListener("click", () => box.classList.remove("teaser"), { once: true });
  }
  box.innerHTML = `<div class="cm-h"><h3 class="cm-count">${$t("댓글")}</h3><button class="pill ghost sortb">${$t("{0} 정렬 기준", icon("sort"))}</button></div><div class="cm-list"><div class="spinner"></div></div>`;
  const list = $(".cm-list", box);
  let cont = "";
  const load = async () => {
    const r = await api(`/api/v1/comments/${info.videoId}?sort_by=${sortBy}${cont ? "&continuation=" + encodeURIComponent(cont) : ""}`);
    if (!cont) { list.innerHTML = ""; if (r.commentCount != null) $(".cm-count", box).textContent = `${$t("댓글 {0}개", (+r.commentCount).toLocaleString(LOCALE))}`; }
    list.insertAdjacentHTML("beforeend", (r.comments || []).map(commentHtml).join(""));
    cont = r.continuation;
    return !!cont;
  };
  try {
    if (await load()) {
      const sent = el(`<div class="sentinel"><div class="spinner"></div></div>`);
      list.after(sent);
      const io = new IntersectionObserver(async (es) => {
        if (!es[0].isIntersecting || io.busy) return;
        io.busy = true; sent.classList.add("busy");
        const more = await load().catch(() => false);
        io.busy = false; sent.classList.remove("busy");
        if (!more) { io.disconnect(); sent.remove(); }
      }, { rootMargin: "600px" });
      io.observe(sent);
      pageCleanup.push(() => io.disconnect());
    }
  } catch (e) { list.innerHTML = `<p class="sub">${e.status === 404 || e.status === 403 ? $t("댓글이 사용 중지되었습니다.") : $t("댓글을 불러오지 못했어요")}</p>`; }
  $(".sortb", box).onclick = (e) => popup(e.currentTarget, mi("top", "trending", $t("인기 댓글순")) + mi("new", "history", $t("최신순")), (a) => renderComments(page, info, a, box), { align: "left" });
  box.onclick = async (e) => {
    const s = e.target.closest("a[href*='&t='], a[href*='?t=']");
    if (s) {
      const u = new URL(s.href, location.origin);
      if (u.searchParams.get("v") === W.id || !u.searchParams.get("v")) { e.preventDefault(); e.stopPropagation(); player.seek(parseT((u.searchParams.get("t") || "0").replace(/s$/, ""))); scrollTo({ top: 0, behavior: "smooth" }); return; }
    }
    const rb = e.target.closest(".rep-btn");
    if (rb) {
      const wrap = rb.nextElementSibling;
      if (wrap.dataset.open) { delete wrap.dataset.open; wrap.hidden = true; rb.classList.remove("open"); return; }
      wrap.dataset.open = "1"; wrap.hidden = false; rb.classList.add("open");
      if (!wrap.dataset.loaded) {
        wrap.innerHTML = `<div class="spinner"></div>`;
        let c = rb.dataset.cont;
        wrap.innerHTML = "";
        while (c) {
          const r = await api(`/api/v1/comments/${info.videoId}?continuation=${encodeURIComponent(c)}`).catch(() => null);
          if (!r) break;
          wrap.insertAdjacentHTML("beforeend", (r.comments || []).map((x) => commentHtml(x, true)).join(""));
          c = r.continuation;
          if (wrap.children.length > 200) break;
        }
        wrap.dataset.loaded = "1";
      }
    }
    const rd = e.target.closest(".cm-more");
    if (rd) { rd.previousElementSibling.classList.toggle("clamp"); rd.textContent = rd.previousElementSibling.classList.contains("clamp") ? $t("자세히 보기") : $t("간략히"); }
  };
  // fold long comments
  requestAnimationFrame(() => $$(".cm-text", box).forEach((t) => { if (t.scrollHeight > t.clientHeight + 4) t.insertAdjacentHTML("afterend", `<button class="cm-more">${$t("자세히 보기")}</button>`); }));
}
function commentHtml(c, reply = false) {
  // newer Invidious sends one "authorThumbnail" address instead of the "authorThumbnails" list
  const av = pickThumb(c.authorThumbnails, 48) || pickThumb(c.authorThumbnail ? [{ url: c.authorThumbnail, width: 48 }] : [], 48);
  const owner = c.authorIsChannelOwner;
  return `<div class="cm ${reply ? "reply" : ""}">
    <a href="/channel/${esc(c.authorId)}" data-nav>${avatar(av, reply ? "xs" : "sm")}</a>
    <div class="cm-b">
      ${c.isPinned ? `<div class="pinned">${$t("{0} {1}님이 고정함", icon("pin"), `<bdi>${esc(W.info?.author || "")}</bdi>`)}</div>` : ""}
      <div class="cm-a"><a href="/channel/${esc(c.authorId)}" data-nav class="${owner ? "owner" : ""}" dir="auto">${esc(c.author)}</a> <span>${esc(c.published ? ago(c.published) : c.publishedText || "")}${c.isEdited ? $t(" (수정됨)") : ""}</span></div>
      <div class="cm-text clamp">${safeHtml(c.contentHtml || esc(c.content || ""))}</div>
      <div class="cm-act"><span>${icon("like")} ${c.likeCount ? fmtCount(c.likeCount) : ""}</span><span>${icon("dislike")}</span>${c.creatorHeart ? `<span class="heart" title="${$t("{0}님이 좋아함", esc(W.info?.author || ""))}">${avatar(pickThumb(c.creatorHeart.creatorThumbnail ? [{ url: c.creatorHeart.creatorThumbnail, width: 48 }] : [], 48), "xxs")}${icon("heart")}</span>` : ""}</div>
      ${c.replies?.replyCount ? `<button class="rep-btn" data-cont="${esc(c.replies.continuation)}">${$t("{0} 답글 {1}개", icon("expand"), c.replies.replyCount)}</button><div class="replies" hidden></div>` : ""}
    </div></div>`;
}

// ---------------------------------------------------------------- Shorts
export async function shorts(page, first, alive, automatic = false) {
  if (player.mode === "mini" || (player.info && state.route !== "watch")) stopPlayer();
  page.innerHTML = `<div class="shorts-view"><div class="sv-scroll"></div>
    <div class="sv-nav"><button class="up">${icon("left")}</button><button class="down">${icon("right")}</button></div></div>`;
  const sc = $(".sv-scroll", page);
  let ids = [];
  try { ids = JSON.parse(sessionStorage.getItem("yt.shortsCtx") || "[]"); } catch { }
  let i0 = ids.indexOf(first);
  // a link to a hidden channel's Short plays it, and so do that channel's own page's (not the ones that come after)
  const openedId = i0 < 0 ? first : null;
  let allowCh = sessionStorage.getItem("yt.shortsCh");
  if (i0 < 0) { ids = [first, ...ids.filter((x) => x !== first)]; i0 = 0; }
  ids = ids.slice(i0);
  const slides = new Map();
  // what this viewing tells the recommender: seconds watched (loops count), like / dislike
  let watched = 0, lastT = 0, cur = null;
  const onTime = () => {
    const t = player.video.currentTime, dt = t - lastT;
    if (dt > 0 && dt < 1.5) watched += dt;
    lastT = t;
  };
  player.video.addEventListener("timeupdate", onTime);
  // every slide has its own volume control, all showing the one player's volume
  const syncShortVolume = (slide) => {
    const v = player.video, range = $(".ss-volrange", slide), mute = $(".ss-mute", slide);
    const value = v.muted ? 0 : v.volume;
    range.value = value;
    range.style.setProperty("--p", value * 100 + "%");
    mute.innerHTML = icon(v.muted || v.volume === 0 ? "mute" : v.volume < 0.5 ? "vollow" : "vol");
  };
  const onVolume = () => slides.forEach((s) => syncShortVolume(s));
  player.video.addEventListener("volumechange", onVolume);
  // a Short with more than one audio track (the original and dubs, #465): a picker beside the volume, showing the
  // language playing; the one picked is kept for the next Shorts (the original when one lacks it), apart from the
  // one for regular videos, which the player's menu sets
  let loaded = null;   // the Short the player has loaded (its tracks, not the last one's)
  const syncAudio = (s) => {
    const b = $(".ss-audio", s), opts = s === active && loaded === s.dataset.id ? player.audioOpts() : [];
    b.hidden = opts.length < 2;
    if (b.hidden) return;
    const a = player.curAudio(), base = (l) => (l || "").split("-")[0];
    // its language code ("EN"), the whole one where two tracks share it ("PT-BR", "PT-PT")
    const code = a && opts.some((o) => o.key !== a.key && o.lang !== a.lang && base(o.lang) === base(a.lang)) ? a.lang : base(a?.lang);
    const tx = b.querySelector("span");
    tx.textContent = code.toUpperCase();
    tx.hidden = !code;
    b.title = a ? `${$t("오디오 트랙")}: ${a.label}` : $t("오디오 트랙");
    b.setAttribute("aria-label", b.title);
  };
  const onTracks = () => { if (active) syncAudio(active); };
  player.on.tracks = onTracks;
  // the device's own player (iPhone, iPad): its tracks come and change on the media element
  const aTracks = player.video.audioTracks;
  aTracks?.addEventListener?.("addtrack", onTracks);
  aTracks?.addEventListener?.("change", onTracks);
  const report = () => {
    if (!cur) return;
    const { id, info } = cur;
    cur = null;
    if (incognito.on) return;
    lib("shorts/sig", {
      method: "POST", quiet: true, body: {
        id, authorId: info.authorId, author: info.author, title: info.title, keywords: info.keywords || [], genre: info.genre || "",
        watched: Math.round(watched * 10) / 10, len: info.lengthSeconds || 0, liked: inList("likes", id), disliked: inList("dislikes", id),
      }
    }).catch(() => { });
  };
  const blocked = (v, id) => v?.authorId && id !== openedId && v.authorId !== allowCh && state.blockedCh[v.authorId];
  const skipped = new Set();
  // Explicit choices (including subscription and channel queues) keep playing.
  // A direct link always opens the requested ID, even if it is in an old queue.
  const fromFeed = automatic || sessionStorage.getItem("yt.shortsSource") === "recommended";
  const recommended = new Set(fromFeed ? ids : []);
  if (!automatic) recommended.delete(first);
  const addRecommendation = (v) => {
    if (slides.has(v.id)) return;
    // The full response can supply original audio even for a titled Short.
    if (!matchesLanguage(v, settings, { pendingDetails: true })) { skipped.add(v.id); return; }
    recommended.add(v.id);
    addSlide(v.id);
  };
  const addSlide = (id) => {
    if (!alive() || skipped.has(id) || slides.has(id)) return;
    if (blocked(known.get(id), id)) { skipped.add(id); return; }
    const s = el(`<section class="short-slide" data-id="${esc(id)}"><div class="ss-media" style="background-image:url('${thumb(id)}')">
        <div class="ss-volume"><button class="ss-mute" title="${$t("음소거 (m)")}">${icon("vol")}</button><div class="ss-volbar"><input class="ss-volrange" type="range" min="0" max="1" step="0.01" aria-label="${$t("볼륨")}"></div></div>
        <button class="ss-audio" hidden aria-haspopup="menu" aria-label="${$t("오디오 트랙")}">${icon("audio")}<span></span></button>
      </div>
      <div class="ss-meta"><div class="ss-ch"></div><div class="ss-t" dir="auto"></div></div>
      <div class="ss-act">
        <button class="sa like">${icon("like")}<span>${$t("좋아요")}</span></button>
        <button class="sa dis">${icon("dislike")}<span>${$t("싫어요")}</span></button>
        <button class="sa cmt">${icon("chat")}<span>${$t("댓글")}</span></button>
        <button class="sa shr">${icon("share")}<span>${$t("공유")}</span></button>
        <button class="sa more">${icon("moreh")}</button>
      </div></section>`);
    const range = $(".ss-volrange", s);
    range.addEventListener("input", () => { player.video.volume = +range.value; player.video.muted = +range.value === 0; });
    // let go after a drag or tap: a focused slider would keep ↑/↓ and the shortcuts from reaching the Shorts
    range.addEventListener("pointerup", () => range.blur());
    $(".ss-mute", s).onclick = () => {
      player.video.muted = !player.video.muted;
      if (!player.video.muted && player.video.volume === 0) player.video.volume = 0.5;
    };
    $(".ss-audio", s).onclick = (e) => {
      if (active !== s) return;
      const on = player.curAudio()?.key;
      popup(e.currentTarget, player.audioOpts().map((o) => mi(esc(o.key), o.key === on ? "check" : "", esc(o.label))).join(""), (key) => {
        const o = player.audioOpts().find((x) => x.key === key);
        if (!o || active !== s) return;
        settings.shortsAudioLang = o.orig ? "" : o.lang;   // for the next Shorts; the original = no preference
        player.pickAudio(key);
        syncAudio(s);
      }, { align: document.documentElement.dir === "rtl" ? "left" : "right" });   // under the button, which stays top right (as the volume stays left)
    };
    syncShortVolume(s);
    slides.set(id, s);
    sc.append(s);
    io.observe(s);
  };
  let loadingMore = false, active = null;
  let fallbackPage = 1;   // hidden channels and duplicates don't count towards slides.size
  const moreShorts = async () => {
    if (loadingMore) return;
    loadingMore = true;
    try {
      // learned on this server from what you watch; popular Shorts if it has nothing yet
      const r = await lib(`shorts/next?n=${settings.recLanguages.length ? 30 : 10}&region=${REGION}&seq=1&seed=${[...slides.keys()][0] || ""}&skip=${[...slides.keys(), ...skipped].slice(-200).join(",")}`, { quiet: true });
      const before = slides.size;
      remember(r.items).forEach(addRecommendation);
      if (slides.size === before) throw 0;
    } catch {
      try {
        // Look past fully filtered pages, but bound the work if search repeats its results.
        const before = slides.size;
        for (let tries = 0; tries < 3 && alive() && slides.size === before; tries++) {
          const r = norm(await api(`/api/v1/search?q=%23shorts&type=video&duration=short&region=${REGION}&sort=views&date=week&page=${fallbackPage}`, { ttl: 600000 }));
          if (!r.length) break;
          fallbackPage++;
          r.forEach(addRecommendation);
        }
      } catch { }
    }
    loadingMore = false;
    if (!alive()) return;
    if (!slides.size) {
      page.innerHTML = `<div class="empty"><p>${esc($t("Shorts 를 찾지 못했어요"))}</p></div>`;
      return;
    }
    // the first Short was the only one when it started: the next ones are prefetched now that they are here
    // (once its own answer is in, as below, so they don't hold it up)
    if (active && W.id === active.dataset.id) prefetchNext(W.id);
  };
  const prefetchNext = (id) => {
    const nx = [...slides.keys()];
    nx.slice(nx.indexOf(id) + 1, nx.indexOf(id) + 3).forEach(prefetch);
  };
  const io = new IntersectionObserver((es) => {
    for (const e of es) if (e.isIntersecting && e.intersectionRatio > 0.6) activate(e.target);
  }, { root: sc, threshold: [0.6] });
  function skipBlocked(s) {
    const id = s.dataset.id;
    skipped.add(id);
    slides.delete(id);
    io.unobserve(s);
    if (s === active) {
      active = null;
      cur = null;
      stopPlayer();
    } else if (W.id === id) {
      // The next slide owns the DOM while the previous Short still owns playback.
      // Keep the player mounted so the next load can use it.
      player.stop();
      W.id = W.info = W.v = null;
    } else if (player.info?.videoId === id) {
      // The next load has started. Silence the old media without cancelling its replacement.
      player.video.pause();
    }
    s.remove();
    if (slides.size < 4) moreShorts();
  }
  const onBlock = (authorId) => {
    if (allowCh === authorId) allowCh = null;
    for (const [id, slide] of slides) {
      if (known.get(id)?.authorId === authorId) skipBlocked(slide);
    }
  };
  async function activate(s) {
    if (!alive() || active === s || !slides.has(s.dataset.id)) return;
    if (blocked(known.get(s.dataset.id), s.dataset.id)) return skipBlocked(s);
    report();
    if (active) {
      $(".ss-audio", active).hidden = true;
      if ($("#popup.show")) closePopup();   // a menu of the last Short (its tracks, its ⋮): not for this one
    }
    loaded = null;
    active = s;
    const id = s.dataset.id;
    const media = s.querySelector(".ss-media");
    player.mode = "shorts";
    player.yielded = false;
    player.root.classList.add("shorts");
    player.root.classList.remove("mini", "theater");
    media.prepend(player.root);   // before the volume control, which shows with the player's controls (app.css)
    player.video.loop = true;
    const all = [...slides.keys()];
    if (all.indexOf(id) > all.length - 4) moreShorts();
    const filterLanguage = () => recommended.has(id) && settings.recLanguages.length;
    let info, full;
    try {
      // Only the full response has the watch-page title. Keep the fast start for unfiltered Shorts.
      full = videoInfo(id);
      const details = filterLanguage() ? full :
        Promise.race([full, videoInfoFast(id).then((f) => (f && !f.error ? f : full), () => full)]);
      [info] = await Promise.all([details, state.libReady]);
      // Settings may have changed while loading. Cached queues can also lack channel IDs.
      if (info.partial && (filterLanguage() || (!info.authorId && Object.keys(state.blockedCh).length))) info = await full;
    } catch (e) { if (alive() && active === s) player.showErr(e.message); return; }
    if (!alive() || active !== s) return;
    const queued = known.get(id);
    if (filterLanguage()) {
      const original = (info.adaptiveFormats || []).filter((f) => /^audio/.test(f.type)).map(atrack).find((t) => t.orig && t.lang && !/^und(?:[-_]|$)/i.test(t.lang));
      const video = {
        ...queued, ...info, title: info.title || queued?.title,
        defaultAudioLanguage: original?.lang || info.defaultAudioLanguage || queued?.defaultAudioLanguage
      };
      if (!matchesLanguage(video, settings)) return skipBlocked(s);
    }
    if (blocked(info, id) || blocked(queued, id)) return skipBlocked(s);
    // Even the full response can lack a channel. Keep a known ID from the queue.
    if (!info.authorId && queued?.authorId) info = { ...info, authorId: queued.authorId };
    if (!info.authorId && id !== openedId && !allowCh && Object.keys(state.blockedCh).length) return skipBlocked(s);
    // A reload treats the URL as an explicit choice. Publish only accepted slides.
    history.replaceState(history.state, "", `/shorts/${id}`);
    // prefetch the next 2 Shorts
    prefetchNext(id);
    flushRecSig();   // a regular video that played until now
    W.id = id; W.info = info; W.v = remember([normVideo(info)])[0]; W.sentMeta = false; W.lastSave = 0; W.unwatchedAt = null; W.watchedLocked = false; W.pl = null; W.plWait = false; W.plEnded = null; W.plSeq++;
    player.next = null; player.hasPrev = false;
    await player.load(info, { start: 0 });
    if (!alive() || active !== s) return;
    if (!hasPos(id)) ensurePos(id);
    player.video.loop = true;
    loaded = id;
    // the next Short's first pieces, now that this one is under way (#459)
    { const nx = [...slides.keys()]; player.preloadShort(nx[nx.indexOf(id) + 1]); }
    syncAudio(s);
    watched = 0; lastT = 0; cur = { id, info };
    const fill = (i) => {
      const av = pickThumb(i.authorThumbnails, 88);
      s.querySelector(".ss-ch").innerHTML = `<a href="/channel/${esc(i.authorId)}" data-nav>${avatar(av, "sm")}<b dir="auto">${esc(i.author)}</b></a>${subBtn(i.authorId, i.author, av)}`;
      s.querySelector(".ss-t").textContent = i.title;
      s.querySelector(".like span").textContent = i.likeCount ? fmtCount(i.likeCount) : $t("좋아요");
    };
    fill(info);
    // started on the quick answer: the rest when the full one comes (still on this Short)
    if (info.partial) full.then((f) => {
      if (active !== s || W.id !== id || !f || f.error) return;
      if (blocked(f, id)) return skipBlocked(s);
      if (!f.authorId && info.authorId) f = { ...f, authorId: info.authorId };
      // The menu needs the channel ID even when the fast response didn't include it.
      if (f.authorId) W.v.authorId = f.authorId;
      if (f.author) W.v.author = f.author;
      info = W.info = f;
      if (cur?.id === id) cur.info = f;
      if (!W.v.authorThumb) W.v.authorThumb = pickThumb(f.authorThumbnails, 88);
      if (f.title) W.v.title = f.title;
      // the player too, and the lock screen: it started with the title the video was uploaded with
      if (f.title && player.info?.videoId === id && player.info.title !== f.title) {
        player.info.title = f.title;
        player.q(".ytp-title").textContent = f.title;
        player.mediaSession();
      }
      fill(f);
    }, () => { });
    s.querySelector(".like").classList.toggle("on", inList("likes", id));
    s.querySelector(".cmt span").textContent = $t("댓글");
    s.querySelector(".like").onclick = (e) => { const on = !e.currentTarget.classList.contains("on"); e.currentTarget.classList.toggle("on", on); setList("likes", W.v, on); };
    s.querySelector(".dis").onclick = (e) => { const on = !e.currentTarget.classList.contains("on"); e.currentTarget.classList.toggle("on", on); setList("dislikes", W.v, on, true); };
    s.querySelector(".shr").onclick = () => shareDialog(W.v);
    const menuVideo = W.v;
    s.querySelector(".more").onclick = (e) => videoMenu(e.currentTarget, menuVideo, { onBlock });
    s.querySelector(".cmt").onclick = () => {
      const sheet = el(`<div class="sheet"><div class="sheet-in"><div class="sheet-h"><b>${$t("댓글")}</b><button>${icon("close")}</button></div><div class="sheet-body"></div></div></div>`);
      document.body.append(sheet);
      sheet.querySelector("button").onclick = () => sheet.remove();
      sheet.onclick = (ev) => { if (ev.target === sheet) sheet.remove(); };
      renderComments(null, info, "top", sheet.querySelector(".sheet-body"));
    };
  }
  ids.forEach(addSlide);
  if (slides.size < 5) moreShorts();
  const go = (d) => { const all = [...sc.children]; const i = all.indexOf(active); const t = all[Math.max(0, Math.min(all.length - 1, i + d))]; t?.scrollIntoView({ behavior: "smooth" }); };
  $(".up", page).onclick = () => go(-1);
  $(".down", page).onclick = () => go(1);
  const onKey = (e) => {
    if (e.target.closest("input,textarea")) return;
    if (e.key === "ArrowDown") { e.preventDefault(); go(1); }
    if (e.key === "ArrowUp") { e.preventDefault(); go(-1); }
  };
  addEventListener("keydown", onKey, true);
  pageCleanup.push(() => {
    report();
    player.video.removeEventListener("timeupdate", onTime);
    player.video.removeEventListener("volumechange", onVolume);
    if (player.on.tracks === onTracks) player.on.tracks = null;
    aTracks?.removeEventListener?.("addtrack", onTracks);
    aTracks?.removeEventListener?.("change", onTracks);
    removeEventListener("keydown", onKey, true);
    io.disconnect();
    player.dropPreloads();
    saveProgress(true);
    player.video.loop = false;
    stopPlayer();
  });
}
