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
import { buildSabrFormat, decodePart, concatenateChunks, buildMediaCapabilities, base64ToU8, getStartMs, getDurationMs } from "googlevideo/utils";
import { UmpReader } from "googlevideo/ump";
import { VideoPlaybackAbrRequest, UMPPartId, SabrError, FormatInitializationMetadata, MediaHeader, NextRequestPolicy, SabrRedirect, SabrSeek,
  SabrContextUpdate, SabrContextWritePolicy, SabrContextSendingPolicy, StreamProtectionStatus } from "googlevideo/protos";

const send = (o) => { try { window.__thHost(JSON.stringify(o)); } catch (e) { /* host gone */ } };
const sessions = new Map();     // video id -> {at, d, sabrUrl, ustreamer, ver}
const forbidden = new Map();    // video id -> how often its address was turned down (403): solved another way next time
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
    // 64 bytes wanted for the first ten (2026-12-13: 65-byte ones were kept pending through a data centre address,
    // a 64-byte one taken at once), then 65 will do
    for (let n = 0; n < (globalThis.__thQjs ? 30 : 3) && size > (n < 10 ? 64 : 65); n++) try {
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
// the page's own player first: an address's n only comes right with the player variant it was made for (the same
// version's variants can differ in their signature timestamp, "tcl" ones have 8 digits, and then answer differently;
// yt-dlp #18135). Its other variants only when that one can't be solved.
async function solveN(url, jsUrl, turn = 0) {
  const id = (jsUrl || "").match(/\/s\/player\/(\w+)\//)?.[1];
  if (!id) return await solveWith(url, jsUrl);
  const ways = [jsUrl, `/s/player/${id}/tv-player-ias.vflset/tv-player-ias.js`, `/s/player/${id}/player_ias.vflset/en_US/base.js`];
  // an address YouTube turned down: the next player first
  for (let i = 0; i < turn % 3; i++) ways.push(ways.shift());
  let err;
  for (const w of ways) { try { return await solveWith(url, w); } catch (e) { err = e; } }
  throw err;
}

async function session(vid, hl, gl) {
  const s = sessions.get(vid);
  if (s && Date.now() - s.at < 4 * 3600e3) return s;
  const html = await (await fetch(`/watch?v=${vid}&hl=${encodeURIComponent(hl || "en")}&gl=${encodeURIComponent(gl || "US")}&has_verified=1&bpctr=9999999999`, { credentials: "omit" })).text();
  const cfg = (k) => (html.match(new RegExp(`"${k}":"([^"]+)"`)) || [])[1];
  const m = html.match(/ytInitialPlayerResponse\s*=\s*(\{.+?\});(?:var|<\/script)/s);
  if (!m) throw new Error("no player answer on the watch page");
  let d = JSON.parse(m[1]);
  const out = { at: Date.now(), d, ver: cfg("INNERTUBE_CLIENT_VERSION"), cn: 1, jsUrl: cfg("PLAYER_JS_URL") || (html.match(/"jsUrl":"([^"]+)"/) || [])[1] };
  // "Sign in to confirm your age" on a video its owner lets other sites show: the embedded player's answer,
  // as yt-dlp's web_embedded client (a player on another site is not asked for the age)
  const ps = d.playabilityStatus || {};
  if (ps.status === "LOGIN_REQUIRED" && ps.playableInEmbed !== false) {
    try { const e = await embedded(vid, hl, gl); if (e) { Object.assign(out, e); d = e.d; } } catch (err) { /* the watch page's answer stands */ }
  }
  const sd = d.streamingData || {};
  const ustreamer = d.playerConfig?.mediaCommonConfig?.mediaUstreamerRequestConfig?.videoPlaybackUstreamerConfig;
  if (d.playabilityStatus?.status === "OK" && sd.serverAbrStreamingUrl && ustreamer) {
    out.sabrUrl = await solveN(sd.serverAbrStreamingUrl, out.jsUrl, forbidden.get(vid) || 0);
    out.ustreamer = ustreamer;
  }
  sessions.set(vid, out);
  if (sessions.size > 30) sessions.delete(sessions.keys().next().value);
  return out;
}

/**
 * The embedded player's answer (WEB_EMBEDDED_PLAYER, 56) for [vid]: the embed page's config, then its player
 * request as from a player on another site (thirdParty.embedUrl), with the signature time of its script, the
 * host flags it was handed and a token for the video. null when it can't play the video either.
 */
async function embedded(vid, hl, gl) {
  const html = await (await fetch(`/embed/${vid}?html5=1&hl=${encodeURIComponent(hl || "en")}`, { credentials: "omit" })).text();
  const c = {};
  for (const m of html.matchAll(/ytcfg\.set\(({.+?})\);/gs)) try { Object.assign(c, JSON.parse(m[1])); } catch (e) { /* not JSON */ }
  const pc = c.WEB_PLAYER_CONTEXT_CONFIGS?.WEB_PLAYER_CONTEXT_CONFIG_ID_EMBEDDED_PLAYER || {};
  const ver = c.INNERTUBE_CONTEXT?.client?.clientVersion || c.INNERTUBE_CLIENT_VERSION || "1.20260708.01.00";
  const visitorData = c.VISITOR_DATA || c.INNERTUBE_CONTEXT?.client?.visitorData || "";
  const jsUrl = c.PLAYER_JS_URL || pc.jsUrl;
  if (!jsUrl) return null;
  let sts = c.STS;
  if (!sts) sts = +((await playerJs(jsUrl)).match(/(?:signatureTimestamp|sts)\s*:\s*(\d{5})/) || [])[1] || undefined;
  const pot = await (await getMinter()).m.mintAsWebsafeString(vid);
  const body = {
    context: { client: { hl: hl || "en", gl: gl || "US", visitorData, clientName: "WEB_EMBEDDED_PLAYER", clientVersion: ver, platform: "DESKTOP",
      originalUrl: `https://www.youtube.com/embed/${vid}` }, thirdParty: { embedUrl: "https://www.reddit.com/" } },
    videoId: vid, contentCheckOk: true, racyCheckOk: true,
    playbackContext: { contentPlaybackContext: { html5Preference: "HTML5_PREF_WANTS", signatureTimestamp: sts,
      ...(pc.encryptedHostFlags ? { encryptedHostFlags: pc.encryptedHostFlags } : {}) } },
    serviceIntegrityDimensions: { poToken: pot },
  };
  const d = await (await fetch("/youtubei/v1/player?prettyPrint=false", { method: "POST", credentials: "omit", body: JSON.stringify(body),
    headers: { "Content-Type": "application/json", "X-Goog-Visitor-Id": visitorData, "X-Youtube-Client-Name": "56", "X-Youtube-Client-Version": ver } })).json();
  if (d.playabilityStatus?.status !== "OK") return null;
  return { d, ver, cn: 56, jsUrl, embed: true };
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

// ------------------------------------------------------------------ one conversation per video (the app's player)
// Picture and sound of a video in one SABR conversation, as YouTube's own player keeps it: the request says where
// the player is (playerTimeMs) and what it holds (bufferedRanges), and is sent again when what is held ahead runs
// short of what the server asked for (NextRequestPolicy), or when it wants to hear from us. A seek is the same
// conversation told the new place; what came for the old place is dropped by its number (epoch).
// Segments go to the host as {t:"seg", sid, a(audio), ep, init} with their bytes; {t:"eos", sid, a, ep} when a
// track has all its segments; {t:"serr", sid, error} when the conversation is over for good.
const plays = new Map();   // sid -> conversation
const keyOf = (x) => `${x.itag ?? x.formatId?.itag ?? ""}:${x.xtags ?? x.formatId?.xtags ?? ""}`;
const sleep = (ms) => new Promise((ok) => setTimeout(ok, ms));

async function inflate(u8, kind) {
  if (!kind) return u8;
  // 1 gzip, 2 brotli: as the browser can
  const fmt = kind === 1 ? "gzip" : kind === 2 ? "brotli" : null;
  if (!fmt || typeof DecompressionStream === "undefined") throw new Error("compressed segment " + kind);
  return new Uint8Array(await new Response(new Blob([u8]).stream().pipeThrough(new DecompressionStream(fmt))).arrayBuffer());
}

function playOpen(sid, vid, ai, vi, startMs) {
  const P = {
    sid, vid, ai, vi, closed: false, playhead: Math.max(0, startMs | 0), seekAt: Date.now(), startAt: Date.now(),
    audioOnly: vi < 0, ep: [0, 0], ranges: [[], []], have: [new Set(), new Set()], initSent: [false, false], ended: [false, false],
    lastSeq: [0, 0], inited: new Map(), ctx: new Map(), active: new Set(), cookie: undefined, policy: undefined, rn: 0,
    cut: null, pot: undefined, minter: null, refused: 0, reloads: 0, fails: 0, wake: null, ctl: null, lastReq: 0, seeking: false,
  };
  plays.set(sid, P);
  playLoop(P).catch((e) => { if (!P.closed) send({ t: "serr", sid, error: String(e?.message || e).slice(0, 200) }); plays.delete(sid); });
  return "ok";
}

function wake(P) { const w = P.wake; P.wake = null; w?.(); }

async function playSetup(P, fresh) {
  if (fresh && sessions.get(P.vid) === P.s) sessions.delete(P.vid);
  const s = await session(P.vid);
  if (!s.sabrUrl) throw new Error("no SABR address");
  const raw = s.d.streamingData.adaptiveFormats;
  const formats = raw.map(buildSabrFormat);
  // the same formats in the new answer (a reload): by itag and xtags
  const pick = (i, old) => old ? formats.find((f) => keyOf(f) === keyOf(old)) || formats[i] : formats[i];
  const af = pick(P.ai, P.af), vf = P.vi >= 0 ? pick(P.vi, P.vf) : undefined;
  if (!af || (P.vi >= 0 && !vf)) throw new Error("no such format");
  P.s = s; P.af = af; P.vf = vf; P.url = new URL(s.sabrUrl); P.ustreamer = base64ToU8(s.ustreamer);
}

async function playToken(P, fresh) {
  if (fresh && P.minter) { P.minter.good = false; turnedDown(P.minter); }
  const m = await getMinter();
  P.minter = m;
  P.pot = base64ToU8(await m.m.mintAsWebsafeString(P.vid));
}

/** how much both tracks hold past the playhead */
const soundOnly = (P) => P.vi < 0 || (P.audioOnly && P.initSent[1]);
function ahead(P) {
  const end = (t) => { let e = -1; for (const r of P.ranges[t]) if (r.ms <= P.playhead + 1500 && r.end > e) e = r.end; return e; };
  const a = P.ended[0] ? Infinity : end(0);
  if (soundOnly(P)) return a - P.playhead;
  const v = P.ended[1] ? Infinity : end(1);
  return Math.min(a, v) - P.playhead;
}

async function playLoop(P) {
  await playSetup(P, false);
  await playToken(P, false);
  getMinter().catch(() => {});
  while (!P.closed) {
    const pol = P.policy || {};
    const target = Math.max(5000, Math.min(pol.targetAudioReadaheadMs || 0, soundOnly(P) ? Infinity : pol.targetVideoReadaheadMs || 0) || 0);
    const gap = pol.maxTimeSinceLastRequestMs > 0 ? pol.maxTimeSinceLastRequestMs : 8000;
    const done = P.ended[0] && (soundOnly(P) || P.ended[1]);
    const due = Date.now() - P.lastReq >= gap;
    if (P.lastReq && (done || (!due && ahead(P) >= target))) {
      await new Promise((ok) => { P.wake = ok; setTimeout(ok, 250); });
      continue;
    }
    if (P.seeking) { P.seeking = false; await sleep(40); }   // both tracks' seeks, as one request
    const back = pol.backoffTimeMs || 0;
    if (back > 0) { P.policy = { ...pol, backoffTimeMs: 0 }; await sleep(back); continue; }
    try {
      await playRequest(P);
      P.fails = 0;
    } catch (e) {
      if (P.closed) break;
      // a seek (or the app's sound-only switch) stopped it: the next one at once, nothing failed
      if (P.lastReq === 0) continue;
      send({ t: "log", run: P.sid, msg: "request failed: " + String(e?.message || e).slice(0, 200) });
      if (++P.fails >= 6) throw e;
      await sleep(Math.min(5000, 500 * 2 ** (P.fails - 1)));
    }
  }
}

function abrRanges(P) {
  const out = [];
  for (const t of soundOnly(P) ? [0] : [0, 1]) {
    const f = t ? P.vf : P.af;
    if (!P.inited.has(keyOf(f))) continue;
    for (const r of P.ranges[t]) {
      out.push({ formatId: P.inited.get(keyOf(f)), startTimeMs: String(r.ms), durationMs: String(Math.max(0, r.end - r.ms)),
        startSegmentIndex: r.s, endSegmentIndex: r.e, timeRange: { startTicks: String(r.ms), durationTicks: String(Math.max(0, r.end - r.ms)), timescale: 1000 } });
    }
  }
  return out;
}

function addRange(P, t, seq, ms, end) {
  const rs = P.ranges[t];
  for (const r of rs) {
    if (seq >= r.s && seq <= r.e) return;
    if (seq === r.e + 1) { r.e = seq; r.end = Math.max(r.end, end); merge(rs); return; }
    if (seq === r.s - 1) { r.s = seq; r.ms = Math.min(r.ms, ms); merge(rs); return; }
  }
  rs.push({ s: seq, e: seq, ms, end });
  rs.sort((a, b) => a.s - b.s);
}
function merge(rs) {
  rs.sort((a, b) => a.s - b.s);
  for (let i = 1; i < rs.length; i++) {
    const a = rs[i - 1], b = rs[i];
    if (b.s <= a.e + 1) { a.e = Math.max(a.e, b.e); a.end = Math.max(a.end, b.end); rs.splice(i--, 1); }
  }
}

// A segment that was cut off halfway (the connection dropped) goes on from where it stopped: the next request says how
// many of its bytes came and YouTube sends only the rest, as its own player does. Asked twice, then for all of it again
function keepCut(P, pending) {
  let best = null;
  for (const p of pending.values()) {
    const n = p.chunks.reduce((a, c) => a + c.length, 0);      // (len only counts whole parts)
    // (without its length nothing could tell whether it came whole)
    if (p.h.isInitializationSegment || !(p.h.segmentNum > 0) || !n || !(+(p.h.segmentLengthBytes || 0) > n)) continue;
    if (!best || getStartMs(p.h) < getStartMs(best.h)) best = { ...p, len: n, asked: 0 };
  }
  if (best) P.cut = best;
}
function cutPart(P, formats) {
  const c = P.cut;
  if (!c || c.ep !== P.ep[c.t] || c.asked++ >= 2 || !formats.some((f) => f && keyOf(f) === keyOf(c.h))) { P.cut = null; return []; }
  const h = c.h;
  return [{ formatId: h.formatId ?? { itag: h.itag, lastModified: h.lmt, xtags: h.xtags }, lmt: h.segmentLmt, sequenceNumber: h.segmentNum,
    timeRange: { startTicks: String(getStartMs(h)), durationTicks: String(getDurationMs(h)), timescale: 1000 }, offsetFromStartOfSegment: c.len }];
}
/** a segment's header came: what it starts with (nothing, or what was kept of it); null when its beginning isn't here */
function headOf(P, h, t, ep) {
  const from = +(h.offsetFromStartOfSegment || 0), c = P.cut;
  const mine = c && !h.isInitializationSegment && c.t === t && c.ep === ep && keyOf(c.h) === keyOf(h) && c.h.segmentNum === h.segmentNum;
  if (mine) P.cut = null;                              // the rest of it, or all of it again
  if (!from) return { h, t, ep, chunks: [], len: 0 };
  if (!mine || c.len !== from) return null;
  send({ t: "log", run: P.sid, msg: "segment " + h.segmentNum + " went on after " + from + " of " + c.h.segmentLengthBytes + " bytes" });
  return { h: c.h, t, ep, chunks: [...c.chunks], len: from };
}

async function playRequest(P) {
  const now = Date.now();
  const ao = soundOnly(P), af = P.af, vf = ao ? undefined : P.vf;
  const sabrContexts = [], unsentSabrContexts = [];
  for (const [type, c] of P.ctx) (P.active.has(type) ? sabrContexts.push(c) : unsentSabrContexts.push(type));
  const inited = [...P.inited.values()];
  const body = VideoPlaybackAbrRequest.encode({
    clientAbrState: {
      playerTimeMs: String(Math.round(P.playhead)), audioTrackId: af.audioTrackId, clientViewportIsFlexible: false,
      drcEnabled: af.isVb ? false : af.isDrc ?? false, enableVoiceBoost: af.isVb,
      mediaCapabilities: buildMediaCapabilities(vf, af), stickyResolution: vf?.height,
      elapsedWallTimeMs: String(now - P.startAt), timeSinceLastActionMs: String(now - P.seekAt), timeSinceLastSeek: String(now - P.seekAt),
      visibility: ao ? 0 : 2, enableSabrHostFallback: true, supportsChangeType: false, enabledTrackTypesBitfield: ao ? 1 : 0,
    },
    bufferedRanges: abrRanges(P),
    partialSegments: cutPart(P, [af, vf]),
    ssapPlaybackInfos: [],
    initializationFormatIds: inited,
    selectedAudioFormatIds: [af],
    selectedVideoFormatIds: vf ? [vf] : [],
    selectedCaptionFormatIds: [],
    videoPlaybackUstreamerConfig: P.ustreamer,
    streamerContext: {
      clientInfo: { clientName: P.s.cn || 1, clientVersion: P.s.ver, ...(globalThis.__thQjs ? { osName: "Windows", osVersion: "10.0" } : osOf(navigator.userAgent)) },
      playbackCookie: P.cookie, unsentSabrContexts, sabrContexts, poToken: P.pot,
    },
    field1000: [],
  }).finish();
  P.url.searchParams.set("rn", String(P.rn++));
  P.lastReq = Date.now();
  const ctl = new AbortController();
  P.ctl = ctl;
  // nothing for 30 s: given up and asked again
  let timer = setTimeout(() => ctl.abort(), 30e3);
  const ep = [...P.ep];
  try {
    const res = await fetch(P.url.toString(), globalThis.__thQjs ? { method: "POST", body, signal: ctl.signal }
      : { method: "POST", body, signal: ctl.signal, headers: { "content-type": "text/plain;charset=UTF-8", accept: "application/vnd.yt-ump" }, credentials: "omit" });
    if (res.status === 403 || res.status === 410) {
      // the address is turned down: a new one, the next player variant for its n
      await res.body?.cancel().catch(() => {});
      if (++P.reloads > 4) throw new Error("address turned down");
      forbidden.set(P.vid, (forbidden.get(P.vid) || 0) + 1);
      send({ t: "log", run: P.sid, msg: "address turned down (" + res.status + "), a new one" });
      await playSetup(P, true);
      return;
    }
    if (!res.ok) throw new Error("status " + res.status);
    const pending = new Map();
    let reload = false;
    const ump = new UmpReader({
      onPart: async (type, data) => {
        switch (type) {
          case UMPPartId.SABR_ERROR: { const e = decodePart(data.chunks, SabrError); if (e) throw new Error(`SABR error ${e.type} ${e.code}`); break; }
          case UMPPartId.FORMAT_INITIALIZATION_METADATA: {
            const m = decodePart(data.chunks, FormatInitializationMetadata);
            if (!m || (m.videoId && m.videoId !== P.vid) || !m.formatId) break;
            const k = keyOf(m);
            if (k !== keyOf(af) && !(vf && k === keyOf(vf))) break;
            P.inited.set(k, m.formatId);
            const t = k === keyOf(af) ? 0 : 1;
            P.lastSeq[t] = parseInt(m.endSegmentNum || "0") || 0;
            break;
          }
          case UMPPartId.MEDIA_HEADER: {
            const h = decodePart(data.chunks, MediaHeader);
            if (!h || (h.videoId && h.videoId !== P.vid)) break;
            const k = keyOf(h);
            const t = k === keyOf(af) ? 0 : vf && k === keyOf(vf) ? 1 : -1;
            if (t < 0) break;
            const p = headOf(P, h, t, ep[t]);
            if (p) pending.set(h.headerId ?? 0, p); else pending.delete(h.headerId ?? 0);
            break;
          }
          case UMPPartId.MEDIA: {
            const p = pending.get(data.getUint8(0));
            if (!p) break;
            const rest = data.split(1).remainingBuffer;
            p.chunks.push(...rest.chunks); p.len += rest.getLength();
            break;
          }
          case UMPPartId.MEDIA_END: {
            const id = data.getUint8(0), p = pending.get(id);
            pending.delete(id);
            if (!p || P.closed) break;
            await playSegment(P, p);
            break;
          }
          case UMPPartId.NEXT_REQUEST_POLICY: {
            const n = decodePart(data.chunks, NextRequestPolicy);
            if (n) { P.policy = n; if (n.playbackCookie) P.cookie = n.playbackCookie; }
            break;
          }
          case UMPPartId.SABR_REDIRECT: { const r = decodePart(data.chunks, SabrRedirect); if (r?.url) P.url = new URL(r.url); break; }
          case UMPPartId.SABR_SEEK: {
            const k = decodePart(data.chunks, SabrSeek);
            if (k && k.seekMediaTime != null) P.playhead = Math.floor(parseInt(k.seekMediaTime) / (k.seekMediaTimescale || 1000) * 1000);
            break;
          }
          case UMPPartId.SABR_CONTEXT_UPDATE: {
            const c = decodePart(data.chunks, SabrContextUpdate);
            if (!c || c.type === undefined || !c.value?.length) break;
            if (c.writePolicy === SabrContextWritePolicy.KEEP_EXISTING && P.ctx.has(c.type)) break;
            P.ctx.set(c.type, c);
            if (c.sendByDefault) P.active.add(c.type);
            break;
          }
          case UMPPartId.SABR_CONTEXT_SENDING_POLICY: {
            const c = decodePart(data.chunks, SabrContextSendingPolicy);
            if (!c) break;
            for (const x of c.startPolicy) P.active.add(x);
            for (const x of c.stopPolicy) P.active.delete(x);
            for (const x of c.discardPolicy) P.ctx.delete(x);
            break;
          }
          case UMPPartId.STREAM_PROTECTION_STATUS: {
            const s = decodePart(data.chunks, StreamProtectionStatus);
            if (!s?.status) break;
            if (s.status === 1) { P.refused = 0; if (P.minter) P.minter.good = true; break; }
            // 2: not decided yet, 3: turned down. A new token; a minter turned down again and again is made anew
            if (s.status === 3 && ++P.refused >= 3) { P.refused = 0; await playToken(P, true); }
            else if (s.status === 3) await playToken(P, false);
            break;
          }
          case UMPPartId.RELOAD_PLAYER_RESPONSE: { reload = true; break; }
        }
      },
    });
    const rd = res.body.getReader();
    try {
      for (;;) {
        const { done, value } = await rd.read();
        if (done) break;
        if (P.closed) break;
        clearTimeout(timer); timer = setTimeout(() => ctl.abort(), 30e3);
        if (value.length) await ump.feed(value);
      }
    } finally { rd.cancel().catch(() => {}); ump.dispose?.(); keepCut(P, pending); }
    if (reload) {
      P.cut = null;
      // a fresh player answer, the same place: what is held is told again from scratch
      if (++P.reloads > 4) throw new Error("reload asked too often");
      send({ t: "log", run: P.sid, msg: "reload asked" });
      await playSetup(P, true);
      P.ctx.clear(); P.active.clear(); P.cookie = undefined; P.inited.clear(); P.ranges = [[], []];
    }
  } finally { clearTimeout(timer); if (P.ctl === ctl) P.ctl = null; }
}

async function playSegment(P, p) {
  const { h, t } = p;
  const want = parseInt(h.segmentLengthBytes || "0");
  if (want > 0 && p.len !== want) return;              // a part of one: asked for again
  if (p.ep !== P.ep[t]) return;                          // for a place the player has left
  const init = !!h.isInitializationSegment;
  const seq = init ? 0 : h.segmentNum | 0;
  if (init ? P.initSent[t] : P.have[t].has(seq)) return;
  let u8 = concatenateChunks(p.chunks);
  try { u8 = await inflate(u8, h.compressionType || 0); } catch (e) { send({ t: "log", run: P.sid, msg: String(e.message) }); return; }
  if (p.ep !== P.ep[t] || P.closed) return;
  if (init) P.initSent[t] = true;
  else {
    const ms = getStartMs(h), dur = getDurationMs(h);
    P.have[t].add(seq);
    if (P.have[t].size > 4000) P.have[t] = new Set([...P.have[t]].slice(-2000));
    addRange(P, t, seq, ms, ms + dur);
  }
  sendPiece({ t: "seg", sid: P.sid, a: t === 0, ep: p.ep, init }, u8);
  if (!init && P.lastSeq[t] > 0 && seq >= P.lastSeq[t] && !P.ended[t]) {
    P.ended[t] = true;
    send({ t: "eos", sid: P.sid, a: t === 0, ep: p.ep });
  }
}

/** the player left for [ms] on one track: what it held there is gone; [fresh]: it starts that track over (its header too) */
function playSeek(sid, audio, ms, ep, fresh) {
  const P = plays.get(sid);
  if (!P) return "gone";
  const t = audio ? 0 : 1;
  P.ep[t] = ep; P.ranges[t] = []; P.have[t] = new Set(); P.ended[t] = false;
  if (fresh) { P.initSent[t] = false; P.inited.delete(keyOf(t ? P.vf : P.af)); }
  if (ms >= 0) { P.playhead = ms; P.seekAt = Date.now(); }
  if (!audio && P.audioOnly && P.vi >= 0) P.audioOnly = false;
  P.seeking = true;
  P.lastReq = 0;
  P.ctl?.abort();
  wake(P);
  return "ok";
}

function playHead(sid, ms) { const P = plays.get(sid); if (!P) return "gone"; if (ms >= 0) P.playhead = ms; wake(P); return "ok"; }
/** background: sound only (no picture asked for or held); back: the picture again (its track seeks there) */
function playTracks(sid, audioOnly, ep) {
  const P = plays.get(sid);
  if (!P) return "gone";
  P.audioOnly = audioOnly || P.vi < 0;
  P.ep[1] = ep; P.ranges[1] = []; P.have[1] = new Set(); P.ended[1] = false;
  P.lastReq = 0; P.ctl?.abort(); wake(P);
  return "ok";
}
function playClose(sid) { const P = plays.get(sid); if (!P) return "ok"; P.closed = true; plays.delete(sid); P.ctl?.abort(); wake(P); return "ok"; }

window.__thSabr = {
  /** the app's player: one conversation for a video's sound (format [ai]) and picture ([vi], -1: none) from [startMs] */
  playOpen, playSeek, playHead, playTracks, playClose,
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
    const ver = sessions.get(vid)?.ver || "2.20261119.01.00", cl = sessions.get(vid)?.embed ? "WEB_EMBEDDED_PLAYER" : "WEB";
    for (let i = 0; i < 4; i++) {
      const m = await getMinter();
      const pot = await m.m.mintAsWebsafeString(vid);
      const r = await fetch(url + "&potc=1&pot=" + encodeURIComponent(pot) + "&c=" + cl + "&cver=" + encodeURIComponent(ver), { credentials: "omit" });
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
        clientInfo: { clientName: s.cn || 1, clientVersion: s.ver, ...(globalThis.__thQjs ? { osName: "Windows", osVersion: "10.0" } : osOf(navigator.userAgent)) },
        poToken: await m.m.mintAsWebsafeString(vid),
        callbacks: {
          onMintPoToken: async () => (await getMinter()).m.mint(vid),
          // YouTube asks for a new player answer in the middle (links about to expire, a new session): a fresh
          // watch page, its address and config
          onReloadPlayerResponse: async () => {
            send({ t: "log", run, msg: "reload asked" });
            if (sessions.get(vid) === s) sessions.delete(vid);
            const f = await session(vid);
            if (!f.sabrUrl) throw new Error("no SABR address");
            return { serverAbrStreamingUrl: f.sabrUrl, videoPlaybackUstreamerConfig: f.ustreamer };
          },
        },
        // as YouTube's own player sends it: a plain-text body (no CORS preflight), no headers a page may not set
        fetchFunction: async (u, o = {}) => {
          const res = await fetch(u, globalThis.__thQjs ? o : { ...o, headers: { "content-type": "text/plain;charset=UTF-8", accept: "application/vnd.yt-ump" }, credentials: "omit" });
          // the address itself is turned down: asking again is no good (the library would, ten times), a new one is
          if (res.status === 403 && r && !r.forbid) {
            r.forbid = true;
            if (sessions.get(vid) === s) sessions.delete(vid);
            forbidden.set(vid, (forbidden.get(vid) || 0) + 1);
            send({ t: "log", run, msg: "address turned down (403), a new one next" });
            stream.abort().catch(() => {});
          }
          return res;
        },
      });
      r = { stream, allow: allows.get(run) ?? Infinity, gate: null, bad: false, forbid: false };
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
      send({ t: "end", run, bad: r.bad, error: r.forbid ? "address turned down" : undefined });
    })().catch((e) => { runs.delete(run); send({ t: "end", run, bad: !!r?.bad, error: r?.bad ? undefined : r?.forbid ? "address turned down" : String(e?.message || e).slice(0, 200) }); });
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
        clientInfo: { clientName: s.cn || 1, clientVersion: s.ver, ...(globalThis.__thQjs ? { osName: "Windows", osVersion: "10.0" } : osOf(navigator.userAgent)) },
        poToken: await m.m.mintAsWebsafeString(vid),
        callbacks: {
          onMintPoToken: async () => (await getMinter()).m.mint(vid),
          onReloadPlayerResponse: async () => {
            if (sessions.get(vid) === s) sessions.delete(vid);
            const f = await session(vid);
            if (!f.sabrUrl) throw new Error("no SABR address");
            return { serverAbrStreamingUrl: f.sabrUrl, videoPlaybackUstreamerConfig: f.ustreamer };
          },
        },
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
