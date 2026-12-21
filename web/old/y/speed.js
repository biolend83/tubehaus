const SPEEDS = [0.25, 0.5, 0.75, 1, 1.25, 1.5, 1.75, 2];
const rate = (r) => Number.isFinite(+r) && +r > 0 ? +r : 0;
function startRate(id, def, picked) {
  return picked && picked.id === id && rate(picked.r) || rate(def) || 1;
}
function isPick(r, last, { loading = false, held = false } = {}) {
  return !loading && !held && rate(r) > 0 && r !== last;
}
function readPick(s) {
  try {
    const p = JSON.parse(s);
    return p && typeof p === "object" && typeof p.id === "string" && rate(p.r) ? { id: p.id, r: rate(p.r) } : null;
  } catch (e) {
    return null;
  }
}
export {
  SPEEDS,
  isPick,
  readPick,
  startRate
};
