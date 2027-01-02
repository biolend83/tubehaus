// The watch page on a TV: the player's own bar for a remote (large buttons with their names, the timeline to seek on),
// the details beside the playing video: channel, subscribe, like, save, and description, comments, chapters, the playing
// list, chat, transcript and related videos to go through, and what to go on with at the end. Only the arrows, OK and Back are needed. tv.js hands every key on the watch page here.
import { $t, LOCALE } from "./i18n.js";
import { $, $$, esc, icon, settings, fmtTime, fmtViews, fmtCount, ago, epoch, exactTime, pickThumb, safeHtml, linkify, parseT, PUBLIC, KEEP } from "./util.js";
import { LG_TV } from "./player.js";
import { player, state, card, videoVisible, navigate, pageCleanup, inList, setList, avatar, subBtn, saveDialog, downloadDialog, fillProgress, popup, mi, queue, isWatched, setWatched, hasPos, ensurePos, syncWatchedMenuItem } from "./core.js";
import { matchesLanguage } from "./recommendation-language.js";
import { watchState as W, stopPlayer, vote, fillOwner, renderComments, relatedCards, relatedMore, renderPlaylistPanel, transcriptInto, renderChat } from "./watch.js";

const STAY = 5000;             // how long the bar stays after the last key
const root = () => player.root;
let bar = null, prog = null, lastKey = 0, menuFrom = null;

// ---------------------------------------------------------------- the bar
const btn = (id, ic, label = "", title = label) => `<button data-b="${id}" title="${esc(title)}" aria-label="${esc(title)}">${icon(ic)}${label ? `<span>${esc(label)}</span>` : ""}</button>`;
const buttons = () => $$("button", bar).filter((b) => b.offsetParent);
const by = (id) => bar.querySelector(`[data-b="${id}"]`);
export const inTvBar = () => !!bar && (bar.contains(document.activeElement) || document.activeElement === prog);

function buildBar() {
  const bottom = player.q(".ytp-bottom");
  prog = player.q(".ytp-prog");
  prog.tabIndex = -1;
  const head = document.createElement("div");
  head.className = "tvb-h";
  head.innerHTML = `<div class="tvb-t" dir="auto"></div><div class="tvb-by" dir="auto"></div>`;
  prog.before(head);
  const tm = document.createElement("div");
  tm.className = "tvb-tm";
  tm.append(player.q(".t-cur"), player.q(".ytp-chap"), player.q(".t-dur"));    // the chapter between the two times
  bar = document.createElement("div");
  bar.className = "tvb";
  bar.innerHTML = btn("prev", "prev", "", $t("이전 (Shift+P)")) + btn("play", "play", "", $t("재생")) + btn("next", "next", "", $t("다음 영상")) + `<i class="gap"></i>` +
    btn("cc", "cc", $t("자막")) + btn("quality", "tune", $t("화질")) + btn("speed", "speed", $t("속도")) + btn("like", "like", $t("좋아요")) +
    btn("more", "moreh", "", $t("더 보기")) + btn("details", "chat", $t("자세히"));
  bar.querySelector('[data-b="next"]').after(player.q(".ytp-livebadge"));
  const hint = document.createElement("div");
  hint.className = "tvb-hint";
  hint.innerHTML = `${icon("down")}<span>${esc($t("설명 · 댓글 · 채널"))}</span>`;
  prog.after(tm, bar, hint);
  bar.addEventListener("click", (e) => {
    e.stopPropagation();
    const b = e.target.closest("[data-b]");
    if (b) press(b.dataset.b);
  });
  hint.addEventListener("click", (e) => { e.stopPropagation(); openDetails(); });
}
function press(id) {
  if (id === "prev") player.on.prev?.();
  if (id === "next") player.on.next?.();
  if (id === "play") player.toggle();
  if (id === "like") player.on.vote?.("likes");
  if (id === "details") openDetails();
  if (id === "cc" || id === "quality" || id === "speed" || id === "more") { menuFrom = id; player.openMenu(id === "more" ? "main" : id); }
}
/** the button an open menu came from gets the focus back */
function menuClosed() {
  const b = bar && menuFrom && by(menuFrom);
  menuFrom = null;
  lastKey = Date.now();
  if (b && b.offsetParent) b.focus({ preventScroll: true }); else root().focus({ preventScroll: true });
}
// what the buttons show, whenever the player draws its own. Only what changed is touched
function paint() {
  if (!bar) return;
  const v = player.video, i = player.info;
  const set = (el, html) => { if (el.dataset.h !== html) { el.dataset.h = html; el.innerHTML = html; } };
  const show = (id, on) => by(id).classList.toggle("off", !on);
  const held = document.activeElement;
  const [ic, does] = player.ended ? ["replay", $t("다시 보기")] : v.paused ? ["play", $t("재생")] : ["pause", $t("일시정지")];
  set(by("play"), icon(ic));
  if (by("play").title !== does) { by("play").title = does; by("play").setAttribute("aria-label", does); }
  show("prev", player.hasPrev);
  show("next", player.next);
  show("cc", i && player.captionList().length);
  show("quality", i && !player.native && player.tracks().length);
  show("speed", !player.live && !LG_TV);
  const voted = root().classList.contains("vote");
  show("like", voted);
  by("like").classList.toggle("on", W.vote === "likes");
  by("cc").classList.toggle("on", !!player.capTrack);
  if (bar.contains(held) && !held.offsetParent) by("play").focus({ preventScroll: true });
  if (i) {
    set(root().querySelector(".tvb-t"), titleHtml(i));
    set(root().querySelector(".tvb-by"), [esc(i.author || ""), i.liveNow ? "" : fmtViews(i.viewCount), epoch(i.published) && !i.liveNow ? esc(ago(i.published)) : ""].filter(Boolean).join(" · "));
  }
  if (early && voted) settle();
  if (D) $$("[data-vote]", D.el).forEach((b) => { b.classList.toggle("on", b.dataset.vote === W.vote); b.setAttribute("aria-pressed", b.dataset.vote === W.vote); });
}
function showBar(focus = "play") {
  lastKey = Date.now();
  paint();
  player.showCtl();
  if (focus) by(focus).focus({ preventScroll: true });
}
export function hideBar() {
  scrubEnd(false);
  root().focus({ preventScroll: true });
  clearTimeout(player.hideT);
  root().classList.remove("ctl");
}

// ---------------------------------------------------------------- seeking on the timeline
// each press moves the mark (faster while held); the video jumps there once it rests, not at every step
let scrubTimer = 0, steps = 0, scrubId = null;     // scrubId: the video the mark belongs to
function scrubBy(dir, repeat) {
  const [lo, hi] = player.range();
  if (!(hi > lo)) return;
  steps = repeat ? steps + 1 : 0;
  if (scrubId !== player.info.videoId) { scrubId = player.info.videoId; player.scrubT = null; }
  const by_ = steps > 20 ? 60 : steps > 6 ? 30 : 10;
  const t = Math.max(lo, Math.min(hi - 1, (player.scrubT ?? player.video.currentTime) + dir * by_));
  player.scrubbing = true;
  root().classList.add("scrubbing");
  player.scrubT = t;
  const r = prog.getBoundingClientRect();
  prog.dispatchEvent(new PointerEvent("pointermove", { clientX: r.left + ((t - lo) / (hi - lo)) * r.width }));   // the preview picture and the time above it
  const cur = root().querySelector(".t-cur");
  if (!player.live) cur.textContent = fmtTime(t);
  clearTimeout(scrubTimer);
  scrubTimer = setTimeout(() => scrubEnd(true), 700);
}
/** true: there was something to end */
export function scrubEnd(jump) {
  clearTimeout(scrubTimer);
  if (!player.scrubbing) return false;
  const t = player.scrubT;
  player.scrubbing = false;
  player.scrubT = null;
  player.hoverT = null;
  root().classList.remove("scrubbing");
  player.q(".ytp-scrubimg").style.display = "none";     // the large preview: shown by its own style, over the video
  player.q(".ytp-tip").classList.remove("show");
  if (jump && t != null && scrubId === player.info?.videoId) player.seek(t);     // not into the video that came meanwhile
  return true;
}

// ---------------------------------------------------------------- the details
let D = null;                  // { el, tab, id, side }: side is where the focus last was on the left
export const detailsOpen = () => !!D;

/** a new element for every title: DeArrow and "Translate titles" (Settings) look at those, as at the ordinary page's heading */
const titleHtml = (i) => `<span data-da-vid="${esc(i.videoId || W.id || "")}">${esc(i.title || "")}</span>`;
const left = () => {
  const i = W.info, v = W.v, av = pickThumb(i.authorThumbnails, 176);
  // "92.8K subscribers", or already in the app's language ("92.800 Abonnenten")
  const n = i.subCountText && i.subCountText !== "-" ? i.subCountText.trim() : "", word = $t("구독자 {0}명", "").trim();
  const subs = !n || n.includes(word) ? n : $t("구독자 {0}명", n.replace(/subscribers?/i, "").trim());
  const when = epoch(i.published) ? `${i.liveNow ? esc($t("실시간 스트리밍 시작: ")) : ""}${esc(ago(i.published))}` : esc(i.publishedText || "");
  return `<h1 dir="auto">${titleHtml(i)}</h1>
    <div class="m">${[i.liveNow ? esc($t("{0}명 시청 중", fmtCount(i.viewCount))) : fmtViews(i.viewCount), when, isWatched(v.id) ? `${icon("check")}${esc($t("시청함"))}` : ""].filter(Boolean).join(" · ")}</div>
    <div class="w-owner"><a href="/channel/${esc(i.authorId)}" data-nav class="ch" data-l>${avatar(av, "md")}<span class="w-ch"><b dir="auto">${esc(i.author)}${i.authorVerified ? icon("verified", "vf") : ""}</b><span class="s">${esc(subs)}</span></span></a></div>
    <div class="tvd-b">${subBtn(i.authorId, i.author, av)}
      <button class="b" data-vote="likes" title="${esc($t("좋아요"))}">${icon("like")}<span>${i.likeCount ? fmtCount(i.likeCount) : ""}</span></button>
      <button class="b" data-vote="dislikes" title="${esc($t("싫어요"))}">${icon("dislike")}<span class="dc">${esc(D?.dis || "")}</span></button>
      <button class="b" data-save>${icon("save")}<span>${esc($t("저장"))}</span></button>
      <button class="b" data-more title="${esc($t("더 보기"))}" aria-label="${esc($t("더 보기"))}">${icon("moreh")}</button></div>`;
};
const tabList = () => [["info", $t("정보")],
  W.pl && ["list", $t("플레이리스트")],
  !settings.hideComments && W.info.chatToken && ["chat", $t(W.info.chatReplay ? "채팅 다시 보기" : "실시간 채팅")],
  !settings.hideComments && !W.info.liveNow && ["comments", $t("댓글")],
  player.chapters.length && ["chapters", $t("챕터")],
  !settings.calm && (W.related.length || W.lists.length) && ["related", $t("관련 콘텐츠")],
  player.captionList().some((c) => !c.liveCc) && ["words", $t("스크립트")]].filter(Boolean);

function paintLeft() {
  const el = $(".tvd-l", D.el), at = $$("a, button", el).indexOf(document.activeElement);
  el.innerHTML = left();
  if (at >= 0) $$("a, button", el)[at]?.focus({ preventScroll: true });
  if (!pickThumb(W.info.authorThumbnails, 88) || !W.info.subCountText || W.info.subCountText === "-") fillOwner(el, W.info);
  paint();
}
function paintTabs() {
  const el = $(".tvd-tabs", D.el), focused = el.contains(document.activeElement);
  el.innerHTML = tabList().map(([k, l]) => `<button data-tab="${k}"${k === D.tab ? ' class="on"' : ""}>${esc(l)}</button>`).join("");
  if (focused) tabBtn()?.focus({ preventScroll: true });
}
const tabBtn = () => $(`.tvd-tabs [data-tab="${D.tab}"]`, D.el) || $(".tvd-tabs button", D.el);
const pane = () => $(`.tvd-p[data-p="${D.tab}"]`, D.el);

export function openDetails() {
  if (D || !W.info || !W.v || W.id !== player.info?.videoId) return;
  scrubEnd(false);
  const el = document.createElement("section");
  el.id = "tvd";
  el.innerHTML = `<div class="tvd-l"></div><div class="tvd-r"><div class="tvd-tabs"></div><div class="tvd-ps"></div></div>`;
  document.body.append(el);
  D = { el, tab: "info", id: W.id, side: null, dis: "", at: -1 };
  document.body.classList.add("tvdet");
  pageCleanup.push(() => closeDetails(true));  // gone as the next page starts to load: W is the next video's from then on
  player.closeMenu();
  player.showCtl(true);                       // keeps the thin line under the picture moving
  paintLeft();
  paintTabs();
  showTab("info");
  tabBtn().focus({ preventScroll: true });
  dislikes();
  el.addEventListener("click", (e) => {
    const t = e.target.closest("[data-tab]");
    if (t) { showTab(t.dataset.tab); return; }
    const s = e.target.closest("[data-seek]");
    if (s) { player.seek(+s.dataset.seek); return; }
    const a = e.target.closest("a[href]");
    if (a) {                                    // a time in the description: there, in this video
      const u = new URL(a.href, location.origin);
      if (u.origin === location.origin && u.searchParams.get("v") === W.id && u.searchParams.get("t")) {
        e.preventDefault(); e.stopPropagation();
        player.seek(parseT(u.searchParams.get("t").replace(/s$/, "")));
      }
      return;
    }
    const v = e.target.closest("[data-vote]");
    if (v) { if (root().classList.contains("vote")) vote(W.v, v.dataset.vote); else early = { v: W.v, list: v.dataset.vote }; return; }
    if (e.target.closest("[data-save]")) { saveDialog(W.v); return; }
    const more = e.target.closest("[data-more]");
    if (more) { moreMenu(more); return; }
    const c = e.target.closest(".cm");             // the pointer of an LG remote
    if (c && !e.target.closest("button")) openComment(c);
  });
}
/** what the ordinary page has in its row of buttons and behind "…", as far as a TV can do it */
function moreMenu(b) {
  const v = W.v;
  let watched = isWatched(v.id);
  const seq = popup(b, [
    mi("queue", "playlists", esc($t("현재 재생목록에 추가"))),
    mi("watched", watched ? "replay" : "check", esc(watched ? $t("시청하지 않음으로 표시") : $t("시청함으로 표시"))),
    KEEP && !PUBLIC && !W.info.liveNow ? mi("keep", "download", esc($t("오프라인 저장"))) : "",
  ].join(""), async (a) => {
    if (a === "queue") queue.add(v);
    if (a === "watched") { await setWatched(v, !watched); if (D && W.v === v) paintLeft(); }
    if (a === "keep") downloadDialog(v);
  });
  if (!W.info.liveNow && !hasPos(v.id)) ensurePos(v.id).then(() => { const n = isWatched(v.id); if (n !== watched && syncWatchedMenuItem(seq, n)) watched = n; });
}
// "At a glance" under the description (Settings): made when it is first looked at, kept for as long as the video is on
let G = null;
function glanceInto(place) {
  if (settings.smart === false || W.info.liveNow) return;
  if (G?.id !== W.id) G = { id: W.id, el: document.createElement("div") };
  const g = G;
  place.append(g.el);
  if (g.busy || g.done) return;
  g.busy = true;
  import("./glance.js").then((m) => m.glance(g.el, W.info)).catch(() => { }).then(() => {
    g.busy = false;
    g.done = !!g.el.firstChild || g.el.isConnected;      // closed before the captions had come: again the next time
  });
}
// how many disliked it (Return YouTube Dislike), asked once the details are open
function dislikes() {
  const d = D, id = W.id;
  if (!settings.dislikes) return;
  fetch(`https://returnyoutubedislikeapi.com/votes?videoId=${id}`, { referrerPolicy: "no-referrer" }).then((r) => r.json()).then((x) => {
    if (D !== d || W.id !== id || x.dislikes == null) return;
    d.dis = fmtCount(x.dislikes);
    $(".dc", d.el).textContent = d.dis;
    const l = $("[data-vote=likes] span", d.el);
    if (l && !l.textContent && x.likes) l.textContent = fmtCount(x.likes);
  }).catch(() => { });
}
// like or dislike pressed before the library was there: only then is it known what to take back. It belongs to its
// video, whether the details are still open or not
let early = null;
function settle() {
  if (!early) return;
  const { v, list } = early, other = list === "likes" ? "dislikes" : "likes";
  if (state.route === "watch" && W.id === v.id) {
    if (!root().classList.contains("vote")) return;      // watch.js is about to say how it stands (paint)
    early = null;
    if (W.vote !== list) vote(W.v, list);
    return;
  }
  early = null;                                          // another page or video since: only the library
  if (inList(other, v.id)) setList(other, v, false, true);
  if (!inList(list, v.id)) setList(list, v, true, list === "dislikes");
}
/** Back while the next video counts down beside the details: it does not come, the details stay. True when there was one */
export function stopNext() {
  const b = root().querySelector(".ytp-end.show .cancel");
  b?.click();
  return !!b;
}
export function closeDetails(gone) {
  if (!D) return;
  clearTimeout(tabTimer);
  D.el.remove();
  D = null;
  document.body.classList.remove("tvdet");
  if (player.mode === "mini") root().classList.remove("ctl"); else hideBar();      // gone on into the mini player: the focus is the page's
  if (gone || !player.ended) return;                     // the video ended meanwhile
  const next = root().querySelector(".ytp-end.show .go");
  if (next) next.focus({ preventScroll: true }); else showRecs();
}
function showTab(k) {
  D.tab = k;
  $$(".tvd-tabs button", D.el).forEach((b) => b.classList.toggle("on", b.dataset.tab === k));
  let p = pane();
  if (!p) {
    p = document.createElement("div");
    p.className = "tvd-p";
    p.dataset.p = k;
    $(".tvd-ps", D.el).append(p);
    fill(p, k);
  }
  $$(".tvd-p", D.el).forEach((x) => { x.hidden = x !== p; });
  freshen(p);
}
/** the full answer came while the focus was in there, or another tab was open: drawn again once it can be */
function freshen(p) {
  if (!p?.dataset.stale || p.hidden || p.contains(document.activeElement)) return;
  delete p.dataset.stale;
  fill(p, p.dataset.p);
}
function fill(p, k) {
  const i = W.info;
  if (k === "info") {
    const pub = epoch(i.published) ? new Date(epoch(i.published) * 1000).toLocaleDateString(LOCALE) : "";
    const text = i.descriptionHtml ? safeHtml(i.descriptionHtml.replace(/\n/g, "<br>")) : linkify(i.description || "");
    const tags = (i.keywords || []).slice(0, 3).map((k) => `<a class="tg" data-i href="/results?search_query=${encodeURIComponent(k)}" data-nav dir="auto">#${esc(k.replace(/\s+/g, ""))}</a>`).join("");
    p.innerHTML = `${tags ? `<div class="tgs">${tags}</div>` : ""}<div class="txt" data-i tabindex="-1">${pub ? `<p class="dt" title="${esc(exactTime(i.published))}">${esc(pub)}</p>` : ""}${text.trim() || esc($t("설명이 없어요"))}</div><button class="txt-more">${esc($t("더 보기"))}</button><div class="gl-place"></div>`;
    glanceInto($(".gl-place", p));
    // folded as on the ordinary page, so what comes after it is in sight; a short one is shown whole
    const txt = $(".txt", p), more = $(".txt-more", p);
    txt.classList.add("clamp");
    if (txt.scrollHeight < txt.clientHeight + 40) { txt.classList.remove("clamp"); more.remove(); }
    more.onclick = () => {
      const shut = txt.classList.toggle("clamp");
      more.textContent = $t(shut ? "더 보기" : "접기");
      D.at = -1;
      if (shut) go(more); else { txt.focus({ preventScroll: true }); txt.scrollIntoView({ block: "start" }); }
    };
  }
  if (k === "list") { p.innerHTML = `<div class="w-plpanel"></div>`; renderPlaylistPanel(p); }
  if (k === "chat") renderChat(null, i, p);
  if (k === "words") transcriptInto(p);
  if (k === "comments") renderComments(null, i, "top", p);
  if (k === "chapters") p.innerHTML = player.chapters.map((c) => `<button data-i data-seek="${c.start}">${frame(c.start + 1)}<i>${fmtTime(c.start)}</i><span dir="auto">${esc(c.title)}</span></button>`).join("");
  if (k === "related") {
    const seen = new Set(), first = relatedCards(W.related, W.lists, seen);
    p.innerHTML = `<div>${first.html}</div>`;
    fillProgress(p);
    relatedMore(p.firstChild, seen, first.count);
  }
}
// the picture at a moment, from the seek bar's little ones
function frame(t) {
  const f = player.sbFrame(t), w = 160;
  return f ? `<span class="pic" style="background-image:url('${f.url}');background-size:${f.cols * w}px auto;background-position:-${(f.x * w) / f.w}px -${(f.y * w) / f.w}px;width:${w}px;height:${(f.h * w) / f.w}px"></span>` : "";
}
// the full answer about the video came after the quick one (watch.js)
addEventListener("watchinfo", () => {
  if (!D || D.id !== W.id) return;
  paintLeft();
  paintTabs();
  for (const k of ["info", "related"]) {
    const p = $(`.tvd-p[data-p="${k}"]`, D.el);
    if (p) { p.dataset.stale = "1"; freshen(p); }
  }
});

// the playing list came, went on or was changed while the details are open
function listChanged() {
  if (!D || D.id !== W.id) return;
  paintTabs();
  const p = $('.tvd-p[data-p="list"]', D.el);
  if (!p) return;
  if (!W.pl) {
    const had = p.contains(document.activeElement), shown = D.tab === "list";
    p.remove();
    if (shown) { showTab("info"); if (had) go(tabBtn()); }
    return;
  }
  const at = $$("a, button", p).indexOf(document.activeElement);
  renderPlaylistPanel(p);
  if (at >= 0) $$("a, button", p)[at]?.focus({ preventScroll: true });
}
addEventListener("watchlist", listChanged);
addEventListener("queuechange", listChanged);
// "at a glance" found chapters for a video that has none
addEventListener("glance", () => { if (D && D.id === W.id) paintTabs(); });

const ITEMS = { comments: ".sortb, .cm", related: ".card .th", list: ".plp-btns button:not(.cl), .plp-it", words: ".tr-pick, .tr-it", chat: ".chat-list",
  info: ".tg, .txt:not(.clamp), .txt-more, .gl-h, .gl-kw button, .gl-it, .gl-find input" };
const items = () => $$(ITEMS[D.tab] || "[data-i]", pane()).filter((x) => x.offsetParent);
const inside = (a) => { const u = new URL(a.href, location.origin); return u.origin === location.origin && a.target !== "_blank"; };
const links = (el) => $$("a[href]", el).filter((a) => a.offsetParent && inside(a));
// up or down: the nearest one in the next row; left or right: the one beside it
function step(I, cur, dir) {
  const a = cur.getBoundingClientRect(), mx = a.left + a.width / 2, side = dir === "left" || dir === "right";
  let best = null, score = Infinity;
  for (const el of I) {
    if (el === cur) continue;
    const b = el.getBoundingClientRect(), same = b.top < a.bottom - 4 && b.bottom > a.top + 4;
    if (side !== same) continue;
    const by_ = dir === "down" ? b.top - a.bottom : dir === "up" ? a.top - b.bottom : dir === "right" ? b.left - a.right : a.left - b.right;
    if (by_ < -8) continue;
    const s = by_ * 4 + (side ? 0 : Math.abs(b.left + b.width / 2 - mx) * .5);
    if (s < score) { score = s; best = el; }
  }
  return best;
}
// a description: its links one after the other as they come into view, the text scrolling between them
function textKey(txt, cur, dir, box, p, page) {
  const L = links(txt), up = dir === "up", seen = (a) => { const r = a.getBoundingClientRect(); return r.top >= box.top - 2 && r.bottom <= box.bottom + 2; };
  const n = up ? L.map((a, i) => i < D.at && seen(a)).lastIndexOf(true) : L.findIndex((a, i) => i > D.at && seen(a));
  if (n >= 0) { D.at = n; L[n].focus({ preventScroll: true }); return true; }
  const r = txt.getBoundingClientRect(), more = up ? box.top - r.top : r.bottom - box.bottom;
  if (more <= 4) { D.at = up ? -1 : L.length; return false; }
  if (cur !== txt && !seen(cur)) txt.focus({ preventScroll: true });
  p.scrollBy({ top: (up ? -1 : 1) * Math.min(page, more + 24) });
  return true;
}
const openReplies = (el) => (el.matches(".cm") ? [...el.querySelector(".cm-b").children].find((x) => x.matches(".replies:not([hidden])")) : null);
function go(el) {
  if (!el) return;
  if (!el.matches("a, button")) el.tabIndex = -1;
  el.focus({ preventScroll: true });
  // a comment with its replies open can be taller than the panel: who wrote it is what has to be in sight
  if (el.closest(".tvd-p")) (el.closest(".card") || (openReplies(el) && el.querySelector(".cm-a")) || el).scrollIntoView({ block: "nearest" });
  if (el.closest(".tvd-tabs")) el.scrollIntoView({ block: "nearest", inline: "nearest" });
  if (D) freshen(pane());
}
let tabTimer = 0;
/** a row as it is on the screen, from left to right: in Arabic it runs the other way */
const onScreen = (row) => (document.documentElement.dir === "rtl" ? [...row].reverse() : row);
function detailsKey(dir, ok, repeat) {
  const cur = document.activeElement, L = $$(".tvd-l a[data-l], .tvd-l button", D.el).filter((b) => b.offsetParent), T = $$(".tvd-tabs button", D.el);
  const onVideo = cur === root(), first = L[0]?.matches("[data-l]") ? 1 : 0, B = onScreen(L.slice(first));     // the channel, and the buttons under it
  if (ok) {
    if (repeat) return;
    if (onVideo) closeDetails();
    else if (cur.matches(".cm")) openComment(cur);
    else if (D.el.contains(cur) && !cur.matches(".txt, .chat-list, input")) cur.click();
    return;
  }
  if (onVideo) {
    if (dir === "up" && !repeat) closeDetails();
    if (dir === "down") go(D.side && L.includes(D.side) ? D.side : L[1] || L[0]);
    if (dir === "right") go(tabBtn());
    return;
  }
  const li = L.indexOf(cur);
  if (li >= 0) {
    D.side = cur;
    const ch = cur.matches("[data-l]"), bi = B.indexOf(cur);
    if (dir === "left" && bi > 0) go(B[bi - 1]);
    if (dir === "right") go((!ch && B[bi + 1]) || tabBtn());
    if (dir === "down" && ch) go(L[1]);
    if (dir === "up") {
      if (!ch && first) go(L[0]);
      else if (!repeat) closeDetails();              // the way they were opened, back
    }
    return;
  }
  const toLeft = () => go(D.side && L.includes(D.side) ? D.side : B[B.length - 1]);
  const ti = onScreen(T).indexOf(cur);
  if (ti >= 0) {
    if (dir === "down") { clearTimeout(tabTimer); if (cur.dataset.tab !== D.tab) showTab(cur.dataset.tab); D.at = -1; const I = items(); go(I.find((x) => x.matches({ comments: ".cm", list: ".cur", words: ".cur" }[D.tab] || "*")) || I[0]); return; }
    if (dir === "up") { if (!repeat) closeDetails(); return; }    // held to scroll up, it stops here
    if (dir === "left" && !ti) return toLeft();
    const n = onScreen(T)[ti + (dir === "left" ? -1 : 1)];
    if (!n) return;
    go(n);
    clearTimeout(tabTimer);                       // passing over the comments does not load them
    tabTimer = setTimeout(() => { if (D && document.activeElement === n) showTab(n.dataset.tab); }, 180);
    return;
  }
  const p = pane(), I = p ? items() : [], cm = cur.closest?.(".cm"), txt = cur.closest?.(".txt");
  const at = I.includes(cur) ? cur : txt || cm;         // a link in a text or a comment counts as that
  if (!at || !I.includes(at)) return go(tabBtn());      // the focus got lost (a dialog closed, a list was drawn again)
  if (dir === "left" || dir === "right") {
    if (cm) {                                           // into a comment: who wrote it, and the moments and links it names
      const L = [cm, ...links(cm.querySelector(".cm-b")).filter((a) => a.closest(".cm") === cm)], n = L[L.indexOf(cur) + (dir === "right" ? 1 : -1)];
      if (n) return n.focus({ preventScroll: true });
    }
    const n = !cm && !txt && step(I, cur, dir);
    if (n) return go(n);
    return dir === "left" ? toLeft() : undefined;
  }
  // a text longer than the panel is read by scrolling, before the focus moves on
  const r = at.getBoundingClientRect(), box = p.getBoundingClientRect(), page = box.height * 0.6;
  const bottom = openReplies(at)?.getBoundingClientRect().top ?? r.bottom;       // its replies are items of their own
  if (txt && textKey(txt, cur, dir, box, p, page)) return;
  if (at.matches(".chat-list")) { const o = at.scrollTop; at.scrollBy({ top: (dir === "up" ? -1 : 1) * page }); if (at.scrollTop !== o || dir === "down") return; }
  if (dir === "down" && bottom > box.bottom + 4) return p.scrollBy({ top: Math.min(page, bottom - box.bottom + 24) });
  if (dir === "up" && r.top < box.top - 4) return p.scrollBy({ top: -Math.min(page, box.top - r.top + 24) });
  const n = D.tab === "comments" ? I[I.indexOf(at) + (dir === "down" ? 1 : -1)] : step(I, at, dir);     // comments one after the other, replies inside theirs
  if (n?.matches(".txt")) D.at = dir === "down" ? -1 : 1e9;
  if (dir === "down") { if (n) go(n); else p.scrollTo({ top: p.scrollHeight }); return; }   // the end: the next page loads there
  if (n) go(n); else { p.scrollTo({ top: 0 }); go(tabBtn()); }
}
// OK on a comment: all of it, then its replies, then folded again
function openComment(c) {
  const b = c.querySelector(".cm-b"), text = b.querySelector(".cm-text"), rep = [...b.children].find((x) => x.matches(".rep-btn"));
  if (text.classList.contains("clamp") && text.scrollHeight > text.clientHeight + 4) { text.classList.remove("clamp"); return; }
  if (rep) { rep.click(); return; }
  text.classList.add("clamp");
}

// ---------------------------------------------------------------- the end of a video
/** videos to go on with, as the "related" tab has them: not seen in this run first */
function recs(n, but) {
  if (settings.calm) return "";
  const L = W.related.filter((v) => v.id !== W.id && v.id !== but && videoVisible(v) && matchesLanguage(v, settings)), seen = (v) => W.watchedSession.has(v.id);
  const html = [...L.filter((v) => !seen(v)), ...L.filter(seen)].slice(0, n).map((v) => card(v, "grid")).join("");
  return html && `<div class="tve"><h3>${esc($t("관련 콘텐츠"))}</h3><div class="tve-g">${html}</div></div>`;
}
/** the next one of the list or the queue; not a suggestion, those are shown as pictures */
const upNext = () => (W.pl || queue.get().some((x) => x.id === player.next?.id)) && player.next;
// a dialog or a list lies over the video: the focus stays in it, whatever changes behind it
const covered = () => !!$("#modal.show, #popup.show");
/** nothing plays on by itself: this one again, the next of the list, and what else there is */
function showRecs() {
  if (D || !player.ended || state.route !== "watch" || W.id !== player.info?.videoId) return false;
  const html = recs(8), next = upNext();
  if (!html && !next) return false;
  const e = root().querySelector(".ytp-end");
  clearInterval(player.endT);
  e.innerHTML = `<div class="tve-top"><b class="tve-t" dir="auto">${titleHtml(W.info)}</b><div class="nx-b"><button class="again">${icon("replay")}<span>${esc($t("다시 보기"))}</span></button>${next ? `<button class="on">${icon("next")}<span>${esc($t("다음 영상"))}</span></button>` : ""}</div></div>${html}`;
  e.classList.add("show");
  e.querySelector(".again").onclick = (ev) => { ev.stopPropagation(); player.replay(); root().focus({ preventScroll: true }); };
  if (next) e.querySelector(".on").onclick = (ev) => { ev.stopPropagation(); player.hideEnd(); player.on.next(); };
  fillProgress(e);
  root().classList.remove("ctl");
  if (!covered()) (e.querySelector(".on") || e.querySelector(".card .th")).focus({ preventScroll: true });
  return true;
}
// it ended in the mini player while its list was still loading, and now that is done: on with the list, or the end after all
function miniOn(id, failed) {
  if (player.mode !== "mini" || W.id !== id || W.plEnded !== id || !player.ended || player.yielded) return;
  W.plEnded = null;
  if (failed) stopPlayer(); else player.on.ended();
}
// its next one became known, or left the queue, while this is on the screen (not during a countdown)
function endChanged(ev) {
  if (player.mode === "mini") { if (ev.type === "watchlist" && !W.plWait) miniOn(W.id); return; }
  const e = root().querySelector(".ytp-end.show");
  // nothing was there to show when it ended, and now there is
  if (!e) { if (ev.type === "watchlist" && player.ended && !player.yielded && !player.menuOpen && !W.plEnded && upNext()) showRecs(); return; }
  if (!e.querySelector(".again") || !e.querySelector(".nx-b .on") === !upNext()) return;
  const at = document.activeElement.closest?.(".tve a[href]")?.getAttribute("href"), moved = at && at !== e.querySelector(".card .th")?.getAttribute("href");
  if (!showRecs()) { player.hideEnd(); if (!covered()) root().focus({ preventScroll: true }); return; }      // nothing left to offer
  if (moved && !covered()) $$(".card .th", e).find((x) => x.getAttribute("href") === at)?.focus({ preventScroll: true });
}
addEventListener("watchlist", endChanged);
addEventListener("queuechange", endChanged);
/** Back at the end leaves the video at once, for the page it was opened from; true when there was an end to leave */
export function endBack() {
  if (!root().querySelector(".ytp-end.show") || D) return false;
  player.hideEnd();                                      // the countdown with it
  if (history.state?.k && history.state.k !== "first") history.back(); else navigate("/", { replace: true });
  return true;
}

// ---------------------------------------------------------------- keys
const DIR = { ArrowUp: "up", ArrowDown: "down", ArrowLeft: "left", ArrowRight: "right" };
/** a key on the watch page (not Back, not with a menu or a dialog open): true when it was for here */
export function watchKey(e) {
  const k = e.key, dir = DIR[k], ok = k === "Enter" || k === "Accept" || k === "Select" || k === " ";
  if (!bar || !(dir || ok) || !player.info || player.mode === "shorts") return false;
  const end = root().querySelector(".ytp-end.show");
  if (end && !D) {                                       // the next video is about to start: now, or not at all
    const I = $$(".nx-b button, .card .th", end), cur = I.find((x) => x === document.activeElement);
    if (ok) { if (!e.repeat) (cur || I.find((x) => x.matches(".go, .again")))?.click(); }
    else (cur ? step(I, cur, dir) : I[0])?.focus({ preventScroll: true });
    return true;
  }
  if (D) { detailsKey(dir, ok, e.repeat); return true; }
  const cur = document.activeElement;
  lastKey = Date.now();
  if (cur === prog) {
    if (dir === "left" || dir === "right") { player.showCtl(); scrubBy(dir === "left" ? -1 : 1, e.repeat); }
    else if (ok) { if (!e.repeat && !scrubEnd(true)) player.toggle(); }
    else if (dir === "down") { scrubEnd(true); showBar(); }
    else hideBar();
    return true;
  }
  if (bar.contains(cur) && root().classList.contains("ctl")) {
    const bs = buttons(), i = bs.indexOf(cur);
    player.showCtl();
    if (ok) { if (!e.repeat) cur.click(); }
    else if (dir === "left" || dir === "right") bs[Math.max(0, Math.min(bs.length - 1, i + (dir === "right" ? 1 : -1)))]?.focus({ preventScroll: true });
    else if (dir === "up") prog.focus({ preventScroll: true });
    else if (!e.repeat) openDetails();
    return true;
  }
  // only the video
  if (cur !== root()) root().focus({ preventScroll: true });
  if (ok) {
    if (e.repeat) return true;
    const err = root().querySelector(".ytp-err.show button");
    const skip = root().querySelector(".ytp-skipbtn.show");
    if (err) err.click();
    else if (skip) skip.click();                       // "Skip" is on the screen: that is what OK means then
    else if (player.autoMuted) player.unmute();
    else { player.toggle(); showBar(); }
  } else if (dir === "left" || dir === "right") {
    const n = dir === "left" ? -10 : 10;
    player.seek(n, true);
    player.seekFx(Math.sign(n), 10);
  } else if (!e.repeat) showBar();
  return true;
}

export function initTvWatch() {
  buildBar();
  // the small picture beside the details, pressed with the pointer: large again, not paused
  root().addEventListener("click", (e) => {
    if (!D || e.target.closest(".ytp-bottom, .ytp-menu, .ytp-err, .ytp-end, .ytp-skipbtn")) return;
    e.preventDefault();
    e.stopImmediatePropagation();
    closeDetails();
  }, true);
  player.on.chapters = () => { openDetails(); if (D && player.chapters.length) { showTab("chapters"); go(tabBtn()); } };
  const showEnd = player.showEnd.bind(player);
  player.showEnd = (next, s, onGo, onCancel) => {
    if (player.mode === "mini") return showEnd(next, s, onGo, onCancel);      // only the countdown (app.css), and the focus stays in the page
    showEnd(next, s, onGo, () => { onCancel?.(); if (!D && !showRecs()) showBar(); });
    const end = root().querySelector(".ytp-end.show");
    if (!end) return;
    const pic = end.querySelector(".nx-card img");       // large here
    pic.onerror = () => { pic.onerror = null; pic.src = `/vi/${next.id}/hqdefault.jpg`; };
    pic.src = `/vi/${next.id}/hq720.jpg`;
    end.insertAdjacentHTML("beforeend", recs(4, next.id));
    fillProgress(end);
    if (!D) end.querySelector(".go").focus({ preventScroll: true });
  };
  // what is chosen at the end takes the place of the ended one, so Back leads to the page before
  root().querySelector(".ytp-end").addEventListener("click", (e) => {
    const a = e.target.closest(".tve a[href]");
    if (!a) return;
    e.preventDefault();
    e.stopPropagation();
    player.hideEnd();                                    // and its countdown with it
    navigate(a.getAttribute("href"), { replace: true });
  });
  // no next one, or autoplay is off: the related videos (not when a list goes on, or waits for its next page)
  const ended = player.on.ended;
  player.on.ended = () => {
    const id = W.id;
    ended();
    // in the mini player: nothing follows, so it goes
    if (player.mode === "mini") {
      if (W.id !== id || player.yielded || root().querySelector(".ytp-end.show")) return;
      if (!W.plEnded) stopPlayer();
      else if (!W.plWait) {                                // (its place in the list: "watchlist")
        const pl = W.pl, on = (failed) => { if (W.pl === pl) miniOn(id, failed); };      // not when it plays out of another list by now
        pl.more().then(() => on(), () => on(true));
      }
      return;
    }
    if (W.plEnded || player.yielded || new URLSearchParams(location.search).get("v") !== W.id || root().querySelector(".ytp-end.show")) return;
    showRecs();
  };
  // the bar goes away a while after the last key, wherever the focus is in it; the video has the keys again
  player.hideCtl = () => {
    if (player.menuOpen || player.scrubbing || D) return;
    if (inTvBar() && Date.now() - lastKey < STAY - 100) return player.autoHide();
    root().classList.remove("ctl");
    if (inTvBar()) root().focus({ preventScroll: true });
  };
  for (const f of ["setIcons", "setVote", "setCaption"]) {
    const own = player[f].bind(player);
    player[f] = (...a) => { const r = own(...a); paint(); return r; };
  }
  // a menu closes by a choice, too: the button it came from has the focus again
  const close = player.closeMenu.bind(player);
  player.closeMenu = () => { const was = player.menuOpen; close(); if (was && player.mode !== "shorts" && player.mode !== "mini") menuClosed(); };
  addEventListener("routed", () => { closeDetails(true); paint(); if (early) state.libReady?.then(settle); });
}
