// Pure watched-state helpers shared by the web UI and browser-local library (no DOM, no top-level await).
export const WATCHED_RATIO = 0.93;

const VID = /^[\w-]{11}$/;

export function isWatchedPos(p) {
  if (!Array.isArray(p) || p.length < 2) return false;
  const t = +p[0] || 0;
  const len = +p[1] || 0;
  return len > 0 && t / len >= WATCHED_RATIO;
}

export function watchedIdsFromLib(d) {
  const pos = (d && d.pos) || {};
  const hist = (d && d.hist) || [];
  const out = [];
  const seen = new Set();
  for (const h of hist) {
    const vid = h && typeof h === "object" ? h.id : null;
    if (!vid || seen.has(vid) || !VID.test(String(vid))) continue;
    const p = Object.hasOwn(pos, vid) ? pos[vid] : null;
    if (!p || p.length < 2 || (+p[1] || 0) <= 0 || isWatchedPos(p)) {
      seen.add(vid);
      out.push(vid);
    }
  }
  for (const [vid, p] of Object.entries(pos)) {
    if (!seen.has(vid) && VID.test(vid) && isWatchedPos(p)) {
      seen.add(vid);
      out.push(vid);
    }
  }
  return out;
}

export function resolveWatchedLength(meta, oldHist, oldPos) {
  const metaLen = meta && +meta.len > 0 ? Math.floor(+meta.len) : 0;
  const histLen = oldHist && +oldHist.len > 0 ? Math.floor(+oldHist.len) : 0;
  const oldPosLen = Array.isArray(oldPos) && oldPos.length >= 2 && +oldPos[1] > 1 ? Math.floor(+oldPos[1]) : 0;
  const len = metaLen || histLen || oldPosLen || 0;
  return { len, posLen: len > 0 ? len : 1 };
}

export function mergeHistoryMeta(oldHist, meta, vid, now) {
  const h = { ...(oldHist || {}) };
  for (const [k, v] of Object.entries(meta || {})) {
    if (k === "title" || k === "author" || k === "authorId") {
      if (v || !h[k]) h[k] = v;
    } else if (k === "len" || k === "published" || k === "views") {
      if ((+v || 0) > 0 || !h[k]) h[k] = v;
    } else if (k === "live") {
      if (v) h.live = true;
    } else {
      h[k] = v;
    }
  }
  h.id = vid;
  h.at = now;
  return h;
}

export function isVideoWatched(id, pos, watchedSet) {
  if (pos !== undefined) {
    if (pos && pos[1] > 0) return isWatchedPos(pos);
    return watchedSet ? watchedSet.has(id) : false;
  }
  return watchedSet ? watchedSet.has(id) : false;
}

export function progressFraction(pos, watched) {
  if (watched) return 1;
  if (!pos || !pos[1]) return 0;
  const f = pos[0] / pos[1];
  return f >= WATCHED_RATIO ? 1 : Math.max(0, Math.min(1, f));
}
