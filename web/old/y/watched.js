const WATCHED_RATIO = 0.93;
function isWatchedPos(p) {
  if (!Array.isArray(p) || p.length < 2) return false;
  const t = +p[0] || 0;
  const len = +p[1] || 0;
  return len > 0 && t / len > WATCHED_RATIO;
}
function progressFraction(p) {
  if (!Array.isArray(p) || p.length < 2) return 0;
  const t = +p[0] || 0;
  const len = +p[1] || 0;
  if (len <= 0) return 0;
  const f = t / len;
  return f > WATCHED_RATIO ? 1 : Math.max(0, Math.min(1, f));
}
function isVideoWatched(pos, inHist = false) {
  if (Array.isArray(pos) && pos.length >= 2 && (+pos[1] || 0) > 0) return isWatchedPos(pos);
  return !!inHist;
}
function resolveWatchedLength(meta, oldHist, oldPos) {
  const metaLen = meta && +meta.len > 0 ? Math.floor(+meta.len) : 0;
  const histLen = oldHist && +oldHist.len > 0 ? Math.floor(+oldHist.len) : 0;
  const oldPosLen = Array.isArray(oldPos) && oldPos.length >= 2 && +oldPos[1] > 1 ? Math.floor(+oldPos[1]) : 0;
  const len = metaLen || histLen || oldPosLen || 0;
  return { len, posLen: len > 0 ? len : 1 };
}
function mergeHistoryMeta(oldHist, meta, vid, now) {
  const h = { ...oldHist || {} };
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
function createPosStore() {
  const cache = /* @__PURE__ */ new Map();
  const itemGen = /* @__PURE__ */ new Map();
  let clearGen = 0;
  const genOf = (id) => itemGen.get(id) || 0;
  const bump = (id) => {
    itemGen.set(id, genOf(id) + 1);
  };
  return {
    has: (id) => cache.has(id),
    get: (id) => cache.get(id),
    token: (id) => ({ clearGen, itemGen: genOf(id) }),
    applyFetched(id, pos, tok) {
      if (!tok || tok.clearGen !== clearGen || genOf(id) !== tok.itemGen) return false;
      cache.set(id, pos || null);
      return true;
    },
    set(id, pos) {
      bump(id);
      cache.set(id, pos || null);
    },
    drop(id) {
      if (id) {
        bump(id);
        cache.set(id, null);
      } else {
        clearGen += 1;
        cache.clear();
      }
    },
    clear(id) {
      if (id) {
        bump(id);
        cache.set(id, null);
      } else {
        clearGen += 1;
        cache.clear();
      }
    }
  };
}
export {
  WATCHED_RATIO,
  createPosStore,
  isVideoWatched,
  isWatchedPos,
  mergeHistoryMeta,
  progressFraction,
  resolveWatchedLength
};
