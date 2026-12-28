// YouTube-style player: controls, captions, storyboards, chapters and SponsorBlock drawn on top of Shaka (DASH/HLS).
// Built once and reused (moving between pages continues seamlessly in the mini player).
import { $, $$, el, esc, icon, fmtTime, settings, toast, copy, localUrl, parseT, toGate, SERVER_MAX_H, PUBLIC, INSTANCE_PUBLIC, IPHONE, IPAD, siteName, LIVE_CC_ENGINES, kept, modeReady } from "./util.js";
// Settings → No more than the screen shows (#561): the smallest quality that fills this whole screen (not the window,
// so full screen stays sharp), by its shorter side in real pixels
export const screenCap = (w = screen.width, h = screen.height, dpr = devicePixelRatio || 1) =>
  [360, 480, 720, 1080, 1440, 2160, 4320].find((q) => q >= Math.round(Math.min(w, h) * dpr) - 8) || 4320;
// a track's quality is its shorter side: 1080p is 1920 x 1080 and, on its side, 1080 x 1920
const Q = (t) => (t.width && t.height ? Math.min(t.width, t.height) : t.height || 0);
// sound codecs, the best first (surround where the device plays it); AAC comes after them
const SOUND = ["ec-3", "ac-3", "opus"];
const soundRank = (t) => { const i = SOUND.indexOf(t.audioCodec); return i < 0 ? SOUND.length : i; };
import { $t, LANG, LANGS, LOCALE } from "./i18n.js";
import { sound } from "./sound.js";
import { sha256Prefix } from "./sha256.js";
import { installDashCapabilities } from "./dash-capabilities.js";
import { SPEEDS, startRate, isPick, readPick } from "./speed.js";
import { fitBufferRange } from "./buffer.js";

const isTouch = matchMedia("(pointer: coarse)").matches;
const SB_CATS = {
  sponsor: [$t("스폰서"), "#00d400"], selfpromo: [$t("자체 홍보"), "#ffff00"], interaction: [$t("구독·좋아요 요청"), "#cc00ff"],
  intro: [$t("인트로"), "#00ffff"], outro: [$t("엔딩"), "#0202ed"], preview: [$t("미리보기·요약"), "#008fd6"],
  music_offtopic: [$t("음악 아닌 부분"), "#ff9900"], filler: [$t("잡담"), "#7300ff"],
};
export { SB_CATS };

// Caption tracks from a local add-on (web/y/local.js, see main.js), e.g. captions a server makes itself.
// Each source: { list(info) -> [{ label, lang, url (unique), poll() -> Promise<{ cues: [[start, end, text]], done }> }] }.
// poll() is asked again every few seconds until done, so the cues can grow while they are being made.
export const captionSources = ((window.tubehaus ||= {}).captionSources ||= []);
const HIGHLIGHT = "poi_highlight", HIGHLIGHT_COLOR = "#ff1684";

// ---------------------------------------------------------------- captions (WebVTT)
function vttTime(s) {
  const p = s.trim().split(":");
  return p.reduce((a, b) => a * 60 + parseFloat(b.replace(",", ".")), 0);
}
function parseVtt(txt) {
  const cues = [];
  for (const block of txt.replace(/\r/g, "").split(/\n{2,}/)) {
    const lines = block.split("\n");
    const i = lines.findIndex((l) => l.includes("-->"));
    if (i < 0) continue;
    const [a, b] = lines[i].split("-->");
    const s = vttTime(a), e = vttTime(b.trim().split(/\s+/)[0]);
    // tags (<c>, <i>, timestamps) and entities (&amp;) off; DOMParser never runs scripts
    // karaoke times ("word<00:01:02.346> word") are no tags to an HTML parser (they start with a digit), and a
    // translated file may carry them escaped: both out, before and after
    const TS = /<\/?\d{1,2}:\d{2}(?::\d{2})?[.,]\d{1,3}>/g;
    const text = new DOMParser().parseFromString(lines.slice(i + 1).join("\n").replace(TS, ""), "text/html").body.textContent
      .replace(TS, "").replace(/[ \t]{2,}/g, " ").trim();
    if (!text || e - s < 0.05) continue;
    cues.push({ s, e, text });
  }
  // Auto-generated captions repeat the previous line in the next cue (two rolling lines). Show overlapping lines once.
  for (let k = 1; k < cues.length; k++) {
    const prev = cues[k - 1].text.split("\n"), cur = cues[k].text.split("\n");
    if (cur.length > 1 && cur[0] === prev[prev.length - 1] && cues[k].s - cues[k - 1].e < 0.1) {
      cues[k].roll = true;
    }
  }
  return cues.sort((x, y) => x.s - y.s);
}

// ---------------------------------------------------------------- caption files
/** a caption file's text. When YouTube refuses the usual way (it does, for hours, from one address) the
 *  server fetches the same track itself; the player, the transcript and "at a glance" all come here. */
export async function capText(c, vid) {
  let st = "net";
  try {
    const r = await fetch(c.url, { credentials: "same-origin" });
    st = r.status;
    if (r.ok) { const t = await r.text(); if (t.includes("-->")) return t; st = "empty"; }
  } catch { }
  if (!vid || c.tr || c.liveCc || c.poll || !/captions\//.test(c.url) || !c.lang) throw new Error(String(st));
  const auto = /auto/i.test(c.label || "") || /kind=asr/.test(c.url);
  const r = await fetch(`/api/p/cap/${vid}.vtt?lang=${encodeURIComponent(c.lang)}&auto=${auto ? 1 : 0}`, { credentials: "same-origin" });
  if (!r.ok) throw new Error(String(r.status));
  return r.text();
}

// ---------------------------------------------------------------- chapters
export function parseChapters(desc, dur) {
  const out = [];
  for (const line of (desc || "").split("\n")) {
    const m = line.match(/^\s*[\[(]?((?:\d{1,2}:)?\d{1,2}:\d{2})[\])]?\s*[-–—:|·.]?\s*(.+?)\s*$/) ||
      line.match(/^\s*(.+?)\s*[-–—:|·]?\s*[\[(]?((?:\d{1,2}:)?\d{1,2}:\d{2})[\])]?\s*$/);
    if (!m) continue;
    const ts = /\d:\d\d$/.test(m[1]) ? m[1] : m[2];
    const title = ts === m[1] ? m[2] : m[1];
    out.push({ start: parseT(ts), title: title.replace(/^[-–—:|·\s]+|[-–—:|·\s]+$/g, "") });
  }
  if (out.length < 3 || out[0].start !== 0) return [];
  for (let i = 1; i < out.length; i++) if (out[i].start <= out[i - 1].start) return [];
  out.forEach((c, i) => (c.end = i + 1 < out.length ? out[i + 1].start : dur));
  return out.filter((c) => c.start < dur);
}

// ---------------------------------------------------------------- SponsorBlock (only the first 4 hash characters are sent)
async function sponsorSegments(id) {
  if (!settings.sponsor) return [];
  try {
    const h = sha256Prefix(id);
    // 'filler' is so frequent that it is fetched only when chosen for auto-skip
    // and the highlight: a point to jump to, not a part to skip
    // the kinds set to "not shown" aren't asked for at all
    const ign = settings.sponsorIgnore || [];
    const cats = encodeURIComponent(JSON.stringify([...Object.keys(SB_CATS).filter((c) => c !== "filler" || settings.sponsorCats.includes(c)), HIGHLIGHT].filter((c) => !ign.includes(c))));
    const acts = encodeURIComponent(JSON.stringify(["skip", "poi"]));
    const r = await fetch(`https://sponsor.ajay.app/api/skipSegments/${h}?categories=${cats}&actionTypes=${acts}`, { referrerPolicy: "no-referrer" });
    if (!r.ok) return [];
    const hit = (await r.json()).find((x) => x.videoID === id);
    return (hit ? hit.segments : []).filter((s) => s.actionType === "skip" || !s.actionType || (s.actionType === "poi" && s.category === HIGHLIGHT))
      .map((s) => ({ start: s.segment[0], end: s.segment[1], cat: s.category }));
  } catch { return []; }
}

// The playback engine (785 KB) is loaded once, when a video is first opened. On the first screen a weak TV would freeze for seconds.
let shakaP = null;
export function loadShaka() {
  if (window.shaka) return Promise.resolve();
  return shakaP || (shakaP = new Promise((ok, fail) => {
    const s = document.createElement("script");
    s.src = "/y/lib/shaka-player.compiled.js?v=4.16.61";   // kept for 30 days (Caddyfile): a new Shaka needs its number here, a changed copy the next -n
    s.async = true;
    s.onload = () => ok();
    s.onerror = () => { shakaP = null; fail(new Error($t("재생 엔진을 불러오지 못했어요"))); };
    document.head.append(s);
  }));
}
// prefetch it in idle time after the home page is up (so a click starts at once)
// (weak devices like TVs do not prefetch right away: the page freezes while it loads)
const SAMSUNG_TV = /Tizen|SMART-TV.*Samsung/i.test(navigator.userAgent);
export const LG_TV = /Web0S|webOS/i.test(navigator.userAgent);
export const TV_DEVICE = /TubeHausTV|HomeTubeTV|Android TV|GoogleTV|Google TV|AFT[A-Z]|BRAVIA|SMART-TV|SmartTV|HbbTV|Tizen|Web0S|webOS|TV Bro|Puffin.*TV|CrKey|AndroidTV/i.test(navigator.userAgent);
// (TVs wait 6 s after the home page, so the first click does not wait either)
setTimeout(() => (window.requestIdleCallback || ((f) => f()))(() => loadShaka().catch(() => { }), { timeout: 8000 }), TV_DEVICE ? 6000 : 0);

// ---------------------------------------------------------------- player
// an audio track's identity: its language and role (main = the original, dub, description)
const audioKey = (t) => `${t.language || ""}|${(t.audioRoles || t.roles || []).filter((r) => r !== "alternate").sort().join(",")}`;
let langNames;
try { langNames = new Intl.DisplayNames([LOCALE, "en"], { type: "language" }); } catch { }
/** "Korean", "English (original)", "English (audio description)" in the interface language */
export function audioName(o) {
  let n = o.lang;
  try { n = langNames?.of(o.lang) || o.lang; } catch { }
  n = n.charAt(0).toLocaleUpperCase(LOCALE) + n.slice(1);
  return o.orig ? `${n} (${$t("원본")})` : o.desc ? `${n} (${$t("음성 해설")})` : n;
}

// a TV remote's pointer rests where it was left, on the bar too; moving it shows the bar again (mousemove)
const onTV = () => document.documentElement.classList.contains("tv");
export class Player {
  constructor() {
    this.stopGeneration = 0;
    this.on = {};            // ended, next, prev, mini, theater, progress, error, title
    this.info = null;
    this.chapters = [];
    this.segments = [];      // sponsorblock
    this.cues = null;
    this.capTrack = null;    // {label, url} | null
    this.lockH = null;
    this.live = false;
    this.next = null;
    this.hasPrev = false;
    this.sleepAt = 0;        // ms epoch, or -1 = at the end of this video
    this.mode = "default";   // default | theater | mini
    this.statsOn = false;
    this.musicOn = false;    // the music played last (music.js): the media keys and the lock screen are its
    this.yielded = false;    // a song was chosen since this video was opened: it doesn't start by itself, not after a reload either, and its list doesn't go on
    this.skipped = new Set();
    this.badCodec = new Set();   // codecs that dropped frames on this device
    this.smooth = new Map();     // track id -> score for decoding smoothly
    this.build();
  }

  build() {
    // made in the page's own document, not in el()'s <template>: a <video> born in a template can play sound
    // with a black picture on Apple WebKit (found in Vildor Pierre's fork, micronlogivdev/tubehaus)
    const r = (this.root = document.createElement("div"));
    r.className = "ytp paused ctl";
    r.tabIndex = -1;
    r.innerHTML = `
  <video playsinline preload="auto"></video>
  <div class="ytp-poster"></div>
  <div class="ytp-scrubimg"></div>
  <div class="ytp-caption"></div>
  <div class="ytp-spin"><i></i></div>
  <div class="ytp-bezel"></div>
  <div class="ytp-seekfx l"><b></b><span></span></div><div class="ytp-seekfx r"><b></b><span></span></div>
  <div class="ytp-flash"></div>
  <div class="ytp-swipe"><b></b><span></span></div>
  <button class="ytp-skipbtn"></button>
  <button class="ytp-unmute">${icon("mute")}<span>${$t("소리 켜기")}</span></button>
  <div class="ytp-top"><div class="ytp-title" dir="auto"></div></div>
  <div class="ytp-center">
    <button class="c-prev">${icon("prev")}</button><button class="c-play">${icon("play")}</button><button class="c-next">${icon("next")}</button>
  </div>
  <div class="ytp-end"></div>
  <div class="ytp-err"></div>
  <div class="ytp-stats"></div>
  <div class="ytp-bottom">
    <div class="ytp-prog">
      <svg class="ytp-heat" viewBox="0 0 1000 100" preserveAspectRatio="none" aria-hidden="true"></svg>
      <div class="ytp-segs"></div><div class="ytp-sbmarks"></div><div class="ytp-scrub"></div>
      <div class="ytp-tip"><div class="ytp-tipimg"></div><div class="ytp-tipsb"></div><div class="ytp-tipchap" dir="auto"></div><div class="ytp-tiptime"></div></div>
    </div>
    <div class="ytp-bar">
      <div class="ytp-l">
        <button class="b-prev" title="${$t("이전 (Shift+P)")}">${icon("prev")}</button>
        <button class="b-play" title="${$t("재생 (k)")}">${icon("play")}</button>
        <button class="b-next" title="${$t("다음 (Shift+N)")}">${icon("next")}</button>
        <div class="ytp-vol"><button class="b-mute" title="${$t("음소거 (m)")}">${icon("vol")}</button><div class="ytp-volbar"><input type="range" min="0" max="1" step="0.01"></div></div>
        <div class="ytp-time"><span class="t-cur">0:00</span><span class="t-sep"> / </span><span class="t-dur">0:00</span></div>
        <button class="ytp-livebadge" title="${$t("실시간으로 이동")}"><i></i>${$t("실시간")}</button>
        <button class="ytp-chap"></button>
      </div>
      <div class="ytp-r">
        <button class="b-like" title="${$t("좋아요")}" aria-pressed="false">${icon("like", "duo")}</button>
        <button class="b-dis" title="${$t("싫어요")}" aria-pressed="false">${icon("dislike", "duo")}</button>
        <button class="b-auto" title="${$t("자동재생")}"><span class="sw"><i></i></span></button>
        <button class="b-cc" title="${$t("자막 (c)")}">${icon("cc")}</button>
        <button class="b-set" title="${$t("설정")}">${icon("gear")}</button>
        <button class="b-pip" title="PIP">${icon("pip")}</button>
        <button class="b-mini" title="${$t("미니 플레이어 (i)")}">${icon("mini")}</button>
        <button class="b-theater" title="${$t("영화관 모드 (t)")}">${icon("theater")}</button>
        <button class="b-fs" title="${$t("전체 화면 (f)")}">${icon("fs")}</button>
      </div>
    </div>
  </div>
  <div class="ytp-menu"></div>
  <div class="ytp-ctx"></div>`;
    this.video = $("video", r);
    const v = this.video;
    // loudness matching (and the equalizer, when it is asked for videos too)
    this.snd = sound(v, "video");
    v.volume = settings.volume >= 0.05 ? settings.volume : 1;
    v.muted = false;
    this.autoMuted = false;
    this.q = (s) => $(s, r);
    // iOS offers no Picture-in-Picture to an app installed on the home screen (webkitSupportsPresentationMode is false there)
    if ((!document.pictureInPictureEnabled && !IPHONE) || (IPHONE && navigator.standalone)) this.q(".b-pip").remove();
    this.bindVideo();
    this.bindControls();
    this.bindProgress();
    this.loop();
  }

  async init() {
    if (this.sp) return;
    await loadShaka();
    shaka.polyfill.installAll();
    installDashCapabilities();
    this.sp = new shaka.Player();
    await this.sp.attach(this.video);
    this.sp.configure({
      streaming: {
        bufferingGoal: +settings.buffer || (settings.dataSaver ? 30 : 120),
        rebufferingGoal: 1,
        segmentPrefetchLimit: 6,
        maxDisabledTime: 0,
        bufferBehind: 30,
        retryParameters: { maxAttempts: 10, baseDelay: 200, backoffFactor: 1.4, fuzzFactor: 0.3, timeout: 30000, stallTimeout: 10000, connectionTimeout: 10000 },
      },
      manifest: {
        retryParameters: { maxAttempts: 5, baseDelay: 500, backoffFactor: 2, timeout: 20000 },
      },
      // Never lower the quality on its own. Assume a huge bandwidth so the very first pick is the best quality
      abr: { enabled: false, defaultBandwidthEstimate: 1e9 },
    });
    // prefer the codec this device decodes smoothly in hardware (AV1 / VP9 / H.264)
    try { this.sp.configure("preferredDecodingAttributes", ["smooth", "powerEfficient"]); } catch { }
    // start with the sound pickHeight picks: another codec right after the start opens the MediaSource again, and a video could stay at 0:00
    this.sp.configure("preferredAudioCodecs", SOUND);
    this.sp.addEventListener("error", (e) => this.onError(e.detail));
    for (const n of ["adaptation", "variantchanged", "trackschanged"]) this.sp.addEventListener(n, () => { this.guard(); this.syncQualityLabel(); this.on.tracks?.(); });
    this.sp.addEventListener("buffering", (e) => this.setBuffering(e.buffering));
  }

  // ------------------------------------------------------------ load
  async load(info, { start = 0, autoplay = true } = {}) {
    // A removed Short can still be waiting for its saved file, player setup or stream.
    const generation = this.stopGeneration;
    const stopped = () => generation !== this.stopGeneration;
    this.snd?.level(info.loudnessDb ?? NaN);
    if (this.voice && this.info?.videoId !== info.videoId) this.voiceOver(false);
    this.rateLoading = true;   // loading resets the rate: no pick until this video's speed is set (below)
    this.root.classList.remove("held2x");   // and a hold for 2x ends: letting go doesn't put the old video's speed on this one
    // the server's defaults for a new device (the default speed among them, #367) are in before the start speed is
    // picked below; kept() waits for them too, a live stream doesn't ask it
    await modeReady;
    if (stopped()) return;
    // LG TVs (webOS) too: Shaka stays at 0:00 there (#684); a stream their player doesn't start goes to Shaka after all.
    // Samsung TVs (Tizen) once their MediaSource refused a video (Shaka's 3014 on the 2026 sets): ownPlayer, see onError.
    // iPhone and iPad: the device's own player (HLS) instead of Shaka. Shaka runs on ManagedMediaSource there, which starts
    // with a black picture (on iPadOS Chrome it stays black), has no Picture-in-Picture over other apps and no AirPlay
    // kept on the server (#126): the browser's own player plays that one file (Safari can't play a WebM one)
    const keptFile = info.liveNow ? null : (await kept())[info.videoId];
    if (stopped()) return;
    this.keptFile = keptFile && !(/\.webm$/.test(keptFile.file || "") && (IPHONE || IPAD)) ? `/api/p/yt/saved/file?id=${encodeURIComponent(info.videoId)}` : null;
    // only a file with picture and sound together (an age-restricted video, #262): that one file, as a kept one
    const muxed = !info.liveNow && !(info.adaptiveFormats || []).length && (info.formatStreams || []).at(-1);
    if (!this.keptFile && muxed) this.keptFile = `/latest_version?id=${encodeURIComponent(info.videoId)}&itag=${encodeURIComponent(muxed.itag)}`;
    let native = this.native = !!this.keptFile || ((LG_TV || this.ownPlayer || ((IPHONE || IPAD) && settings.nativeIphone)) && !(info.liveNow && !info.hlsUrl));
    if (!native || this.keptFile) await this.init();
    if (stopped()) return;
    this.info = info;
    this.live = !!(info.liveNow && info.hlsUrl);
    this.lockH = null;
    // a reload (onError) comes back through here: its count stays with the video, or one that never plays
    // (a codec this browser can't decode, a stream that always fails) reloads forever
    if (this.retriedId !== info.videoId) { this.retriedId = info.videoId; this.retried = 0; }
    this.skipped = new Set(); this.sbLast = -1;
    this.segments = [];
    this.heat = null;
    this.cues = null;
    this.capTrack = null;
    this.ended = false;
    this.hideEnd();
    this.hideErr();
    this.closeMenu();
    const r = this.root;
    r.classList.toggle("live", this.live);
    r.classList.toggle("native", native);
    r.classList.remove("ended");
    this.q(".ytp-title").textContent = info.title;
    this.q(".ytp-poster").style.backgroundImage = `url(/vi/${info.videoId}/maxres.jpg), url(/vi/${info.videoId}/hqdefault.jpg)`;
    r.classList.add("poster");
    this.chapters = this.live ? [] : parseChapters(info.description, info.lengthSeconds);
    this.sb = this.pickStoryboard(info.storyboards);
    this.drawSegs();
    r.classList.add("buffering");
    if (native && !(await this.loadNative(info, start))) {
      if (this.info !== info) return;
      // the server could not make HLS for this video (or the kept file won't play here): Shaka plays it
      native = this.native = false;
      this.keptFile = null;
      r.classList.remove("native", "buffering");
      this.hideErr();
      await this.init();
      if (stopped()) return;
      r.classList.add("buffering");
    }
    if (!native) {
      this.releaseNative();
      // how far behind live: in seconds, as a piece is 1 s long in one stream and 5 s in another (20 pieces were up to 100 s)
      this.sp.configure("manifest.defaultPresentationDelay", !this.live ? 0 : /_LATENCY_(ULTRA_)?LOW$/.test(info.latencyClass || "") ? 20 : 30);
      this.sp.configure("streaming.bufferingGoal", this.live ? 30 : +settings.buffer || (TV_DEVICE ? 20 : settings.dataSaver ? 30 : 120));
      // the cap applies from the first segment (so a TV does not start with 4K/8K and switch late)
      this.sp.configure("abr.restrictions.maxHeight", this.live ? Infinity : this.capHeight());
      if (TV_DEVICE) this.sp.configure({ streaming: { segmentPrefetchLimit: 2, bufferBehind: 10 } });
      // VOD: the server's own list (every quality, VP9 too); the companion's list (MP4 only, so up to 1080p
      // on many videos) only if that fails, e.g. on an older server
      const src = this.live ? info.hlsUrl.replace(/^https?:\/\/[^/]+/, "") : `/api/p/dash/${info.videoId}.mpd`;
      // a Short got ready while the last one played (preloadShort): its first pieces are here already
      const pre = !this.live && !start ? this.takePreload(info.videoId) : null;
      try {
        const pm = pre && await pre.catch(() => null);
        if (stopped()) { pm?.destroy(); return; }
        if (pm) await this.sp.load(pm).catch((e) => {
          if (stopped() || e?.code === 7000) throw e;
          return this.sp.load(src, 0);
        });
        else await this.sp.load(src, this.live ? null : start || 0);
      } catch (e) {
        if (stopped() || e?.code === 7000) return;   // interrupted by switching to another video
        if (this.live || this.info !== info) { this.onError(e); return; }
        try {
          // This extensionless fallback is DASH; HEAD responses may omit Content-Type.
          await this.sp.load(`/api/manifest/dash/id/${info.videoId}?local=true`, start || 0, "application/dash+xml");
        } catch (e2) {
          if (stopped() || e2?.code === 7000) return;
          this.onError(e2);
          return;
        }
      }
    }
    if (stopped()) return;
    // the default speed, or the one picked for this same video in this tab (#367); the default rate too,
    // so a reset by the media element lands on it
    // (storage that can't be read, blocked or turned off, just has no pick)
    let pick = null;
    try { pick = readPick(sessionStorage.getItem("yt.speed")); } catch { }
    this.rate = startRate(info.videoId, settings.speed, pick);
    this.rateLoading = false;
    this.video.defaultPlaybackRate = this.video.playbackRate = this.rate;
    this.startAudio();
    if (!native) {
      await this.rateTracks();
      if (stopped()) return;
      this.applyDefaultQuality();
    }
    this.dropWatch();
    this.setupCaptions();
    this.syncQualityLabel();
    this.mediaSession();
    sponsorSegments(info.videoId).then((s) => { if (this.info === info) { this.segments = s; this.drawSegs(); this.refreshTip?.(); } });
    if (!this.live && settings.heatmap) {
      fetch(`/api/p/yt/heat?v=${encodeURIComponent(info.videoId)}`, { credentials: "same-origin" }).then((r) => (r.ok ? r.json() : null))
        .then((h) => { if (this.info === info && h && h.heat && h.heat.length) { this.heat = h; this.drawHeat(); } }).catch(() => { });
    }
    if (autoplay && !this.yielded && !stopped()) this.play();
  }

  // native path (see load): the browser's own player. VOD comes as the HLS the server builds from the MP4 streams
  // (/api/p/hls), live as the server's live HLS. Resolves false if superseded or if the stream would not start
  async loadNative(info, start) {
    const v = this.video;
    if (this.sp) await this.sp.unload().catch(() => { });   // let go of Shaka's MediaSource
    if (this.info !== info) return false;
    v.disableRemotePlayback = false;
    this.nativeSrc = true;
    this.nativeOk = false;
    // one quality (the best up to the cap): the device's player would otherwise step down on its own
    const h = this.nativePick?.id === info.videoId ? this.nativePick.h : this.capHeight();
    v.src = this.keptFile || (this.live ? info.hlsUrl.replace(/^https?:\/\/[^/]+/, "") : `/api/p/hls/${info.videoId}.m3u8?h=${Number.isFinite(h) ? h : 4320}`);
    try {
      await new Promise((ok, no) => {
        const ac = new AbortController();
        v.addEventListener("loadedmetadata", () => { ac.abort(); ok(); }, { signal: ac.signal });
        v.addEventListener("error", () => { ac.abort(); no(v.error); }, { signal: ac.signal });
        // an LG TV can wait on a stream without ever saying it failed
        if (LG_TV || this.ownPlayer) { const t = setTimeout(() => { ac.abort(); no(new Error("timeout")); }, 25000); ac.signal.addEventListener("abort", () => clearTimeout(t)); }
      });
    } catch {
      return false;
    }
    if (this.info !== info) return false;
    this.nativeOk = true;
    if (start && !this.live) v.currentTime = start;
    return true;
  }
  releaseNative() {
    if (!this.nativeSrc) return;
    this.nativeSrc = false;
    this.nativeOk = false;
    this.video.removeAttribute("src");
    this.video.load();
  }

  play() {
    const p = this.video.play();
    if (p) p.catch((err) => {
      if (err && err.name === "AbortError") return;
      // if autoplay with sound is blocked, start muted and say so
      // (this mute is not saved; one tap on the video lifts it)
      if (!this.video.muted) {
        this.autoMuted = true;
        this.video.muted = true;
        this.video.play().then(() => this.root.classList.add("automuted")).catch(() => { this.autoMuted = false; this.video.muted = false; });
      }
    });
  }
  toggle() {
    if (this.ended) return this.replay();
    if (this.video.paused) this.play(); else this.video.pause();
    this.bezel(this.video.paused ? "pause" : "play");
  }
  unmute() {
    this.autoMuted = false;
    this.root.classList.remove("automuted");
    this.video.muted = false;
    if (this.video.volume < 0.05) this.video.volume = 1;
    this.bezel("vol");
  }
  replay() { this.hideEnd(); this.video.currentTime = 0; this.play(); }
  seek(t, rel = false) {
    const v = this.video;
    const [lo, hi] = this.range();
    let x = rel ? v.currentTime + t : t;
    x = Math.max(lo, Math.min(hi - (this.live ? 0 : 0.2), x));
    v.currentTime = x;
    if (this.ended && x < hi - 1) { this.hideEnd(); this.ended = false; this.root.classList.remove("ended"); this.setIcons(); }
    this.showCtl();
  }
  range() {
    // native first: after a Shaka fallback this.sp stays set (unloaded) and its range would be stale
    if (this.live && this.native) { const s = this.video.seekable; return s.length ? [s.start(0), s.end(s.length - 1)] : [0, 0]; }
    if (this.live && this.sp) { const s = this.sp.seekRange(); return [s.start, s.end]; }
    return [0, this.video.duration || this.info?.lengthSeconds || 0];
  }
  stop() {
    this.stopGeneration++;
    this.video.pause();
    if (this.sp) this.sp.unload().catch(() => { });
    this.releaseNative();
    this.info = null;
    if (this.voice) this.voiceOver(false);
  }

  // ------------------------------------------------------------ quality
  tracks() {
    if (!this.sp) return [];
    const all = this.sp.getVariantTracks();
    const a = all.find((t) => t.active);
    // only tracks with the current audio (language and role: the original, a dub, audio description)
    return all.filter((t) => !a || audioKey(t) === audioKey(a));
  }
  // the quality cap on the frame's shorter side: 1080p is 1920 x 1080 and, for a portrait Short, 1080 x 1920 (#458)
  restrict(cap) {
    const tall = this.sp.getVariantTracks().some((t) => t.width && t.height > t.width);
    this.sp.configure({ abr: { restrictions: tall ? { maxHeight: Infinity, maxWidth: cap } : { maxHeight: cap, maxWidth: Infinity } } });
  }
  heights() {
    const m = new Map();
    for (const t of this.tracks()) if (Q(t)) {
      const k = Q(t);
      if (!m.has(k) || (t.frameRate || 0) > (m.get(k).frameRate || 0)) m.set(k, t);
    }
    // above the operator's cap (HT_MAX_HEIGHT) isn't offered at all
    return [...m.values()].filter((t) => Q(t) <= SERVER_MAX_H).sort((a, b) => Q(b) - Q(a));
  }
  pickHeight(h) {
    // same height: 60 fps first -> a codec this device plays smoothly -> codecs that dropped frames last -> higher bitrate
    const fps = (t) => Math.round(t.frameRate || 0);
    const ts = this.tracks().filter((t) => Q(t) === h).sort((a, b) =>
      fps(b) - fps(a) || (this.badCodec.has(a.videoCodec) - this.badCodec.has(b.videoCodec)) ||
      (this.smooth.get(b.id) || 0) - (this.smooth.get(a.id) || 0) || soundRank(a) - soundRank(b) || b.bandwidth - a.bandwidth);
    return ts[0];
  }
  async rateTracks() {
    // ask MediaCapabilities per track whether it decodes 'smooth' and 'powerEfficient' (in hardware)
    this.smooth = new Map();
    if (!navigator.mediaCapabilities) return;
    await Promise.all(this.tracks().filter((t) => t.videoCodec && t.height).map(async (t) => {
      try {
        const r = await navigator.mediaCapabilities.decodingInfo({ type: "media-source", video: {
          contentType: `${t.videoMimeType || (/^(vp|av01)/.test(t.videoCodec) && !/av01/.test(t.videoCodec) ? "video/webm" : "video/mp4")}; codecs="${t.videoCodec}"`,
          width: t.width || 1920, height: t.height, bitrate: t.videoBandwidth || t.bandwidth || 5e6, framerate: t.frameRate || 30 } });
        this.smooth.set(t.id, (r.supported ? 1 : -5) + (r.smooth ? 2 : 0) + (r.powerEfficient ? 1 : 0));
      } catch { }
    }));
  }
  setQuality(h) {
    // choosing a quality above the cap in the menu lifts the cap
    const r = this.sp.getConfiguration().abr.restrictions, lim = Math.min(r.maxHeight, r.maxWidth);
    if (h > lim) this.restrict(SERVER_MAX_H);   // lift the user cap, never the server's
    const t = this.pickHeight(h);
    if (!t) return;
    this.lockH = h;
    this.sp.configure({ abr: { enabled: false } });
    this.fitBuffer(t);
    const a = this.curTrack();
    if (!a || a.id !== t.id) this.sp.selectVariantTrack(t, true, 4);
    this.syncQualityLabel();
  }
  // the device's own player (iPhone, iPad) gets one quality, so another one is another stream: the H.264 ones, which are
  // all it plays. h: the height as the server counts it (a portrait video's long side)
  nativeHeights() {
    if (!this.native || !(IPHONE || IPAD) || this.live || this.keptFile) return [];
    const m = new Map();
    for (const f of this.info?.adaptiveFormats || []) {
      const s = /^(\d+)x(\d+)$/.exec(f.size || "");
      if (!s || !/^video\/mp4.*avc1/.test(f.type || "")) continue;
      const q = Math.min(+s[1], +s[2]), fps = Math.round(f.fps || 0);
      if (q <= SERVER_MAX_H && !(m.get(q)?.fps >= fps)) m.set(q, { q, h: +s[2], fps, label: `${q}p${fps > 30 ? fps : ""}` });
    }
    return [...m.values()].sort((a, b) => b.q - a.q);
  }
  nativeQ() { return Math.min(this.video.videoWidth, this.video.videoHeight) || 0; }
  /** opened again in quality q where it is, with the same speed and sound; the one before comes back if it won't open */
  async setNativeQuality(q) {
    const info = this.info, v = this.video, list = this.nativeHeights(), x = list.find((o) => o.q === q);
    if (!x || q === this.nativeQ()) return;
    const at = v.currentTime, play = !v.paused, rate = v.playbackRate, snd = this.curAudio()?.key, before = this.nativePick;
    const pick = this.nativePick = { id: info.videoId, h: x.h };
    const mine = () => this.info === info && this.native && this.nativePick === pick;
    this.root.classList.add("buffering");
    const ok = await this.loadNative(info, at);
    if (!mine()) return;
    if (!ok) { this.nativePick = before; this.on.reload?.(info.videoId, at); return; }
    this.rememberQuality(q, list[0].q);
    v.playbackRate = rate;
    if (snd) this.pickAudio(snd);
    if (play) this.play(); else this.root.classList.remove("buffering");
  }
  // a quality picked in the player's menu becomes the preferred one (Settings), so the next videos keep it:
  // this video's best saves "best quality", a lower one is saved as the "up to" height of Settings' list
  rememberQuality(h, top = Q(this.heights()[0] || {})) {
    const cap = settings.quality === "auto" || settings.quality === "max" ? Infinity : +settings.quality;
    if (h >= top) { if (top > cap) settings.quality = "auto"; return; }   // this video's best: a cap it was over goes, one it fits in stays
    settings.quality = String([144, 240, 360, 480, 720, 1080, 1440, 2160, 4320].find((x) => x >= h) || 4320);
  }
  fitBuffer(t) {
    // The browser's media buffer (MSE) is capped at about 150 MB. Buffering 120 s of 8K (~58 Mbps) overflows it
    // and it stutters, appending and evicting over and over. So size the buffer from the chosen track's bitrate.
    if (this.live || !t) return;
    const { goal, behind } = fitBufferRange(t.bandwidth, {
      bufferSetting: settings.buffer,
      dataSaver: settings.dataSaver,
      tvDevice: TV_DEVICE,
    });
    this.sp.configure({ streaming: { bufferingGoal: goal, bufferBehind: behind } });
  }
  // The next Short, as YouTube's own Shorts do: its list and the first pieces of sound and picture fetched while
  // this one plays, so a swipe starts it at once instead of after a spinner (#459). One ahead (about 1 MB); none
  // with data saver, or on the device's own player (iPhone, iPad), which Shaka doesn't drive.
  preloadShort(id) {
    if (!id || settings.dataSaver || this.native || !this.sp || !this.sp.preload) return;
    this.preloads ||= new Map();
    if (this.preloads.has(id)) return;
    for (const [k, p] of this.preloads) { this.preloads.delete(k); p.then((m) => m?.destroy(), () => { }); }
    this.preloads.set(id, this.sp.preload(`/api/p/dash/${id}.mpd`, 0).catch(() => null));
  }
  takePreload(id) {
    const p = this.preloads?.get(id);
    if (p) this.preloads.delete(id);
    return p || null;
  }
  dropPreloads() {
    for (const p of this.preloads?.values() || []) p.then((m) => m?.destroy(), () => { });
    this.preloads?.clear();
  }
  capHeight() {
    return Math.min(SERVER_MAX_H, this.userCap());
  }
  userCap() {
    // Default: always the best quality, on TVs too. A cap chosen in settings limits it; data saver means 480p or less.
    if (settings.dataSaver) return 480;
    const cap = settings.quality !== "auto" && settings.quality !== "max" ? +settings.quality : Infinity;
    return settings.fitScreen ? Math.min(cap, screenCap()) : cap;
  }
  applyDefaultQuality() {
    // if the video has 60 fps, 60 fps comes first
    let cap = this.capHeight();
    if (!this.live) this.restrict(cap);
    const hs = this.heights().filter((t) => Q(t) <= cap);
    if (!hs.length) { const all = this.heights(); if (all.length) this.setQuality(Q(all[all.length - 1])); return; }
    const top = Math.max(...hs.map((t) => Math.round(t.frameRate || 0)));
    // Settings → Frame rate (#411): resolution first takes the highest height (60 fps at it, pickHeight)
    const h = settings.fpsPref === "res" ? Q(hs[0]) : Q(hs.find((t) => Math.round(t.frameRate || 0) >= top - 1));
    this.setQuality(h);
  }
  dropWatch() {
    // When many frames drop (the device struggles with this codec) switch to another codec at the same height and frame rate. The quality stays.
    clearInterval(this.dropT);
    if (LG_TV && this.native && !this.live) { this.nativeWatch(); return; }
    let last = null, bad = 0, stuck = 0;
    this.dropT = setInterval(() => {
      const v = this.video, q = v.getVideoPlaybackQuality?.();
      if (!q || v.paused || !this.info || this.lockH == null) { last = q; stuck = 0; return; }
      // Not a single new frame for 8 s while seconds of video wait in the buffer: the decoder took the track and
      // gives nothing back (4K AV1 on some GPUs that say they play it smoothly). Another codec at the same
      // height, or else the next height down: this is the one case the quality goes down on its own.
      const b = v.buffered, ahead = b.length ? b.end(b.length - 1) - v.currentTime : 0;
      if (last && !this.live && q.totalVideoFrames === last.totalVideoFrames && v.readyState < 3 && ahead > 3) {
        if (++stuck >= 2) {
          stuck = 0;
          const cur = this.curTrack();
          if (cur) {
            this.badCodec.add(cur.videoCodec);
            const alt = this.tracks().find((t) => Q(t) === Q(cur) && t.videoCodec !== cur.videoCodec && !this.badCodec.has(t.videoCodec));
            const lower = this.heights().find((t) => Q(t) < Q(cur));
            if (alt) this.sp.selectVariantTrack(alt, true, 2);
            else if (lower) this.setQuality(Q(lower));
            if (alt || lower) toast($t("이 기기에서 {0}이 재생되지 않아 다른 화질로 바꿨어요", this.qLabel(cur)));
          }
        }
        last = q;
        return;
      }
      stuck = 0;
      if (last) {
        const tot = q.totalVideoFrames - last.totalVideoFrames, drop = q.droppedVideoFrames - last.droppedVideoFrames;
        bad = tot > 30 && drop / tot > 0.08 ? bad + 1 : 0;
        if (bad >= 2) {
          bad = 0;
          const cur = this.curTrack();
          const alt = this.tracks().find((t) => Q(t) === Q(cur) && Math.round(t.frameRate || 0) === Math.round(cur.frameRate || 0) && t.videoCodec !== cur.videoCodec && !this.badCodec.has(t.videoCodec));
          if (alt) {
            this.badCodec.add(cur.videoCodec);
            this.sp.selectVariantTrack(alt, true, 2);
            toast(`${$t("프레임이 빠져서 더 부드러운 코덱({0})으로 바꿨어요", alt.videoCodec.split(".")[0])}`);
          }
          // never lower the resolution automatically - only switch to another codec at the same resolution
        }
      }
      last = q;
    }, 4000);
  }
  // An LG TV's own player can stand still with seconds of video loaded and never say a word (#684): opened again at
  // the same place after 24 s, twice at most (counted anew after 2 minutes of playing)
  nativeWatch() {
    const info = this.info, v = this.video;
    let at = -1, still = 0, moving = 0, tries = 0, busy = false;
    const timer = this.dropT = setInterval(async () => {
      if (this.info !== info || !this.native) { clearInterval(timer); return; }
      if (busy) return;
      if (v.paused || v.seeking || v.ended || v.error || v.currentTime > v.duration - 3) { at = -1; still = 0; return; }
      if (v.currentTime !== at) { at = v.currentTime; still = 0; if (++moving >= 30) tries = 0; return; }
      moving = 0;
      if (++still < 6 || tries >= 2) return;
      still = 0; tries++; busy = true;
      const ok = await this.loadNative(info, at);
      busy = false;
      if (this.info !== info || this.dropT !== timer) return;
      if (ok) this.play();
      else this.on.reload?.(info.videoId, at);
    }, 4000);
  }
  guard() {
    // if the chosen quality changes (after an error etc.) return to another track of the same height
    if (this.lockH == null || !this.sp) return;
    const a = this.sp.getVariantTracks().find((t) => t.active);
    if (a && Q(a) !== this.lockH) {
      const t = this.pickHeight(this.lockH);
      if (t) this.sp.selectVariantTrack(t, false);
    }
  }
  curTrack() { return this.sp && this.sp.getVariantTracks().find((t) => t.active); }
  qLabel(t) {
    if (!t) return "";
    const fps = t.frameRate > 30 ? Math.round(t.frameRate) : "";
    return `${Q(t)}p${fps}`;
  }
  syncQualityLabel() {
    const t = this.curTrack();
    const b = this.q(".b-set");
    b.dataset.hd = !t ? "" : Q(t) >= 4320 ? "8K" : Q(t) >= 2160 ? "4K" : Q(t) >= 720 ? "HD" : "";
  }

  // ------------------------------------------------------------ captions
  captionList() {
    // YouTube gives no captions for live streams -> our server transcribes the audio (whisper)
    if (this.live && this.info) {
      if (this.native) return [];
      // one track per engine the server has; with several, the engine's name tells them apart
      const names = { whisper: "Whisper", sensevoice: "SenseVoice" };
      const engines = LIVE_CC_ENGINES.length ? LIVE_CC_ENGINES : ["whisper"];
      return engines.map((e) => ({
        label: $t("자동 받아쓰기 (실시간)") + (engines.length > 1 ? " · " + (names[e] || e) : ""),
        lang: "auto", url: `live:${this.info.videoId}:${e}`, liveCc: true, engine: e,
      }));
    }
    const list = (this.info?.captions || []).map((c) => ({ label: c.label, lang: c.language_code, url: c.url.replace(/^https?:\/\/[^/]+/, "") }));
    if (this.info && !this.live && !list.some((c) => c.lang.startsWith(LANG) && !/auto/i.test(c.label)) && list.length) {
      const name = (LANGS.find(([c]) => c === LANG) || [, LANG])[1];
      list.push({ label: $t("{0} (자동 번역)", name), lang: LANG, url: `/api/p/sub/${this.info.videoId}.vtt?tl=${LANG}`, tr: true });
    }
    // an add-on's tracks first in the menu, where they are seen without scrolling past every language
    if (this.info) for (const src of [...captionSources].reverse()) { try { list.unshift(...(src.list(this.info) || [])); } catch { } }
    return list;
  }
  setupCaptions() {
    const list = this.captionList();
    this.q(".b-cc").style.display = list.length ? "" : "none";
    if (!settings.captions || !list.length) return this.setCaption(null);
    const want = settings.capLang;
    // an add-on's tracks (e.g. captions a server makes, which take its time) are only chosen by hand
    const own = list.filter((c) => !c.poll);
    const pick = own.find((c) => c.lang.startsWith(want) && !/auto/i.test(c.label)) ||
      own.find((c) => c.lang.startsWith(want) && !c.tr) ||
      (settings.autoTranslate && want === LANG && own.find((c) => c.tr)) ||
      null;
    this.setCaption(pick);
  }
  async setCaption(c) {
    this.capTrack = c;
    if (this.voice) this.hush();
    this.cues = null;
    this.q(".b-cc").classList.toggle("on", !!c);
    this.renderCaption(true);
    clearInterval(this.liveCcT);
    this.liveCcT = null;
    this.liveCcSq = new Map();
    if (!c) return;
    if (c.liveCc) {
      this.cues = [];
      this.liveCcT = setInterval(() => this.liveCcPoll(c), 3000);
      this.liveCcPoll(c);
      return;
    }
    if (c.poll) {
      // a track that is still being made: show what there is, ask again until it is complete
      this.cues = [];
      const tick = async () => {
        if (this.capTrack !== c) return;
        try {
          const r = await c.poll();
          if (this.capTrack !== c) return;
          this.cues = (r.cues || []).map(([s, e, text]) => ({ s, e, text }));
          this.renderCaption(true);
          if (!r.done) this.liveCcT = setTimeout(tick, 4000);
        } catch { if (this.capTrack === c) toast($t("자막을 불러오지 못했어요")); }
      };
      tick();
      return;
    }
    const info = this.info;
    if (c.tr) {
      // machine translation: what is translated so far first (the rest in the original), then again until done
      const more = async () => {
        try {
          const r = await fetch(c.url + "&part=1", { credentials: "same-origin" });
          if (!r.ok) throw new Error(String(r.status));
          const t = await r.text();
          if (this.info !== info || this.capTrack !== c) return;
          this.cues = parseVtt(t);
          this.renderCaption(true);
          if (r.headers.get("X-Sub-Done") === "0") setTimeout(more, 1500);
        } catch { if (this.capTrack === c) toast($t("자막을 불러오지 못했어요")); }
      };
      return more();
    }
    try {
      const cues = parseVtt(await capText(c, info?.videoId));
      if (this.info === info && this.capTrack === c) { this.cues = cues; this.renderCaption(true); }
    } catch {
      if (this.capTrack === c) toast($t("자막을 불러오지 못했어요"));
    }
  }
  // segments of the current manifest: playback time <-> YouTube segment number (sq). The segment URL contains /sq/<number>/.
  liveRefs() {
    try {
      const m = this.sp.getManifest();
      const tr = this.curTrack();
      const v = m.variants.find((x) => tr && x.id === tr.id) || m.variants[0];
      const idx = (v.video || v.audio)?.segmentIndex;
      const out = [];
      if (!idx) return out;
      for (const ref of idx) {
        if (!ref) continue;
        const b = ref.getUris()[0].split("/").pop().replace(/\.ts.*$/, "");
        const sq = /\/sq\/(\d+)\//.exec(atob(b.replace(/-/g, "+").replace(/_/g, "/")))?.[1];
        if (sq) out.push({ sq: +sq, s: ref.getStartTime(), e: ref.getEndTime() });
      }
      return out;
    } catch { return []; }
  }
  async liveCcPoll(c) {
    if (this.capTrack !== c || !this.live) { clearInterval(this.liveCcT); this.liveCcT = null; return; }
    if (this.liveCcBusy) return;
    const refs = this.liveRefs();
    const t = this.video.currentTime;
    const cur = refs.find((r) => r.s <= t && t < r.e) || refs.find((r) => r.s > t);
    if (!cur) return;
    this.liveCcBusy = true;
    try {
      const r = await fetch(`/api/p/live/${this.info.videoId}/cc.json?from=${cur.sq}&to=${cur.sq + 12}&engine=${c.engine || ""}`, { credentials: "same-origin" });
      const j = await r.json();
      if (this.capTrack !== c) return;
      const bySq = new Map(refs.map((x) => [x.sq, x]));
      for (const [k, list] of Object.entries(j.cues || {})) {
        const ref = bySq.get(+k);
        if (ref) this.liveCcSq.set(+k, list.map(([a, b, text]) => ({ s: ref.s + a, e: ref.s + Math.min(b, a + 8), text })));
      }
      for (const k of [...this.liveCcSq.keys()]) if (k < cur.sq - 30) this.liveCcSq.delete(k);
      // one line at a time: a line ends when the next one starts, and repeated sentences are dropped
      const all = [...this.liveCcSq.values()].flat().sort((x, y) => x.s - y.s);
      const out = [];
      for (const c of all) {
        const prev = out[out.length - 1];
        if (out.slice(-3).some((p) => p.text === c.text)) continue;
        if (prev && prev.e > c.s) prev.e = c.s;
        out.push({ ...c });
      }
      this.cues = out;
    } catch { } finally { this.liveCcBusy = false; }
  }
  toggleCaptions() {
    if (this.capTrack) { this.setCaption(null); settings.captions = false; this.flash($t("자막 꺼짐")); }
    else {
      settings.captions = true;
      this.setupCaptions();
      if (!this.capTrack) { const l = this.captionList(); const c = l.find((x) => !x.poll) || l[0]; if (c) this.setCaption(c); }
      if (this.capTrack) this.flash(this.capTrack.label);
    }
  }
  // Voice-over: the captions read aloud by the device's own voice (speechSynthesis), the video turned down meanwhile.
  // Off again with the next video. A line that comes while the one before is still read is read faster, and only
  // the newest one waits, so the voice never falls far behind the picture.
  voiceOver(on) {
    this.voice = !!on;
    this.hush();
  }
  hush() {
    this.spoken = null;
    if (window.speechSynthesis) speechSynthesis.cancel();
    this.duck(false);
  }
  duck(on) {
    if (!!this.ducked === !!on) return;
    if (on) { this.ducked = { v: this.video.volume }; this.video.volume = this.ducked.v * 0.25; }
    else { const was = this.ducked.v; this.ducked = null; this.video.volume = was; }
  }
  speakCaption() {
    if (!this.voice || !this.capTrack || !this.cues || !window.speechSynthesis) return;
    if (this.video.paused) { if (this.ducked) this.hush(); return; }
    const t = this.video.currentTime;
    let c = null;
    for (const x of this.cues) { if (x.s > t) break; if (x.e > t) c = x; }
    if (!c || c === this.spoken) return;
    // rolling captions repeat the line before: only what is new is read
    const last = this.spoken ? this.spoken.text.split("\n") : [];
    const text = c.text.split("\n").filter((l) => !last.includes(l)).join(" ").replace(/\[[^\]]*\]|♪/g, "").trim();
    this.spoken = c;
    if (!text) return;
    const busy = speechSynthesis.speaking;
    if (speechSynthesis.pending) speechSynthesis.cancel();
    const u = new SpeechSynthesisUtterance(text);
    u.lang = this.capTrack.lang && this.capTrack.lang !== "auto" ? this.capTrack.lang : LANG;
    u.rate = Math.min(2, this.video.playbackRate * (busy ? 1.4 : 1.1));
    u.onstart = () => { if (this.voice) this.duck(true); };
    u.onend = u.onerror = () => { if (!speechSynthesis.speaking && !speechSynthesis.pending) this.duck(false); };
    speechSynthesis.speak(u);
  }
  renderCaption(force) {
    const box = this.q(".ytp-caption");
    if (!this.cues) { if (force || box.innerHTML) box.innerHTML = ""; return; }
    const t = this.video.currentTime;
    const act = [];
    for (const c of this.cues) { if (c.s > t) break; if (c.e > t) act.push(c); }
    const key = act.map((c) => c.s).join(",");
    if (!force && key === this.capKey) return;
    this.capKey = key;
    let lines = [];
    for (const c of act) for (const l of c.text.split("\n")) if (lines[lines.length - 1] !== l) lines.push(l);
    if (lines.length > 3) lines = lines.slice(-3);
    box.style.setProperty("--cs", settings.capSize / 100);
    box.style.setProperty("--cb", settings.capBg / 100);
    // each line in its own direction: an English line in an Arabic interface (or the other way round) keeps its "!" where it belongs
    box.innerHTML = lines.map((l) => `<span dir="auto">${esc(l)}</span>`).join("<br>");
  }

  // ------------------------------------------------------------ storyboards (seek previews)
  pickStoryboard(list) {
    if (!list || !list.length) return null;
    const s = [...list].filter((x) => x.templateUrl).sort((a, b) => b.width - a.width)[0];
    if (!s) return null;
    return { ...s, tpl: s.templateUrl.replace(/^https?:\/\/i\.ytimg\.com\/sb\//, "/sb/i/") };
  }
  sbFrame(t) {
    const s = this.sb;
    if (!s) return null;
    const per = s.storyboardWidth * s.storyboardHeight;
    let i = Math.min(s.count - 1, Math.max(0, Math.floor((t * 1000) / (s.interval || 1))));
    if (!s.interval) i = Math.min(s.count - 1, Math.floor((t / (this.range()[1] || 1)) * s.count));
    const sheet = Math.floor(i / per), p = i % per;
    return {
      url: s.tpl.replace("$M", sheet), w: s.width, h: s.height,
      x: (p % s.storyboardWidth) * s.width, y: Math.floor(p / s.storyboardWidth) * s.height,
      cols: s.storyboardWidth, rows: s.storyboardHeight,
    };
  }

  // ------------------------------------------------------------ progress bar
  drawSegs() {
    const [, dur0] = this.range();
    const dur = dur0 || this.info?.lengthSeconds || 1;
    const segs = this.chapters.length ? this.chapters : [{ start: 0, end: dur }];
    this.q(".ytp-segs").innerHTML = segs.map((c) =>
      `<div class="seg" style="flex:${Math.max(0.001, (c.end - c.start) / dur)}"><i class="ld"></i><i class="hv"></i><i class="pl"></i></div>`).join("");
    this.segEls = $$(".seg", this.q(".ytp-segs"));
    this.q(".ytp-sbmarks").innerHTML = this.segments.map((s) =>
      `<i style="left:${(s.start / dur) * 100}%;width:${s.cat === HIGHLIGHT ? "4px" : ((s.end - s.start) / dur) * 100 + "%"};background:${s.cat === HIGHLIGHT ? HIGHLIGHT_COLOR : SB_CATS[s.cat]?.[1] || "#0f0"}"></i>`).join("");
    this.q(".ytp-prog").classList.toggle("chaptered", segs.length > 1);
    this.drawHeat();
  }
  // "Most replayed": YouTube's wave over the progress bar, from /api/p/yt/heat (a hundred equal slices,
  // 0..1 each). Drawn as a smooth curve; shown while the pointer is on the bar, as on YouTube
  drawHeat() {
    const svg = this.q(".ytp-heat");
    const h = this.live ? null : this.heat;
    const dur = this.range()[1] || this.info?.lengthSeconds || 0;
    if (!svg) return;
    if (!h || !h.heat.length || !dur) { svg.innerHTML = ""; return; }
    const n = h.heat.length, w = 1000 * Math.min(1, (h.span || dur) / dur);
    const pts = h.heat.map((v, i) => [((i + 0.5) / n) * w, 100 - Math.max(0.04, v) * 92]);
    const f = (x) => x.toFixed(1);
    let d = `M0,100 L0,${f(pts[0][1])}`;
    pts.forEach(([x, y], i) => {
      const [px, py] = i ? pts[i - 1] : [0, pts[0][1]];
      const mx = (px + x) / 2;
      d += ` C${f(mx)},${f(py)} ${f(mx)},${f(y)} ${f(x)},${f(y)}`;
    });
    d += ` L${f(w)},${f(pts[n - 1][1])} L${f(w)},100 Z`;
    svg.innerHTML = `<path d="${d}"/>`;
  }
  paintProgress(hoverT) {
    const v = this.video;
    const [lo, hi] = this.range();
    const span = hi - lo || 1;
    const cur = this.scrubT ?? v.currentTime;
    let buf = cur;
    for (let i = 0; i < v.buffered.length; i++) if (v.buffered.start(i) <= cur + 0.5 && v.buffered.end(i) > buf) buf = v.buffered.end(i);
    const segs = this.chapters.length ? this.chapters : [{ start: lo, end: hi }];
    const f = (t, s) => Math.max(0, Math.min(1, (t - s.start) / ((s.end - s.start) || 1)));
    segs.forEach((s, i) => {
      const e = this.segEls?.[i];
      if (!e) return;
      e.children[0].style.transform = `scaleX(${f(buf, s)})`;
      e.children[1].style.transform = `scaleX(${hoverT != null ? f(hoverT, s) : 0})`;
      e.children[2].style.transform = `scaleX(${f(cur, s)})`;
    });
    this.q(".ytp-scrub").style.left = ((cur - lo) / span) * 100 + "%";
  }
  bindProgress() {
    const pg = this.q(".ytp-prog");
    const tip = this.q(".ytp-tip");
    const tAt = (x) => {
      const b = pg.getBoundingClientRect();
      const [lo, hi] = this.range();
      return lo + Math.max(0, Math.min(1, (x - b.left) / b.width)) * (hi - lo);
    };
    const showTip = (x) => {
      this.tipX = x;
      const t = tAt(x);
      this.hoverT = t;
      const b = pg.getBoundingClientRect();
      const fr = this.live ? null : this.sbFrame(t);
      const img = this.q(".ytp-tipimg");
      if (fr) {
        const scale = 160 / fr.w;
        img.style.cssText = `display:block;width:${fr.w * scale}px;height:${fr.h * scale}px;background-image:url("${fr.url}");` +
          `background-size:${fr.cols * fr.w * scale}px ${fr.rows * fr.h * scale}px;background-position:-${fr.x * scale}px -${fr.y * scale}px`;
        // while dragging, show that frame large over the whole video (the approach of pncsoares/youtube-video-player-clone, MIT)
        if (this.scrubbing) {
          const big = this.q(".ytp-scrubimg"), W = this.root.clientWidth, H = this.root.clientHeight;
          const s2 = Math.min(W / fr.w, H / fr.h), bw = fr.w * s2, bh = fr.h * s2;
          big.style.cssText = `display:block;left:${(W - bw) / 2}px;top:${(H - bh) / 2}px;width:${bw}px;height:${bh}px;background-image:url("${fr.url}");` +
            `background-size:${fr.cols * bw}px ${fr.rows * bh}px;background-position:-${fr.x * s2}px -${fr.y * s2}px`;
        }
      } else img.style.display = "none";
      const ch = this.chapters.find((c) => t >= c.start && t < c.end);
      // near the peak YouTube says "Most replayed" where the chapter name would be
      const hot = this.heat && this.heat.peak != null && Math.abs(t - this.heat.peak) <= Math.max(2, (this.range()[1] || 0) * 0.012);
      this.q(".ytp-tipchap").textContent = hot ? $t("가장 많이 다시 본 장면") : ch ? ch.title : "";
      // the SponsorBlock part under the pointer, named next to its timeline colour. Marks are painted in this.segments order,
      // so where they overlap the last one covering the pointer is the one on top. The highlight is painted 4px wide from its
      // start; only where no other mark is under the pointer does it also count up to 4px to its left, as it's hard to hit
      const near = (4 / (b.width || 1)) * ((this.range()[1] - this.range()[0]) || 0);
      const sb = this.live ? null : this.segments.filter((x) => x.cat === HIGHLIGHT ? t >= x.start && t <= x.start + near : t >= x.start && t < x.end).pop()
        || this.segments.find((x) => x.cat === HIGHLIGHT && t >= x.start - near && t < x.start);
      const sbEl = this.q(".ytp-tipsb");
      if (sb) {
        const [name, col] = sb.cat === HIGHLIGHT ? [$t("하이라이트"), HIGHLIGHT_COLOR] : SB_CATS[sb.cat] || [sb.cat, "#0f0"];
        sbEl.innerHTML = `<i style="background:${col}"></i>${esc(name)}`;
      }
      sbEl.classList.toggle("on", !!sb);
      this.q(".ytp-tiptime").textContent = this.live ? "-" + fmtTime(this.range()[1] - t) : fmtTime(t);
      tip.classList.add("show");
      const w = tip.offsetWidth, x0 = Math.max(4, Math.min(b.width - w - 4, x - b.left - w / 2));
      tip.style.left = x0 + "px";
    };
    pg.addEventListener("pointermove", (e) => { if (e.pointerType === "mouse" || this.scrubbing) showTip(e.clientX); });
    // SponsorBlock segments arrive after the page: redraw an open tooltip so it names the part already under the pointer
    this.refreshTip = () => { if (tip.classList.contains("show") && this.tipX != null) showTip(this.tipX); };
    pg.addEventListener("pointerleave", () => { if (!this.scrubbing) { tip.classList.remove("show"); this.hoverT = null; } });
    pg.addEventListener("pointerdown", (e) => {
      e.preventDefault();
      e.stopPropagation();
      this.scrubbing = true;
      this.root.classList.add("scrubbing");
      pg.setPointerCapture(e.pointerId);
      this.scrubT = tAt(e.clientX);
      showTip(e.clientX);
      const move = (ev) => { this.scrubT = tAt(ev.clientX); showTip(ev.clientX); };
      const up = (ev) => {
        pg.removeEventListener("pointermove", move);
        pg.removeEventListener("pointerup", up);
        pg.removeEventListener("pointercancel", up);
        this.scrubbing = false;
        this.root.classList.remove("scrubbing");
        this.q(".ytp-scrubimg").style.display = "none";
        const t = this.scrubT;
        this.scrubT = null;
        tip.classList.remove("show");
        this.hoverT = null;
        if (ev.type === "pointerup") this.seek(t);
      };
      pg.addEventListener("pointermove", move);
      pg.addEventListener("pointerup", up);
      pg.addEventListener("pointercancel", up);
    });
  }

  // ------------------------------------------------------------ video events
  bindVideo() {
    const v = this.video, r = this.root;
    v.addEventListener("play", () => { r.classList.remove("paused"); if (this.ended) { this.ended = false; r.classList.remove("ended"); } this.setIcons(); this.autoHide(); });
    v.addEventListener("pause", () => { r.classList.add("paused"); this.setIcons(); this.showCtl(true); this.on.progress?.(true); });
    v.addEventListener("playing", () => {
      this.setBuffering(false); r.classList.remove("poster"); this.hideErr();
      // public instances count how many videos are played (just the number, see stat() on the server)
      if (INSTANCE_PUBLIC && this.info && this.counted !== this.info) { this.counted = this.info; navigator.sendBeacon?.("/api/p/stat/play"); }
    });
    v.addEventListener("waiting", () => this.setBuffering(true));
    v.addEventListener("loadeddata", () => r.classList.remove("poster"));
    v.addEventListener("durationchange", () => this.drawSegs());
    v.addEventListener("volumechange", () => {
      // turned down for the voice-over (duck) isn't a volume anyone chose; changed by hand meanwhile is
      if (this.ducked) { if (Math.abs(v.volume - this.ducked.v * 0.25) > 0.01) this.ducked.v = v.volume; }
      else if (!v.muted && v.volume > 0) settings.volume = v.volume;
      if (!v.muted && this.autoMuted) { this.autoMuted = false; this.root.classList.remove("automuted"); }
      this.setIcons();
    });
    v.addEventListener("ratechange", () => {
      // held down for 2x, still loading or a late event for the rate the load set: not a speed to keep
      if (!this.info || !isPick(v.playbackRate, this.rate, { loading: this.rateLoading, held: this.root.classList.contains("held2x") })) return;
      this.rate = v.playbackRate;
      // for this video only; with "remember playback speed" it becomes the default speed too
      try { sessionStorage.setItem("yt.speed", JSON.stringify({ id: this.info.videoId, r: this.rate })); } catch { }
      if (settings.rememberSpeed) settings.speed = this.rate;
    });
    v.addEventListener("ended", () => {
      if (v.loop) return;
      this.setBuffering(false);   // a "waiting" right at the end would otherwise leave the spinner up for good
      this.ended = true;
      r.classList.add("ended");
      this.setIcons();
      this.on.progress?.(true);
      if (this.sleepAt === -1) { this.sleepAt = 0; toast($t("수면 타이머: 재생을 멈췄어요")); return; }
      this.on.ended?.();
    });
    v.addEventListener("enterpictureinpicture", () => r.classList.add("pip"));
    v.addEventListener("leavepictureinpicture", () => r.classList.remove("pip"));
    // native player failing mid-video (expired stream URL, dropped connection): same reopen-once path as Shaka's errors
    v.addEventListener("error", () => { if (this.native && this.nativeOk && this.info) { this.nativeOk = false; this.onError({ code: 1002 }); } });
    v.addEventListener("webkitpresentationmodechanged", () => r.classList.toggle("pip", v.webkitPresentationMode === "picture-in-picture"));
  }
  setBuffering(on) {
    // a spinner shown for every tiny wait (segment boundaries etc.) looks like flicker -> only after 0.4 s
    clearTimeout(this.bufT);
    if (on && (this.ended || this.video.ended)) on = false;   // nothing left to load once the video is over
    if (on) this.bufT = setTimeout(() => this.root.classList.add("buffering"), 400);
    else this.root.classList.remove("buffering");
  }
  setIcons() {
    const v = this.video;
    const playIc = this.ended ? "replay" : v.paused ? "play" : "pause";
    this.q(".b-play").innerHTML = icon(playIc);
    if (this._playIc !== playIc) {
      const c = this.q(".c-play");
      c.innerHTML = icon(playIc);
      if (this._playIc) { c.classList.remove("pop"); void c.offsetWidth; c.classList.add("pop"); }
      this._playIc = playIc;
    }
    this.q(".b-play").title = this.ended ? $t("다시 보기") : v.paused ? $t("재생 (k)") : $t("일시중지 (k)");
    this.q(".b-mute").innerHTML = icon(v.muted || v.volume === 0 ? "mute" : v.volume < 0.5 ? "vollow" : "vol");
    const sl = this.q(".ytp-volbar input");
    sl.value = v.muted ? 0 : v.volume;
    sl.style.setProperty("--p", (v.muted ? 0 : v.volume) * 100 + "%");
    this.q(".b-auto").classList.toggle("on", settings.autoplay);
    this.q(".b-auto").title = settings.autoplay ? $t("자동재생 사용") : $t("자동재생 사용 안함");
    const fs = !!(document.fullscreenElement || document.webkitFullscreenElement) || document.body.classList.contains("tvfull");
    this.q(".b-fs").innerHTML = icon(fs ? "fsx" : "fs");
    this.q(".b-theater").innerHTML = icon(this.mode === "theater" ? "theaterx" : "theater");
    this.root.classList.toggle("fs", fs);
    if (!fs) this.root.classList.remove("zoomed");   // filled only in fullscreen, as it was asked for there
    this.q(".b-next").style.display = this.next ? "" : "none";
    this.q(".c-next").style.visibility = this.next ? "" : "hidden";
    this.q(".b-prev").style.display = this.hasPrev ? "" : "none";
    this.q(".c-prev").style.visibility = this.hasPrev ? "" : "hidden";
  }

  // ------------------------------------------------------------ controls
  bindControls() {
    const r = this.root, v = this.video;
    // skip buttons this device does not have (e.g. PiP removed on TVs). A missing button must not stop the whole app.
    const on = (s, f) => this.q(s)?.addEventListener("click", (e) => { e.stopPropagation(); f(e); });
    on(".b-play", () => this.toggle());
    on(".c-play", () => this.toggle());
    on(".b-next", () => this.on.next?.());
    on(".c-next", () => this.on.next?.());
    on(".b-prev", () => this.on.prev?.());
    on(".c-prev", () => this.on.prev?.());
    on(".b-mute", () => { v.muted = !v.muted; if (!v.muted && v.volume === 0) v.volume = 0.5; });
    on(".b-auto", () => { settings.autoplay = !settings.autoplay; this.setIcons(); this.flash(settings.autoplay ? $t("자동재생 사용") : $t("자동재생 사용 안함")); });
    on(".b-cc", () => this.toggleCaptions());
    on(".b-set", () => (this.menuOpen ? this.closeMenu() : this.openMenu("main")));
    on(".b-mini", () => this.on.mini?.());
    on(".b-theater", () => this.on.theater?.());
    on(".b-fs", () => this.fullscreen());
    on(".b-like", () => this.on.vote?.("likes"));
    on(".b-dis", () => this.on.vote?.("dislikes"));
    on(".b-pip", () => this.pip());
    on(".ytp-unmute", () => this.unmute());
    on(".ytp-livebadge", () => this.seek(this.range()[1]));
    on(".ytp-chap", () => this.on.chapters?.());
    on(".ytp-skipbtn", () => { const s = this.pendingSkip; if (s) { this.seek(s.cat === HIGHLIGHT ? s.start : s.end); this.skipped.add(s); } });
    const sl = this.q(".ytp-volbar input");
    sl.addEventListener("input", () => { v.volume = +sl.value; v.muted = +sl.value === 0; });
    sl.addEventListener("click", (e) => e.stopPropagation());

    // swiped sideways on a touch screen: seeks, a minute and a half across the whole width; where it
    // lands shows in the middle and it jumps there when the finger lifts
    let sw = null, swallow = false;
    if (isTouch) {
      const box = this.q(".ytp-swipe");
      r.addEventListener("touchstart", (e) => {
        sw = null;
        if (e.touches.length !== 1 || this.mode === "mini" || this.mode === "shorts" || this.live || !(v.duration > 0)) return;
        if (e.target.closest(".ytp-bottom,.ytp-menu,.ytp-ctx,.ytp-end,.ytp-err,.ytp-skipbtn,.ytp-top")) return;
        const t = e.touches[0];
        sw = { x: t.clientX, y: t.clientY, on: false, base: v.currentTime, to: v.currentTime, tick: v.currentTime };
      }, { passive: true });
      r.addEventListener("touchmove", (e) => {
        if (!sw) return;
        const t = e.touches[0], dx = t.clientX - sw.x, dy = t.clientY - sw.y;
        if (!sw.on) {
          if (Math.abs(dy) > 12 && Math.abs(dy) > Math.abs(dx)) { sw = null; return; }
          if (Math.abs(dx) < 16) return;
          sw.on = true; sw.x = t.clientX;
          this.root.classList.add("swiping");
        }
        e.preventDefault();
        const span = Math.min(90, v.duration);
        const w = r.getBoundingClientRect().width || 1;
        sw.to = Math.max(0, Math.min(v.duration - 0.5, sw.base + (t.clientX - sw.x) / w * span));
        const by = sw.to - sw.base;
        box.querySelector("b").textContent = fmtTime(sw.to);
        box.querySelector("span").textContent = (by < 0 ? "-" : "+") + fmtTime(Math.abs(by));
        if (Math.abs(sw.to - sw.tick) >= 5) { sw.tick = sw.to; navigator.vibrate?.(6); }
      }, { passive: false });
      const end = () => {
        if (sw?.on) {
          this.root.classList.remove("swiping");
          if (Math.abs(sw.to - sw.base) > 0.3) this.seek(sw.to);
          swallow = true; setTimeout(() => { swallow = false; }, 400);
        }
        sw = null;
      };
      r.addEventListener("touchend", end);
      r.addEventListener("touchcancel", () => { this.root.classList.remove("swiping"); sw = null; });

      // two fingers in fullscreen, as in the apps and on YouTube: spread them to fill the screen (the edges cut
      // off), pinch them to see the whole picture again. Also keeps the browser from zooming the page.
      let pinch = null;
      const apart = (e) => Math.hypot(e.touches[0].clientX - e.touches[1].clientX, e.touches[0].clientY - e.touches[1].clientY);
      r.addEventListener("touchstart", (e) => {
        if (e.touches.length !== 2 || !this.root.classList.contains("fs")) { pinch = null; return; }
        if (sw?.on) this.root.classList.remove("swiping");
        sw = null;
        pinch = { d: apart(e) || 1, done: false };
      }, { passive: true });
      r.addEventListener("touchmove", (e) => {
        if (!pinch || e.touches.length !== 2) return;
        e.preventDefault();
        const k = apart(e) / pinch.d;
        if (pinch.done || (k < 1.15 && k > 0.87)) return;
        pinch.done = true;
        const fill = k > 1;
        if (fill === this.root.classList.contains("zoomed")) return;
        this.root.classList.toggle("zoomed", fill);
        this.flash(fill ? $t("화면에 맞게 확대") : $t("원래 크기"));
        navigator.vibrate?.(8);
      }, { passive: false });
      const pinchEnd = (e) => {
        if (!pinch || e.touches.length >= 2) return;
        if (pinch.done) { swallow = true; setTimeout(() => { swallow = false; }, 400); }
        pinch = null;
      };
      r.addEventListener("touchend", pinchEnd);
      r.addEventListener("touchcancel", pinchEnd);
    }

    // held down on the picture: twice the speed until let go, as YouTube (not on a live stream or past 2x)
    let holdT = null, held = null, hx = 0, hy = 0;
    const letGo = () => {
      clearTimeout(holdT); holdT = null;
      if (held === null) return;
      if (this.root.classList.contains("held2x")) v.playbackRate = held;   // not when a new video ended the hold
      held = null;
      this.root.classList.remove("held2x");
      swallow = true; setTimeout(() => { swallow = false; }, 400);
    };
    r.addEventListener("pointerdown", (e) => {
      if (e.button !== 0 || this.mode === "mini" || this.live || v.paused) return;
      if (e.target.closest(".ytp-bottom,.ytp-menu,.ytp-ctx,.ytp-end,.ytp-err,.ytp-center button,.ytp-skipbtn,.ytp-top")) return;
      hx = e.clientX; hy = e.clientY;
      clearTimeout(holdT);
      holdT = setTimeout(() => {
        holdT = null;
        if (sw?.on || v.paused || v.playbackRate >= 2 || this.rateLoading) return;
        held = v.playbackRate; v.playbackRate = 2;
        this.root.classList.add("held2x"); this.flash("2x ▸▸"); navigator.vibrate?.(10);
      }, 500);
    });
    r.addEventListener("pointermove", (e) => { if (holdT && Math.hypot(e.clientX - hx, e.clientY - hy) > 12) { clearTimeout(holdT); holdT = null; } });
    for (const n of ["pointerup", "pointercancel", "pointerleave"]) r.addEventListener(n, letGo);
    // a long press on a phone otherwise opens the browser's menu, or the player's own (below), over the video
    // while it plays at 2x (#407); the browser may fire it before the hold's 500 ms are up
    if (isTouch) r.addEventListener("contextmenu", (e) => { if (held !== null || holdT) { e.preventDefault(); e.stopImmediatePropagation(); } });

    // click / tap
    let lastTap = 0, tapT, taps = 0, tapSide = 0;
    r.addEventListener("click", (e) => {
      if (swallow) { swallow = false; return; }
      if (e.target.closest(".ytp-bottom,.ytp-menu,.ytp-ctx,.ytp-end,.ytp-err,.ytp-center button,.ytp-skipbtn,.ytp-top")) return;
      if (this.menuOpen || this.ctxOpen) { this.closeMenu(); this.closeCtx(); return; }
      if (this.autoMuted) { this.unmute(); return; }
      if (this.mode === "mini") { return; }
      if (this.mode === "shorts") { this.toggle(); return; }
      if (!isTouch) {
        // desktop: single = play/pause, double = fullscreen
        clearTimeout(tapT);
        if (Date.now() - lastTap < 300) { lastTap = 0; this.toggle(); this.fullscreen(); return; }
        lastTap = Date.now();
        this.toggle();
        return;
      }
      // touch: single = show/hide controls, double left/right = 10 s seek (keeps adding while tapping)
      const b = r.getBoundingClientRect();
      const side = e.clientX < b.left + b.width * 0.35 ? -1 : e.clientX > b.left + b.width * 0.65 ? 1 : 0;
      const now = Date.now();
      if (side && now - lastTap < 350 && (taps === 0 || side === tapSide)) {
        clearTimeout(tapT);
        taps++;
        tapSide = side;
        lastTap = now;
        this.seek(side * 10, true);
        this.seekFx(side, taps * 10);
        tapT = setTimeout(() => { taps = 0; }, 700);
        return;
      }
      if (taps && side === tapSide && now - lastTap < 700) { taps++; lastTap = now; this.seek(side * 10, true); this.seekFx(side, taps * 10); clearTimeout(tapT); tapT = setTimeout(() => { taps = 0; }, 700); return; }
      lastTap = now;
      taps = 0;
      clearTimeout(tapT);
      tapT = setTimeout(() => {
        if (r.classList.contains("ctl") && !v.paused) this.hideCtl(); else this.showCtl();
      }, side ? 260 : 0);
    });
    r.addEventListener("mousemove", () => { if (!isTouch) this.showCtl(); });
    r.addEventListener("mouseleave", () => { if (!v.paused && !this.menuOpen) this.hideCtl(); });
    r.addEventListener("contextmenu", (e) => { if (this.mode === "mini") return; e.preventDefault(); this.openCtx(e); });
    for (const n of ["fullscreenchange", "webkitfullscreenchange"]) document.addEventListener(n, () => { this.setIcons(); this.on.fullscreen?.(); });
  }
  // like / dislike of this video as the watch page has it: "likes", "dislikes", "" (neither) or null (no buttons).
  // The bar shows them in fullscreen only (#329); under the video are the page's own.
  setVote(to) {
    this.root.classList.toggle("vote", to != null);
    for (const [s, k] of [[".b-like", "likes"], [".b-dis", "dislikes"]]) {
      const b = this.q(s);
      b.classList.toggle("on", to === k);
      b.setAttribute("aria-pressed", to === k);
    }
  }
  showCtl(stay) {
    this.root.classList.add("ctl");
    clearTimeout(this.hideT);
    if (!stay) this.autoHide();
  }
  autoHide() {
    clearTimeout(this.hideT);
    this.hideT = setTimeout(() => {
      if (!this.video.paused && !this.menuOpen && !this.scrubbing && (onTV() || !this.root.matches(".ytp-bottom:hover, .ytp-bottom *:hover"))) this.hideCtl();
      else if (!this.video.paused) this.autoHide();
    }, isTouch ? 3000 : 2500);
  }
  hideCtl() {
    if (this.menuOpen || this.scrubbing) return;
    // keep it up while the keyboard or a TV remote is on its buttons, but not because a button was clicked
    // (a clicked button, the fullscreen one say, keeps the focus and the bar never went away)
    const a = document.activeElement;
    if (this.q(".ytp-bar").contains(a) && a.matches?.(":focus-visible")) return;
    if (this.q(".ytp-bottom").matches(":hover") && !isTouch && !onTV()) return;
    this.root.classList.remove("ctl");
  }
  bezel(name) {
    const b = this.q(".ytp-bezel");
    b.innerHTML = icon(name);
    b.classList.remove("go");
    void b.offsetWidth;
    b.classList.add("go");
  }
  /** the next chapter, or back to this one's start (near its start, to the one before); false without chapters */
  chapterStep(d) {
    const list = this.chapters, t = this.video.currentTime;
    if (!list.length) return false;
    let at = list.length - 1;
    while (at > 0 && list[at].start > t + 0.5) at--;
    const to = d > 0 ? list[at + 1] : t - list[at].start > 3 ? list[at] : list[Math.max(0, at - 1)];
    if (to) { this.seek(to.start); this.flash(to.title); }
    return true;
  }
  seekFx(side, n) {
    const f = this.q(side < 0 ? ".ytp-seekfx.l" : ".ytp-seekfx.r");
    f.querySelector("span").textContent = $t("{0}초", n);
    f.classList.remove("go");
    void f.offsetWidth;
    f.classList.add("go");
  }
  flash(text) {
    const f = this.q(".ytp-flash");
    f.textContent = text;
    f.classList.remove("go");
    void f.offsetWidth;
    f.classList.add("go");
  }

  async fullscreen() {
    const r = this.root, v = this.video;
    const fsEl = document.fullscreenElement || document.webkitFullscreenElement;
    if (fsEl) {
      (document.exitFullscreen || document.webkitExitFullscreen).call(document);
      return;
    }
    if (r.requestFullscreen) {
      try {
        await r.requestFullscreen({ navigationUI: "hide" });
        const vw = v.videoWidth, vh = v.videoHeight;
        if (screen.orientation?.lock && vw > vh) screen.orientation.lock("landscape").catch(() => { });
      } catch { }
    } else if (r.webkitRequestFullscreen) r.webkitRequestFullscreen();
    else if (v.webkitEnterFullscreen) v.webkitEnterFullscreen();   // iPhone
  }
  async pip() {
    const v = this.video;
    try {
      // iPhone's native player: Safari's own Picture-in-Picture, the one that floats over other apps
      if (this.native && v.webkitSupportsPresentationMode?.("picture-in-picture")) {
        v.webkitSetPresentationMode(v.webkitPresentationMode === "picture-in-picture" ? "inline" : "picture-in-picture");
        return;
      }
      if (document.pictureInPictureElement) await document.exitPictureInPicture();
      else await this.video.requestPictureInPicture();
    } catch { toast($t("PIP 를 열 수 없어요")); }
  }

  // ------------------------------------------------------------ settings menu
  openMenu(page) {
    this.menuOpen = true;
    this.showCtl(true);
    const m = this.q(".ytp-menu");
    m.innerHTML = this.menuHtml(page);
    m.classList.add("show");
    m.onclick = (e) => {
      e.stopPropagation();
      const it = e.target.closest("[data-a]");
      if (!it) return;
      this.menuAct(it.dataset.a, it.dataset.v);
    };
    const inp = m.querySelector("input[type=range]");
    if (inp) inp.oninput = () => { this.video.playbackRate = +inp.value; m.querySelector(".spdv").textContent = (+inp.value).toFixed(2) + "x"; };
  }
  closeMenu() {
    this.menuOpen = false;
    this.q(".ytp-menu").classList.remove("show");
    if (!this.video.paused) this.autoHide();
  }
  menuHtml(page) {
    const v = this.video;
    const row = (a, ic, label, val, vv = "") => `<div class="mi" data-a="${a}" data-v="${esc(vv)}">${icon(ic)}<span class="lb">${label}</span><span class="vl">${val}</span>${a.startsWith("go:") ? icon("right", "ar") : ""}</div>`;
    const tog = (a, ic, label, on) => `<div class="mi" data-a="${a}">${icon(ic)}<span class="lb">${label}</span><span class="tg ${on ? "on" : ""}"><i></i></span></div>`;
    const head = (t) => `<div class="mh" data-a="go:main">${icon("left")}<span>${t}</span></div>`;
    const opt = (a, v2, label, sel, sub = "") => `<div class="mo ${sel ? "sel" : ""}" data-a="${a}" data-v="${v2}">${sel ? icon("check") : "<i class=sp></i>"}<span>${label}</span>${sub ? `<em>${sub}</em>` : ""}</div>`;
    if (page === "main") {
      const t = this.curTrack();
      const caps = this.captionList();
      const auds = this.audioOpts();
      const sleepTxt = this.sleepAt === -1 ? $t("동영상 끝날 때") : this.sleepAt ? $t("{0}분", Math.ceil((this.sleepAt - Date.now()) / 60000)) : $t("사용 안함");
      return [
        tog("ambient", "ambient", $t("앰비언트 모드"), settings.ambient),
        caps.length ? row("go:cc", "cc", `${$t("자막 ({0})", caps.length)}`, this.capTrack ? esc(this.capTrack.label) : $t("사용 안함")) : "",
        row("go:speed", "speed", $t("재생 속도"), v.playbackRate === 1 ? $t("표준") : v.playbackRate + ""),
        this.native ? (this.nativeHeights().length > 1 ? row("go:quality", "tune", $t("화질"), this.nativeHeights().find((x) => x.q === this.nativeQ())?.label || "") : "")
          : this.live && !this.tracks().length ? "" : row("go:quality", "tune", $t("화질"), this.qLabel(t)),
        auds.length > 1 ? row("go:audio", "audio", $t("오디오 트랙"), esc(this.curAudio()?.label || "")) : "",
        row("go:sleep", "timer", $t("수면 타이머"), sleepTxt),
        tog("loop", "loop", $t("반복 재생"), v.loop),
        tog("stats", "info", $t("전문가용 통계"), this.statsOn),
      ].join("");
    }
    if (page === "speed") {
      return head($t("재생 속도")) +
        `<div class="spd"><span class="spdv">${v.playbackRate.toFixed(2)}x</span><input type="range" min="0.25" max="4" step="0.05" value="${v.playbackRate}"></div>` +
        SPEEDS.map((s) => opt("speed", s, s === 1 ? $t("표준") : s, Math.abs(v.playbackRate - s) < 0.001)).join("");
    }
    if (page === "quality" && this.native) {
      return head($t("화질")) + this.nativeHeights().map((x) => opt("quality", x.q, x.label, x.q === this.nativeQ(), x.q >= 720 ? "HD" : "")).join("");
    }
    if (page === "quality") {
      const t = this.curTrack();
      return head($t("화질")) + this.heights().map((x) =>
        opt("quality", Q(x), this.qLabel(x), this.lockH === Q(x), Q(x) >= 4320 ? "8K" : Q(x) >= 2160 ? "4K" : Q(x) >= 720 ? "HD" : "")).join("");
    }
    if (page === "cc") {
      return head($t("자막")) + opt("cc", "", $t("사용 안함"), !this.capTrack) +
        (window.speechSynthesis && this.capTrack ? `<div class="mi" data-a="voice">${icon("audio")}<span class="lb">${$t("자막 소리로 읽기")}</span><span class="tg ${this.voice ? "on" : ""}"><i></i></span></div>` : "") +
        this.captionList().map((c, i) => opt("cc", i, esc(c.label), this.capTrack && this.capTrack.url === c.url)).join("") +
        `<div class="mo" data-a="go:capstyle"><i class=sp></i><span>${$t("옵션 (크기·배경)")}</span></div>`;
    }
    if (page === "capstyle") {
      return `<div class="mh" data-a="go:cc">${icon("left")}<span>${$t("자막 옵션")}</span></div>` +
        [50, 75, 100, 150, 200].map((s) => opt("capsize", s, `${$t("글자 크기 {0}%", s)}`, settings.capSize === s)).join("") +
        [0, 50, 75, 100].map((s) => opt("capbg", s, `${$t("배경 불투명도 {0}%", s)}`, settings.capBg === s)).join("");
    }
    if (page === "audio") {
      const cur = this.curAudio()?.key;
      return head($t("오디오 트랙")) + this.audioOpts().map((o) => opt("audio", esc(o.key), esc(o.label), o.key === cur)).join("");
    }
    if (page === "sleep") {
      return head($t("수면 타이머")) + opt("sleep", 0, $t("사용 안함"), !this.sleepAt) +
        [10, 15, 20, 30, 45, 60].map((m) => opt("sleep", m, $t("{0}분", m), false)).join("") +
        (this.live ? "" : opt("sleep", -1, $t("동영상 끝날 때"), this.sleepAt === -1));
    }
    return "";
  }
  menuAct(a, val) {
    const v = this.video;
    if (a.startsWith("go:")) return this.openMenu(a.slice(3));
    if (a === "ambient") { settings.ambient = !settings.ambient; this.on.ambient?.(); return this.openMenu("main"); }
    if (a === "loop") { v.loop = !v.loop; this.flash(v.loop ? $t("반복 재생 켜짐") : $t("반복 재생 꺼짐")); return this.openMenu("main"); }
    if (a === "stats") { this.statsOn = !this.statsOn; this.q(".ytp-stats").classList.toggle("show", this.statsOn); return this.closeMenu(); }
    if (a === "speed") { v.playbackRate = +val; this.flash(val + "x"); return this.closeMenu(); }
    if (a === "quality" && this.native) { this.setNativeQuality(+val); return this.closeMenu(); }
    if (a === "quality") { this.setQuality(+val); this.rememberQuality(+val); return this.closeMenu(); }
    if (a === "cc") {
      const c = val === "" ? null : this.captionList()[+val];
      settings.captions = !!c;
      // (a live stream's own transcript has no language, "auto": kept, it left later videos without their captions)
      if (c && !c.poll && !c.liveCc) settings.capLang = c.lang.split("-")[0];
      this.setCaption(c);
      return this.closeMenu();
    }
    if (a === "voice") { this.voiceOver(!this.voice); return this.openMenu("cc"); }
    if (a === "capsize") { settings.capSize = +val; this.renderCaption(true); return this.openMenu("capstyle"); }
    if (a === "capbg") { settings.capBg = +val; this.renderCaption(true); return this.openMenu("capstyle"); }
    if (a === "audio") {
      const o = this.audioOpts().find((x) => x.key === val);
      if (o) settings[this.audioPref()] = o.orig ? "" : o.lang;   // remembered for the next videos; the original = no preference
      this.pickAudio(val);
      return this.closeMenu();
    }
    if (a === "sleep") {
      const m = +val;
      this.sleepAt = m === -1 ? -1 : m ? Date.now() + m * 60000 : 0;
      toast(m === -1 ? $t("이 동영상이 끝나면 멈춰요") : m ? `${$t("{0}분 뒤에 멈춰요", m)}` : $t("수면 타이머 꺼짐"));
      return this.closeMenu();
    }
  }
  /** the audio tracks: one per language and role, the original first, then by name */
  audioOpts() {
    // iPhone and iPad, the device's own player: the tracks of the server's HLS (the original first, as its default)
    if (this.native) {
      const L = this.video.audioTracks;
      if (!L || L.length < 2) return [];
      const out = [];
      for (let i = 0; i < L.length; i++) {
        const t = L[i];
        const desc = /desc/i.test(t.kind || "") || /description/i.test(t.label || "");
        const o = { key: "n|" + i, idx: i, lang: t.language || "", orig: i === 0 && !desc, desc };
        out.push({ ...o, label: o.lang ? audioName(o) : t.label || "Audio " + (i + 1) });
      }
      return out;
    }
    if (!this.sp) return [];
    const m = new Map();
    for (const t of this.sp.getVariantTracks()) {
      const k = audioKey(t);
      if (!m.has(k) && t.language && t.language !== "und") {
        const roles = t.audioRoles || t.roles || [];
        m.set(k, { key: k, lang: t.language, orig: roles.includes("main"), desc: roles.includes("description") });
      }
    }
    const opts = [...m.values()].map((o) => ({ ...o, label: audioName(o) }));
    return opts.sort((a, b) => b.orig - a.orig || a.desc - b.desc || a.label.localeCompare(b.label, LOCALE));
  }
  curAudio() {
    if (this.native) { const L = this.video.audioTracks; return this.audioOpts().find((o) => L[o.idx]?.enabled) || null; }
    const t = this.curTrack();
    return t ? this.audioOpts().find((o) => o.key === audioKey(t)) : null;
  }
  /** switch the audio, keeping the picture at the same height */
  pickAudio(key) {
    if (this.native) {
      const L = this.video.audioTracks, i = +key.split("|")[1];
      if (L && L[i]) for (let j = 0; j < L.length; j++) L[j].enabled = j === i;
      return;
    }
    const cur = this.curTrack();
    const h = this.lockH || (cur ? Q(cur) : 0);
    const fps = (t) => Math.round(t.frameRate || 0);
    const ts = this.sp.getVariantTracks().filter((t) => audioKey(t) === key);
    if (!ts.length) return;
    // the same height, then the same video codec, then the highest frame rate and bitrate
    const best = ts.sort((a, b) => (Math.abs(Q(a) - h) - Math.abs(Q(b) - h)) ||
      ((b.videoCodec === cur?.videoCodec) - (a.videoCodec === cur?.videoCodec)) || fps(b) - fps(a) || soundRank(a) - soundRank(b) || b.bandwidth - a.bandwidth)[0];
    if (cur && best.id === cur.id) return;
    this.sp.selectVariantTrack(best, true, 4);
    this.syncQualityLabel?.();
  }
  /** which language picked last applies: Shorts keep their own (#465), regular videos theirs */
  audioPref() { return this.mode === "shorts" ? "shortsAudioLang" : "audioLang"; }
  /** on load: the language picked last time if this video has it, else the original */
  startAudio() {
    const opts = this.audioOpts();
    if (opts.length < 2) return;
    const lang = settings[this.audioPref()];
    const want = (lang && opts.find((o) => o.lang.split("-")[0] === lang.split("-")[0] && !o.desc && !o.orig)) ||
      opts.find((o) => o.orig);
    if (want && this.curAudio()?.key !== want.key) this.pickAudio(want.key);
  }

  /** a part this person has just marked: skipped here from now on, as if it had come with the video */
  addPart(s) {
    this.segments = [...this.segments, s];
    this.drawSegs();
  }

  // ------------------------------------------------------------ context menu
  openCtx(e) {
    const c = this.q(".ytp-ctx");
    const v = this.video;
    const items = [
      ["loop", "loop", $t("반복 재생"), v.loop],
      ["url", "link", $t("동영상 URL 복사")],
      ["urlt", "link", $t("현재 시간에 동영상 URL 복사")],
      ["yt", "open", $t("YouTube 에서 열기")],
      ["pip", "pip", $t("PIP 모드")],
      ["stats", "info", $t("전문가용 통계")],
      ...(settings.sponsor && !this.live && !this.root.classList.contains("shorts") ? [["sb", "flag", $t("SponsorBlock에 구간 알리기")]] : []),
      ["keys", "keyboard", $t("단축키")],
    ];
    c.innerHTML = items.map(([a, ic, l, on]) => `<div class="mi" data-a="${a}">${icon(ic)}<span class="lb">${l}</span>${on ? icon("check") : ""}</div>`).join("");
    const b = this.root.getBoundingClientRect();
    c.classList.add("show");
    c.style.left = Math.min(e.clientX - b.left, b.width - c.offsetWidth - 8) + "px";
    c.style.top = Math.min(e.clientY - b.top, b.height - c.offsetHeight - 8) + "px";
    this.ctxOpen = true;
    c.onclick = (ev) => {
      ev.stopPropagation();
      const a = ev.target.closest("[data-a]")?.dataset.a;
      this.closeCtx();
      const id = this.info?.videoId;
      if (a === "loop") { v.loop = !v.loop; this.flash(v.loop ? $t("반복 재생 켜짐") : $t("반복 재생 꺼짐")); }
      if (a === "url") copy(`${location.origin}/watch?v=${id}`);
      if (a === "urlt") copy(`${location.origin}/watch?v=${id}&t=${Math.floor(v.currentTime)}`);
      if (a === "yt") window.open(`https://www.youtube.com/watch?v=${id}&t=${Math.floor(v.currentTime)}`, "_blank", "noopener");
      if (a === "pip") this.pip();
      if (a === "stats") { this.statsOn = !this.statsOn; this.q(".ytp-stats").classList.toggle("show", this.statsOn); }
      if (a === "sb") import("./sbsubmit.js").then((m) => m.submitPart(this));
      if (a === "keys") this.on.keys?.();
    };
  }
  closeCtx() { this.ctxOpen = false; this.q(".ytp-ctx").classList.remove("show"); }

  // ------------------------------------------------------------ end screen / errors
  // Update only the preview so a late recommendation keeps the timer and button handlers.
  updateEndCard(next) {
    const card = this.q(".ytp-end.show .nx-card");
    if (!card) return;
    if (!next) return this.hideEnd();
    card.querySelector("img").src = `/vi/${next.id}/mqdefault.jpg`;
    card.querySelector(".nx-t").textContent = next.title || "";
    card.querySelector(".nx-a").textContent = next.author || "";
  }
  showEnd(next, seconds, onGo, onCancel) {
    const e = this.q(".ytp-end");
    if (!next) return this.hideEnd();
    e.innerHTML = `
      <div class="nx">
        <div class="nx-h">${$t("다음 동영상")} <b class="cnt">${seconds}</b></div>
        <div class="nx-card"><img alt=""><div><div class="nx-t"></div><div class="nx-a"></div></div></div>
        <div class="nx-b"><button class="cancel">${$t("취소")}</button><button class="go">${$t("지금 재생")}</button></div>
      </div>`;
    e.classList.add("show");
    this.updateEndCard(next);
    this.showCtl(true);
    let n = seconds;
    clearInterval(this.endT);
    this.endT = setInterval(() => {
      n--;
      const c = e.querySelector(".cnt");
      if (c) c.textContent = n;
      if (n <= 0) { clearInterval(this.endT); this.hideEnd(); onGo(); }
    }, 1000);
    e.querySelector(".go").onclick = (ev) => { ev.stopPropagation(); clearInterval(this.endT); this.hideEnd(); onGo(); };
    e.querySelector(".cancel").onclick = (ev) => { ev.stopPropagation(); clearInterval(this.endT); this.hideEnd(); onCancel?.(); };
    e.querySelector(".nx-card").onclick = (ev) => { ev.stopPropagation(); clearInterval(this.endT); this.hideEnd(); onGo(); };
  }
  hideEnd() { clearInterval(this.endT); this.q(".ytp-end").classList.remove("show"); }
  onError(err) {
    const d = err || {};
    console.warn("player error", d);
    const status = d.data && d.data[1];
    if (d.code === 1001 && status === 401) {
      return this.showErr($t("로그인이 끝났어요"), $t("다시 로그인"), () => {
        toGate(`${location.origin}/watch?v=${this.info?.videoId}&t=${Math.floor(this.video.currentTime)}`);
      });
    }
    // the video URL expired (403) or the connection dropped: reopen once at the same time
    // (a link that expires after an hour of playing may reopen again: the count starts over a minute after the last one)
    if (this.retriedAt && Date.now() - this.retriedAt > 60000) this.retried = 0;
    // Samsung's 2026 TVs refuse some videos in MediaSource (3014), and would again on every try: the TV's own player
    // then, from the same place, for the rest of the visit
    if (SAMSUNG_TV && d.category === 3 && !this.ownPlayer && this.info) {
      this.ownPlayer = true;
      return this.on.reload?.(this.info.videoId, this.video.currentTime);
    }
    if (this.info && this.retried < 2 && (d.code === 1001 || d.code === 1002 || d.code === 3016 || d.category === 3)) {
      this.retried++;
      this.retriedAt = Date.now();
      // not decoded the second time either: another codec at this height, where there is one
      const bad = d.category === 3 && this.retried === 2 && this.curTrack()?.videoCodec;
      if (bad) this.badCodec.add(bad);
      const t = this.video.currentTime, info = this.info;
      this.on.reload?.(info.videoId, t);
      return;
    }
    if (d.severity === 1) return;   // recoverable errors are handled by Shaka itself
    this.showErr(`${$t("재생 중 문제가 생겼어요 (오류 {0})", d.code || "?")}`, $t("다시 시도"), () => { this.yielded = false; this.on.reload?.(this.info?.videoId, this.video.currentTime); });
  }
  showErr(msg, btn, fn) {
    const e = this.q(".ytp-err");
    e.innerHTML = `<div>${icon("info")}<p>${esc(msg)}</p>${btn ? `<button>${esc(btn)}</button>` : ""}</div>`;
    e.classList.add("show");
    this.root.classList.remove("buffering");
    const b = e.querySelector("button");
    if (b) b.onclick = (ev) => { ev.stopPropagation(); this.hideErr(); fn(); };
    // no network: tried again by itself once it is back
    if (b && btn === $t("다시 시도") && !navigator.onLine)
      addEventListener("online", () => { if (b.isConnected && e.classList.contains("show")) b.click(); }, { once: true });
  }
  hideErr() { this.q(".ytp-err").classList.remove("show"); }

  // ------------------------------------------------------------ periodic work (progress bar, captions, SponsorBlock, stats, sleep timer)
  loop() {
    // drawing (progress bar, captions) runs in rAF only while the page is visible,
    // skipping, the sleep timer and the clock run on a timer so they work with the screen off (background playback)
    let lastStats = 0;
    const draw = () => {
      // no video: look again in a quarter second instead of running every frame for nothing
      if (!this.info) { setTimeout(() => requestAnimationFrame(draw), 250); return; }
      requestAnimationFrame(draw);
      const now = performance.now();
      if (this.root.classList.contains("ctl") || this.scrubbing || this.mode === "mini" || this.mode === "shorts") this.paintProgress(this.hoverT);
      this.renderCaption();
      if (this.statsOn && now - lastStats > 500) { lastStats = now; this.renderStats(); }
    };
    requestAnimationFrame(draw);
    setInterval(() => {
      if (!this.info) return;
      const v = this.video;
      const [, hi] = this.range();
      if (this.live) {
        this.q(".ytp-livebadge").classList.toggle("edge", hi - v.currentTime < 30);
      } else {
        const cur = fmtTime(this.scrubT ?? v.currentTime), dur = fmtTime(hi);
        if (this.q(".t-cur").textContent !== cur) this.q(".t-cur").textContent = cur;
        if (this.q(".t-dur").textContent !== dur) this.q(".t-dur").textContent = dur;
      }
      const ch = this.chapters.find((c) => v.currentTime >= c.start && v.currentTime < c.end);
      const cb = this.q(".ytp-chap");
      // the title isolated in its own direction (U+2068 … U+2069): an Arabic one keeps its "?" at its end in the left-to-right bar
      const txt = ch ? `• \u2068${ch.title}\u2069` : "";
      if (cb.dataset.t !== txt) { cb.dataset.t = txt; cb.innerHTML = txt ? `${esc(txt)} ${icon("right")}` : ""; }
      this.sponsorCheck();
      this.speakCaption();
      if (this.sleepAt > 0 && Date.now() > this.sleepAt) { this.sleepAt = 0; v.pause(); toast($t("수면 타이머: 재생을 멈췄어요")); }
      this.on.tick?.(v.currentTime);
      if (!this.musicOn && "mediaSession" in navigator && navigator.mediaSession.setPositionState && !this.live && isFinite(v.duration)) {
        try { navigator.mediaSession.setPositionState({ duration: v.duration, playbackRate: v.playbackRate, position: Math.min(v.currentTime, v.duration) }); } catch { }
      }
    }, 250);
    setInterval(() => { if (this.info && !this.video.paused) this.on.progress?.(false); }, 10000);
  }
  sponsorCheck() {
    const v = this.video, t = v.currentTime;
    const btn = this.q(".ytp-skipbtn");
    // where the last check found the video: was a part played into, or jumped into
    const before = this.sbLast ?? -1;
    this.sbLast = t;
    // where segments overlap, the auto-skip categories win
    const hits = this.segments.filter((x) => x.cat !== HIGHLIGHT && t >= x.start && t < x.end - 0.3);
    const s = hits.find((x) => settings.sponsorCats.includes(x.cat) && !this.skipped.has(x)) || hits[0];
    this.pendingSkip = s;
    if (!s) {
      // the highlight: offered in the first 20 seconds, while it is still ahead
      const hl = this.segments.find((x) => x.cat === HIGHLIGHT && !this.skipped.has(x) && t < x.start - 2 && t < 20);
      this.pendingSkip = hl;
      if (hl) { btn.innerHTML = `${$t("하이라이트로 이동")} ${icon("skip")}`; btn.classList.add("show"); }
      else btn.classList.remove("show");
      return;
    }
    const auto = settings.sponsorCats.includes(s.cat);
    // skipped by itself only when playing ran into it: a jump into the part means it is wanted (#118)
    if (auto && !this.skipped.has(s) && !v.paused && !(before >= s.start - 3 && before <= t)) this.skipped.add(s);
    if (auto && !this.skipped.has(s) && !v.paused) {
      this.skipped.add(s);
      v.currentTime = s.end;
      toast(`${$t("{0} 건너뜀", SB_CATS[s.cat]?.[0] || $t("구간"))}`, $t("실행취소"), () => { v.currentTime = s.start; });
      btn.classList.remove("show");
      return;
    }
    if (!auto || this.skipped.has(s)) {
      btn.innerHTML = `${$t("{0} 건너뛰기 {1}", esc(SB_CATS[s.cat]?.[0] || $t("구간")), icon("skip"))}`;
      btn.classList.add("show");
    }
  }
  renderStats() {
    const s = this.sp?.getStats?.() || {};
    const t = this.curTrack() || {};
    const v = this.video;
    let buf = 0;
    for (let i = 0; i < v.buffered.length; i++) if (v.buffered.start(i) <= v.currentTime && v.buffered.end(i) >= v.currentTime) buf = v.buffered.end(i) - v.currentTime;
    const q = v.getVideoPlaybackQuality?.() || {};
    const rows = [
      [$t("동영상 ID"), this.info?.videoId],
      [$t("화면 / 프레임"), `${$t("{0}x{1}*{2} / 손실 {3} / {4}", this.root.clientWidth, this.root.clientHeight, devicePixelRatio, q.droppedVideoFrames ?? s.droppedFrames ?? 0, q.totalVideoFrames ?? s.decodedFrames ?? 0)}`],
      [$t("현재 / 최적 해상도"), `${v.videoWidth}x${v.videoHeight}@${Math.round(t.frameRate || 0)}fps / ${t.width || "?"}x${t.height || "?"}`],
      [$t("60프레임 버전"), this.tracks().some((x) => (x.frameRate || 0) > 48) ? $t("있음 (사용 중: ") + (t.frameRate > 48 ? $t("예") : $t("아니오")) + ")" : $t("없음 (올린 영상이 30프레임)")],
      [$t("코덱"), `${t.videoCodec || "?"} (${t.originalVideoId || t.id || ""}) / ${t.audioCodec || "?"}`],
      [$t("볼륨"), `${Math.round(v.volume * 100)}%${v.muted ? $t(" (음소거)") : ""}`],
      [$t("연결 속도"), `${Math.round((s.estimatedBandwidth || 0) / 1000).toLocaleString()} Kbps`],
      [$t("트랙 비트레이트"), `${Math.round((t.bandwidth || 0) / 1000).toLocaleString()} Kbps`],
      [$t("버퍼 상태"), `${buf.toFixed(2)} s`],
      this.live ? [$t("실시간 지연"), `${(this.range()[1] - v.currentTime).toFixed(1)} s`] : null,
      [$t("재생 속도"), v.playbackRate + "x"],
      [$t("모드"), this.live ? $t("HLS 실시간") : "DASH"],
    ].filter(Boolean);
    this.q(".ytp-stats").innerHTML = `<button class="x">${icon("close")}</button>` + rows.map(([k, x]) => `<div><b>${k}</b><span>${esc(x)}</span></div>`).join("");
    this.q(".ytp-stats .x").onclick = (e) => { e.stopPropagation(); this.statsOn = false; this.q(".ytp-stats").classList.remove("show"); };
  }

  // ------------------------------------------------------------ ambient mode (video colours glowing behind it)
  ambientTo(canvas) {
    this.ambCanvas = canvas;
    if (this.ambT) return;
    this.ambT = setInterval(() => {
      const c = this.ambCanvas, v = this.video;
      // Copying a large hardware-decoded frame breaks the accelerated path: frames collapse and flicker (down to 1 fps at 8K).
      // So draw only in the dark theme (where it shows), at 1440p or less, not HDR, once a second.
      const t = this.curTrack();
      const heavy = !t || Q(t) > 1440 || t.hdr === "PQ" || t.hdr === "HLG" || /\.10\./.test(t.videoCodec || "");
      if (!c || !c.isConnected || !settings.ambient || heavy || document.documentElement.dataset.theme !== "dark" ||
          v.readyState < 2 || v.paused || document.hidden || this.mode !== "default" && this.mode !== "theater") { if (c && heavy) c.classList.remove("on"); return; }
      try {
        const g = c.getContext("2d");
        g.globalAlpha = 0.5;    // draw over the previous picture so it changes smoothly
        g.drawImage(v, 0, 0, c.width, c.height);
        c.classList.add("on");
      } catch { }
    }, 1000);
  }

  // ------------------------------------------------------------ lock screen / Bluetooth buttons
  mediaSession() {
    if (!("mediaSession" in navigator) || !this.info || this.musicOn) return;
    const i = this.info;
    navigator.mediaSession.metadata = new MediaMetadata({
      title: i.title, artist: i.author,
      artwork: [
        { src: `${location.origin}/vi/${i.videoId}/mqdefault.jpg`, sizes: "320x180", type: "image/jpeg" },
        { src: `${location.origin}/vi/${i.videoId}/maxres.jpg`, sizes: "1280x720", type: "image/jpeg" },
      ],
      album: i.liveNow ? $t("실시간") : siteName(),
    });
    const ms = navigator.mediaSession;
    const set = (a, f) => { try { ms.setActionHandler(a, f); } catch { } };
    set("play", () => this.play());
    set("pause", () => this.video.pause());
    set("seekbackward", (d) => this.seek(-(d.seekOffset || 10), true));
    set("seekforward", (d) => this.seek(d.seekOffset || 10, true));
    set("seekto", (d) => this.seek(d.seekTime));
    set("nexttrack", this.next ? () => this.on.next?.() : null);
    set("previoustrack", this.hasPrev ? () => this.on.prev?.() : null);
  }

  // ------------------------------------------------------------ keyboard shortcuts (same as YouTube)
  key(e) {
    const v = this.video, k = e.key;
    // Ctrl (Option on a Mac) + left or right: the chapter before or after
    const mod = /Mac/.test(navigator.platform) ? e.altKey && !e.ctrlKey : e.ctrlKey && !e.altKey;
    if (mod && !e.metaKey && !e.shiftKey && (k === "ArrowLeft" || k === "ArrowRight")) return this.chapterStep(k === "ArrowLeft" ? -1 : 1);
    // AltGr (Ctrl+Alt on Windows) types < and > on some layouts
    if ((e.ctrlKey || e.metaKey || e.altKey) && !e.getModifierState?.("AltGraph")) return false;
    const frame = 1 / (this.curTrack()?.frameRate || 30);
    // speed by the key's place as well as its character: Shift + the comma/period keys, whatever the layout puts there
    const step = k === "<" || (e.shiftKey && e.code === "Comma") ? -1 : k === ">" || (e.shiftKey && e.code === "Period") ? 1 : 0;
    if (step) { v.playbackRate = Math.min(2, Math.max(0.25, +(v.playbackRate + step * 0.25).toFixed(2))); this.flash(v.playbackRate + "x"); e.preventDefault?.(); return true; }
    switch (k) {
      case " ": case "k": case "K": this.toggle(); break;
      case "j": case "J": this.seek(-10, true); this.seekFx(-1, 10); break;
      case "l": case "L": this.seek(10, true); this.seekFx(1, 10); break;
      case "ArrowLeft": this.seek(-5, true); this.seekFx(-1, 5); break;
      case "ArrowRight": this.seek(5, true); this.seekFx(1, 5); break;
      case "ArrowUp": v.muted = false; v.volume = Math.min(1, v.volume + 0.05); this.flash(Math.round(v.volume * 100) + "%"); break;
      case "ArrowDown": v.volume = Math.max(0, v.volume - 0.05); this.flash(Math.round(v.volume * 100) + "%"); break;
      case "m": case "M": v.muted = !v.muted; this.bezel(v.muted ? "mute" : "vol"); break;
      case "f": case "F": this.fullscreen(); break;
      case "t": case "T": this.on.theater?.(); break;
      case "i": case "I": this.on.mini?.(); break;
      case "c": case "C": this.toggleCaptions(); break;
      case "Home": this.seek(this.range()[0]); break;
      case "End": this.seek(this.range()[1]); break;
      case ",": if (v.paused) v.currentTime = Math.max(0, v.currentTime - frame); break;
      case ".": if (v.paused) v.currentTime += frame; break;
      case "N": if (e.shiftKey) this.on.next?.(); else return false; break;
      case "P": if (e.shiftKey) this.on.prev?.(); else return false; break;
      case "Escape": if (this.menuOpen) this.closeMenu(); else return false; break;
      default:
        if (/^[0-9]$/.test(k) && !this.live) { this.seek((this.range()[1] * +k) / 10); break; }
        return false;
    }
    this.showCtl();
    return true;
  }
}
