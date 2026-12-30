// TubeHaus SABR in a browser page whose origin is https://www.youtube.com (a hidden WebView on Android, Edge or
// Chrome on a computer, WKWebView on an iPad): the page's own fetch talks to YouTube and its video servers as
// YouTube's web player does, and BotGuard runs in a real browser engine. Bundled into common/sabr/sabr-page.js
// with googlevideo and bgutils-js (MIT); yt-dlp's EJS solver (common/ejs) is loaded into the same page first.
//
// The same code also runs without a browser (globalThis.__thQjs): in QuickJS inside the app, with jsdom as the
// document (common/sabr/lite, built into common/sabr/sabr-lite.js). The differences are marked where they are.
//
// The app calls window.__thSabr.*; pieces go back through the host's bridge function `__thHost(json)`:
//   {t:"piece", run, at, init, ms, data(base64)}   one SABR piece and its place in YouTube's file
//   {t:"end", run, bad, error}                      a fetch is over (bad: YouTube turned its token down)
import { BotGuardClient } from "bgutils-js/botguard";
import { WebPoMinter } from "bgutils-js/webpo";
import { getHeaders, buildURL, parseLooseJSON } from "bgutils-js/utils";
import { SabrStream } from "googlevideo/sabr-stream";
import { resumable } from "./resume.mjs";
import { buildSabrFormat } from "googlevideo/utils";

const send = (o) => { try { window.__thHost(JSON.stringify(o)); } catch (e) { /* host gone */ } };
const sessions = new Map();     // video id -> {at, d, sabrUrl, ustreamer, ver}
const runs = new Map();         // run id -> {stream, allow, gate}
const allows = new Map(), stopped = new Set();   // what the app said before a run had started
let minter = null, minting = null;

async function makeMinter() {
  const html = await (await fetch("/", { credentials: "omit" })).text();
  // BotGuard's program reads the page's config (EVENT_ID): YouTube's home page config, as on YouTube's own pages
  const cfg = html.match(/ytcfg\.set\(({.+?})\);/s)?.[1];
  if (cfg) { window.yt = window.yt || {}; window.yt.config_ = Object.assign(window.yt.config_ || {}, JSON.parse(cfg)); }
  // the challenge as the page hands it to its own script: {'R': '<JSON>', 'T': '…',} (escaped for a JS string)
  const a0 = html.indexOf("window.ytAtN({");
  if (a0 < 0) throw new Error("no BotGuard challenge on YouTube's home page");
  const a1 = html.indexOf("',})", a0);
  let R;
  try { R = (0, eval)("(" + html.slice(a0 + 13, a1 + 3) + ")").R; } catch (e) { R = parseLooseJSON(html.slice(a0).match(/window\.ytAtN\(\s*({[\s\S]*?})\s*\)/)[1]).R; }
  if (typeof R === "string") R = JSON.parse(R);
  const ch = R.bgChallenge, challenge = String(R.challenge || "").split("\\u0026").join("&");
  // the interpreter as a <script> (as YouTube's page loads it: a fetch of it is refused, it has no CORS headers)
  if (globalThis.__thQjs) { if (!globalThis[ch.globalName]) (0, eval)(await (await fetch("https:" + ch.interpreterUrl.privateDoNotAccessOrElseTrustedResourceUrlWrappedValue)).text()); }
  else if (!window[ch.globalName]) await new Promise((ok, no) => {
    const el = document.createElement("script");
    el.src = "https:" + ch.interpreterUrl.privateDoNotAccessOrElseTrustedResourceUrlWrappedValue;
    el.onload = ok; el.onerror = () => no(new Error("BotGuard script not loaded"));
    document.head.appendChild(el);
  });
  const newBg = () => BotGuardClient.create({ program: ch.program, globalName: ch.globalName, globalObject: globalThis.__thQjs ? globalThis : window });
  let bg = await newBg(), webPoSignalOutput = [];
  // As YouTube's own page: BotGuard's answer is bound to this challenge and goes to att/log, which hands back the
  // integrity token. YouTube's verdict shows in its size: 64 or 65 bytes when trusted; 66 or more when a new
  // visitor is kept waiting ("pending": YouTube stops sending after about 70 seconds of the video). A real browser
  // is trusted at once; without one (QuickJS) an untrusted answer is made again, up to 30 times, the smallest kept.
  // One from GenerateIT (or an unbound answer) is always pending.
  let it = null, size = 99;
  if (challenge) {
    const c = cfg ? JSON.parse(cfg) : {};
    const visitorData = c.VISITOR_DATA || c.INNERTUBE_CONTEXT?.client?.visitorData || "", ver = c.INNERTUBE_CLIENT_VERSION || "2.20261202.10.00";
    for (let n = 0; n < (globalThis.__thQjs ? 30 : 3) && size > 65; n++) try {
      const b = n ? await newBg() : bg, out = [];
      const resp = await b.snapshot({ contentBinding: { e: "ENGAGEMENT_TYPE_INTEGRITY_GENERATION", c: challenge }, webPoSignalOutput: out });
      const body = { context: { client: { hl: "en", gl: "US", visitorData, clientName: "WEB", clientVersion: ver, platform: "DESKTOP", originalUrl: "https://www.youtube.com/" } },
        challenge, engagementType: "ENGAGEMENT_TYPE_INTEGRITY_GENERATION", webResponse: resp, returnIntegrityToken: true };
      const j = await (await fetch("/youtubei/v1/att/log?prettyPrint=false", { method: "POST", credentials: "omit", body: JSON.stringify(body),
        headers: { "Content-Type": "application/json", "X-Goog-Visitor-Id": visitorData, "X-Youtube-Client-Name": "1", "X-Youtube-Client-Version": ver } })).json();
      const t = j.integrityToken;
      if (!t?.integrityToken) continue;
      const sz = atob(t.integrityToken.replace(/-/g, "+").replace(/_/g, "/")).length;
      if (sz < size) { size = sz; bg = b; webPoSignalOutput = out; it = [t.integrityToken, t.estimatedTtlSecs, t.mintRefreshThreshold, undefined]; }
    } catch (e) { /* the next try, or the older way below */ }
  }
  if (!it) webPoSignalOutput.length = 0;
  const [integrityToken, estimatedTtlSecs, mintRefreshThreshold, websafeFallbackToken] = it || await (await fetch(buildURL("GenerateIT", true),
    { method: "POST", headers: getHeaders(), body: JSON.stringify(["O43z0dpjhgX20SCx4KAo", await bg.snapshot({ webPoSignalOutput })]), credentials: "omit" })).json();
  if (!integrityToken) throw new Error("no integrity token");
  const m = await WebPoMinter.create({ integrityToken, estimatedTtlSecs, mintRefreshThreshold, websafeFallbackToken }, webPoSignalOutput);
  // an untrusted one is made again before long
  return { m, at: Date.now(), ttl: size <= 65 ? (estimatedTtlSecs || 3600) * 1000 : 150e3, good: false };
}
async function getMinter() {
  if (minter && Date.now() - minter.at < minter.ttl * 0.8) return minter;
  // without a browser BotGuard's answer is turned down about half the time: a new challenge, up to 5 times
  const tries = async () => { for (let i = 0; ; i++) { try { return await makeMinter(); } catch (e) { if (!globalThis.__thQjs || i >= 4) throw e; } } };
  minting ??= tries().then((m) => (minter = m)).finally(() => { minting = null; });
  return minting;
}
function turnedDown(m) { if (minter === m) minter = null; }

// n of the streaming address, by yt-dlp's solver in a Web Worker: it runs YouTube's player script, which in the
// page itself would act on the page (it navigates away). The app hands its code in with setSolver().
let solverSrc = null, worker = null, wid = 0;
const pending = new Map();
let solverFn = null;
function jsc(input) {
  // no browser (QuickJS): the solver in its own function scope, nothing of a page to navigate away
  if (globalThis.__thQjs) {
    if (!solverFn) { if (!solverSrc) throw new Error("no solver"); solverFn = new Function(solverSrc + "\n;return jsc;")(); }
    return new Promise((ok) => setTimeout(() => ok(solverFn(input)), 0));
  }
  if (!worker) {
    if (!solverSrc) throw new Error("no solver");
    // the worker too keeps the last player compiled: an n is then a call, not the whole player compiled again
    const src = solverSrc + "\n;var thLast=null,thN=null;function thSolve(i){if(i&&i.type==='preprocessed'&&i.requests.length===1&&i.requests[0].type==='n'){" +
      "if(thLast!==i.preprocessed_player){var r={n:null,sig:null};Function('_result',i.preprocessed_player)(r);thLast=i.preprocessed_player;thN=r.n}" +
      "if(thN){var d={};for(var c of i.requests[0].challenges)d[c]=thN(c);return{type:'result',responses:[{type:'result',data:d}]}}}return jsc(i)}" +
      "\n;onmessage=(e)=>{let r;try{r={id:e.data.id,r:thSolve(e.data.input)}}catch(x){r={id:e.data.id,err:String(x)}}postMessage(r)};";
    worker = new Worker(URL.createObjectURL(new Blob([src], { type: "text/javascript" })));
    worker.onmessage = (e) => { const p = pending.get(e.data.id); pending.delete(e.data.id); if (p) e.data.err ? p[1](new Error(e.data.err)) : p[0](e.data.r); };
  }
  return new Promise((ok, no) => { const id = ++wid; pending.set(id, [ok, no]); worker.postMessage({ id, input }); });
}
const players = new Map(), scripts = new Map(), nFns = new Map();
function playerJs(jsUrl) {
  let p = scripts.get(jsUrl);
  if (!p) {
    p = fetch(jsUrl, { credentials: "omit" }).then((r) => { if (!r.ok) throw new Error("player script " + r.status); return r.text(); });
    p.catch(() => scripts.delete(jsUrl));
    scripts.set(jsUrl, p);
    if (scripts.size > 3) scripts.delete(scripts.keys().next().value);
  }
  return p;
}
async function solveWith(url, jsUrl) {
  const u = new URL(url), n = u.searchParams.get("n");
  if (!n) return url;
  let pre = players.get(jsUrl);
  // without a browser this takes seconds (QuickJS): the host may keep it on disk, per player version
  const key = "player-" + ((jsUrl || "").match(/\/s\/player\/(\w+)\//)?.[1] || "") + "-" + (jsUrl || "").replace(/\W+/g, "_").slice(-40);
  if (!pre && globalThis.__cacheGet) pre = __cacheGet(key) || null;
  if (!pre) {
    const js = await playerJs(jsUrl);
    pre = (await jsc({ type: "player", player: js, requests: [], output_preprocessed: true })).preprocessed_player;
    if (pre && globalThis.__cacheSet) __cacheSet(key, pre);
  }
  if (!players.has(jsUrl)) {
    players.set(jsUrl, pre);
    if (players.size > 3) players.delete(players.keys().next().value);
  }
  // the solver compiles the whole preprocessed player for every n (over a second in QuickJS): compiled once per player
  // version here, an n is then a call (milliseconds), as on YouTube's own page
  let ans;
  if (globalThis.__thQjs) {
    let f = nFns.get(pre);
    if (!f) {
      const r = { n: null, sig: null };
      Function("_result", pre)(r);
      f = r.n; if (!f) throw new Error("no n function");
      nFns.clear(); nFns.set(pre, f);
    }
    ans = f(n);
  } else ans = (await jsc({ type: "preprocessed", preprocessed_player: pre, requests: [{ type: "n", challenges: [n] }] })).responses?.[0]?.data?.[n];
  if (!ans) throw new Error("n not solved");
  u.searchParams.set("n", ans);
  return u.toString();
}
// the TV player first: since 2026-11 YouTube's main web player can't be solved outside a browser
// (yt-dlp too: "a.addOnDisposeCallback is not a function"), its TV player still can; then the page's own
async function solveN(url, jsUrl) {
  const id = (jsUrl || "").match(/\/s\/player\/(\w+)\//)?.[1];
  if (!id) return await solveWith(url, jsUrl);
  try { return await solveWith(url, `/s/player/${id}/tv-player-ias.vflset/tv-player-ias.js`); } catch (e) {
    try { return await solveWith(url, jsUrl); } catch (e2) {
      return await solveWith(url, `/s/player/${id}/player_ias.vflset/en_US/base.js`);
    }
  }
}

async function session(vid, hl, gl) {
  const s = sessions.get(vid);
  if (s && Date.now() - s.at < 4 * 3600e3) return s;
  const html = await (await fetch(`/watch?v=${vid}&hl=${encodeURIComponent(hl || "en")}&gl=${encodeURIComponent(gl || "US")}&has_verified=1&bpctr=9999999999`, { credentials: "omit" })).text();
  const cfg = (k) => (html.match(new RegExp(`"${k}":"([^"]+)"`)) || [])[1];
  const m = html.match(/ytInitialPlayerResponse\s*=\s*(\{.+?\});(?:var|<\/script)/s);
  if (!m) throw new Error("no player answer on the watch page");
  const d = JSON.parse(m[1]);
  const sd = d.streamingData || {};
  const ustreamer = d.playerConfig?.mediaCommonConfig?.mediaUstreamerRequestConfig?.videoPlaybackUstreamerConfig;
  const out = { at: Date.now(), d, ver: cfg("INNERTUBE_CLIENT_VERSION") };
  if (d.playabilityStatus?.status === "OK" && sd.serverAbrStreamingUrl && ustreamer) {
    out.sabrUrl = await solveN(sd.serverAbrStreamingUrl, cfg("PLAYER_JS_URL") || (html.match(/"jsUrl":"([^"]+)"/) || [])[1]);
    out.ustreamer = ustreamer;
  }
  sessions.set(vid, out);
  if (sessions.size > 30) sessions.delete(sessions.keys().next().value);
  return out;
}

// the system the web player says it runs on, as YouTube's own does: from the browser's user agent
function osOf(ua) {
  let m;
  if ((m = ua.match(/Windows NT ([\d.]+)/))) return { osName: "Windows", osVersion: m[1] };
  if ((m = ua.match(/Mac OS X ([\d_]+)/))) return { osName: "Macintosh", osVersion: m[1].replace(/_/g, ".") };
  if ((m = ua.match(/Android ([\d.]+)/))) return { osName: "Android", osVersion: m[1] };
  return { osName: "X11", osVersion: "" };
}
function sendPiece(o, u8) {
  if (globalThis.__thPiece) { __thPiece(JSON.stringify(o), u8); return; }
  if (window.__thBin) {
    try {
      const head = new TextEncoder().encode(JSON.stringify(o));
      const buf = new Uint8Array(4 + head.length + u8.length);
      new DataView(buf.buffer).setUint32(0, head.length);
      buf.set(head, 4); buf.set(u8, 4 + head.length);
      window.__thBin.postMessage(buf.buffer);
      return;
    } catch (e) { window.__thBin = null; }
  }
  send({ ...o, data: b64(u8) });
}
const b64 = (u8) => { let s = ""; for (let i = 0; i < u8.length; i += 0x8000) s += String.fromCharCode.apply(null, u8.subarray(i, i + 0x8000)); return btoa(s); };

window.__thSabr = {
  /** the watch page's player answer (JSON text), with its caption addresses already carrying a token */
  async prepare(vid, hl, gl) {
    const s = await session(vid, hl, gl);
    const d = structuredClone(s.d);
    if (!s.sabrUrl && d.playabilityStatus?.status === "OK") d.playabilityStatus = { status: "UNPLAYABLE", reason: "No SABR address" };
    getMinter().catch(() => {});
    return JSON.stringify(d);
  },
  /** a caption file whose address wants a token: its text, or "" */
  async caption(vid, url) {
    const ver = sessions.get(vid)?.ver || "2.20261119.01.00";
    for (let i = 0; i < 4; i++) {
      const m = await getMinter();
      const pot = await m.m.mintAsWebsafeString(vid);
      const r = await fetch(url + "&potc=1&pot=" + encodeURIComponent(pot) + "&c=WEB&cver=" + encodeURIComponent(ver), { credentials: "omit" });
      const t = await r.text();
      if (r.ok && t.length > 60) { m.good = true; return t; }
      if (!r.ok) return "";
      turnedDown(m);
    }
    return "";
  },
  /** starts fetch [run]: format [index] of the video's adaptiveFormats from [startMs]; pieces go to the host */
  start(run, vid, index, startMs) {
    let r = null;
    (async () => {
      const s = await session(vid);
      if (!s.sabrUrl) throw new Error("no SABR address");
      const raw = s.d.streamingData.adaptiveFormats;
      const f = raw[index];
      if (!f) throw new Error("no such format");
      const video = (f.mimeType || "").startsWith("video/");
      const formats = raw.map(buildSabrFormat), me = formats[index];
      const audioOf = video ? formats.filter((x) => x.hasAudio).sort((a, b) => a.bitrate - b.bitrate)[0] : me;
      const m = await getMinter();
      const stream = new SabrStream({
        videoId: vid, formats, serverAbrStreamingUrl: s.sabrUrl, videoPlaybackUstreamerConfig: s.ustreamer,
        clientInfo: { clientName: 1, clientVersion: s.ver, ...(globalThis.__thQjs ? { osName: "Windows", osVersion: "10.0" } : osOf(navigator.userAgent)) },
        poToken: await m.m.mintAsWebsafeString(vid),
        callbacks: { onMintPoToken: async () => (await getMinter()).m.mint(vid) },
        // as YouTube's own player sends it: a plain-text body (no CORS preflight), no headers a page may not set
        fetchFunction: (u, o = {}) => fetch(u, globalThis.__thQjs ? o : { ...o, headers: { "content-type": "text/plain;charset=UTF-8", accept: "application/vnd.yt-ump" }, credentials: "omit" }),
      });
      r = { stream, allow: allows.get(run) ?? Infinity, gate: null, bad: false };
      allows.delete(run);
      if (stopped.delete(run)) { stream.abort().catch(() => {}); return; }
      runs.set(run, r);
      let first = true, refused = 0;
      stream.on("streamProtectionStatusUpdate", (p) => {
        send({ t: "log", run, msg: "protection " + p.status });
        if (first) { first = false; if (p.status === 1) m.good = true; }
        // without a browser a minter YouTube does not take at once is no good: a new one for the next fetch
        if (globalThis.__thQjs && p.status !== 1 && !m.good) { r.bad = true; turnedDown(m); stream.abort().catch(() => {}); return; }
        if (p.status === 1) m.good = true;
        refused = p.status === 3 ? refused + 1 : 0;
        if (refused >= 3) { r.bad = true; m.good = false; turnedDown(m); stream.abort().catch(() => {}); }
      });
      stream.on("error", (e) => send({ t: "log", run, msg: "error " + String(e?.message || e).slice(0, 200) }));
      resumable(stream, (h, n) => send({ t: "log", run, msg: "segment " + h.segmentNum + " went on after " + n + " of " + h.segmentLengthBytes + " bytes" }));
      const kind = video ? "video" : "audio";
      const heads = [];
      const sb = stream.segmentBuffer, fin = sb.finalizeSegment.bind(sb);
      let cur = null;
      sb.finalizeSegment = (id) => { cur = sb.pendingSegments.get(id)?.mediaHeader || null; try { return fin(id); } finally { cur = null; } };
      const out = stream.trackCollection[kind].output, enq = out.controller.enqueue.bind(out.controller);
      out.controller.enqueue = (chunk) => { heads.push(cur); enq(chunk); };
      const st = stream.start({ videoFormat: video ? me : undefined, audioFormat: audioOf, startTimeMs: startMs || 0,
        enabledTrackTypes: video ? 2 : 1, isPostLiveDvr: false, stallDetectionMs: 1e12 });
      const mine = video ? st.videoStream : st.audioStream, other = video ? st.audioStream : st.videoStream;
      (async () => { const rd = other.getReader(); while (!(await rd.read()).done); })().catch(() => {});
      const rd = mine.getReader();
      let head = 0;
      for (;;) {
        // the app says how far it wants this fetch to go (it waits for its players)
        while (head > r.allow && runs.get(run) === r) await new Promise((ok) => { r.gate = ok; setTimeout(ok, 10e3); });
        if (runs.get(run) !== r) break;
        const { done, value } = await rd.read();
        if (done) break;
        const h = heads.shift();
        if (!h) continue;
        const u8 = value instanceof Uint8Array ? value : new Uint8Array(value.buffer, value.byteOffset, value.byteLength);
        const at = h.isInitializationSegment ? 0 : +(h.segmentByteRangeStart ?? -1);
        if (at < 0) continue;
        if (!h.isInitializationSegment) head = at + u8.length;
        sendPiece({ t: "piece", run, at, init: !!h.isInitializationSegment, ms: h.startMs != null ? +h.startMs : -1 }, u8);
      }
      stream.abort().catch(() => {});
      runs.delete(run);
      send({ t: "end", run, bad: r.bad });
    })().catch((e) => { runs.delete(run); send({ t: "end", run, bad: !!r?.bad, error: r?.bad ? undefined : String(e?.message || e).slice(0, 200) }); });
    return "ok";
  },
  /** a live stream: one conversation for picture (format [index]) and sound together near the live edge (a
   *  picture-only live conversation gets the same sound segment for ever). Picture pieces go as run [runV], sound
   *  as [runA], each {at: segment number, ms: its start time, init}. stop(runV) ends both. */
  liveStart(runV, runA, vid, index) {
    let r = null;
    (async () => {
      const s = await session(vid);
      if (!s.sabrUrl) throw new Error("no SABR address");
      const raw = s.d.streamingData.adaptiveFormats;
      const f = raw[index];
      if (!f || !(f.mimeType || "").startsWith("video/")) throw new Error("no such picture format");
      const formats = raw.map(buildSabrFormat), me = formats[index];
      const sound = raw.map((x, i) => [x, i]).filter(([x]) => (x.mimeType || "").startsWith("audio/mp4"))
        .sort((a, b) => (b[0].bitrate || 0) - (a[0].bitrate || 0))[0];
      if (!sound) throw new Error("no mp4 sound");
      const m = await getMinter();
      let last = 0;
      const stream = new SabrStream({
        videoId: vid, formats, serverAbrStreamingUrl: s.sabrUrl, videoPlaybackUstreamerConfig: s.ustreamer,
        clientInfo: { clientName: 1, clientVersion: s.ver, ...(globalThis.__thQjs ? { osName: "Windows", osVersion: "10.0" } : osOf(navigator.userAgent)) },
        poToken: await m.m.mintAsWebsafeString(vid),
        callbacks: { onMintPoToken: async () => (await getMinter()).m.mint(vid) },
        // straight on after an answer with a new piece, as YouTube's own player (it holds the next one back until it is made); else at most one request a second
        fetchFunction: async (u, o = {}) => {
          const gap = 1000 - (Date.now() - last);
          if (gap > 0) await new Promise((ok) => setTimeout(ok, gap));
          last = Date.now();
          return fetch(u, { ...o, headers: { "content-type": "text/plain;charset=UTF-8", accept: "application/vnd.yt-ump" }, credentials: "omit" });
        },
      });
      r = { stream, allow: Infinity, gate: null, bad: false };
      if (stopped.delete(runV)) { stream.abort().catch(() => {}); return; }
      runs.set(runV, r);
      let refused = 0;
      stream.on("streamProtectionStatusUpdate", (p) => {
        if (p.status === 1) m.good = true;
        refused = p.status === 3 ? refused + 1 : 0;
        if (refused >= 3) { r.bad = true; m.good = false; turnedDown(m); stream.abort().catch(() => {}); }
      });
      stream.on("error", (e) => send({ t: "log", run: runV, msg: "live error " + String(e?.message || e).slice(0, 200) }));
      const heads = { video: [], audio: [] };
      const sb = stream.segmentBuffer, fin = sb.finalizeSegment.bind(sb);
      let cur = null;
      sb.finalizeSegment = (id) => {
        const p = sb.pendingSegments.get(id);
        cur = p ? { ...p.mediaHeader, num: p.segmentNumber, start: p.startTimeMs } : null;
        if (p?.segmentNumber > 0) last = 0;   // a new piece: no pause before the next request (fetchFunction)
        try { return fin(id); } finally { cur = null; }
      };
      for (const kind of ["video", "audio"]) {
        const out = stream.trackCollection[kind].output, enq = out.controller.enqueue.bind(out.controller);
        out.controller.enqueue = (chunk) => { heads[kind].push(cur); enq(chunk); };
      }
      const st = stream.start({ videoFormat: me, audioFormat: formats[sound[1]], enabledTrackTypes: 0, isPostLiveDvr: false, stallDetectionMs: 1e12 });
      const pump = async (rs, kind, run) => {
        const rd = rs.getReader();
        let n = 0;
        for (;;) {
          if (runs.get(runV) !== r) break;
          const { done, value } = await rd.read();
          if (done) break;
          const h = heads[kind].shift();
          const u8 = value instanceof Uint8Array ? value : new Uint8Array(value.buffer, value.byteOffset, value.byteLength);
          const init = !!h?.isInitializationSegment;
          const seq = init ? 0 : (h?.num != null && +h.num > 0 ? +h.num : n + 1);
          if (!init) n = seq;
          sendPiece({ t: "piece", run, at: seq, init, ms: h?.start != null ? +h.start : -1 }, u8);
        }
        stream.abort().catch(() => {});
      };
      await Promise.all([pump(st.videoStream, "video", runV), pump(st.audioStream, "audio", runA)]);
      runs.delete(runV);
      send({ t: "end", run: runA, bad: r.bad });
      send({ t: "end", run: runV, bad: r.bad });
    })().catch((e) => {
      runs.delete(runV);
      const error = r?.bad ? undefined : String(e?.message || e).slice(0, 200);
      send({ t: "end", run: runA, bad: !!r?.bad, error });
      send({ t: "end", run: runV, bad: !!r?.bad, error });
    });
    return "ok";
  },
  /** the app wants fetch [run] to go up to byte [n] for now */
  allow(run, n) { const r = runs.get(run); if (r) { r.allow = n; r.gate?.(); } else allows.set(run, n); return "ok"; },
  stop(run) { const r = runs.get(run); allows.delete(run); if (r) { runs.delete(run); r.gate?.(); r.stream.abort().catch(() => {}); } else { stopped.add(run); if (stopped.size > 200) stopped.delete(stopped.values().next().value); } return "ok"; },
  /** yt-dlp's solver (lib, then core) as one text, from the app's copy of common/ejs */
  setSolver(src) { solverSrc = src; solverFn = null; worker?.terminate(); worker = null; return "ok"; },
  ready() { return solverSrc ? "ok" : "no solver"; },
};
