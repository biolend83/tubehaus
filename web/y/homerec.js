// Home helpers without the page: the music filter and the server's own Home order (#267, opt-in per account)

// a song rather than a video: a "- Topic" or VEVO channel, or a title that says it is one
export const MUSIC_TITLE = /official\s*(music\s*)?(video|audio|mv|visuali[sz]er)|\bm\/?v\b|\blyrics?\b|lyric video|full album|\(audio\)|\[audio\]|뮤직\s*비디오|[[(]가사|歌詞|リリック/i;
export const isMusic = (v) => / - Topic$/.test(v.author) || /vevo/i.test(v.author) || /vevo/i.test(v.authorId) || MUSIC_TITLE.test(v.title);

// a channel whose recent uploads are mostly songs is a music channel
export function musicChannels(items) {
  const by = new Map();
  for (const v of items) { const c = by.get(v.authorId) || [0, 0]; c[0]++; if (isMusic(v)) c[1]++; by.set(v.authorId, c); }
  return new Set([...by].filter(([, [n, m]]) => n >= 3 && m / n >= 0.6).map(([id]) => id));
}

// songs out, and the other videos of music channels found in sample
export function musicFilter(list, sample) {
  const ch = musicChannels(sample);
  return list.filter((v) => !isMusic(v) && !ch.has(v.authorId));
}

// "Home music" off on the server's Home: it holds only a few uploads of a channel, so channels are judged by the
// feed's (about 15 each) when it's here
export const homeMusicFilter = (items, feed) => musicFilter(items, feed?.length ? feed : items);

// the answer, or null when it fails or takes longer than ms
export function withTimeout(p, ms) {
  let t;
  return Promise.race([
    Promise.resolve(p).catch(() => null),
    new Promise((r) => { t = setTimeout(() => r(null), ms); }),
  ]).finally(() => clearTimeout(t));
}

// the server ordered Home and has something to show
export const serverHomeUsable = (r) => !!(r && Array.isArray(r.items) && r.items.length > 0);

// the account learns from regular videos: both of its switches are on
export const recOn = (rec) => !!(rec?.learn && rec?.home);

// one viewing's watch time, for the account's recommendations: only what is watched with the switches on counts.
// Switching them on or off starts the viewing anew, so nothing watched before counts
export function recTick(w, on, dt, now) {
  if (on !== w.sigOn) { w.sigOn = on; recRestart(w, now); }
  else if (on && dt > 0 && dt <= 1.5) w.sigT += dt;
}

// a new viewing from now, as after resetting what was learned: nothing watched before counts
export function recRestart(w, now) {
  Object.assign(w, { sigT: 0, sigAt: now, sigSent: false });
}

// a hidden tab ends the viewing only when the video has ended: a paused one may still be watched to the end
export const recDoneOnHide = (video) => !!video?.ended;
