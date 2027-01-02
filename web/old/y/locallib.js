import { resolveWatchedLength, mergeHistoryMeta } from "./watched.js";
const KEY = "yt.library";
const VID = /^[\w-]{11}$/, UCID = /^UC[\w-]{22}$/, PLID = /^HP[0-9a-f]{16}$/;
const plOf = (d, id) => PLID.test(String(id)) && Object.hasOwn(d.playlists, id) ? d.playlists[id] : null;
const now = () => Math.floor(Date.now() / 1e3);
function load() {
  var _a;
  let d = {};
  try {
    d = JSON.parse(localStorage.getItem(KEY) || "{}") || {};
  } catch (e) {
  }
  for (const [k, v] of [["subs", {}], ["hist", []], ["pos", {}], ["wl", []], ["likes", []], ["dislikes", []], ["playlists", {}], ["groups", []]]) (_a = d[k]) != null ? _a : d[k] = v;
  return d;
}
function save(d) {
  try {
    localStorage.setItem(KEY, JSON.stringify(d));
  } catch (e) {
    d.hist = d.hist.slice(0, Math.floor(d.hist.length / 2));
    localStorage.setItem(KEY, JSON.stringify(d));
  }
}
function meta(v) {
  v = v || {};
  const out = { id: String(v.id || "").slice(0, 11) };
  for (const k of ["title", "author", "authorId"]) out[k] = String(v[k] || "").slice(0, 300);
  for (const k of ["len", "published", "views"]) out[k] = Math.floor(+v[k] || 0);
  if (v.live) out.live = true;
  return VID.test(out.id) ? out : null;
}
const summary = (pl) => {
  var _a;
  return { title: pl.title || "", count: pl.items.length, first: ((_a = pl.items[0]) == null ? void 0 : _a.id) || null, updated: pl.updated || 0, ids: pl.items.map((x) => x.id) };
};
function cleanGroups(raw) {
  const out = [], seen = /* @__PURE__ */ new Set();
  for (const g of Array.isArray(raw) ? raw : []) {
    const name = String((g == null ? void 0 : g.name) || "").trim().slice(0, 100);
    if (!name || seen.has(name)) continue;
    seen.add(name);
    out.push({ name, channels: [...new Set((Array.isArray(g.channels) ? g.channels : []).filter((c) => UCID.test(String(c))))].slice(0, 5e3) });
    if (out.length >= 100) break;
  }
  return out;
}
const fail = (status, error) => {
  const e = new Error(error);
  e.status = status;
  throw e;
};
function delHist(d, vid) {
  d.hist = d.hist.filter((x) => x.id !== vid);
  delete d.pos[vid];
}
function trimPos(d) {
  const keys = Object.keys(d.pos);
  if (keys.length > 5e3) keys.sort((a, c) => d.pos[a][2] - d.pos[c][2]).slice(0, keys.length - 5e3).forEach((k) => delete d.pos[k]);
}
function libGet() {
  const d = load();
  return { subs: d.subs, wl: d.wl, likes: d.likes, dislikes: d.dislikes, playlists: Object.fromEntries(Object.entries(d.playlists).map(([k, v]) => [k, summary(v)])), groups: d.groups };
}
function libQuery(path, qs) {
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
  if (path === "rec") return {};
  return fail(404, "not found");
}
function libPost(path, b) {
  const d = load(), t = now();
  const res = { ok: true };
  if (path === "pos") {
    const vid = String(b.id || "");
    if (!VID.test(vid)) fail(400, "bad id");
    d.pos[vid] = [Math.floor(+b.t || 0), Math.floor(+b.len || 0), t];
    trimPos(d);
    const m = b.meta ? meta(b.meta) : null, old = d.hist.find((h) => h.id === vid);
    if (m || old) d.hist = [mergeHistoryMeta(old, m, vid, t), ...d.hist.filter((x) => x.id !== vid)].slice(0, 3e3);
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
    for (const x of (b.list || []).slice(0, 2e3)) {
      const cid = String(x.id || "");
      if (UCID.test(cid) && !d.subs[cid]) {
        d.subs[cid] = { name: String(x.name || cid).slice(0, 200), thumb: String(x.thumb || "").slice(0, 500), at: t };
        added++;
      }
    }
    res.added = added;
  } else if (path === "list") {
    const lst = String(b.list || ""), on = !!b.on, m = meta(b.video);
    if (!m) fail(400, "bad video");
    if (lst === "wl" || lst === "likes") {
      d[lst] = d[lst].filter((x) => x.id !== m.id);
      if (on) d[lst].unshift(m);
      d[lst] = d[lst].slice(0, 5e3);
    } else if (lst === "dislikes") {
      d.dislikes = [...d.dislikes.filter((x) => x !== m.id), ...on ? [m.id] : []];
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
    if (b.all) {
      d.hist = [];
      d.pos = {};
    } else delHist(d, String(b.id || ""));
  } else if (path === "pos/del") {
    if (b.all) d.pos = {};
    else if (Array.isArray(b.ids)) b.ids.forEach((id) => delete d.pos[String(id)]);
    else fail(400, "bad ids");
  } else if (path === "watched") {
    const vid = String(b.id || "");
    if (!VID.test(vid)) fail(400, "bad id");
    if (typeof b.watched !== "boolean") fail(400, "bad watched");
    if (b.watched) {
      const m = b.meta && typeof b.meta === "object" ? meta({ ...b.meta, id: vid }) : null;
      const oldHist = d.hist.find((h2) => h2.id === vid);
      const { len, posLen } = resolveWatchedLength(m, oldHist, d.pos[vid]);
      d.pos[vid] = [posLen, posLen, t];
      trimPos(d);
      const baseMeta = m || { id: vid, title: "", author: "", authorId: "", len, published: 0, views: 0 };
      const h = mergeHistoryMeta(oldHist, baseMeta, vid, t);
      if (len > 0 && !h.len) h.len = len;
      d.hist = [h, ...d.hist.filter((x) => x.id !== vid)].slice(0, 3e3);
      Object.assign(res, { watched: true, pos: [posLen, posLen] });
    } else {
      delHist(d, vid);
      Object.assign(res, { watched: false, pos: null });
    }
  } else if (path === "shorts/sig" || path === "shorts/reset" || path === "rec" || path === "rec/sig" || path === "rec/reset") {
    return res;
  } else fail(404, "not found");
  save(d);
  return res;
}
function libMerge(p) {
  const d = load(), t = now();
  const n = { format: p.format, subs: 0, hist: 0, playlists: 0, wl: 0, likes: 0 };
  for (const [cid, s] of Object.entries(p.subs || {})) if (!d.subs[cid]) {
    d.subs[cid] = { ...s, at: t };
    n.subs++;
  }
  const have = new Set(d.hist.map((h) => h.id));
  const fresh = (p.hist || []).filter((h) => !have.has(h.id));
  if (fresh.length) {
    const add = new Map(fresh.map((h) => [h.id, { ...h, at: h.at || t }]));
    d.hist = [...d.hist, ...add.values()].sort((a, c) => (c.at || 0) - (a.at || 0)).slice(0, 3e3);
    n.hist = add.size;
  }
  for (const lst of ["wl", "likes"]) {
    const ids = new Set(d[lst].map((x) => x.id));
    const before = d[lst].length;
    d[lst] = [...d[lst], ...(p[lst] || []).filter((m) => !ids.has(m.id) && ids.add(m.id))].slice(0, 5e3);
    n[lst] = Math.max(0, d[lst].length - before);
  }
  d.dislikes = [.../* @__PURE__ */ new Set([...d.dislikes, ...p.dislikes || []])];
  for (const [k, v] of Object.entries(p.pos || {})) if (!d.pos[k] || d.pos[k][2] < v[2]) d.pos[k] = v;
  for (const g of cleanGroups(p.groups)) {
    const old = d.groups.find((x) => x.name === g.name);
    if (old) old.channels = [.../* @__PURE__ */ new Set([...old.channels, ...g.channels])];
    else d.groups.push(g);
  }
  d.groups = cleanGroups(d.groups);
  const uniq = (items) => {
    const seen = /* @__PURE__ */ new Set();
    return items.filter((x) => !seen.has(x.id) && seen.add(x.id));
  };
  const byTitle = /* @__PURE__ */ new Map();
  for (const [k, have2] of Object.entries(d.playlists)) {
    const t0 = have2.title || "Imported";
    if (!byTitle.has(t0)) byTitle.set(t0, k);
  }
  for (const pl of p.playlists || []) {
    const items = uniq(pl.items || []);
    if (!items.length) continue;
    const title = pl.title || "Imported";
    const pid = PLID.test(pl.id || "") ? pl.id : null;
    const into = pid && Object.hasOwn(d.playlists, pid) ? pid : byTitle.get(title);
    if (into) {
      const have2 = d.playlists[into], ids = new Set(have2.items.map((x) => x.id));
      const add = items.filter((x) => !ids.has(x.id));
      if (add.length) {
        have2.items = uniq(have2.items.concat(add)).slice(0, 5e3);
        have2.updated = t;
      }
      continue;
    }
    const id = pid || "HP" + [...crypto.getRandomValues(new Uint8Array(8))].map((x) => x.toString(16).padStart(2, "0")).join("");
    d.playlists[id] = { title, items: items.slice(0, 5e3), updated: t };
    if (!byTitle.has(title)) byTitle.set(title, id);
    n.playlists++;
  }
  save(d);
  return n;
}
function untitledOf(p) {
  const every = [...p.hist || [], ...p.wl || [], ...p.likes || [], ...(p.playlists || []).flatMap((pl) => pl.items || [])];
  return [...new Set(every.filter((x) => x && !x.title).map((x) => x.id))];
}
function libFillTitles(got) {
  const d = load();
  for (const lst of [d.hist, d.wl, d.likes, ...Object.values(d.playlists).map((pl) => pl.items)])
    lst.forEach((x, i) => {
      if (Object.hasOwn(got, x.id) && !x.title) lst[i] = { ...x, ...Object.fromEntries(Object.entries(got[x.id]).filter(([, v]) => v)) };
    });
  try {
    localStorage.setItem(KEY, JSON.stringify(d));
    return true;
  } catch (e) {
    return false;
  }
}
const libAll = () => load();
const MUSIC = ["recent", "likes", "opened", "searches"];
const filled = (d) => !!(Object.keys(d.subs).length || d.hist.length || d.wl.length || d.likes.length || Object.keys(d.playlists).length);
const hasLib = () => filled(load());
function markGuest() {
  try {
    localStorage.setItem("yt.wasGuest", "1");
    localStorage.removeItem("yt.hiddenUp");
    localStorage.removeItem("yt.blockedUp");
  } catch (e) {
  }
}
async function moveToAccount(user, post) {
  let raw, music = {};
  try {
    if (!localStorage.getItem("yt.wasGuest") && (localStorage.getItem("tubehaus-lib-moved:" + user) || !filled(load()))) return false;
    raw = localStorage.getItem(KEY);
    for (const k of MUSIC) {
      const v = JSON.parse(localStorage.getItem("yt.music." + k) || "[]");
      if (Array.isArray(v) && v.length) music[k] = v;
    }
  } catch (e) {
    return false;
  }
  const l = load();
  let moved = false;
  if (filled(l)) {
    const r = await post("/api/p/yt/export", { format: "tubehaus", lib: l });
    if (!r.ok) return false;
    const i = await post("/api/p/yt/import", { text: await r.text(), name: "browser.json" });
    if (!i.ok) return false;
    if (localStorage.getItem(KEY) !== raw) return true;
    localStorage.removeItem(KEY);
    moved = true;
  }
  if (Object.keys(music).length && !(await post("/api/p/yt/mstate", { lists: music })).ok) return moved;
  localStorage.removeItem("yt.wasGuest");
  return moved;
}
function forgetAccount(musicSent) {
  try {
    if (localStorage.getItem("yt.hiddenUp") === "true") for (const k of ["hidden", "hiddenUp"]) localStorage.removeItem("yt." + k);
    if (localStorage.getItem("yt.blockedUp") === "true") for (const k of ["blockedCh", "blockedUp"]) localStorage.removeItem("yt." + k);
    if (musicSent) for (const k of MUSIC) localStorage.removeItem("yt.music." + k);
  } catch (e) {
  }
}
const musicLists = () => Object.fromEntries(MUSIC.map((k) => {
  try {
    return [k, JSON.parse(localStorage.getItem("yt.music." + k) || "[]")];
  } catch (e) {
    return [k, []];
  }
}));
const subIds = () => Object.keys(load().subs);
export {
  cleanGroups,
  forgetAccount,
  hasLib,
  libAll,
  libFillTitles,
  libGet,
  libMerge,
  libPost,
  libQuery,
  markGuest,
  meta,
  moveToAccount,
  musicLists,
  subIds,
  untitledOf
};
