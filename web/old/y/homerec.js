const MUSIC_TITLE = /official\s*(music\s*)?(video|audio|mv|visuali[sz]er)|\bm\/?v\b|\blyrics?\b|lyric video|full album|\(audio\)|\[audio\]|뮤직\s*비디오|[[(]가사|歌詞|リリック/i;
const isMusic = (v) => / - Topic$/.test(v.author) || /vevo/i.test(v.author) || /vevo/i.test(v.authorId) || MUSIC_TITLE.test(v.title);
function musicChannels(items) {
  const by = /* @__PURE__ */ new Map();
  for (const v of items) {
    const c = by.get(v.authorId) || [0, 0];
    c[0]++;
    if (isMusic(v)) c[1]++;
    by.set(v.authorId, c);
  }
  return new Set([...by].filter(([, [n, m]]) => n >= 3 && m / n >= 0.6).map(([id]) => id));
}
function musicFilter(list, sample) {
  const ch = musicChannels(sample);
  return list.filter((v) => !isMusic(v) && !ch.has(v.authorId));
}
const homeMusicFilter = (items, feed) => musicFilter(items, (feed == null ? void 0 : feed.length) ? feed : items);
function withTimeout(p, ms) {
  let t;
  return Promise.race([
    Promise.resolve(p).catch(() => null),
    new Promise((r) => {
      t = setTimeout(() => r(null), ms);
    })
  ]).finally(() => clearTimeout(t));
}
const serverHomeUsable = (r) => !!(r && Array.isArray(r.items) && r.items.length > 0);
const recOn = (rec) => !!((rec == null ? void 0 : rec.learn) && (rec == null ? void 0 : rec.home));
function recTick(w, on, dt, now) {
  if (on !== w.sigOn) {
    w.sigOn = on;
    recRestart(w, now);
  } else if (on && dt > 0 && dt <= 1.5) w.sigT += dt;
}
function recRestart(w, now) {
  Object.assign(w, { sigT: 0, sigAt: now, sigSent: false });
}
const recDoneOnHide = (video) => !!(video == null ? void 0 : video.ended);
export {
  MUSIC_TITLE,
  homeMusicFilter,
  isMusic,
  musicChannels,
  musicFilter,
  recDoneOnHide,
  recOn,
  recRestart,
  recTick,
  serverHomeUsable,
  withTimeout
};
