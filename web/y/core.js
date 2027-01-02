// App skeleton: router, shared state (my library), cards, popup menus, dialogs
import { $, $$, el, esc, icon, api, lib, settings, local, toast, copy, fmtTime, fmtViews, ago, exactTime, thumb, normVideo, metaOf, pickThumb, dropCache, PUBLIC, INSTANCE_PUBLIC, siteName, KEEP, kept } from "./util.js";
import { Player, audioName } from "./player.js";
import { knownAvatar } from "./avatars.js";
import { $t, $tMsg, fmtShort, LANG, LOCALE } from "./i18n.js";
import { isWatchedPos, isVideoWatched, progressFraction, createPosStore } from "./watched.js";

export const player = new Player();
export const routes = [];        // [regex, handler]
export const state = {
  lib: { subs: {}, wl: [], likes: [], dislikes: [], playlists: {}, groups: [] },
  libReady: null,
  route: "",
  hidden: new Set(local.get("hidden", [])),
  blockedCh: local.get("blockedCh", {}),       // channels whose videos are never shown, id -> name (#139)
};

// a channel hidden everywhere but on its own page (Settings -> My data gives it back)
export function blockChannel(id, name, on = true) {
  if (!id) return;
  if (on) state.blockedCh[id] = name || id;
  else delete state.blockedCh[id];
  local.set("blockedCh", state.blockedCh);
  // a server that keeps the library keeps the list too, so the channel is hidden on every device (#253)
  if (state.lib.blocked) lib("block", { method: "POST", body: { id, name, on }, quiet: true }).catch(() => {});
}
// the server's list wins; what this browser had blocked before it kept one goes up once
function syncBlocked(server) {
  if (!server) return;
  const up = local.get("blockedUp", false) ? [] : Object.entries(state.blockedCh).filter(([k]) => !server[k]);
  for (const [id, name] of up) lib("block", { method: "POST", body: { id, name, on: true }, quiet: true }).catch(() => {});
  state.blockedCh = { ...server, ...Object.fromEntries(up) };
  local.set("blockedCh", state.blockedCh);
  local.set("blockedUp", true);
}
// videos marked "Not interested": on a server that keeps the library they are hidden on every device too (#622)
function keepHidden(ids) {
  state.hidden = new Set([...ids].slice(-5000));      // as many as the server keeps, oldest first
  return local.set("hidden", [...state.hidden]);      // false: this browser couldn't store it (an import says so)
}
// the writes reach the server one after the other, in the order they were made: an Undo sent next to its
// "Not interested" could otherwise land first and leave the video hidden. Home from the server leaves hidden videos
// out, so once videos given back reached it, its kept answer goes (they can come again); a hide needs no new Home,
// the cards already leave it out
let hideQueue = Promise.resolve();
let hideN = 0, hideDone = 0;      // writes made, and the number of the last one through (they finish in order)
const recent = [];      // the writes on their way, and those through since the oldest library load still on its way asked
const loading = [];     // hideDone when each library load on its way asked: what came through after may be missing from it
function postHidden(body, changed = []) {
  const w = { n: ++hideN, ids: body.ids || [body.id], on: body.on !== false, changed };
  recent.push(w);
  hideQueue = hideQueue.then(() => lib("hide", { method: "POST", body, quiet: true })).then(() => true, () => false)
    .then((ok) => {
      hideDone = w.n;
      if (!w.on && ok) dropCache("/yt/home");
      else if (!w.on) putBack(w);
      if (!ok) recent.splice(recent.indexOf(w), 1);     // not on the server: no library gets it on top
      trimRecent();
      return ok;
    });
  return hideQueue;
}
// once the writes made so far are through: an import waits for them, or its reload could take one the server had
// before the import for one that came after it (an Undo would take out a video the backup hides again). Those made
// before the library arrived join hideQueue only then, so it waits for them first (more may come while it waits)
let early = Promise.resolve();
export async function hiddenSettled() {
  for (let e; e !== early; ) await (e = early);
  return hideQueue;
}
// the writes through that every library load on its way already has
function trimRecent() {
  const oldest = Math.min(...loading);
  while (recent.length && recent[0].n <= hideDone && recent[0].n <= oldest) recent.shift();
}
// videos given back that didn't reach the server are hidden there still: back in here, where Settings counts them
// and a retry sends them again (those a later write changed stay as it left them). A failed hide stays, or its card
// would come back; the next load takes the server's list anyway
function putBack(w) {
  const later = new Set(recent.filter((x) => x.n > w.n).flatMap((x) => x.ids));
  const back = w.changed.filter((id) => !later.has(id));
  if (back.length) keepHidden([...state.hidden, ...back]);
}
// done once the server has it (or the write failed): true unless a write failed, so Settings says "restored" only
// when it will last (the next load takes the server's list again)
export async function hideVideos(ids, on = true) {
  ids = ids.filter(Boolean);
  if (!ids.length) return hideDone < hideN ? hideQueue : true;     // asked again while the last one is on its way: its answer
  const changed = keepChange(ids, on);
  if (state.lib.hidden) return sendHidden(ids, on, changed);
  if (!state.libReady) return true;
  // made before the library arrived: it takes the server's list, so the change waits for it, then goes on top and up
  const sent = state.libReady.then(() => (state.lib.hidden ? sendHidden(ids, on, keepChange(ids, on)) : true));
  early = Promise.all([early, sent]);
  return sent;
}
async function sendHidden(ids, on, changed) {
  const sent = [];
  for (let i = 0; i < ids.length; i += 5000) {
    const part = ids.slice(i, i + 5000);
    sent.push(postHidden(ids.length === 1 ? { id: ids[0], on } : { ids: part, on }, part.filter((id) => changed.has(id))));
  }
  return (await Promise.all(sent)).every(Boolean);
}
// the ids whose state it changes
function keepChange(ids, on) {
  const changed = new Set(ids.filter((id) => state.hidden.has(id) !== on));
  const now = new Set(state.hidden);
  for (const id of ids) if (on) now.add(id); else now.delete(id);
  keepHidden(now);
  return changed;
}
// a backup imported into this browser's own library (public visitors, guests): its hidden videos join this browser's,
// whose own count as the newest, as in the server's import. How many new ones fit, -1 when they couldn't be stored
export function hideImported(ids) {
  if (!Array.isArray(ids) || !ids.length) return 0;
  const add = [...new Set(ids.filter((id) => typeof id === "string" && !state.hidden.has(id)))], was = state.hidden;
  if (!keepHidden([...add, ...state.hidden])) { state.hidden = was; return -1; }     // failed: not hidden here either
  return add.filter((id) => state.hidden.has(id)).length;
}
// as with the channels: the server's list wins; what this browser had hidden before it kept one goes up once, in one call.
// Marked as sent only once that call went through: a failed one (offline, busy server) would otherwise lose the whole
// list at the next load, so until then each load joins the two again and sends it again
function syncHidden(server, from) {
  if (!Array.isArray(server)) return;      // an older server that doesn't keep them: only this browser's list
  const have = new Set(server);
  const up = local.get("hiddenUp", false) ? [] : [...state.hidden].filter((id) => !have.has(id)).slice(-5000);
  if (up.length) postHidden({ ids: up, on: true }).then((ok) => ok && local.set("hiddenUp", true));
  else local.set("hiddenUp", true);
  // writes not through when the server was asked may be missing from this list (startup, an import's reload): they
  // go on top, in order, also those whose answer came back before this one. One the list has already isn't added
  // again: past 5,000 that would bring back what later ones pushed out. The server puts a hide's new ids at the end in
  // order and drops the oldest past 5,000, so a list that has it has its last id and lacks none of the new ones, or,
  // when the server's list is full (only there is anything dropped), only its first ones. A list with the last id but
  // other gaps (an import's reload with only part of a batch) gets the ids missing, as does one without it. Videos
  // given back are taken out either way
  const now = new Set([...server, ...up]);
  for (const w of recent) if (w.n > from) {
    if (!w.on) { for (const id of w.ids) now.delete(id); continue; }
    const miss = w.ids.filter((id) => !now.has(id));
    const has = now.has(w.ids[w.ids.length - 1]) && (!miss.length || have.size >= 5000 && miss.every((id, i) => id === w.ids[i]));
    if (!has) for (const id of miss) now.add(id);
  }
  keepHidden(now);
}

// ---------------------------------------------------------------- my library (stored on the server -> same on every device)
export function loadLib() {
  const from = hideDone;
  loading.push(from);
  state.libReady = lib("lib").then((d) => {
    if (d) state.lib = { groups: [], ...d };
    syncBlocked(d && d.blocked);
    syncHidden(d && d.hidden, from);
    renderGuideSubs();
    return state.lib;
  }).catch(() => state.lib).finally(() => { loading.splice(loading.indexOf(from), 1); trimRecent(); });
  return state.libReady;
}
// titles looked up after an import kept in this browser (util.js fillTitles): into Watch later and liked videos
// as loaded here too, which their pages show (history and playlists are read afresh each time)
addEventListener("libtitles", (e) => {
  for (const lst of [state.lib?.wl, state.lib?.likes]) (lst || []).forEach((x, i) => {
    const m = e.detail[x.id];
    if (m && !x.title) lst[i] = { ...x, ...Object.fromEntries(Object.entries(m).filter(([, v]) => v)) };
  });
});
export const isSub = (cid) => !!state.lib.subs[cid];
export const inList = (list, id) => (list === "wl" || list === "likes" ? state.lib[list].some((v) => v.id === id) : list === "dislikes" ? state.lib.dislikes.includes(id) : (state.lib.playlists[list]?.ids || []).includes(id));

export async function setSub(cid, name, thumbUrl, on) {
  try {
    await lib("sub", { method: "POST", body: { id: cid, name, thumb: thumbUrl, on } });
    if (on) state.lib.subs[cid] = { name, thumb: thumbUrl, at: Date.now() / 1000 };
    else delete state.lib.subs[cid];
    dropCache("/yt/feed");
    renderGuideSubs();
    toast(on ? $t("구독했어요") : $t("구독을 취소했어요"));
    $$(`[data-subbtn="${cid}"]`).forEach((b) => subBtnPaint(b, on));
  } catch (e) { toast(e.message); }
}
export function subBtn(cid, name, thumbUrl, big = false) {
  const on = isSub(cid);
  return `<button class="subbtn ${on ? "on" : ""} ${big ? "big" : ""}" data-subbtn="${esc(cid)}" data-name="${esc(name)}" data-thumb="${esc(thumbUrl || "")}">${on ? icon("bell") + $t("구독중") : $t("구독")}</button>`;
}
function subBtnPaint(b, on) {
  b.classList.toggle("on", on);
  b.innerHTML = on ? icon("bell") + $t("구독중") : $t("구독");
}

export async function setList(list, v, on, quiet) {
  try {
    const r = await lib("list", { method: "POST", body: { list, video: metaOf(v), on } });
    if (list === "wl" || list === "likes") {
      state.lib[list] = state.lib[list].filter((x) => x.id !== v.id);
      if (on) state.lib[list].unshift(metaOf(v));
    } else if (list === "dislikes") {
      state.lib.dislikes = state.lib.dislikes.filter((x) => x !== v.id);
      if (on) state.lib.dislikes.push(v.id);
    } else if (r && r.playlist) state.lib.playlists[list] = r.playlist;
    dropCache("/yt/pl?");
    // the list's own page draws it again (numbers, count, "Play all"); a failed change (the toast says why) leaves it as it is
    dispatchEvent(new CustomEvent("listed", { detail: { list, v, on } }));
    if (!quiet) {
      const name = list === "wl" ? $t("나중에 볼 동영상") : list === "likes" ? $t("좋아요 표시한 동영상") : state.lib.playlists[list]?.title;
      if (list !== "dislikes") toast(on ? `${$t("{0}에 저장됨", name)}` : `${$t("{0}에서 삭제됨", name)}`);
    }
    return true;
  } catch (e) { toast(e.message); }
}

// ---------------------------------------------------------------- current queue (this tab only)
export const queue = {
  // only what's still to come stays queued (as on YouTube), so a finished queue doesn't come back later.
  // Called as each video starts on the watch page; without session storage it does nothing and the video still plays.
  started(v, fromQueue) {
    try {
      const q = this.get(), was = sessionStorage.getItem("yt.queueCur");
      if (fromQueue) sessionStorage.setItem("yt.queueCur", v.id); else sessionStorage.removeItem("yt.queueCur");
      if (sessionStorage.getItem("yt.plloop") === "QUEUE") return;   // a looping queue goes round again: nothing leaves it
      const i = q.findIndex((x) => x.id === v.id), left = was && was !== v.id && q.some((x) => x.id === was);
      if (!fromQueue) { if (left) this.set(q.filter((x) => x.id !== was)); return; }   // left the queue: the one playing from it is done
      if (i < 0) this.set([metaOf(v), ...q]);              // back to one already played (Back button): it leads again
      else if (sessionStorage.getItem("yt.shuffle") === "QUEUE") { if (left) this.set(q.filter((x) => x.id !== was)); }   // shuffled: only the one just played goes, the rest may still come
      else if (i > 0) this.set(q.slice(i));                // in order: the ones before it were played or skipped
    } catch { }
  },
  get() { try { return JSON.parse(sessionStorage.getItem("yt.queue") || "[]"); } catch { return []; } },
  set(a) { sessionStorage.setItem("yt.queue", JSON.stringify(a)); dispatchEvent(new Event("queuechange")); },
  add(v) { const q = this.get().filter((x) => x.id !== v.id); q.push(metaOf(v)); this.set(q); toast($t("현재 재생목록에 추가됨")); },
  // right after the video playing now (the queue's first if that one isn't in it), ahead of the rest
  next(v) {
    const q = this.get().filter((x) => x.id !== v.id), i = q.findIndex((x) => x.id === player.info?.videoId);
    q.splice(i + 1, 0, metaOf(v));
    try { sessionStorage.setItem("yt.queueNext", v.id); } catch { }   // so a shuffled queue plays it next too (watch.js nextItem)
    this.set(q);
    toast($t("다음에 재생해요"));
  },
};

// ---------------------------------------------------------------- resume positions & watched state
const posStore = createPosStore();
const posInflight = new Map();
let watchedListener = null;
export function onWatchedChange(fn) { watchedListener = fn; }
export const hasPos = (id) => posStore.has(id);
export const getPos = (id) => posStore.get(id);
export const posToken = (id) => posStore.token(id);
export function isWatched(id, inHist = false) {
  return isVideoWatched(posStore.get(id), inHist);
}
function removeContinueItem(id) {
  const sel = id ? `.h2-ci[data-id="${CSS.escape(id)}"]` : ".h2-ci";
  $$(sel).forEach((it) => {
    const row = it.closest(".h2-cont"), at = document.activeElement, had = at === document.body || it.contains(at);
    const to = (it.nextElementSibling || it.previousElementSibling)?.querySelector(".th");
    it.remove();
    if (row && !row.querySelector(".h2-ci")) row.remove();
    // on a TV the choice goes on to the one beside it, or to the list below after the last
    if (id && had && document.documentElement.classList.contains("tv")) (to || $("#page .vgrid .card .th"))?.focus({ preventScroll: true });
  });
}
/** out of "Continue watching": only the place it stopped at goes, the video stays in the history. False: not saved */
export async function forgetPos(id) {
  try { await lib("pos/del", { method: "POST", body: { ids: [id] } }); } catch { return false; }
  dropPos(id);
  removeContinueItem(id);
  return true;
}
function paintCardProgress(c) {
  const id = c.dataset.vid;
  if (!id) return;
  const p = posStore.get(id);
  const watched = isWatchedPos(p);
  const f = progressFraction(p);
  c.classList.toggle("watched", watched);
  const th = c.querySelector(".th");
  if (!th) return;
  let bar = th.querySelector(".resume");
  if (f > 0.01) {
    if (!bar) { bar = el(`<div class="resume"><i></i></div>`); th.append(bar); }
    bar.firstElementChild.style.width = `${f * 100}%`;
  } else {
    bar?.remove();
  }
  let badgeEl = th.querySelector(".watched-badge");
  if (watched) {
    if (!badgeEl) th.append(el(`<span class="watched-badge">${icon("check")}<span>${$t("시청함")}</span></span>`));
  } else {
    badgeEl?.remove();
  }
}
export function paintVideoProgress(id) {
  const sel = id ? `.card[data-vid="${CSS.escape(id)}"]` : ".card[data-vid]";
  $$(sel).forEach(paintCardProgress);
  const wSel = id ? `.w-watched[data-vid="${CSS.escape(id)}"]` : ".w-watched[data-vid]";
  $$(wSel).forEach((b) => { b.hidden = !isWatched(b.dataset.vid); });
}
export function applyPosFetched(id, pos, tok) {
  if (!posStore.applyFetched(id, pos, tok)) return false;
  paintVideoProgress(id);
  return true;
}
export function ensurePos(id) {
  if (!id) return Promise.resolve(null);
  if (posStore.has(id)) return Promise.resolve(posStore.get(id));
  if (posInflight.has(id)) return posInflight.get(id);
  const tok = posStore.token(id);
  const p = lib("pos?ids=" + id, { quiet: true })
    .then((d) => {
      applyPosFetched(id, (d && d[id]) || null, tok);
      return posStore.get(id) || null;
    }, () => null)
    .finally(() => { if (posInflight.get(id) === p) posInflight.delete(id); });
  posInflight.set(id, p);
  return p;
}
/** the positions of many videos at once, those not known yet */
export async function loadPos(list) {
  const ids = [...new Set(list)].filter((id) => !posStore.has(id));
  for (let i = 0; i < ids.length; i += 100) {
    const batch = ids.slice(i, i + 100);
    const tokens = new Map(batch.map((id) => [id, posStore.token(id)]));
    try {
      const d = await lib("pos?ids=" + batch.join(","), { quiet: true });
      for (const id of batch) {
        posStore.applyFetched(id, (d && d[id]) || null, tokens.get(id));
      }
    } catch { break; }
  }
}
export async function fillProgress(root) {
  const cards = $$(".card[data-vid]", root).filter((c) => !c.dataset.pos);
  await loadPos(cards.map((c) => c.dataset.vid));
  if (root !== document && !root.isConnected) return;
  for (const c of cards) {
    if (!posStore.has(c.dataset.vid)) continue; // batch failed: leave the card unmarked so the next call retries it
    c.dataset.pos = "1";
    paintCardProgress(c);
  }
}
// a video became watched, or is not any more: on a TV it no longer counts at the bell (main.js)
const watchedChanged = () => dispatchEvent(new Event("watchedchange"));
export function setPosCache(id, t, len) {
  const was = isWatched(id);
  posInflight.delete(id);
  posStore.set(id, [t, len]);
  paintVideoProgress(id);
  if (isWatched(id) !== was) watchedChanged();
}
// resume points were cleared (one video, or all with no id): forget them and take their bars off the cards on screen
export function dropPos(id) {
  if (id) posInflight.delete(id); else posInflight.clear();
  posStore.drop(id);
  paintVideoProgress(id);
}
export function clearWatchedCache(id) {
  if (id) posInflight.delete(id); else posInflight.clear();
  posStore.clear(id);
  dropCache("/yt/hist");
  paintVideoProgress(id);
  removeContinueItem(id);
  watchedListener?.(id || null, false);
  watchedChanged();
}
export async function setWatched(v, on) {
  const metaV = on && !(v.len > 0) && player.info?.videoId === v.id && player.video.duration
    ? { ...v, len: Math.floor(player.video.duration) }
    : v;
  try {
    const r = await lib("watched", { method: "POST", body: on ? { id: v.id, watched: true, meta: metaOf(metaV) } : { id: v.id, watched: false } });
    if (on) {
      const fallbackLen = metaV.len > 0 ? metaV.len : 1;
      const pos = r && Array.isArray(r.pos) ? r.pos : [fallbackLen, fallbackLen];
      posInflight.delete(v.id);
      posStore.set(v.id, pos);
      $$(`.card[data-vid="${CSS.escape(v.id)}"]`).forEach((c) => delete c.dataset.unwatched);
      dropCache("/yt/hist");
      paintVideoProgress(v.id);
      removeContinueItem(v.id);
      watchedListener?.(v.id, true);
      watchedChanged();
      toast($t("시청함으로 표시했어요"));
    } else {
      $$(`[data-ctx="hist"] .card[data-vid="${CSS.escape(v.id)}"]`).forEach((c) => { c.dataset.unwatched = "1"; });
      clearWatchedCache(v.id);
      toast($t("시청하지 않음으로 표시했어요"));
    }
    return true;
  } catch (e) {
    toast(e.message);
    return false;
  }
}

// ---------------------------------------------------------------- cards
function badge(v) {
  if (v.live) return `<span class="dur live">${$t("{0}실시간", icon("live"))}</span>`;
  if (v.upcoming) return `<span class="dur up">${$t("예정")}</span>`;
  if (v.short) return `<span class="dur">${icon("shorts")}</span>`;
  return v.len ? `<span class="dur">${fmtTime(v.len)}</span>` : "";
}
export function metaLine(v) {
  const parts = [];
  let tip = "";
  if (v.live) parts.push(v.views != null ? `${fmtViewsLive(v.views)}` : $t("실시간"));
  else if (v.upcoming) parts.push(v.premiere ? `${$t("{0} 공개 예정", new Date(v.premiere * 1000).toLocaleString(LOCALE, { month: "numeric", day: "numeric", hour: "numeric", minute: "2-digit" }))}` : $t("공개 예정"));
  else {
    if (v.views != null && v.views !== "") parts.push(fmtViews(v.views));
    else if (v.viewsText) parts.push(v.viewsText);
    const a = v.published ? ago(v.published) : v.publishedText;
    if (a) parts.push(a);
    if (v.published && a) tip = exactTime(v.published);
  }
  return parts.map((p, i) => tip && i === parts.length - 1 ? `<span title="${esc(tip)}">${esc(p)}</span>` : esc(p)).join(" • ");
}
const fmtViewsLive = (n) => $t("{0}명 시청 중", fmtShort(+n));

export function avatar(src, cls = "") {
  return src ? `<img class="av ${cls}" loading="lazy" src="${esc(src)}" alt="">` : `<span class="av ph ${cls}">${icon("account")}</span>`;
}
export function chAvatar(v) {
  const s = v.authorThumb || state.lib.subs[v.authorId]?.thumb || knownAvatar(v.authorId);
  return s;
}

// The channel page exception is for its cards only, never for the mini player's recommendations.
export function videoVisible(v, onChannelPage = false) {
  if (!v?.id || state.hidden.has(v.id) || (v.short && (settings.calm || settings.hideShorts))) return false;
  return onChannelPage || !v.authorId || !state.blockedCh[v.authorId];
}

// kind: grid | row (search results / history) | compact (related videos) | short
export function card(v, kind = "grid", extra = "") {
  if (!videoVisible(v, state.route === "channel")) return "";
  const href = v.short ? `/shorts/${v.id}` : `/watch?v=${v.id}${extra}`;
  const by = v.authorId ? `<a href="/channel/${esc(v.authorId)}" data-nav class="by" dir="auto">${esc(v.author)}${v.verified ? icon("verified", "vf") : ""}</a>` : `<span class="by" dir="auto">${esc(v.author)}</span>`;
  const more = `<button class="dots" data-menu="${esc(v.id)}" aria-label="${$t("작업 메뉴")}">${icon("more")}</button>`;
  const th = `<a href="${href}" data-nav class="th"><img loading="lazy" src="${thumb(v.id)}" alt="">${badge(v)}</a>`;
  if (kind === "short") {
    return `<div class="card short" data-vid="${esc(v.id)}"><a href="/shorts/${esc(v.id)}" data-nav class="th"><img loading="lazy" src="${thumb(v.id, "oar2")}" onerror="this.onerror=null;this.classList.add('lb');this.src='${thumb(v.id)}'" onload="if(this.naturalWidth<=120&&!this.classList.contains('lb')){this.classList.add('lb');this.src='${thumb(v.id)}'}" alt=""></a>
      <div class="meta"><a href="/shorts/${esc(v.id)}" data-nav class="t" dir="auto" title="${esc(v.title)}">${esc(v.title)}</a><div class="s">${v.views != null ? fmtViews(v.views) : ""}</div></div>${more}</div>`;
  }
  if (kind === "grid") {
    const av = chAvatar(v);
    return `<div class="card grid" data-vid="${esc(v.id)}">${th}
      <div class="meta">${v.authorId ? `<a href="/channel/${esc(v.authorId)}" data-nav class="avl">${avatar(av)}</a>` : ""}
      <div class="tx"><a href="${href}" data-nav class="t" dir="auto" title="${esc(v.title)}">${esc(v.title)}</a>${by}<div class="s">${metaLine(v)}</div></div>${more}</div></div>`;
  }
  if (kind === "row") {
    const av = chAvatar(v);
    return `<div class="card row" data-vid="${esc(v.id)}">${th}
      <div class="tx"><a href="${href}" data-nav class="t" dir="auto" title="${esc(v.title)}">${esc(v.title)}</a><div class="s">${metaLine(v)}</div>
      <div class="chl">${v.authorId ? `<a href="/channel/${esc(v.authorId)}" data-nav>${avatar(av, "sm")}</a>` : ""}${by}</div>
      ${v.desc ? `<div class="d">${esc(v.desc.slice(0, 160))}</div>` : ""}
      <div class="bd">${v.isNew ? `<i>${$t("새 동영상")}</i>` : ""}${v.is4k ? "<i>4K</i>" : ""}${v.cc ? `<i>${$t("자막")}</i>` : ""}</div></div>${more}</div>`;
  }
  // compact
  return `<div class="card compact" data-vid="${esc(v.id)}">${th}<div class="tx"><a href="${href}" data-nav class="t" dir="auto" title="${esc(v.title)}">${esc(v.title)}</a>${by}<div class="s">${metaLine(v)}</div></div>${more}</div>`;
}
export function channelCard(c) {
  const th = pickThumb(c.authorThumbnails, 176);
  return `<div class="card chan"><a href="/channel/${esc(c.authorId)}" data-nav class="cth">${avatar(th, "xl")}</a>
    <div class="tx"><a href="/channel/${esc(c.authorId)}" data-nav class="t" dir="auto">${esc(c.author)}${c.authorVerified ? icon("verified", "vf") : ""}</a>
    <div class="s"><bdi>${esc(c.channelHandle || "")}</bdi>${c.subCount != null ? " • " + esc($t("구독자 {0}명", fmtShort(+c.subCount))) : ""}</div>
    <div class="d">${esc((c.description || "").slice(0, 140))}</div></div>
    ${subBtn(c.authorId, c.author, th)}</div>`;
}
export function playlistCard(p) {
  const first = p.videos?.[0]?.videoId || p.first;
  const img = p.playlistThumbnail ? p.playlistThumbnail.replace(/^https?:\/\/[^/]+(?=\/vi\/)/, "") : first ? thumb(first) : "";
  const href = `/playlist?list=${esc(p.playlistId || p.id)}`;
  return `<div class="card grid pl"><a href="${href}" data-nav class="th stack">${img ? `<img loading="lazy" src="${esc(img)}" alt="">` : ""}<span class="dur">${$t("{0}동영상 {1}개", icon("playlists"), p.videoCount ?? p.count ?? 0)}</span></a>
    <div class="meta"><div class="tx"><a href="${href}" data-nav class="t" dir="auto">${esc(p.title)}</a><span class="by" dir="auto">${esc(p.author || "")}</span><a href="${href}" data-nav class="s">${$t("전체 재생목록 보기")}</a></div></div></div>`;
}

// keep video objects where the card menu can find them
export const known = new Map();
export function remember(list) {
  for (const v of list) if (v && v.id) known.set(v.id, v);
  return list;
}
export const norm = (list) => remember((list || []).filter((x) => x && (x.type === undefined || x.type === "video" || x.type === "shortVideo" || x.videoId)).map(normVideo));

// ---------------------------------------------------------------- infinite scroll
export function infinite(container, loadMore) {
  const sent = el(`<div class="sentinel"><div class="spinner"></div></div>`);
  container.after(sent);
  let busy = false, done = false;
  const io = new IntersectionObserver(async (es) => {
    if (!es[0].isIntersecting || busy || done) return;
    busy = true; sent.classList.add("busy");
    try { done = !(await loadMore()); } catch (e) { done = true; console.warn(e); }
    busy = false; sent.classList.remove("busy");
    if (done) { sent.remove(); io.disconnect(); }
    else if (sent.getBoundingClientRect().top < innerHeight + 400) { io.unobserve(sent); io.observe(sent); }
  }, { rootMargin: "800px" });
  io.observe(sent);
  pageCleanup.push(() => io.disconnect());
}
export const pageCleanup = [];

// ---------------------------------------------------------------- popup menu (⋮)
let closer = null, escCloser = null, popupAnchor = null, popupSeq = 0;
export function syncWatchedMenuItem(seq, watched) {
  const p = $("#popup");
  if (!p || !p.classList.contains("show") || p.dataset.menuSeq !== String(seq)) return false;
  const it = p.querySelector('.mi[data-a="watched"]');
  if (!it) return false;
  it.innerHTML = `${icon(watched ? "replay" : "check")}<span>${watched ? $t("시청하지 않음으로 표시") : $t("시청함으로 표시")}</span>`;
  return true;
}
export function popup(anchor, html, onClick, { align = "right" } = {}) {
  closePopup();
  popupAnchor = anchor;
  const seq = ++popupSeq;
  const p = $("#popup");
  p.innerHTML = html;
  p.dataset.menuSeq = String(seq);
  p.className = "show";
  $$(".mi[data-a]", p).forEach((it) => {
    it.tabIndex = 0;
    it.dataset.tvfocus = "";
    it.setAttribute("role", "menuitem");
  });
  const b = anchor.getBoundingClientRect();
  const w = p.offsetWidth, hgt = p.offsetHeight;
  // right to left (Arabic) the page is mirrored: the menu opens towards the other side, still inwards
  if (document.documentElement.dir === "rtl") align = align === "right" ? "left" : "right";
  let x = align === "right" ? b.right - w : b.left;
  let y = b.bottom + 4;
  if (y + hgt > innerHeight - 8) y = Math.max(8, b.top - hgt - 4);
  x = Math.max(8, Math.min(innerWidth - w - 8, x));
  p.style.left = x + "px";
  p.style.top = y + "px";
  const tv = document.documentElement.classList.contains("tv");
  p.onclick = (e) => {
    const it = e.target.closest("[data-a]");
    if (!it) return;
    e.stopPropagation();
    closePopup(tv);
    onClick(it.dataset.a, it);
  };
  p.onkeydown = (e) => {
    if (e.key === "Escape") {
      e.preventDefault();
      e.stopPropagation();
      closePopup(true);
    } else if ((e.key === "Enter" || e.key === " ") && !e.repeat) {
      const it = e.target.closest?.("[data-a]");
      if (it) {
        e.preventDefault();
        e.stopPropagation();
        it.click();
      }
    }
  };
  if (tv) p.querySelector(".mi[data-a]")?.focus({ preventScroll: true });
  setTimeout(() => {
    closer = (e) => { if (!p.contains(e.target)) closePopup(); };
    escCloser = (e) => {
      if (e.key === "Escape") {
        e.preventDefault();
        closePopup(true);
      }
    };
    document.addEventListener("click", closer);
    document.addEventListener("keydown", escCloser);
  }, 0);
  return seq;
}
export function closePopup(restoreFocus = false) {
  const p = $("#popup");
  const prev = popupAnchor;
  popupAnchor = null;
  if (p) {
    p.className = "";
    p.onclick = null;
    p.onkeydown = null;
    delete p.dataset.menuSeq;
  }
  if (closer) { document.removeEventListener("click", closer); closer = null; }
  if (escCloser) { document.removeEventListener("keydown", escCloser); escCloser = null; }
  if (restoreFocus && prev && prev.isConnected && !$("#modal")?.classList.contains("show") && !$("#popup")?.classList.contains("show")) {
    prev.focus({ preventScroll: true });
  }
}
export const mi = (a, ic, label) => `<div class="mi" data-a="${a}">${icon(ic)}<span>${label}</span></div>`;

/** take a card away with the row it stands in (its number); with a remote the choice goes on to its neighbour */
function dropCard(c) {
  const row = c?.closest(".plrow, .rank") || c;
  if (!row) return;
  // the nearest one that has a picture: a heading (a day in the history) can stand in between
  const near = (step) => { for (let e = row[step]; e; e = e[step]) { const th = e.querySelector(".th"); if (th) return th; } };
  const at = document.activeElement, to = near("nextElementSibling") || near("previousElementSibling");
  const had = at === document.body || row.contains(at);
  row.remove();
  if (had && to && document.documentElement.classList.contains("tv")) to.focus({ preventScroll: true });
}
export function videoMenu(anchor, v, ctx = {}) {
  const inHist = !!ctx.hist && !anchor.closest?.(".card")?.dataset.unwatched;
  let watched = isWatched(v.id, inHist);
  const tv = document.documentElement.classList.contains("tv");      // it has no clipboard, and nowhere to put a file but the server
  const items = [
    player.info && player.info.videoId !== v.id && player.mode !== "shorts" && !queue.otherList ? mi("next", "next", $t("다음에 재생")) : "",
    mi("queue", "playlists", $t("현재 재생목록에 추가")),
    mi("watched", watched ? "replay" : "check", watched ? $t("시청하지 않음으로 표시") : $t("시청함으로 표시")),
    mi("wl", "later", inList("wl", v.id) ? $t("나중에 볼 동영상에서 삭제") : $t("나중에 볼 동영상에 저장")),
    mi("save", "save", $t("재생목록에 저장")),
    v.live || PUBLIC || INSTANCE_PUBLIC || (tv && !KEEP) ? "" : mi("dl", "download", $t(tv ? "오프라인 저장" : "오프라인 저장 (다운로드)")),
    tv ? "" : mi("share", "share", $t("공유")),
    PUBLIC || tv ? "" : mi("cast", "tv", $t("TV로 보내기")),
    "<hr>",
    ctx.cont ? mi("uncont", "trash", esc($t("이어서 보기에서 삭제"))) : "",
    ctx.hist ? mi("unhist", "trash", $t("시청 기록에서 삭제")) : "",
    ctx.pl ? mi("unpl", "trash", $t("재생목록에서 삭제")) : "",
    ctx.home ? mi("hide", "close", $t("관심 없음")) : "",
    v.authorId ? mi("chan", "account", $t("채널로 이동")) : "",
    v.authorId && !state.lib.subs[v.authorId] ? mi("block", "close", $t("채널 추천 안함")) : "",
  ].join("");
  const seq = popup(anchor, items, async (a) => {
    if (a === "queue") queue.add(v);
    if (a === "next") queue.next(v);
    if (a === "watched") await setWatched(v, !watched);
    if (a === "wl") setList("wl", v, !inList("wl", v.id));
    if (a === "save") saveDialog(v);
    if (a === "dl") downloadDialog(v);
    if (a === "share") shareDialog(v);
    if (a === "cast") import("./cast.js").then((m) => m.castTo(v, anchor));
    if (a === "chan") navigate(`/channel/${v.authorId}`);
    if (a === "hide") {
      hideVideos([v.id]);
      dropCard(anchor.closest(".card"));
      toast($t("동영상이 삭제됨"), $t("실행취소"), () => { hideVideos([v.id], false); render(); });
    }
    if (a === "block") {
      blockChannel(v.authorId, v.author);
      ctx.onBlock?.(v.authorId);
      document.querySelectorAll(".card[data-vid]").forEach((c) => { if (c.querySelector(`a.by[href="/channel/${CSS.escape(v.authorId)}"]`)) dropCard(c); });
      toast($t("이 채널 영상은 이제 보이지 않아요"), $t("실행취소"), () => { blockChannel(v.authorId, v.author, false); render(); });
    }
    if (a === "uncont") await forgetPos(v.id);
    if (a === "unhist") {
      await lib("hist/del", { method: "POST", body: { id: v.id } }).catch(() => { });
      clearWatchedCache(v.id);
      dropCard(anchor.closest(".card"));
      toast($t("시청 기록에서 삭제됨"));
    }
    if (a === "unpl") {
      await setList(ctx.pl, v, false);
    }
  });
  if (!v.live && !hasPos(v.id)) {
    ensurePos(v.id).then(() => {
      const next = isWatched(v.id, inHist);
      if (next !== watched && syncWatchedMenuItem(seq, next)) watched = next;
    });
  }
}

// ---------------------------------------------------------------- dialogs
export function dialog(html, { cls = "", onClose } = {}) {
  const m = $("#modal");
  m.dismiss?.();   // one dialog at a time: the open one closes first (its onClose runs, a confirmation answers false)
  m.innerHTML = `<div class="dlg ${cls}" role="dialog">${html}</div>`;
  m.className = "show";
  const box = m.firstElementChild;
  let open = true;
  // once only, and it clears #modal only while this dialog is the one in it (a late close of an old one leaves a newer one alone)
  const close = () => {
    if (!open) return;
    open = false;
    removeEventListener("keydown", esc_);
    if (m.firstElementChild === box) { m.className = ""; m.innerHTML = ""; m.dismiss = null; }
    onClose?.();
  };
  m.dismiss = close;   // for closing it from elsewhere (TV Back) the same way
  const esc_ = (e) => { if (e.key === "Escape") close(); };
  addEventListener("keydown", esc_);
  m.onclick = (e) => { if (e.target === m || e.target.closest("[data-close]")) close(); };
  return { box, close };
}

/** a line of text from the viewer: the browser's own box, on a TV (whose app may have none) one of ours; "" when left */
export function askText(title, value = "") {
  if (!document.documentElement.classList.contains("tv")) return Promise.resolve(prompt(title, value) || "");
  return new Promise((resolve) => {
    let out = "";
    const opener = document.activeElement;
    const { box, close } = dialog(`<div class="dh"><b>${esc(title)}</b><button data-close>${icon("close")}</button></div>
      <form class="asktext"><input maxlength="150" value="${esc(value)}" aria-label="${esc(title)}"><button class="pill">${esc($t("저장"))}</button></form>`,
    { cls: "narrow", onClose: () => { if (opener?.isConnected) opener.focus({ preventScroll: true }); resolve(out); } });
    $("form", box).onsubmit = (e) => { e.preventDefault(); out = $("input", box).value; close(); };
    setTimeout(() => $("input", box).focus(), 50);
  });
}
/** a yes/no question in the app's own dialog instead of the browser's confirm(), styled like YouTube's
    "Unsubscribe from …?": the question, then Cancel and the action (in blue) on the right. Resolves true only
    for the action; Cancel, Escape and a click outside resolve false */
let askN = 0;
export function confirmDialog(text, action) {
  return new Promise((resolve) => {
    let yes = false;
    const back = document.activeElement, id = "ask-q" + ++askN;
    // Tab and Shift+Tab stay on the two buttons, as with confirm(): the page behind can't be reached until it's answered
    const trap = (e) => {
      if (e.key !== "Tab") return;
      const bs = [...box.querySelectorAll("button")], i = bs.indexOf(document.activeElement);
      e.preventDefault();
      bs[(i < 0 ? 0 : i + (e.shiftKey ? bs.length - 1 : 1)) % bs.length].focus();
    };
    const { box, close } = dialog(`<p class="ask-q" id="${id}">${esc(text)}</p>
      <div class="ask-b"><button class="ask-no" data-close>${esc($t("취소"))}</button><button class="ask-yes">${esc(action)}</button></div>`,
    { cls: "ask", onClose: () => { removeEventListener("keydown", trap, true); if (back?.isConnected) back.focus?.(); resolve(yes); } });   // focus back where it was
    addEventListener("keydown", trap, true);
    box.setAttribute("aria-modal", "true");
    box.setAttribute("aria-labelledby", id);   // the question names the dialog
    const ok = box.querySelector(".ask-yes");
    ok.onclick = () => { yes = true; close(); };
    ok.focus();   // Enter answers, as with confirm()
  });
}

export function shareDialog(v) {
  const t = player.info?.videoId === v.id ? Math.floor(player.video.currentTime) : 0;
  const base = `${location.origin}/watch?v=${v.id}`;
  const { box, close } = dialog(`
    <div class="dh"><b>${$t("공유")}</b><button data-close>${icon("close")}</button></div>
    <div class="share-row">
      ${navigator.share ? `<button class="sh-btn" data-s="sys">${icon("share")}<span>${$t("기기 공유")}</span></button>` : ""}
      <button class="sh-btn" data-s="yt">${icon("open")}<span>${$t("YouTube 링크")}</span></button>
    </div>
    <div class="share-link"><input readonly value="${esc(base)}"><button class="pill blue" data-s="copy">${$t("복사")}</button></div>
    ${t ? `<label class="chk"><input type="checkbox" class="st"> ${$t("시작 시간 {0}", fmtTime(t))}</label>` : ""}`);
  const inp = box.querySelector(".share-link input");
  const st = box.querySelector(".st");
  const url = () => (st && st.checked ? `${base}&t=${t}` : base);
  if (st) st.onchange = () => (inp.value = url());
  box.onclick = async (e) => {
    const s = e.target.closest("[data-s]")?.dataset.s;
    if (s === "copy") { copy(url()); close(); }
    if (s === "yt") { copy(`https://youtu.be/${v.id}${st && st.checked ? "?t=" + t : ""}`); close(); }
    if (s === "sys") { try { await navigator.share({ title: v.title, url: url() }); } catch { } close(); }
  };
}

export async function saveDialog(v) {
  await state.libReady;
  const pls = Object.entries(state.lib.playlists).sort((a, b) => (b[1].updated || 0) - (a[1].updated || 0));
  const row = (list, label, on) => `<label class="chk"><input type="checkbox" data-l="${esc(list)}" ${on ? "checked" : ""}> ${esc(label)}</label>`;
  const { box, close } = dialog(`
    <div class="dh"><b>${$t("동영상 저장...")}</b><button data-close>${icon("close")}</button></div>
    <div class="savelist">${row("wl", $t("나중에 볼 동영상"), inList("wl", v.id))}${pls.map(([id, p]) => row(id, p.title, (p.ids || []).includes(v.id))).join("")}</div>
    <div class="newpl"><button class="ghost add">${$t("{0} 새 재생목록 만들기", icon("add"))}</button>
      <div class="newform" hidden><input maxlength="150" placeholder="${$t("이름 입력...")}"><button class="pill blue mk">${$t("만들기")}</button></div></div>`, { cls: "narrow" });
  box.querySelectorAll("input[data-l]").forEach((c) => (c.onchange = () => setList(c.dataset.l, v, c.checked)));
  box.querySelector(".add").onclick = () => { box.querySelector(".newform").hidden = false; box.querySelector(".add").hidden = true; box.querySelector(".newform input").focus(); };
  const mk = async () => {
    const title = box.querySelector(".newform input").value.trim();
    if (!title) return;
    try {
      const r = await lib("pl/new", { method: "POST", body: { title, video: metaOf(v) } });
      state.lib.playlists[r.id] = r.playlist;
      toast(`${$t("{0}에 저장됨", title)}`);
      close();
    } catch (e) { toast(e.message); }
  };
  box.querySelector(".mk").onclick = mk;
  box.querySelector(".newform input").onkeydown = (e) => { if (e.key === "Enter") mk(); };
}

export async function downloadDialog(v) {
  const { box, close } = dialog(`<div class="dh"><b>${$t("오프라인 저장")}</b><button data-close>${icon("close")}</button></div><div class="dlbody"><div class="spinner"></div></div>`, { cls: "narrow dl" });
  let info;
  try { info = await api(`/api/v1/videos/${v.id}`, { ttl: 600000 }); } catch (e) { box.querySelector(".dlbody").textContent = e.message; return; }
  const name = (info.title || v.id).replace(/[\/:*?"<>|]+/g, " ").slice(0, 120);
  const af = info.adaptiveFormats || [];
  const audAll = af.filter((f) => /^audio/.test(f.type));
  // "stable volume" (drc) copies are left out, as the player does
  const aud = audAll.filter((f) => !atrack(f).drc).length ? audAll.filter((f) => !atrack(f).drc) : audAll;
  const best = (list) => list.sort((a, b) => b.bitrate - a.bitrate)[0];
  // the audio tracks (original, dubs, audio description): one per language and role, the original first
  const tracks = [];
  for (const f of aud) { const t = atrack(f); if (!tracks.some((x) => x.id === t.id)) tracks.push(t); }
  for (const t of tracks) t.label = (t.lang ? audioName({ lang: t.lang, orig: t.orig, desc: t.kind === "descriptive" }) : t.name || $t("오디오")) + (t.kind === "dubbed-auto" ? ` (${$t("자동 더빙")})` : "");
  tracks.sort((a, b) => b.orig - a.orig || (a.kind === "descriptive") - (b.kind === "descriptive") || a.label.localeCompare(b.label, LOCALE));
  const caps = info.liveNow ? [] : (info.captions || []);
  const vids = af.filter((f) => /^video/.test(f.type) && f.clen);
  const heights = [...new Set(vids.map((f) => parseInt(f.qualityLabel || f.resolution) || 0))].filter(Boolean).sort((a, b) => b - a);
  const mb = (n) => (n >= 1073741824 ? (n / 1073741824).toFixed(2) + " GB" : (n / 1048576).toFixed(0) + " MB");
  const body = box.querySelector(".dlbody");
  let tr = tracks[0], hd = [], direct = [];
  const picks = (tracks.length > 1 ? `<label>${$t("오디오 트랙")}<select class="dl-at">${tracks.map((t, i) => `<option value="${i}">${esc(t.label)}</option>`).join("")}</select></label>` : "") +
    (caps.length ? `<label>${$t("자막")}<select class="dl-cc"><option value="">${$t("넣지 않음")}</option>${caps.map((c, i) => `<option value="${i}">${esc(c.label)}</option>`).join("")}</select></label>` : "");
  const tv = document.documentElement.classList.contains("tv");      // a TV has nowhere to put a file: the server keeps it
  const keepBox = KEEP && !PUBLIC ? `<label class="dlkeep"><input type="checkbox" class="dl-keep"${tv ? " checked disabled" : ""}>${esc($t("서버에 보관 (모든 기기에서 서버 파일로 재생)"))}</label>` : "";
  body.innerHTML = (picks ? `<div class="dlpick">${picks}</div>` : "") + keepBox + `<div class="dlopts"></div>` +
    `<div class="dlprog" hidden><div class="dlbar"><i></i></div><div class="dltxt"></div></div>` +
    `<p class="hint">${$t("영상과 소리를 서버가 받아서 한 파일로 합친 다음 내려줘요. 창을 닫아도 서버에서 계속 준비하고, 다 되면 알려줘요.")}</p>`;
  const opts = body.querySelector(".dlopts");
  const draw = () => {
    const mine = aud.filter((f) => !tr || atrack(f).id === tr.id);
    const m4a = best(mine.filter((f) => /mp4/.test(f.type)));
    const opus = best(mine.filter((f) => /webm/.test(f.type)));
    // one per quality: H.264 (MP4) plays everywhere -> else AV1 (MP4) -> else VP9 (WebM)
    hd = [];
    for (const h of heights) {
      const at = vids.filter((f) => (parseInt(f.qualityLabel || f.resolution) || 0) === h);
      const pick = (re) => at.filter((f) => re.test(f.type)).sort((a, b) => (+b.fps || 0) - (+a.fps || 0) || b.bitrate - a.bitrate)[0];
      const f = pick(/avc1/) || pick(/av01/) || pick(/vp9|vp09/);
      if (!f) continue;
      const webm = /webm/.test(f.type);
      const a = webm ? opus : m4a;
      if (!a) continue;
      const codec = /avc1/.test(f.type) ? $t("H.264 · 어디서나 재생") : /av01/.test(f.type) ? $t("AV1 · 최신 기기") : $t("VP9 · 컴퓨터/안드로이드");
      hd.push({ v: f.itag, a: a.itag, ext: webm ? "webm" : "mp4", label: `${f.qualityLabel || h + "p"}`, sub: codec, size: (+f.clen || 0) + (+a.clen || 0), h });
    }
    direct = [];
    if (m4a && !tv) direct.push({ itag: m4a.itag, label: `${$t("음악만 · M4A {0}kbps", Math.round(m4a.bitrate / 1000))}`, ext: "m4a", size: m4a.clen });
    if (opus && !tv) direct.push({ itag: opus.itag, label: `${$t("음악만 · Opus {0}kbps", Math.round(opus.bitrate / 1000))}`, ext: "webm", size: opus.clen });
    // the original sound comes straight from YouTube; another track has to be picked out by the server
    opts.innerHTML =
      (hd.length ? `<div class="dlsec">${$t("동영상 (소리 포함)")}</div>` + hd.map((o, i) =>
        `<button class="dlopt" data-i="${i}">${icon("download")}<span><b>${esc(o.label)}</b> <small>${esc(o.sub)}</small></span><em>${mb(o.size)}</em></button>`).join("") : "") +
      (direct.length ? `<div class="dlsec">${$t("음악")}</div>` + direct.map((o, i) => !tr || tr.orig
        ? `<a class="dlopt" href="/latest_version?id=${esc(v.id)}&itag=${o.itag}&local=true&title=${encodeURIComponent(name + "." + o.ext)}" download="${esc(name + "." + o.ext)}">${icon("audio")}<span>${esc(o.label)}</span>${o.size ? `<em>${mb(+o.size)}</em>` : ""}</a>`
        : `<button class="dlopt" data-m="${i}">${icon("audio")}<span>${esc(o.label)}</span>${o.size ? `<em>${mb(+o.size)}</em>` : ""}</button>`).join("") : "");
    opts.querySelectorAll("a.dlopt").forEach((a) => (a.onclick = () => { toast($t("다운로드를 시작했어요")); setTimeout(close, 300); }));
  };
  const btns = () => box.querySelectorAll("button.dlopt, .dlpick select");
  opts.addEventListener("click", async (e) => {
    const b = e.target.closest("button.dlopt");
    if (!b) return;
    const cc = caps[box.querySelector(".dl-cc")?.value ?? ""];
    const o = b.dataset.i != null ? hd[+b.dataset.i] : { ...direct[+b.dataset.m], v: "", a: direct[+b.dataset.m].itag, label: "" };
    const what = [o.label, tr && !tr.orig ? tr.label : "", o.v && cc ? cc.label : ""].filter(Boolean).join(", ");
    const keep = !!(o.v && box.querySelector(".dl-keep")?.checked);
    btns().forEach((x) => (x.disabled = true));
    try {
      const r = await api("/api/p/yt/dl", { method: "POST", body: {
        id: v.id, v: o.v, a: o.a, ext: o.ext, name: what ? `${name} (${what})` : name,
        at: tr && !tr.orig ? tr.id : "", al: tr?.lang || "", sub: o.v && cc ? cc.label : "", sl: o.v && cc ? cc.language_code : "",
        ...(keep ? { keep: true, meta: { title: info.title, author: info.author, authorId: info.authorId, len: info.lengthSeconds, height: o.h } } : {}) } });
      watchDl(r.job, box, keep);
    } catch (err) { toast(err.message); btns().forEach((x) => (x.disabled = false)); }
  });
  box.querySelector(".dl-at")?.addEventListener("change", (e) => { tr = tracks[+e.target.value]; draw(); });
  draw();
}
// an audio stream's track, as the server reads it (_atrack): from audioTrack, else from the address's xtags
// (acont=dubbed:lang=ko, drc=1 = stable volume, vb=1 = voice boost)
export function atrack(f) {
  const x = {};
  try { for (const p of (new URL(f.url, location.href).searchParams.get("xtags") || "").split(":")) { const i = p.indexOf("="); if (i > 0) x[p.slice(0, i)] = p.slice(i + 1); } } catch { }
  const t = f.audioTrack || {};
  const lang = x.lang || (t.id || "").split(".")[0];
  const kind = x.acont || (t.isDefault ? "original" : Object.keys(t).length ? "dubbed" : "");
  return { id: t.id || (lang ? `${lang}.${kind}` : ""), lang, kind, orig: kind === "original" || !!t.isDefault || !lang, drc: x.drc === "1" || x.vb === "1", name: t.displayName || "" };
}
// downloads the server is still getting, shown in a small bar at the bottom once their dialog is closed
const dlJobs = new Map();
function dlPill() {
  let p = $("#dlpill");
  const open = [...dlJobs.values()].filter((j) => !j.box.isConnected);
  if (!open.length) { p?.remove(); return; }
  if (!p) {
    p = el(`<div id="dlpill" role="status"></div>`);
    p.onclick = () => { const k = [...dlJobs.values()].pop(); if (k?.keep) navigate("/feed/saved"); };
    document.body.append(p);
  }
  const j = open[open.length - 1];
  p.innerHTML = `${icon("download", "sm")}<span dir="auto">${esc(j.name)}</span><b>${j.text}</b>${open.length > 1 ? `<i>+${open.length - 1}</i>` : ""}<em style="width:${j.pct}%"></em>`;
}
// follow the server job and download the file when it is done (keeps going if the dialog is closed)
function watchDl(job, box, keep) {
  const prog = box.querySelector(".dlprog");
  prog.hidden = false;
  const tick = async () => {
    let s;
    try { s = await api(`/api/p/yt/dl?job=${job}`, { quiet: true }); } catch { return setTimeout(tick, 3000); }
    const text = s.status === "merge" ? $t("영상과 소리를 합치는 중...") : s.status === "done" ? (keep ? $t("서버에 보관했어요") : $t("완료! 저장을 시작해요")) : s.status === "error" ? $tMsg(s.err) : `${$t("서버가 받는 중 {0}%", Math.floor(s.pct))}`;
    if (box.isConnected) {
      box.querySelector(".dlbar i").style.width = s.pct + "%";
      box.querySelector(".dltxt").textContent = text;
    }
    if (s.status === "done" || s.status === "error") dlJobs.delete(job);
    else dlJobs.set(job, { box, keep, name: s.name || "", pct: Math.floor(s.pct || 0), text: s.status === "merge" ? text : Math.floor(s.pct || 0) + "%" });
    dlPill();
    if (s.status === "error") { toast($t("저장 실패: ") + $tMsg(s.err || "")); return; }
    if (s.status === "done" && s.warn) toast($tMsg(s.warn));
    if (s.status !== "done") return setTimeout(tick, 1500);
    if (keep) {
      kept(true);
      if (!s.warn) toast($t("서버에 보관했어요"), $t("보기"), () => navigate("/feed/saved"), 8000);
      if (box.isConnected) setTimeout(() => $("#modal").className === "show" && box.isConnected && ($("#modal").className = ""), 800);
      return;
    }
    const a = el(`<a href="/api/p/yt/dl/file?job=${job}" download="${esc(s.name)}" hidden></a>`);
    document.body.append(a);
    a.click();
    a.remove();
    toast(`${$t("{0} 저장 시작", s.name)}`, $t("다시 받기"), () => { location.href = `/api/p/yt/dl/file?job=${job}`; }, 10000);
    if (box.isConnected) setTimeout(() => $("#modal").className === "show" && box.isConnected && ($("#modal").className = ""), 800);
  };
  tick();
}

export function keysDialog() {
  const k = [
    [$t("k / 스페이스"), $t("재생 / 일시중지")], ["j / l", $t("10초 뒤로 / 앞으로")], ["← / →", $t("5초 뒤로 / 앞으로")],
    ["↑ / ↓", $t("볼륨 5% 올리기 / 내리기")], ["m", $t("음소거")], ["f", $t("전체 화면")], ["t", $t("영화관 모드")], ["i", $t("미니 플레이어")],
    ["c", $t("자막 켜기 / 끄기")], ["0 … 9", $t("영상의 0% … 90% 지점으로")], [", / .", $t("(일시중지 중) 한 프레임 뒤 / 앞")],
    ["< / >", $t("재생 속도 느리게 / 빠르게")], ["Shift + N / P", $t("다음 / 이전 동영상")], [`${/Mac/.test(navigator.platform) ? "⌥" : "Ctrl"} + → / ←`, $t("다음 / 이전 챕터")], ["Home / End", $t("처음 / 끝으로")], ["/", $t("검색창으로")], ["?", $t("이 단축키 목록")],
  ];
  // right to left each key gets its own left-to-right box, in reading order like the words next to it: in one
  // right-to-left run "< / >" would be mirrored, the key for slower shown as ">"
  const kbd = (a) => document.documentElement.dir === "rtl" ? a.split(" / ").map((x) => `<kbd dir="ltr">${esc(x)}</kbd>`).join(" / ") : `<kbd>${esc(a)}</kbd>`;
  dialog(`<div class="dh"><b>${$t("단축키")}</b><button data-close>${icon("close")}</button></div><table class="keys">${k.map(([a, b]) => `<tr><td>${kbd(a)}</td><td>${esc(b)}</td></tr>`).join("")}</table>`);
}

// ---------------------------------------------------------------- side menu
export function renderGuideSubs() {
  const box = $("#guide .g-subs");
  if (!box) return;
  const subs = Object.entries(state.lib.subs).sort((a, b) => a[1].name.localeCompare(b[1].name, LANG));
  const show = box.dataset.all ? subs : subs.slice(0, 7);
  box.innerHTML = subs.length
    ? show.map(([id, s]) => `<a href="/channel/${esc(id)}" data-nav class="gi">${avatar(s.thumb, "xs")}<span dir="auto">${esc(s.name)}</span></a>`).join("") +
    (subs.length > 7 ? `<button class="gi more">${icon(box.dataset.all ? "expand" : "expand")}<span>${box.dataset.all ? $t("간략히 보기") : `${$t("{0}개 더보기", subs.length - 7)}`}</span></button>` : "")
    : `<div class="g-empty">${$t("구독한 채널이 여기에 나와요")}</div>`;
  const m = box.querySelector(".more");
  if (m) m.onclick = () => { if (box.dataset.all) delete box.dataset.all; else box.dataset.all = "1"; renderGuideSubs(); };
}

// ---------------------------------------------------------------- router
let renderSeq = 0;
export function navigate(url, { replace = false } = {}) {
  const u = new URL(url, location.origin);
  if (u.origin !== location.origin) { open(url, "_blank", "noopener"); return; }
  saveScroll();
  // what takes the place of the first page is the first page: there is none of the app before it to go back to
  const st = { k: replace && history.state?.k === "first" ? "first" : Math.random().toString(36).slice(2) };
  if (replace) history.replaceState(st, "", u.pathname + u.search + u.hash);
  else history.pushState(st, "", u.pathname + u.search + u.hash);
  render();
}
function saveScroll() {
  const k = history.state?.k;
  if (k) { const m = JSON.parse(sessionStorage.getItem("yt.scroll") || "{}"); m[k] = scrollY; sessionStorage.setItem("yt.scroll", JSON.stringify(m)); }
}
export { saveScroll };
function restoreScroll() {
  const k = history.state?.k;
  const m = JSON.parse(sessionStorage.getItem("yt.scroll") || "{}");
  if (k && m[k] != null) { const y = m[k]; requestAnimationFrame(() => scrollTo(0, y)); setTimeout(() => scrollTo(0, y), 300); }
}
export async function render() {
  const seq = ++renderSeq;
  while (pageCleanup.length) try { pageCleanup.pop()(); } catch { }
  closePopup();
  const path = location.pathname;
  const page = $("#page");
  for (const [re, fn, opt] of routes) {
    const m = path.match(re);
    if (!m) continue;
    state.route = opt?.name || "";
    document.body.dataset.route = state.route;
    $$("#guide .gi, #mguide a, #bnav a").forEach((a) => a.classList.toggle("act", a.dataset.r === state.route));
    page.innerHTML = "";
    document.title = siteName();            // a page with a name of its own (a video, music) sets it again
    page.classList.remove("enter");         // restart the "rise in" of the new page (app.css: Motion)
    void page.offsetWidth;
    page.classList.add("enter");
    const restoring = _restore;
    _restore = false;
    if (!restoring) scrollTo(0, 0);
    try { await fn(page, m, () => seq === renderSeq, restoring); }   // restoring: back (or forward) to it
    catch (e) {
      console.error(e);
      if (seq === renderSeq) page.innerHTML = `<div class="empty">${icon("info")}<p>${esc(e instanceof TypeError ? $t("서버에 연결할 수 없어요. 네트워크를 확인하고 다시 시도하세요") : e.message || $t("문제가 생겼어요"))}</p><button class="pill again">${esc($t("다시 시도"))}</button></div>`;
      // only this page again: without the server a reload would leave nothing at all
      if (seq === renderSeq) $(".again", page).onclick = () => render();
    }
    if (restoring && seq === renderSeq) restoreScroll();
    if (seq === renderSeq) dispatchEvent(new CustomEvent("routed"));
    return;
  }
  document.title = siteName();
  page.innerHTML = `<div class="empty">${icon("info")}<p>${$t("페이지를 찾을 수 없어요")}</p><a class="pill" href="/" data-nav>${$t("홈으로")}</a></div>`;
}
// restore the old scroll position only when going back
let _restore = false;
export const markRestore = () => (_restore = true);

// the thin bar along the very top while a page loads again in place, as on YouTube. It lies over the page, so
// nothing moves down. Returns done(), which fills it and fades it out
let barT = 0;
export function topBar() {
  let b = $("#topbar");
  if (!b) { b = el(`<div id="topbar" aria-hidden="true"></div>`); document.body.append(b); }
  clearTimeout(barT);
  b.className = "";
  void b.offsetWidth;   // start again from empty
  b.className = "run";
  return () => { b.className = "done"; barT = setTimeout(() => { b.className = ""; }, 600); };
}

/** the current page made again, in place: the old page stays on screen (under the top bar) while the new one is
    built out of sight, then replaces it at once. A page that fills parts in after it returns can return
    { settled } (a promise) to be waited for, up to 8s, so those parts don't push the page down afterwards */
let refreshing = 0;   // the render number of the refresh under way (a navigation since then ends it)
export async function refresh() {
  const page = $("#page");
  const r = routes.find(([re]) => re.test(location.pathname));
  if (!r || !page || (refreshing && refreshing === renderSeq)) return;
  const seq = refreshing = ++renderSeq, alive = () => seq === renderSeq;
  const done = topBar();
  const old = pageCleanup.splice(0);   // the old page's, run when it goes
  // in the page's flow (same width, same styles) but with no height and hidden
  const next = el(`<div style="height:0;overflow:hidden;visibility:hidden" aria-hidden="true"></div>`);
  page.append(next);
  let ok = true;
  try {
    const res = await r[1](next, location.pathname.match(r[0]), alive);
    if (res?.settled && alive()) await Promise.race([res.settled, new Promise((go) => setTimeout(go, 8000))]);
  } catch (e) { ok = false; if (alive()) console.error(e); }
  if (refreshing === seq) refreshing = 0;
  if (alive() || !refreshing) done();   // a newer refresh keeps its bar running
  const run = (fs) => { for (const f of fs) try { f(); } catch { } };
  if (!alive()) { next.remove(); run(old); return; }   // left the page meanwhile (render() ran the new page's)
  if (!ok) {   // it failed: keep the page that works
    run(pageCleanup.splice(0));
    next.remove();
    pageCleanup.push(...old);
    return;
  }
  run(old);
  page.classList.remove("enter");   // no "rise in": the new page simply takes the old one's place
  page.replaceChildren(...next.childNodes);
  dispatchEvent(new CustomEvent("routed"));
}

// ---------------------------------------------------------------- prefetch / moving thumbnails
// When a finger touches a card or the mouse rests on it, fetch the video info early -> it opens instantly.
// Hovering flips through storyboard frames (like YouTube's moving previews).
export const videoInfo = (id) => api(`/api/v1/videos/${id}`, { ttl: 300000 });
// the streams and the title without the related videos (the server doesn't wait for YouTube's watch page):
// the player starts on this while the full answer is still coming
export const videoInfoFast = (id) => api(`/api/v1/videos/${id}?fast=1`, { ttl: 60000 });
const prefetched = new Set();
export function prefetch(id) {
  if (!id || prefetched.has(id)) return;
  if (prefetched.size > 500) prefetched.clear();
  prefetched.add(id);
  videoInfo(id).catch(() => prefetched.delete(id));
}
function sbOf(info) {
  const s = (info.storyboards || []).filter((x) => x.templateUrl).sort((a, b) => b.width - a.width)[0];
  return s ? { ...s, tpl: s.templateUrl.replace(/^https?:\/\/i\.ytimg\.com\/sb\//, "/sb/i/") } : null;
}
let hovT = null;
async function hoverPreview(th, id) {
  let info;
  try { info = await videoInfo(id); } catch { return; }
  if (!th.dataset.hov || info.liveNow) return;
  const sb = sbOf(info);
  if (!sb || !sb.count) return;
  if (th._sbT) return;          // already showing (two hovers in quick succession both got here)
  const box = el(`<div class="sbprev"></div>`);
  th.append(box);
  const per = sb.storyboardWidth * sb.storyboardHeight, W = th.clientWidth, H = (W * sb.height) / sb.width;
  let k = 0;
  const show = () => {
    const i = Math.min(sb.count - 1, Math.floor(((k % 16) + 1) * sb.count / 17));
    const sheet = Math.floor(i / per), p = i % per;
    box.style.cssText = `background-image:url("${sb.tpl.replace("$M", sheet)}");background-size:${sb.storyboardWidth * W}px ${sb.storyboardHeight * H}px;` +
      `background-position:-${(p % sb.storyboardWidth) * W}px -${Math.floor(p / sb.storyboardWidth) * H}px;height:${H}px;top:${(th.clientHeight - H) / 2}px`;
    k++;
  };
  show();
  th._sbT = setInterval(show, 700);
}
export function initCardHover() {
  document.addEventListener("pointerover", (e) => {
    const th = e.target.closest(".card .th");
    if (!th || th.dataset.hov || e.pointerType !== "mouse") return;
    const id = th.closest("[data-vid]")?.dataset.vid;
    if (!id) return;
    th.dataset.hov = "1";
    clearTimeout(hovT);
    hovT = setTimeout(() => { prefetch(id); if (!th.closest(".short,.pl")) hoverPreview(th, id); }, 450);
  });
  document.addEventListener("pointerout", (e) => {
    const th = e.target.closest(".card .th");
    if (!th || th.contains(e.relatedTarget)) return;
    delete th.dataset.hov;
    clearTimeout(hovT);
    clearInterval(th._sbT);
    th._sbT = 0;
    th.querySelectorAll(".sbprev").forEach((b) => b.remove());
  });
  document.addEventListener("touchstart", (e) => {
    const c = e.target.closest("[data-vid]");
    if (c) prefetch(c.dataset.vid);
  }, { passive: true });
  // the video is asked for when the mouse rests on its card a moment (anywhere on it, not only the picture),
  // and at the latest when the button goes down: a click comes about 100 ms after that
  let restT = 0, restOn = null;
  document.addEventListener("pointerover", (e) => {
    if (e.pointerType !== "mouse") return;
    const c = e.target.closest("[data-vid]");
    if (!c || c === restOn) return;
    restOn = c;
    clearTimeout(restT);
    restT = setTimeout(() => prefetch(c.dataset.vid), 120);
  });
  document.addEventListener("pointerdown", (e) => {
    const c = e.target.closest("[data-vid]");
    if (c) prefetch(c.dataset.vid);
  }, { capture: true, passive: true });
}
