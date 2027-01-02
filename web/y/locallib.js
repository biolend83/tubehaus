// The library (subscriptions, history, resume points, playlists) kept in this browser.
// Used on public instances (HT_PUBLIC_MODE=1), where the server keeps nothing about its
// visitors. Same paths and answers as the server's /api/p/yt/* so the rest of the app
// doesn't need to know which one it talks to.
import { resolveWatchedLength, mergeHistoryMeta } from "./watched.js";

const KEY = "yt.library";
const VID = /^[\w-]{11}$/, UCID = /^UC[\w-]{22}$/, PLID = /^HP[0-9a-f]{16}$/;
// only our own playlist IDs ever index the playlists object (no "__proto__" and friends)
const plOf = (d, id) => (PLID.test(String(id)) && Object.hasOwn(d.playlists, id) ? d.playlists[id] : null);
const now = () => Math.floor(Date.now() / 1000);

function load() {
  let d = {};
  try { d = JSON.parse(localStorage.getItem(KEY) || "{}") || {}; } catch { }
  for (const [k, v] of [["subs", {}], ["hist", []], ["pos", {}], ["wl", []], ["likes", []], ["dislikes", []], ["playlists", {}], ["groups", []]]) d[k] ??= v;
  return d;
}
function save(d) {
  try { localStorage.setItem(KEY, JSON.stringify(d)); }
  catch {
    // storage full: drop the oldest half of the history and try once more
    d.hist = d.hist.slice(0, Math.floor(d.hist.length / 2));
    localStorage.setItem(KEY, JSON.stringify(d));
  }
}

// same rules as the server's _yt_meta
export function meta(v) {
  v = v || {};
  const out = { id: String(v.id || "").slice(0, 11) };
  for (const k of ["title", "author", "authorId"]) out[k] = String(v[k] || "").slice(0, 300);
  for (const k of ["len", "published", "views"]) out[k] = Math.floor(+v[k] || 0);
  if (v.live) out.live = true;
  return VID.test(out.id) ? out : null;
}
const summary = (pl) => ({ title: pl.title || "", count: pl.items.length, first: pl.items[0]?.id || null, updated: pl.updated || 0, ids: pl.items.map((x) => x.id) });
// same rules as the server's _yt_groups (#171)
export function cleanGroups(raw) {
  const out = [], seen = new Set();
  for (const g of Array.isArray(raw) ? raw : []) {
    const name = String(g?.name || "").trim().slice(0, 100);
    if (!name || seen.has(name)) continue;
    seen.add(name);
    out.push({ name, channels: [...new Set((Array.isArray(g.channels) ? g.channels : []).filter((c) => UCID.test(String(c))))].slice(0, 5000) });
    if (out.length >= 100) break;
  }
  return out;
}
const fail = (status, error) => { const e = new Error(error); e.status = status; throw e; };

function delHist(d, vid) {
  d.hist = d.hist.filter((x) => x.id !== vid);
  delete d.pos[vid];
}

function trimPos(d) {
  const keys = Object.keys(d.pos);
  if (keys.length > 5000) keys.sort((a, c) => d.pos[a][2] - d.pos[c][2]).slice(0, keys.length - 5000).forEach((k) => delete d.pos[k]);
}

export function libGet() {
  const d = load();
  return { subs: d.subs, wl: d.wl, likes: d.likes, dislikes: d.dislikes, playlists: Object.fromEntries(Object.entries(d.playlists).map(([k, v]) => [k, summary(v)])), groups: d.groups };
}

export function libQuery(path, qs) {
  const d = load();
  if (path === "pos") {
    const ids = (qs.get("ids") || "").split(",").filter((i) => VID.test(i)).slice(0, 200);
    return Object.fromEntries(ids.filter((i) => d.pos[i]).map((i) => [i, d.pos[i].slice(0, 2)]));
  }
  if (path === "hist") {
    const n = Math.min(+qs.get("n") || 40, 200), o = +qs.get("o") || 0, q = (qs.get("q") || "").trim().toLowerCase();
    const h = d.hist.filter((x) => !q || `${x.title || ""} ${x.author || ""}`.toLowerCase().includes(q));
    return { items: h.slice(o, o + n), total: h.length };
  }
  if (path === "pl") return plOf(d, qs.get("id")) || fail(404, "Playlist not found");
  if (path === "rec") return {};      // recommendations learn on the server only
  return fail(404, "not found");
}

export function libPost(path, b) {
  const d = load(), t = now();
  const res = { ok: true };
  if (path === "pos") {
    const vid = String(b.id || "");
    if (!VID.test(vid)) fail(400, "bad id");
    d.pos[vid] = [Math.floor(+b.t || 0), Math.floor(+b.len || 0), t];
    trimPos(d);
    const m = b.meta ? meta(b.meta) : null, old = d.hist.find((h) => h.id === vid);
    if (m || old) d.hist = [mergeHistoryMeta(old, m, vid, t), ...d.hist.filter((x) => x.id !== vid)].slice(0, 3000);
  } else if (path === "sub") {
    const cid = String(b.id || "");
    if (!UCID.test(cid)) fail(400, "bad channel");
    if (b.on) d.subs[cid] = { name: String(b.name || cid).slice(0, 200), thumb: String(b.thumb || "").slice(0, 500), at: t };
    else delete d.subs[cid];
  } else if (path === "groups") {
    d.groups = cleanGroups(b.groups);
    res.groups = d.groups;
  } else if (path === "subs/import") {
    let added = 0;
    for (const x of (b.list || []).slice(0, 2000)) {
      const cid = String(x.id || "");
      if (UCID.test(cid) && !d.subs[cid]) { d.subs[cid] = { name: String(x.name || cid).slice(0, 200), thumb: String(x.thumb || "").slice(0, 500), at: t }; added++; }
    }
    res.added = added;
  } else if (path === "list") {
    const lst = String(b.list || ""), on = !!b.on, m = meta(b.video);
    if (!m) fail(400, "bad video");
    if (lst === "wl" || lst === "likes") {
      d[lst] = d[lst].filter((x) => x.id !== m.id);
      if (on) d[lst].unshift(m);
      d[lst] = d[lst].slice(0, 5000);
    } else if (lst === "dislikes") {
      d.dislikes = [...d.dislikes.filter((x) => x !== m.id), ...(on ? [m.id] : [])];
    } else if (plOf(d, lst)) {
      const pl = plOf(d, lst);
      pl.items = pl.items.filter((x) => x.id !== m.id);
      if (on) pl.items.push(m);
      pl.updated = t;
      res.playlist = summary(pl);
    } else fail(404, "Playlist not found");
  } else if (path === "pl/new") {
    const title = String(b.title || "").trim().slice(0, 150);
    if (!title) fail(400, "Please enter a name");
    const pid = "HP" + [...crypto.getRandomValues(new Uint8Array(8))].map((x) => x.toString(16).padStart(2, "0")).join("");
    const m = b.video ? meta(b.video) : null;
    d.playlists[pid] = { title, items: m ? [m] : [], updated: t };
    Object.assign(res, { id: pid, playlist: summary(d.playlists[pid]) });
  } else if (path === "pl/del") {
    if (plOf(d, b.id)) delete d.playlists[b.id];
  } else if (path === "pl/rename") {
    const pl = plOf(d, b.id) || fail(404, "Playlist not found");
    pl.title = String(b.title || pl.title).trim().slice(0, 150);
    pl.updated = t;
    res.playlist = summary(pl);
  } else if (path === "hist/del") {
    if (b.all) { d.hist = []; d.pos = {}; }
    else delHist(d, String(b.id || ""));
  } else if (path === "pos/del") {    // resume points only: the history stays
    if (b.all) d.pos = {};
    else if (Array.isArray(b.ids)) b.ids.forEach((id) => delete d.pos[String(id)]);
    else fail(400, "bad ids");
  } else if (path === "watched") {
    const vid = String(b.id || "");
    if (!VID.test(vid)) fail(400, "bad id");
    if (typeof b.watched !== "boolean") fail(400, "bad watched");
    if (b.watched) {
      const m = b.meta && typeof b.meta === "object" ? meta({ ...b.meta, id: vid }) : null;
      const oldHist = d.hist.find((h) => h.id === vid);
      const { len, posLen } = resolveWatchedLength(m, oldHist, d.pos[vid]);
      d.pos[vid] = [posLen, posLen, t];
      trimPos(d);
      const baseMeta = m || { id: vid, title: "", author: "", authorId: "", len, published: 0, views: 0 };
      const h = mergeHistoryMeta(oldHist, baseMeta, vid, t);
      if (len > 0 && !h.len) h.len = len;
      d.hist = [h, ...d.hist.filter((x) => x.id !== vid)].slice(0, 3000);
      Object.assign(res, { watched: true, pos: [posLen, posLen] });
    } else {
      delHist(d, vid);
      Object.assign(res, { watched: false, pos: null });
    }
  } else if (path === "shorts/sig" || path === "shorts/reset" || path === "rec" || path === "rec/sig" || path === "rec/reset") {
    return res;                       // no learning on public instances
  } else fail(404, "not found");
  save(d);
  return res;
}

// an import parsed by the server (dry run), merged here like the server would
export function libMerge(p) {
  const d = load(), t = now();
  const n = { format: p.format, subs: 0, hist: 0, playlists: 0, wl: 0, likes: 0 };
  for (const [cid, s] of Object.entries(p.subs || {})) if (!d.subs[cid]) { d.subs[cid] = { ...s, at: t }; n.subs++; }
  const have = new Set(d.hist.map((h) => h.id));
  const fresh = (p.hist || []).filter((h) => !have.has(h.id));
  if (fresh.length) {
    const add = new Map(fresh.map((h) => [h.id, { ...h, at: h.at || t }]));
    d.hist = [...d.hist, ...add.values()].sort((a, c) => (c.at || 0) - (a.at || 0)).slice(0, 3000);
    n.hist = add.size;
  }
  for (const lst of ["wl", "likes"]) {
    const ids = new Set(d[lst].map((x) => x.id));
    const before = d[lst].length;
    d[lst] = [...d[lst], ...(p[lst] || []).filter((m) => !ids.has(m.id) && ids.add(m.id))].slice(0, 5000);
    n[lst] = Math.max(0, d[lst].length - before);   // the new ones that fit
  }
  d.dislikes = [...new Set([...d.dislikes, ...(p.dislikes || [])])];
  for (const [k, v] of Object.entries(p.pos || {})) if (!d.pos[k] || d.pos[k][2] < v[2]) d.pos[k] = v;
  for (const g of cleanGroups(p.groups)) {
    const old = d.groups.find((x) => x.name === g.name);
    if (old) old.channels = [...new Set([...old.channels, ...g.channels])];
    else d.groups.push(g);
  }
  d.groups = cleanGroups(d.groups);
  // as on the server: a video once per playlist (#499); a playlist already here, or one with the same name (#497),
  // gets the videos it didn't have; anything else is a new playlist
  const uniq = (items) => { const seen = new Set(); return items.filter((x) => !seen.has(x.id) && seen.add(x.id)); };
  const byTitle = new Map();
  for (const [k, have] of Object.entries(d.playlists)) {
    const t0 = have.title || "Imported";
    if (!byTitle.has(t0)) byTitle.set(t0, k);
  }
  for (const pl of p.playlists || []) {
    const items = uniq(pl.items || []);
    if (!items.length) continue;
    const title = pl.title || "Imported";
    const pid = PLID.test(pl.id || "") ? pl.id : null;
    const into = pid && Object.hasOwn(d.playlists, pid) ? pid : byTitle.get(title);
    if (into) {
      const have = d.playlists[into], ids = new Set(have.items.map((x) => x.id));
      const add = items.filter((x) => !ids.has(x.id));
      if (add.length) { have.items = uniq(have.items.concat(add)).slice(0, 5000); have.updated = t; }
      continue;
    }
    const id = pid || "HP" + [...crypto.getRandomValues(new Uint8Array(8))].map((x) => x.toString(16).padStart(2, "0")).join("");
    d.playlists[id] = { title, items: items.slice(0, 5000), updated: t };
    if (!byTitle.has(title)) byTitle.set(title, id);
    n.playlists++;
  }
  save(d);
  return n;
}

// an import's videos that came as bare IDs, once each, in the server's order (ytlib_import: history, Watch later,
// liked videos, playlists), so a list's first ones get titles
export function untitledOf(p) {
  const every = [...(p.hist || []), ...(p.wl || []), ...(p.likes || []), ...(p.playlists || []).flatMap((pl) => pl.items || [])];
  return [...new Set(every.filter((x) => x && !x.title).map((x) => x.id))];
}
// their titles once looked up ({id: meta}), into every place that has none yet (as the server's _yt_import_fill).
// Only nice to have: when the browser's storage is full the library stays as it was (save() would give up half the
// history to make room); false then
export function libFillTitles(got) {
  const d = load();
  for (const lst of [d.hist, d.wl, d.likes, ...Object.values(d.playlists).map((pl) => pl.items)])
    lst.forEach((x, i) => {
      if (Object.hasOwn(got, x.id) && !x.title) lst[i] = { ...x, ...Object.fromEntries(Object.entries(got[x.id]).filter(([, v]) => v)) };
    });
  try { localStorage.setItem(KEY, JSON.stringify(d)); return true; } catch { return false; }
}

export const libAll = () => load();

// ---------------------------------------------------------------- from this browser into an account
const MUSIC = ["recent", "likes", "opened", "searches"];     // music.js's lists, "yt.music.<name>"
const filled = (d) => !!(Object.keys(d.subs).length || d.hist.length || d.wl.length || d.likes.length || Object.keys(d.playlists).length);
/** something was kept here without an account (the sign-up page says it comes along) */
export const hasLib = () => filled(load());
/** this browser is used without an account now: what it keeps from here on goes into the next account signed in,
 * and so do its hidden videos and channels (core.js sends those lists up once per mark) */
export function markGuest() {
  try {
    localStorage.setItem("yt.wasGuest", "1");
    localStorage.removeItem("yt.hiddenUp");
    localStorage.removeItem("yt.blockedUp");
  } catch { }
}
/**
 * What this browser kept without an account goes into [user]'s: subscriptions, groups, history, where each video was
 * left, playlists, likes, Watch later and the music lists. Taken out here once the server has it, so it doesn't end up
 * in the next account on this browser as well. [post](path, body) -> the Response. True when something was moved; a
 * failed one is tried again at the next load.
 */
export async function moveToAccount(user, post) {
  let raw, music = {};
  try {
    // moved by an earlier version, which left the copy here, and nobody was without an account since
    // (or nothing is left: the music lists here are then only the account's own copy, not to be sent again)
    if (!localStorage.getItem("yt.wasGuest") && (localStorage.getItem("tubehaus-lib-moved:" + user) || !filled(load()))) return false;
    raw = localStorage.getItem(KEY);
    for (const k of MUSIC) { const v = JSON.parse(localStorage.getItem("yt.music." + k) || "[]"); if (Array.isArray(v) && v.length) music[k] = v; }
  } catch { return false; }
  const l = load();
  let moved = false;
  if (filled(l)) {
    const r = await post("/api/p/yt/export", { format: "tubehaus", lib: l });
    if (!r.ok) return false;
    const i = await post("/api/p/yt/import", { text: await r.text(), name: "browser.json" });
    if (!i.ok) return false;
    // (another tab may have written meanwhile: then it stays, and goes at the next load)
    if (localStorage.getItem(KEY) !== raw) return true;
    localStorage.removeItem(KEY);
    moved = true;
  }
  if (Object.keys(music).length && !(await post("/api/p/yt/mstate", { lists: music })).ok) return moved;
  localStorage.removeItem("yt.wasGuest");
  return moved;
}
/** signed out: the account's lists this browser kept a copy of aren't the next person's. Only what the server has */
export function forgetAccount(musicSent) {
  try {
    if (localStorage.getItem("yt.hiddenUp") === "true") for (const k of ["hidden", "hiddenUp"]) localStorage.removeItem("yt." + k);
    if (localStorage.getItem("yt.blockedUp") === "true") for (const k of ["blockedCh", "blockedUp"]) localStorage.removeItem("yt." + k);
    if (musicSent) for (const k of MUSIC) localStorage.removeItem("yt.music." + k);
  } catch { }
}
/** the music lists as they are here, to send before [forgetAccount] */
export const musicLists = () => Object.fromEntries(MUSIC.map((k) => { try { return [k, JSON.parse(localStorage.getItem("yt.music." + k) || "[]")]; } catch { return [k, []]; } }));
export const subIds = () => Object.keys(load().subs);
