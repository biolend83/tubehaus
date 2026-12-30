// SABR for the TubeHaus server (run by deno; started and restarted by tubehaus_server.py).
//
// YouTube's web player gets its video as SABR: no plain stream address, but a POST conversation in
// which the player says where it is and the server sends the next pieces. A web proof-of-origin token
// rides along; without one the answers stop after about a minute.
//
// This helper speaks SABR for the server, so the players (web, apps, TVs) need not:
//  - /prepare?v=<id>&hl=&gl=   the watch page's player answer, each format's address pointing at
//                              /companion/sabr on this server (the server's video answer is built from it)
//  - /track?v=<id>&itag=<n>&xtags=<..>   one format as an ordinary file with byte ranges. Every SABR piece
//                              says where in YouTube's file it belongs (its byte offset), so the pieces are
//                              written to their place in a file on disk and ranges are answered from there.
//                              A range not there yet is fetched: SABR is asked to start at the time that byte
//                              plays (from the pieces seen, else the bitrate), so a jump far ahead does not
//                              wait for everything before it.
//
// The token: YouTube's own BotGuard challenge from its home page, minted for the video id. No account, no
// cookies. It runs as YouTube's page runs it (bound to the challenge, integrity token from att/log): in JSDOM
// or with Chrome or Chromium on the machine (HT_SABR_CHROME, or found in the usual places) in a headless browser.
//
// The npm libraries (jsdom, bgutils-js, googlevideo: MIT) are bundled in vendor.mjs, so nothing is
// downloaded when this runs (see build-vendor.mjs). yt-dlp's EJS solver (server/ejs, Unlicense) solves n.
import { USER_AGENT, SabrStream, buildSabrFormat } from "./vendor-sabr.mjs";
import { resumable } from "./resume.mjs";
import vm from "node:vm";
import { FROM, THREAD, fetch } from "./way.mjs";

// (THREAD: one worker's thread on a box, box.mjs. What differs from worker to worker comes with the thread, the rest from the environment)
const PORT = THREAD ? 0 : +(Deno.env.get("HT_SABR_PORT") || 3033);      // (a thread: any that is free, box.mjs hears which)
const DIR = (THREAD?.dir || Deno.env.get("HT_SABR_DIR") || "/tmp/tubehaus-sabr").replace(/\/+$/, "");
const EJS = new URL("../ejs/", import.meta.url);
let DISK_MAX = +(Deno.env.get("HT_SABR_DISK_MB") || 3000) * 1e6;
if (THREAD) {
  globalThis.onmessage = (e) => { if (e.data?.disk > 0) DISK_MAX = e.data.disk * 1e6; };   // its share of the box's (box.mjs)
  setInterval(() => postMessage("alive"), 5e3);
}
const AHEAD = 24e6;                 // read at most this far past what a player has asked for (it may never want the rest)
const NEAR = 6e6;                   // a byte this close ahead of where a fetch is will come from it: no new fetch
const OPEN_IDLE_MS = 20 * 60e3;     // a format not asked for in 20 minutes is deleted
// HT_SABR_IDLE_SEC: sooner once no player has it open. A stream worker takes 2 minutes: its viewer has left (one who only
// paused has that much in the player, and the rest is fetched again)
const IDLE_MS = Math.min(OPEN_IDLE_MS, +(Deno.env.get("HT_SABR_IDLE_SEC") || 1200) * 1000);
const SESSION_MS = 4 * 3600e3;      // the watch page's answer is used for 4 hours (YouTube gives 6)
const SESSION_IDLE_MS = Math.min(3600e3, IDLE_MS * 3);   // and dropped after a while in which nobody asked for the video (a megabyte or more each)
const UA = USER_AGENT;
const log = (...a) => console.log("[sabr]", ...(THREAD ? [THREAD.tag] : []), ...a);
await Deno.mkdir(DIR, { recursive: true });
for await (const e of Deno.readDir(DIR)) await Deno.remove(DIR + "/" + e.name).catch(() => {});

// ---------------------------------------------------------------- the token
// One minter (BotGuard) for many tokens, made again before its integrity token runs out or when YouTube
// turned its token down or kept it waiting. `good` once YouTube took one of its tokens.
// Without a browser, BotGuard runs in JSDOM (botguard.mjs).
let minter = null, minting = null;
// HT_SABR_MINTER: other helpers' addresses (http://w1:3034, by commas) that make this one's tokens. BotGuard takes ten
// times the memory of everything else here, so several workers on one machine share one or two (HT_SABR_SHARE, below).
// The tokens belong to a video, not to an address. Without an answer from any of them: tried again at the next token.
const REMOTE = (Deno.env.get("HT_SABR_MINTER") || "").split(",").map((s) => s.trim().replace(/\/+$/, "")).filter(Boolean);
let remoteBad = "";      // the minter turned down last, as "<address> <its number>"
// With several: first the one that has a token right now (now=1), so that one that just began, or hangs, keeps nobody waiting
async function ask(path) {
  let err;
  for (const now of REMOTE.length > 1 ? [true, false] : [false]) for (const u of REMOTE) try {
    const p = path(u);
    const r = await fetch(u + p + (now ? (p.includes("?") ? "&" : "?") + "now=1" : ""), { signal: AbortSignal.timeout(now ? 8e3 : 60e3) });
    if (r.ok) return { u, j: await r.json() };
    await r.body?.cancel();
    err = new Error("token helper " + r.status);
  } catch (e) { err = e; }
  throw err;
}
async function remoteMinter() {
  const { u, j } = await ask((u) => "/minter" + (remoteBad.startsWith(u + " ") ? "?not=" + remoteBad.slice(u.length + 1) : ""));
  const mintStr = async (id) => (await ask(() => "/mint?v=" + encodeURIComponent(id))).j.tok;
  const m = { mintAsWebsafeString: mintStr, mint: async (id) => Uint8Array.from(atob((await mintStr(id)).replace(/-/g, "+").replace(/_/g, "/")), (x) => x.charCodeAt(0)) };
  return { m, at: Date.now(), ttl: j.ttl, good: j.good, remote: u + " " + j.n };
}
let made = 0;
async function makeMinter() {
  if (REMOTE.length) return remoteMinter();
  const { makeJsdomMinter } = await import("./botguard.mjs");      // jsdom is loaded only here
  const { m, ttl, trusted } = await makeJsdomMinter(UA, log);
  return { m, at: Date.now(), ttl: trusted ? ttl : Math.min(ttl, 150e3), good: false, n: ++made };   // untrusted: tried again soon
}
// A browser's BotGuard, when Chrome or Chromium is on the machine: the same steps in YouTube's own page.
// Headless, with the browser's ordinary user agent ("HeadlessChrome" is refused).
// (one that borrows its tokens needs none, and Chrome wouldn't go out through the tunnel)
const CHROME = REMOTE.length || FROM ? "" : Deno.env.get("HT_SABR_CHROME") ?? ["/usr/bin/chromium", "/usr/bin/chromium-browser", "/snap/bin/chromium", "/usr/bin/google-chrome",
  "C:/Program Files/Google/Chrome/Application/chrome.exe"].find((p) => { try { return Deno.statSync(p).isFile; } catch { return false; } });
const CHROME_PID = DIR + "-chrome.pid";
let chrome = null;   // {proc, ws, call}
const SETUP = `(async () => {
  const html = await (await fetch("/", { credentials: "omit" })).text();
  const i = html.indexOf("ytcfg.set({"), cfg = i < 0 ? {} : JSON.parse(html.slice(i + 10, html.indexOf("});", i) + 1));
  window.yt = { config_: cfg };
  const a0 = html.indexOf("window.ytAtN({"); if (a0 < 0) throw new Error("no BotGuard challenge");
  let R = (0, eval)("(" + html.slice(a0 + 13, html.indexOf("',})", a0) + 3) + ")").R; if (typeof R === "string") R = JSON.parse(R);
  const ch = R.bgChallenge, challenge = R.challenge;
  if (!window[ch.globalName]) await new Promise((ok, no) => { const el = document.createElement("script");
    el.src = "https:" + ch.interpreterUrl.privateDoNotAccessOrElseTrustedResourceUrlWrappedValue; el.onload = ok; el.onerror = () => no(new Error("BotGuard script")); document.head.appendChild(el); });
  const snap = await new Promise((ok) => window[ch.globalName].a(ch.program, (s) => ok(s), true, undefined, () => {}, [[], []]));
  const out = [];
  const resp = await new Promise((ok) => snap(ok, [{ e: "ENGAGEMENT_TYPE_INTEGRITY_GENERATION", c: challenge }, undefined, out, undefined]));
  const vd = cfg.VISITOR_DATA || "", ver = cfg.INNERTUBE_CLIENT_VERSION || "2.20261202.10.00";
  const j = await (await fetch("/youtubei/v1/att/log?prettyPrint=false", { method: "POST", credentials: "omit",
    headers: { "Content-Type": "application/json", "X-Goog-Visitor-Id": vd, "X-Youtube-Client-Name": "1", "X-Youtube-Client-Version": ver },
    body: JSON.stringify({ context: { client: { hl: "en", gl: "US", visitorData: vd, clientName: "WEB", clientVersion: ver, platform: "DESKTOP" } },
      challenge, engagementType: "ENGAGEMENT_TYPE_INTEGRITY_GENERATION", webResponse: resp, returnIntegrityToken: true }) })).json();
  const t = j.integrityToken; if (!t || !t.integrityToken) throw new Error("no integrity token");
  const it = Uint8Array.from(atob(t.integrityToken.replace(/-/g, "+").replace(/_/g, "/")), (c) => c.charCodeAt(0));
  const m = await out[0](it); if (typeof m !== "function") throw new Error("no minter");
  window.__thMint = async (id) => { const b = await m(new TextEncoder().encode(id)); let s = ""; for (const x of b) s += String.fromCharCode(x);
    return btoa(s).replace(/\\+/g, "-").replace(/\\//g, "_").replace(/=+$/, ""); };
  return t.estimatedTtlSecs || 3600;
})()`;
async function startChrome() {
  // one left by a helper that did not end cleanly holds the profile: ended, if it is still that browser
  try { const old = +(await Deno.readTextFile(CHROME_PID));
    if (old && (await Deno.readTextFile(`/proc/${old}/cmdline`)).includes(DIR + "-chrome")) Deno.kill(old, "SIGKILL"); } catch { /* none left */ }
  const l = Deno.listen({ hostname: "127.0.0.1", port: 0 }); const port = l.addr.port; l.close();
  const proc = new Deno.Command(CHROME, { args: ["--headless=new", "--remote-debugging-port=" + port, "--user-data-dir=" + DIR + "-chrome",
    "--no-first-run", "--no-default-browser-check", "--mute-audio", "--disable-extensions", "--disable-sync", "--disable-gpu",
    ...(Deno.uid?.() === 0 ? ["--no-sandbox"] : []), "about:blank"], stdin: "null", stdout: "null", stderr: "null" }).spawn();
  await Deno.writeTextFile(CHROME_PID, String(proc.pid)).catch(() => {});
  let url = null;
  for (let i = 0; i < 100 && !url; i++) {
    await new Promise((r) => setTimeout(r, 200));
    try { url = (await (await fetch(`http://127.0.0.1:${port}/json`)).json()).find((t) => t.type === "page")?.webSocketDebuggerUrl; } catch { /* not up yet */ }
  }
  if (!url) { try { proc.kill("SIGKILL"); } catch { /* gone */ } throw new Error("browser did not start"); }
  const ws = new WebSocket(url); let id = 0; const wait = new Map();
  await new Promise((ok, no) => { ws.onopen = ok; ws.onerror = () => no(new Error("browser socket")); });
  ws.onmessage = (e) => { const m = JSON.parse(e.data); if (m.id && wait.has(m.id)) { wait.get(m.id)(m); wait.delete(m.id); } };
  const c = { proc, ws };
  ws.onclose = () => { if (chrome === c) chrome = null; try { proc.kill("SIGKILL"); } catch { /* gone */ } };
  c.call = (method, params = {}, ms = 30e3) => new Promise((ok, no) => { const n = ++id; wait.set(n, ok); ws.send(JSON.stringify({ id: n, method, params }));
    setTimeout(() => { if (wait.delete(n)) no(new Error(method + " timed out")); }, ms); });
  c.ev = async (expr, ms) => { const r = await c.call("Runtime.evaluate", { expression: expr, awaitPromise: true, returnByValue: true }, ms);
    if (r.result?.exceptionDetails) throw new Error(r.result.exceptionDetails.exception?.description || r.result.exceptionDetails.text); return r.result?.result?.value; };
  const ua = String(await c.ev("navigator.userAgent")).replace("HeadlessChrome", "Chrome");
  await c.call("Emulation.setUserAgentOverride", { userAgent: ua });
  return c;
}
async function browserMinter() {
  if (!chrome) chrome = await startChrome();
  const c = chrome;
  try {
    await c.call("Page.navigate", { url: "https://www.youtube.com/robots.txt" });
    for (let i = 0; i < 100; i++) { await new Promise((r) => setTimeout(r, 100)); if (await c.ev("location.href === 'https://www.youtube.com/robots.txt' && document.readyState === 'complete'").catch(() => false)) break; }
    const ttl = await c.ev(SETUP, 60e3);
    const mintStr = (id) => c.ev("window.__thMint(" + JSON.stringify(id) + ")");
    const m = { mintAsWebsafeString: mintStr, mint: async (id) => Uint8Array.from(atob((await mintStr(id)).replace(/-/g, "+").replace(/_/g, "/")), (x) => x.charCodeAt(0)) };
    return { m, at: Date.now(), ttl: ttl * 1000, good: false, browser: true };
  } catch (e) { try { c.ws.close(); } catch { /* closed */ } if (chrome === c) chrome = null; throw e; }
}
globalThis.addEventListener("unload", () => { try { chrome?.proc.kill("SIGKILL"); } catch { /* gone */ } });
for (const s of THREAD ? [] : ["SIGTERM", "SIGINT"]) try { Deno.addSignalListener(s, () => { try { chrome?.proc.kill("SIGKILL"); } catch { /* gone */ } Deno.exit(0); }); } catch { /* not on this system */ }

async function getMinter() {
  // ready before anyone waits: made at start, and again in the background once most of its time is gone
  const age = minter ? Date.now() - minter.at : Infinity;
  if (age < minter?.ttl * 0.8 && (age < minter.ttl * 0.5 || minting)) return minter;
  if (!minting) {
    const t = Date.now();
    const make = CHROME ? () => browserMinter().catch((e) => { log("browser token failed, JSDOM instead:", String(e?.message || e)); return makeMinter(); }) : makeMinter;
    minting = make().then((m) => { if (!(m.ttl <= 150e3 && minter && Date.now() - minter.at < minter.ttl * 0.8)) { retire(minter); minter = m; } else retire(m); if (!m.remote) log("token minter ready", m.browser ? "(browser)" : "(JSDOM)", Date.now() - t, "ms"); return m; })
      .finally(() => { minting = null; });
    minting.catch(() => {});
  }
  return age < minter?.ttl * 0.8 ? minter : minting;
}
function turnedDown(m) { if (minter === m) { minter = null; if (m.remote) remoteBad = m.remote; else retire(m); } }
// one that's been replaced: its BotGuard process (300 MB) ends once the streams that began with it are past their token,
// not hours later with its integrity token
function retire(m) { if (m?.m.close) setTimeout(m.m.close, 3 * 60e3); }

// HT_SABR_SHARE=<port>: this helper's tokens for the others (their HT_SABR_MINTER), on the containers' own network:
//  /minter?not=<n>  the minter in use: its number, how long it is good for, and whether YouTube has taken one of its
//                   tokens; not: that one was turned down, so a new one, if it is older than a minute
//  /mint?v=<id>     a token for the video
//  /n?js=<path>&n=  an address's n solved with that player script: reading the script takes another 300 MB
//  now=1            only when it is there at once; else 503, and it is made for the next one
const SHARE = +(Deno.env.get("HT_SABR_SHARE") || 0);
function notNow(url) {
  if (!url.searchParams.get("now") || (minter && Date.now() - minter.at < minter.ttl * 0.8)) return false;
  getMinter().catch(() => {});
  return true;
}
if (SHARE) Deno.serve({ hostname: Deno.env.get("HT_SABR_SHARE_HOST") || "0.0.0.0", port: SHARE, onListen: () => log("tokens for other workers on port " + SHARE) }, async (req) => {
  const url = new URL(req.url);
  try {
    if (url.pathname === "/minter") {
      if (minter && !minter.remote && String(minter.n) === url.searchParams.get("not") && Date.now() - minter.at > 60e3) turnedDown(minter);
      if (notNow(url)) return new Response("not yet", { status: 503 });
      const m = await getMinter();
      return Response.json({ n: m.n, ttl: Math.max(60e3, m.at + m.ttl - Date.now()), good: m.good });
    }
    if (url.pathname === "/mint" && /^[\w-]{11}$/.test(url.searchParams.get("v") || "")) return notNow(url) ? new Response("not yet", { status: 503 }) :
      Response.json({ tok: await (await getMinter()).m.mintAsWebsafeString(url.searchParams.get("v")) });
    if (url.pathname === "/n" && /^\/s\/player\/[\w.\/-]+\.js$/.test(url.searchParams.get("js") || "") && !url.searchParams.get("js").includes("..") && url.searchParams.get("n"))
      return Response.json({ n: await solveValue(url.searchParams.get("n"), url.searchParams.get("js")) });
    return new Response("not found", { status: 404 });
  } catch (e) { log("token for another worker:", String(e?.message || e).slice(0, 160)); return new Response("no token", { status: 503 }); }
});

// ---------------------------------------------------------------- n (yt-dlp's EJS solver)
const players = new Map();   // player script path -> preprocessed script
let solverCtx = null;
async function solverReady() {
  if (solverCtx) return solverCtx;
  const lib = await Deno.readTextFile(new URL("yt.solver.lib.min.js", EJS)), core = await Deno.readTextFile(new URL("yt.solver.core.min.js", EJS));
  solverCtx = vm.createContext({});
  vm.runInContext(lib + ";var meriyah=(lib.lib||lib).meriyah,astring=(lib.lib||lib).astring;" + core + ";if(typeof jsc==='object'&&jsc.default)jsc=jsc.default;", solverCtx);
  return solverCtx;
}
// the page's own player first: an address's n only comes right with the player variant it was made for (the same
// version's variants can differ in their signature timestamp and then answer differently; yt-dlp #18135). EJS 0.9.0
// solves the main web player outside a browser again. Its other variants when that one can't be solved, or first
// (turn) after YouTube turned an address down
const forbidden = new Map();   // video id -> how often its address was turned down (403)
async function solveN(url, jsUrl, turn = 0) {
  const id = (jsUrl || "").match(/\/s\/player\/(\w+)\//)?.[1];
  if (!id) return await solveWith(url, jsUrl);
  const ways = [jsUrl, `/s/player/${id}/tv-player-ias.vflset/tv-player-ias.js`, `/s/player/${id}/player_es6.vflset/en_US/base.js`];
  for (let i = 0; i < turn % ways.length; i++) ways.push(ways.shift());
  let err;
  for (const u of ways) {
    try { return await solveWith(url, u); } catch (e) { err = e; players.delete(u); }
  }
  throw err;
}
async function solveWith(url, jsUrl) {
  const u = new URL(url), n = u.searchParams.get("n");
  if (!n) return url;
  u.searchParams.set("n", await solveValue(n, jsUrl));
  return u.toString();
}
async function solveValue(n, jsUrl) {
  if (REMOTE.length) return (await ask(() => "/n?js=" + encodeURIComponent(jsUrl) + "&n=" + encodeURIComponent(n))).j.n;
  const ctx = await solverReady();
  let pre = players.get(jsUrl);
  if (!pre) {
    const js = await (await fetch("https://www.youtube.com" + jsUrl, { headers: { "User-Agent": UA } })).text();
    ctx.input = { type: "player", player: js, requests: [], output_preprocessed: true };
    pre = vm.runInContext("jsc(input)", ctx).preprocessed_player;
    players.set(jsUrl, pre);
    if (players.size > 4) players.delete(players.keys().next().value);
  }
  ctx.input = { type: "preprocessed", preprocessed_player: pre, requests: [{ type: "n", challenges: [n] }] };
  const ans = vm.runInContext("jsc(input)", ctx).responses?.[0]?.data?.[n];
  if (!ans) throw new Error("n not solved");
  return ans;
}

// the n solver and YouTube's current player script made ready before the first video needs them (they took four of
// the five seconds of the first video after a start), and again each hour, so a new player version is ready too
const WARM_ID = "jNQXAC9IVRw";
async function warmPlayer() {
  const t = Date.now();
  try {
    const r = await fetch(`https://www.youtube.com/watch?v=${WARM_ID}&hl=en&has_verified=1`, { headers: { "User-Agent": UA, "Accept-Language": "en" } });
    const html = await r.text();
    const js = (html.match(/"PLAYER_JS_URL":"([^"]+)"/) || html.match(/"jsUrl":"([^"]+)"/) || [])[1];
    const sd = JSON.parse((html.match(/ytInitialPlayerResponse\s*=\s*(\{.+?\});(?:var|<\/script)/s) || [])[1] || "{}").streamingData || {};
    if (js && sd.serverAbrStreamingUrl && !players.has(js)) { await solveN(sd.serverAbrStreamingUrl, js); log("player ready", js.split("/")[3], Date.now() - t, "ms"); }
    const sts = +((html.match(/"STS":(\d+)/) || [])[1] || 0), ver = (html.match(/"INNERTUBE_CLIENT_VERSION":"([^"]+)"/) || [])[1];
    if (js && sts && ver) { fast = { js, sts, ver }; THREAD && postMessage({ fast, at: Date.now() }); }
  } catch (e) { log("player warm-up:", String(e?.message || e).slice(0, 120)); }
  finally {
    setTimeout(warmPlayer, 3600e3);
    setTimeout(() => globalThis.gc?.(), 1000);      // reading a new player script leaves a few hundred MB
  }
}

// ---------------------------------------------------------------- the watch page's answer
const sessions = new Map();   // video id -> {at, d, sabrUrl, ustreamer, ver, formats}
const preparing = new Map();
const fkey = (f) => String(f.itag) + ":" + (f.xtags || "");
// a format by itag and xtags; with no xtags, the original audio track (YouTube lists dubbed ones under the same itag)
function pick(s, itag, xtags) {
  const exact = s.formats.get(itag + ":" + (xtags || ""));
  if (exact) return exact;
  const same = [...s.formats.values()].filter((x) => String(x.itag) === String(itag));
  const original = (x) => { try { return /original/.test(atob(decodeURIComponent(x.xtags).replace(/-/g, "+").replace(/_/g, "/"))); } catch { return false; } };
  const plain = same.filter((x) => !x.isDrc && !x.isVb), of = plain.length ? plain : same;   // not the steady volume or voice boost copy
  return of.find((x) => x.audioTrack?.audioIsDefault) || of.find((x) => !x.xtags || original(x)) || of[0];
}
// As YouTube's own page does when it moves to a video: one player request (a few kB) instead of the watch page (over
// 1 MB), with the player script, its signature timestamp and the client version from the hourly warm-up, and a token
// for the video when a minter is ready. No visitor: one visitor for every video had the first SABR answer say "back
// off 4.8 s" (2026-12-13); without one YouTube makes a new one each time, as for the watch page, and media comes at
// once. Anything short of a playable answer: the watch page. HT_SABR_FAST=0: the watch page only.
let fast = THREAD?.fast || null;   // {js, sts, ver} from warmPlayer (a thread's: what another one found within the hour)
async function playerApi(vid, hl, gl) {
  const f = fast;
  if (!f || Deno.env.get("HT_SABR_FAST") === "0") return null;
  let poToken;
  const m = minter && Date.now() - minter.at < minter.ttl * 0.8 && minter.good !== false ? minter : null;
  if (m) try { poToken = await m.m.mintAsWebsafeString(vid); } catch { poToken = undefined; }
  const r = await fetch("https://www.youtube.com/youtubei/v1/player?prettyPrint=false", { method: "POST",
    headers: { "User-Agent": UA, "Content-Type": "application/json", "Accept-Language": hl + ",en;q=0.8", Origin: "https://www.youtube.com",
      Referer: "https://www.youtube.com/watch?v=" + vid, "X-Youtube-Client-Name": "1", "X-Youtube-Client-Version": f.ver },
    body: JSON.stringify({ context: { client: { hl, gl, userAgent: UA, clientName: "WEB", clientVersion: f.ver, platform: "DESKTOP",
      originalUrl: "https://www.youtube.com/watch?v=" + vid } },
      videoId: vid, racyCheckOk: true, contentCheckOk: true,
      playbackContext: { contentPlaybackContext: { html5Preference: "HTML5_PREF_WANTS", signatureTimestamp: f.sts, currentUrl: "/watch?v=" + vid } },
      ...(poToken ? { serviceIntegrityDimensions: { poToken } } : {}) }) });
  if (!r.ok) return null;
  const d = await r.json();
  const sd = d.streamingData || {}, ustreamer = d.playerConfig?.mediaCommonConfig?.mediaUstreamerRequestConfig?.videoPlaybackUstreamerConfig;
  if (d.playabilityStatus?.status !== "OK" || !sd.serverAbrStreamingUrl || !ustreamer) return null;
  return { d, sd, ustreamer, js: f.js, ver: f.ver };
}
// a watch page with no player answer (a "sorry" page, 429): the same error for 30 s instead of a fetch on
// every /track request, which kept the address blocked (#513)
const prepFailed = new Map();
// a refused answer ("Sign in to confirm you're not a bot") is kept for 2 minutes, not the 4 hours of a good one
const FAILED_SESSION_MS = 120e3;
async function prepare(vid, hl = "en", gl = "US", lookup = false, fresh = false) {
  const s = sessions.get(vid);
  if (s && !(fresh && s.failed) && Date.now() - s.at < (s.failed ? FAILED_SESSION_MS : SESSION_MS)) { s.used = Date.now(); return s; }
  if (preparing.has(vid)) return preparing.get(vid);
  // not for the server's own lookup: it asks once per video, and again at once after a new WARP address
  const bad = prepFailed.get(vid);
  if (bad && !lookup && Date.now() - bad.at < 30_000) throw bad.err;
  const p = (async () => {
    const t = Date.now();
    const q = await playerApi(vid, hl, gl).catch(() => null);
    if (q) {
      const sabrUrl = await solveN(q.sd.serverAbrStreamingUrl, q.js, forbidden.get(vid) || 0);
      const out = { at: Date.now(), d: q.d, sabrUrl, ustreamer: q.ustreamer, ver: q.ver, formats: new Map() };
      for (const f of q.sd.adaptiveFormats || []) out.formats.set(fkey(f), f);
      log("video", vid, "SABR ready (player request),", out.formats.size, "formats", Date.now() - t, "ms");
      return out;
    }
    const r = await fetch(`https://www.youtube.com/watch?v=${vid}&hl=${encodeURIComponent(hl)}&gl=${encodeURIComponent(gl)}&has_verified=1&bpctr=9999999999`,
      { headers: { "User-Agent": UA, "Accept-Language": hl + ",en;q=0.8" } });
    const html = await r.text();
    const cfg = (k) => (html.match(new RegExp(`"${k}":"([^"]+)"`)) || [])[1];
    const m = html.match(/ytInitialPlayerResponse\s*=\s*(\{.+?\});(?:var|<\/script)/s);
    if (!m) {
      const err = Object.assign(new Error(`no player answer on the watch page (${r.status})`), { code: 502 });
      prepFailed.set(vid, { at: Date.now(), err });
      if (prepFailed.size > 500) prepFailed.delete(prepFailed.keys().next().value);
      throw err;
    }
    const d = JSON.parse(m[1]);
    const ps = d.playabilityStatus || {};
    const sd = d.streamingData || {};
    const ustreamer = d.playerConfig?.mediaCommonConfig?.mediaUstreamerRequestConfig?.videoPlaybackUstreamerConfig;
    if (ps.status !== "OK" || !sd.serverAbrStreamingUrl || !ustreamer) return { at: Date.now(), d, failed: true };
    const sabrUrl = await solveN(sd.serverAbrStreamingUrl, cfg("PLAYER_JS_URL") || (html.match(/"jsUrl":"([^"]+)"/) || [])[1], forbidden.get(vid) || 0);
    const out = { at: Date.now(), d, sabrUrl, ustreamer, ver: cfg("INNERTUBE_CLIENT_VERSION"), formats: new Map() };
    for (const f of sd.adaptiveFormats || []) out.formats.set(fkey(f), f);
    log("video", vid, "SABR ready,", out.formats.size, "formats", Date.now() - t, "ms");
    return out;
  })();
  preparing.set(vid, p);
  try {
    const s2 = await p;
    sessions.set(vid, s2);
    return s2;
  } finally { preparing.delete(vid); }
}
async function answer(vid, s) {
  // the player answer with each format's address pointing at the server's SABR path
  const d = structuredClone(s.d);
  for (const f of d.streamingData?.adaptiveFormats || []) {
    const q = new URLSearchParams({ v: vid, itag: String(f.itag) });
    if (f.xtags) q.set("xtags", f.xtags);
    f.url = "/companion/sabr?" + q;
  }
  if (d.streamingData) delete d.streamingData.formats;   // the muxed ones have no SABR path
  return d;
}

// ---------------------------------------------------------------- a format: pieces written to their place on disk
// t.ranges: the byte ranges on disk, [start, end) sorted and merged. t.run: the SABR fetch going on (at most one).
// t.points: [byte, ms] of the pieces seen, to turn a byte into the time SABR is asked to start at.
const tracks = new Map();   // "<vid>|<itag>:<xtags>" -> track
function wake(t) { const w = t.waiters; t.waiters = []; for (const f of w) f(); }
function onDisk(t, n) { for (const [a, b] of t.ranges) { if (n < a) return 0; if (n < b) return b; } return 0; }   // end of the range holding n
function addRange(t, a, b) {
  const r = [...t.ranges, [a, b]].sort((x, y) => x[0] - y[0]), out = [];
  for (const x of r) { const l = out[out.length - 1]; if (l && x[0] <= l[1]) l[1] = Math.max(l[1], x[1]); else out.push([x[0], x[1]]); }
  t.ranges = out;
  t.done = t.length > 0 && out.length === 1 && out[0][0] === 0 && out[0][1] >= t.length;
}
function timeOf(t, n) {
  // the start time of the piece holding byte n: from the pieces seen around it, else the average bitrate
  if (n <= t.headEnd) return 0;
  let lo = null, hi = null;
  for (const p of t.points) { if (p[0] <= n && (!lo || p[0] > lo[0])) lo = p; if (p[0] > n && (!hi || p[0] < hi[0])) hi = p; }
  const dur = +t.f.approxDurationMs || 0, len = t.length || 1;
  lo ??= [t.headEnd, 0];
  hi ??= [len, dur];
  const ms = lo[1] + (hi[1] - lo[1]) * ((n - lo[0]) / Math.max(1, hi[0] - lo[0]));
  return Math.max(0, Math.floor(ms - 2000));
}
// The file's own index (MP4 sidx, WebM Cues) sits in the header SABR sends first: every piece's byte and time, so a
// far seek asks SABR for the right time at once (the bitrate guess was often minutes off on long 4K files: several
// fetches that started late, ~30 s or more before the picture moved)
function u32(b, i) { return ((b[i] << 24) >>> 0) + (b[i + 1] << 16) + (b[i + 2] << 8) + b[i + 3]; }
function u64(b, i) { return u32(b, i) * 4294967296 + u32(b, i + 4); }
function sidxPoints(b) {
  for (let i = 0; i + 8 <= b.length;) {
    let size = u32(b, i), hdr = 8;
    if (size === 1) { size = u64(b, i + 8); hdr = 16; }
    if (size < hdr) return null;
    if (b[i + 4] === 0x73 && b[i + 5] === 0x69 && b[i + 6] === 0x64 && b[i + 7] === 0x78) {   // "sidx"
      let j = i + hdr;
      const v = b[j]; j += 8;                              // version, flags, reference id
      const scale = u32(b, j); j += 4;
      let t = v === 0 ? u32(b, j) : u64(b, j); j += v === 0 ? 4 : 8;
      let at = i + size + (v === 0 ? u32(b, j) : u64(b, j)); j += v === 0 ? 4 : 8;
      const n = (b[j + 2] << 8) | b[j + 3]; j += 4;
      if (!scale || j + n * 12 > b.length) return null;
      const out = [];
      for (let k = 0; k < n; k++, j += 12) {
        out.push([at, Math.round(t * 1000 / scale)]);
        at += u32(b, j) & 0x7fffffff; t += u32(b, j + 4);
      }
      out.push([at, Math.round(t * 1000 / scale)]);
      return out;
    }
    i += size;
  }
  return null;
}
function ebml(b, i, id) {
  // an element at i: [id, start of data, size (-1: unknown)], or null
  if (i >= b.length) return null;
  let len = 1, m = 0x80;
  while (len <= 4 && !(b[i] & m)) { len++; m >>= 1; }
  if (len > 4 || i + len > b.length) return null;
  let v = 0; for (let k = 0; k < len; k++) v = v * 256 + b[i + k];
  const j = i + len;
  let sl = 1; m = 0x80;
  while (sl <= 8 && !(b[j] & m)) { sl++; m >>= 1; }
  if (sl > 8 || j + sl > b.length) return null;
  let size = b[j] & (m - 1), all = size === m - 1;
  for (let k = 1; k < sl; k++) { size = size * 256 + b[j + k]; if (b[j + k] !== 255) all = false; }
  return [v, j + sl, all ? -1 : size];
}
function uint(b, i, n) { let v = 0; for (let k = 0; k < n; k++) v = v * 256 + b[i + k]; return v; }
function cuesPoints(b) {
  let e = ebml(b, 0);
  if (!e || e[0] !== 0x1A45DFA3) return null;
  e = ebml(b, e[1] + e[2]);
  if (!e || e[0] !== 0x18538067) return null;                       // Segment
  const seg = e[1], end = e[2] < 0 ? b.length : Math.min(b.length, seg + e[2]);
  let scale = 1e6, cues = null;
  for (let i = seg; i < end;) {
    const c = ebml(b, i);
    if (!c || c[2] < 0) break;
    if (c[0] === 0x1F43B675) break;                                  // the first Cluster: the header is over
    if (c[0] === 0x1549A966) {                                       // Info: TimecodeScale
      for (let k = c[1]; k < c[1] + c[2];) { const x = ebml(b, k); if (!x || x[2] < 0) break; if (x[0] === 0x2AD7B1) scale = uint(b, x[1], x[2]); k = x[1] + x[2]; }
    }
    if (c[0] === 0x1C53BB6B) cues = c;                               // Cues
    i = c[1] + c[2];
  }
  if (!cues || cues[1] + cues[2] > b.length) return null;
  const out = [];
  for (let i = cues[1]; i < cues[1] + cues[2];) {
    const p = ebml(b, i); if (!p || p[2] < 0) break;
    if (p[0] === 0xBB) {
      let time = -1, pos = -1;
      for (let k = p[1]; k < p[1] + p[2];) {
        const x = ebml(b, k); if (!x || x[2] < 0) break;
        if (x[0] === 0xB3) time = uint(b, x[1], x[2]);
        if (x[0] === 0xB7) for (let q = x[1]; q < x[1] + x[2];) { const y = ebml(b, q); if (!y || y[2] < 0) break; if (y[0] === 0xF1) pos = uint(b, y[1], y[2]); q = y[1] + y[2]; }
        k = x[1] + x[2];
      }
      if (time >= 0 && pos >= 0) out.push([seg + pos, Math.round(time * scale / 1e6)]);
    }
    i = p[1] + p[2];
  }
  return out.length ? out : null;
}
export function indexPoints(b) {
  try { return sidxPoints(b) || cuesPoints(b) || null; } catch { return null; }
}
function learnIndex(t, b) {
  if (t.indexed) return;
  const pts = indexPoints(b);
  if (!pts) return;
  t.indexed = true;
  t.segStarts = pts.map((p) => p[0]);
  t.points.push(...pts);
  log("format", t.vid, t.key, "index:", pts.length, "pieces");
}
// YouTube may ask a SABR conversation to reload its streaming data (after a far seek, or an address that has aged):
// without a handler the fetch failed ("no handler was found"), and six of those gave the format up (#218)
async function reloaded(vid) {
  sessions.delete(vid);
  const s = await prepare(vid);
  if (s.failed) throw new Error("video not playable over SABR");
  log("video", vid, "streaming data reloaded");
  return { serverAbrStreamingUrl: s.sabrUrl, videoPlaybackUstreamerConfig: s.ustreamer };
}
async function fetchFrom(t, n, back, run) {
  // a SABR fetch starting at the piece holding byte n (back: seconds earlier, after a start that came too late).
  // run is already t.run while the session, the minter and the token are made, so players waiting meanwhile
  // see a fetch on its way and don't start their own (#218)
  const s = await prepare(t.vid);
  if (s.failed) throw new Error("video not playable over SABR");
  const video = (t.f.mimeType || "").startsWith("video/");
  const formats = [...s.formats.values()].map(buildSabrFormat);
  const me = buildSabrFormat(t.f);
  const audioOf = video ? formats.filter((x) => x.hasAudio).sort((a, b) => a.bitrate - b.bitrate)[0] : me;
  const startMs = Math.max(0, timeOf(t, n) - back * 1000);
  // a conversation for sound alone is answered from the start of the file whatever time it asks for (a seek far
  // into a long video then waited for all the sound before it, #218): the sound is asked for together with the
  // smallest picture, which is read and dropped
  const low = video ? null : formats.filter((x) => !x.hasAudio && x.height).sort((a, b) => a.bitrate - b.bitrate)[0];
  // started without a token, like YouTube's own player: the first answer says "pending" and still carries about a
  // minute of the video, and the stream asks onMintPoToken for one then, so nobody waits for a minter to be made.
  // m: the minter whose token went out, judged by the answer after the next (one may already be on its way)
  let m = null, judge = 0, reloadedAt = 0, barren = 0;
  // a minter already made (and not turned down): its token goes with the first request, so the answers never go
  // pending and stop after a minute (a whole save took 32 s for 18 MB that way); minting is a few milliseconds
  let poToken;
  const ready = minter && Date.now() - minter.at < minter.ttl * 0.8 && minter.good !== false ? minter : null;
  if (ready) {
    try { poToken = await ready.m.mintAsWebsafeString(t.vid); m = ready; judge = 2; } catch { poToken = undefined; }
  }
  const stream = new SabrStream({
    videoId: t.vid, formats, serverAbrStreamingUrl: s.sabrUrl, videoPlaybackUstreamerConfig: s.ustreamer,
    clientInfo: { clientName: 1, clientVersion: s.ver, osName: "Windows", osVersion: "10.0" },
    poToken,
    callbacks: { onMintPoToken: async () => { const x = await getMinter(); const k = await x.m.mint(t.vid); m = x; judge = 2; return k; }, onReloadPlayerResponse: () => reloaded(t.vid) },
    fetchFunction: async (u, o = {}) => {
      // answers without a piece this file can use kept the conversation going for hours, after the player had left too
      if (run.waiting) barren = 0;      // (waiting for the player to read on)
      else if (++barren > BARREN) { run.stop("barren"); throw new Error("nothing for this format"); }
      const r = await fetch(u, { ...o, headers: { ...(o.headers || {}), "User-Agent": UA, Origin: "https://www.youtube.com", Referer: "https://www.youtube.com/" } });
      // a refused address (403 with an empty answer) is refused with or without a token: a fresh watch page at once
      // (the stream only does that itself once the address has expired, and otherwise tried the same one ten times)
      // (counted: its n is solved with the page's next player variant then)
      if (r.status === 403 && Date.now() - reloadedAt > 30e3) {
        reloadedAt = Date.now(); forbidden.set(t.vid, (forbidden.get(t.vid) || 0) + 1);
        log("format", t.vid, t.key, "address refused, fresh watch page");
        await stream.tryReloadStreamingData().catch(() => {});
      }
      return r;
    },
  });
  if (run.replaced || t.run !== run || t.dead) { stream.abort().catch(() => {}); return run; }   // taken over while it was being made
  resumable(stream, (h, n) => log("format", t.vid, t.key, "cut off in piece", h.segmentNum, "- went on after", n, "of", h.segmentLengthBytes, "bytes"));
  run.stream = stream; run.startMs = startMs;
  // YouTube's first word on the token: 1 = taken; anything else = turned down (a new minter for the next fetch)
  stream.on("streamProtectionStatusUpdate", (p) => {
    const first = judge > 0 && --judge === 0;
    // 1 = taken; 2 = pending: YouTube still sends about the first minute of the video, so the stream stays
    // (dropping it at once made a new minter and a new fetch over and over, #218); 3 = turned down
    // A minter whose first token is kept waiting is not used again: a new one is made at once, for the fetch
    // that follows when this one goes quiet
    if (p.status === 1) { run.pending = false; t.stuck = 0; if (first) m.good = true; }
    else if (p.status === 2) { run.pending = true; if (first && !m.good) { turnedDown(m); getMinter().catch(() => {}); } }
    // a start past the first minute sent with no token (or before the token minted for it went out) is turned down
    // at once: the stream mints one and asks again (aborting there failed every seek far into a video)
    else if (p.status === 3 && (!m || judge > 0)) run.pending = true;
    else if (p.status === 3) { run.bad = true; m.good = false; turnedDown(m); stream.abort().catch(() => {}); }
  });
  stream.on("error", () => {});
  // each piece's header (its place in the file) in the order the pieces reach the stream
  const kind = video ? "video" : "audio";
  const heads = [];
  const sb = stream.segmentBuffer, fin = sb.finalizeSegment.bind(sb);
  let cur = null;
  sb.finalizeSegment = (id) => { cur = sb.pendingSegments.get(id)?.mediaHeader || null; try { return fin(id); } finally { cur = null; } };
  const out = stream.trackCollection[kind].output, enq = out.controller.enqueue.bind(out.controller);
  out.controller.enqueue = (chunk) => { heads.push(cur); enq(chunk); };
  const { videoStream, audioStream } = stream.start({
    videoFormat: video ? me : low, audioFormat: audioOf, startTimeMs: startMs,
    enabledTrackTypes: video ? 2 : low ? 0 : 1, isPostLiveDvr: false,
    stallDetectionMs: 1e12,   // waiting for a player that is not reading on is not a stall
  });
  const mine = video ? videoStream : audioStream, other = video ? audioStream : videoStream;
  // the other kind is not asked for, but its stream is read so nothing waits on it
  (async () => { const r = other.getReader(); while (!(await r.read()).done); })().catch(() => {});
  let fh = null, fk = -1;      // the block file being written, and which one it is
  const rd = mine.getReader();
  let media = 0;
  try {
    for (;;) {
      // far enough ahead of what the players asked for: wait until one reads on (SABR waits with us)
      // the newest request's fetch follows the players' mark; one for an older request reads AHEAD past its own
      // start, and says when it is only waiting (a request for another place may have it then) (#218)
      const mark = () => (run.rq >= t.wantRq ? Math.max(t.want, run.from) : run.from);
      while (run.head > mark() + AHEAD && t.run === run && !t.dead) {
        run.waiting = true;
        await new Promise((r) => { t.wantWaiters.push(r); setTimeout(r, 10e3); });
      }
      run.waiting = false;
      if (t.run !== run || t.dead) break;
      // past that first minute a pending stream just goes quiet: the fetch ends here, and ensure tries again
      // with a new minter a few times, then gives the format up (for FAIL_MS) so the player hears it now
      const next = rd.read();
      // (or until the fetch is told to stop: taken over, its format gone, or nothing useful coming. Waiting for the
      // next piece alone never ended when none came, while the stream kept downloading.) Never Promise.race with a
      // promise that lives as long as the fetch: it holds every race's outcome, so all the video read so far (3.1.0)
      let quiet = 0;
      const got = await new Promise((ok, no) => {
        run.wake = ok;
        next.then(ok, no);
        if (run.pending) quiet = setTimeout(() => ok(null), PENDING_MS);
        if (run.why) ok(run.why);
      });
      run.wake = null;
      clearTimeout(quiet);
      if (typeof got === "string") {
        next.catch(() => {});
        if (got === "barren") throw new Error("no pieces for this format in " + BARREN + " answers");
        break;
      }
      if (!got) { next.catch(() => {}); run.pending = "stuck"; log("format", t.vid, t.key, "token pending, no media past", run.head); break; }
      const { done, value } = got;
      if (done) break;
      const h = heads.shift();
      const b = value instanceof Uint8Array ? value : new Uint8Array(value.buffer, value.byteOffset, value.byteLength);
      let at = h?.isInitializationSegment ? 0 : +(h?.segmentByteRangeStart ?? -1);
      // some videos' pieces come without their place in the file: the file's own index has it, by piece number
      if (h && !h.isInitializationSegment && !(at > 0) && h.segmentNum > 0 && t.segStarts) at = t.segStarts[h.segmentNum - 1] ?? -1;
      if (at < 0) continue;
      if (h.isInitializationSegment) { t.headEnd = Math.max(t.headEnd, b.length); learnIndex(t, b); }
      else {
        if (h.startMs != null) t.points.push([at, +h.startMs]);
        // (a wanted byte inside the header is met by the first piece right after it)
        if (media++ === 0 && at > Math.max(n, t.headEnd)) {
          // started after the byte wanted (the time was guessed late): again, earlier
          run.over = true;
          break;
        }
      }
      for (let w = 0; w < b.length;) {
        const p = at + w, k = Math.floor(p / BLOCK), e = Math.min(b.length, (k + 1) * BLOCK - at);
        if (fk !== k || !t.blocks.has(k)) { fh?.close(); fh = null; fh = await Deno.open(blockPath(t, k), { write: true, create: true }); fk = k; }
        t.blocks.set(k, Date.now());
        await fh.seek(p - k * BLOCK, Deno.SeekMode.Start);
        while (w < e) w += await fh.write(b.subarray(w, e));
      }
      if (t.dead) break;
      if (onDisk(t, at) < at + b.length) barren = 0;
      addRange(t, at, at + b.length);
      if (!h.isInitializationSegment) run.head = at + b.length;
      wake(t);
      if (t.done) break;
      // caught up with bytes already on disk for a while: this fetch has nothing new to give
      if (!h.isInitializationSegment && onDisk(t, run.head) - run.head > NEAR) break;
    }
  } catch (e) {
    // no room on the disk, whoever filled it: these videos make do with less from now on
    if (/no space|os error (28|112)\b/i.test(String(e?.message || e))) { DISK_MAX = Math.max(100e6, 0.7 * held()); log("disk full, keeping at most", Math.round(DISK_MAX / 1e6), "MB"); sweep().catch(() => {}); }
    throw e;
  } finally {
    fh?.close();
    if (t.dead) clear(t);      // (a file made after the format was swept)
    stream.abort().catch(() => {});
    if (t.run === run) t.run = null;
    wake(t);
  }
  return run;
}
// A format is kept in files of 16 MB, so that what has been watched can go while the video plays on
const BLOCK = 16e6;
const blockPath = (t, k) => t.path + "." + k;
const size = (t) => t.ranges.reduce((a, [x, y]) => a + y - x, 0);
const held = () => { let a = 0; for (const t of tracks.values()) a += size(t); return a; };
function dropBlock(t, k) {
  const a = k * BLOCK, b = a + BLOCK;
  t.ranges = t.ranges.flatMap(([x, y]) => [[x, Math.min(y, a)], [Math.max(x, b), y]].filter(([p, q]) => p < q));
  t.blocks.delete(k);
  return Deno.remove(blockPath(t, k)).catch(() => {});
}
function clear(t) { return Promise.all([...t.blocks.keys()].map((k) => dropBlock(t, k))); }
const BARREN = 20;        // see fetchFrom: this many requests in a row that brought nothing new for the file: the fetch ends
const GRACE_MS = 3e3;     // a fetch taken over may still finish the piece it is reading, for this long
const PENDING_MS = 3e3;   // see fetchFrom: a pending token's stream that has gone quiet (its minute comes in a second or two)
const FAIL_MS = 120e3;   // a format that failed is tried again after two minutes, not only once it is swept
function failed(t) {
  if (t.failed && Date.now() - t.failedAt > FAIL_MS) { t.failed = false; t.fails = 0; t.retryAt = 0; }
  return t.failed;
}
let reqSeq = 0;   // each player request's number: a later one is a newer wish
let takenOver = 0;
setInterval(() => { if (takenOver > 50) log("fetches taken over in the last minute:", takenOver); takenOver = 0; }, 60e3);
function ensure(t, n, rq = 0) {
  // byte n is wanted: a fetch that will bring it, unless one is on its way
  if (onDisk(t, n) || failed(t) || t.dead) return;
  // after a failed fetch the next one waits a moment (1, 2, 4… up to 30 s), so a format that keeps failing
  // can't start fetch after fetch while every player waiting on it wakes up (#218)
  if (Date.now() < t.retryAt) return;
  const r = t.run;
  // (a fetch started a little earlier than its byte is still on its way there while it catches up)
  // (and past what it has written: a part that went to make room doesn't come again from a fetch further on)
  if (r && r.from <= n && n >= r.head && n - r.head < NEAR) {
    // that fetch serves this request too: it reads on for the newer one
    if (rq > r.rq) { r.rq = rq; const w = t.wantWaiters; t.wantWaiters = []; for (const f of w) f(); }
    return;
  }
  // only a request at least as new as the fetch's own may take it over (unless the fetch is only waiting): two
  // requests far apart, a player's old place and its new one, otherwise took the fetch from each other for ever (#218)
  if (r && r.rq > rq && !r.waiting) return;
  // that fetch ends at its next piece, or soon when none comes; this one takes over
  if (r) { r.replaced = true; t.run = null; takenOver++; setTimeout(() => r.stop("over"), GRACE_MS); }
  const tries = (back = 0, left = 4) => {
    const run = { stream: null, from: n, head: n, startMs: 0, bad: false, over: false, rq, waiting: false };
    run.stop = (why) => { run.why ??= why; run.wake?.(run.why); };
    t.run = run;
    return fetchFrom(t, n, back, run).then(() => {
      // taken over by a newer fetch: that one counts, this one says nothing about the format (#218)
      if (run.replaced || t.dead) return;
      // stuck past the first minute: again with the new minter (a few times), then given up
      if (run.pending === "stuck" && !onDisk(t, n) && (t.stuck = (t.stuck || 0) + 1) <= 4) return t.dead || tries(back, left);
      if (run.pending === "stuck" && !onDisk(t, n)) { t.fails = 6; t.failed = true; t.failedAt = Date.now(); wake(t); return; }
      t.fails = run.bad ? t.fails + 1 : 0;
      if (run.bad) t.retryAt = Date.now() + Math.min(30e3, 1000 * 2 ** (t.fails - 1));
      if (run.over && left > 0) return tries(back ? back * 3 : 20, left - 1);
      if (run.bad && t.fails < 6 && !onDisk(t, n)) return new Promise((ok) => setTimeout(ok, t.retryAt - Date.now())).then(() => t.dead || tries(back, left));
      if (t.fails >= 6) { t.failed = true; t.failedAt = Date.now(); log("format", t.vid, t.key, "FAIL: tokens turned down"); wake(t); }
    }).catch((e) => {
      if (t.run === run) t.run = null;
      if (run.replaced || t.dead) return;      // (as above)
      t.fails++;
      t.retryAt = Date.now() + Math.min(30e3, 1000 * 2 ** (t.fails - 1));
      const msg = String(e?.message || e);
      log("format", t.vid, t.key, "fetch FAIL", msg.slice(0, 160));
      if (t.fails >= 6) { t.failed = true; t.failedAt = Date.now(); }
      // a fresh watch page answer for the next try (at once when YouTube refused the address)
      if (/ 403\b/.test(msg)) forbidden.set(t.vid, (forbidden.get(t.vid) || 0) + 1);
      if (t.fails === 2 || / 40[13]\b/.test(msg)) sessions.delete(t.vid);
      // the players waiting are told once the pause is over (or now, when the format has failed)
      setTimeout(() => wake(t), t.failed ? 0 : t.retryAt - Date.now());
    });
  };
  tries();
}
function track(vid, f) {
  const key = fkey(f), id = vid + "|" + key;
  let t = tracks.get(id);
  if (t) { t.used = Date.now(); return t; }
  t = { id, vid, key, f, length: +f.contentLength || 0, ranges: [], blocks: new Map(), points: [], headEnd: 0, run: null, want: 0, wantWaiters: [], waiters: [],
    fails: 0, retryAt: 0, failedAt: 0, wantRq: 0, done: false, failed: false, dead: false, open: 0, used: Date.now(), path: `${DIR}/${vid}-${key.replace(/[^\w]/g, "_").slice(0, 60)}` };
  tracks.set(id, t);
  return t;
}
function want(t, n, rq = Infinity) {
  // only the newest request moves the mark: an older one (often given up, at a place the player has left) set it far
  // off, and the fetch then read on without limit (106 MB for a 1 MB request) (#218)
  if (rq < t.wantRq) return;
  if (rq !== Infinity) t.wantRq = rq;
  t.want = n;
  const w = t.wantWaiters; t.wantWaiters = []; for (const f of w) f();
}
async function until(t, n, rq = 0) {
  // wait for byte n to be on disk; a minute and a half with no piece arriving is a failure, and so is a minute and a
  // half in all: pieces for other places kept the quiet time from running out, so waits whose players had gone (a
  // closed connection doesn't abort the request in deno) lived on and kept starting fetches (#218)
  let quiet = Date.now();
  const deadline = Date.now() + 90e3;
  while (!onDisk(t, n)) {
    if (failed(t) || t.dead) throw new Error("format failed");
    if (Date.now() > deadline) throw new Error("stalled");
    ensure(t, n, rq);
    const before = JSON.stringify(t.ranges);
    await new Promise((r) => { t.waiters.push(r); setTimeout(r, 15e3); });
    if (JSON.stringify(t.ranges) !== before) quiet = Date.now();
    else if (Date.now() - quiet > 90e3) throw new Error("stalled");
  }
}
async function sweep() {
  const now = Date.now();
  let total = held(), left = false;
  const all = [...tracks.values()].sort((a, b) => a.used - b.used);
  for (const t of all) {
    // (too much on the disk: a format somebody is watching stays; see below)
    if (t.waiters.length === 0 && (now - t.used > (watched(t) ? OPEN_IDLE_MS : IDLE_MS) || (total > DISK_MAX && now - t.used > 60e3))) {
      left = true;
      total -= size(t);
      tracks.delete(t.id);
      t.dead = true;
      t.run?.stop("dead");
      t.run = null;
      wake(t);
      want(t, Infinity);
      await clear(t);
    }
  }
  // still too much: of the videos being watched, the parts looked at longest ago. Never the file's beginning (its index),
  // nor from a little before where the player is to where the fetch is
  if (total > DISK_MAX) {
    const old = [];
    for (const t of tracks.values()) {
      const from = Math.floor(t.want / BLOCK) - 1, to = Math.floor(Math.max(t.want, t.run?.head || 0) / BLOCK) + 1;
      for (const [k, at] of t.blocks) if (k > 0 && !(k >= from && k <= to) && now - at > 20e3) old.push([at, t, k]);
    }
    for (const [, t, k] of old.sort((a, b) => a[0] - b[0])) {
      if (total <= DISK_MAX) break;
      const before = size(t);
      await dropBlock(t, k);
      total -= before - size(t);
    }
  }
  const playing = new Set([...tracks.values(), ...lives.values()].map((t) => t.vid));
  for (const [k, s] of sessions) if (now - s.at > SESSION_MS || (!playing.has(k) && now - (s.used || s.at) > SESSION_IDLE_MS)) { sessions.delete(k); left = true; }
  if (left && !tracks.size && !lives.size) globalThis.gc?.();      // the last viewer has gone: the memory goes back now (--expose-gc)
}
setInterval(() => sweep().catch(() => {}), Math.min(60e3, IDLE_MS / 4));

// a caption file whose address wants a token (exp=xpe): with one bound to the video, as the web player sends it.
// An empty answer means YouTube turned the token down: again with a new minter.
async function caption(u, vid) {
  const url = new URL(u);
  if (url.hostname !== "www.youtube.com" || url.pathname !== "/api/timedtext" || !/^[\w-]{11}$/.test(vid)) return new Response("bad address", { status: 400 });
  const ver = sessions.get(vid)?.ver || "2.20261119.01.00";
  for (let i = 0; i < 4; i++) {
    const m = await getMinter();
    const pot = await m.m.mintAsWebsafeString(vid);
    const r = await fetch(u + "&potc=1&pot=" + encodeURIComponent(pot) + "&c=WEB&cver=" + encodeURIComponent(ver),
      { headers: { "User-Agent": UA, Origin: "https://www.youtube.com", Referer: "https://www.youtube.com/watch?v=" + vid } });
    const body = await r.arrayBuffer();
    if (r.ok && body.byteLength > 60) { m.good = true; return new Response(body, { headers: { "Content-Type": r.headers.get("content-type") || "text/plain" } }); }
    if (!r.ok) return new Response("YouTube answered " + r.status, { status: 502 });
    turnedDown(m);
  }
  return new Response("captions turned down", { status: 502 });
}

// which format is asked for and which of its bytes: { t, mime, m (a range was named), start, end, length }, or the answer that says no
async function asks(req, url) {
  const vid = url.searchParams.get("v") || "", itag = url.searchParams.get("itag") || "", xtags = url.searchParams.get("xtags") || "";
  if (!/^[\w-]{11}$/.test(vid) || !/^\d+$/.test(itag)) return new Response("bad request", { status: 400 });
  const s = await prepare(vid);
  if (s.failed) return new Response("not playable", { status: 404 });
  const f = pick(s, itag, xtags);
  if (!f) return new Response("no such format", { status: 404 });
  const t = track(vid, f), length = t.length;
  const m = (req.headers.get("range") || "").match(/bytes=(\d*)-(\d*)/);
  const start = m && m[1] ? +m[1] : 0;
  let end = m && m[2] ? +m[2] : (length ? length - 1 : Infinity);
  if (length && end >= length) end = length - 1;
  if (length && start >= length) return new Response(null, { status: 416, headers: { "Content-Range": `bytes */${length}` } });
  return { t, m, start, end, length, mime: (f.mimeType || "application/octet-stream").split(";")[0] };
}

// The same for the server on this machine, which sends the bytes to the player itself, straight from the file: they never
// pass through here. /where?...&at=<byte>&r=<reader>&rq=<from the first answer> waits until that byte is on disk and
// says where; the next question says how far the player has come. /left?r=<reader>: it has gone.
const PART = 2e6;               // at most this much between two questions, so that the fetch hears where the player is
const READER_MS = 10 * 60e3;    // one not heard of for this long (a player that paused, or gone without a word) no longer holds the format
const readers = new Map();      // reader -> { t, at }
async function where(req, url) {
  const id = url.searchParams.get("r") || "";
  if (!/^\w{1,40}$/.test(id)) return new Response("bad request", { status: 400 });
  const a = await asks(req, url);
  if (a instanceof Response) return a;
  const { t, end } = a, pos = +(url.searchParams.get("at") || a.start), rq = +(url.searchParams.get("rq") || 0) || ++reqSeq;
  if (!(pos >= a.start && pos <= end)) return new Response("bad request", { status: 400 });
  readers.set(id, { t, at: Date.now() });
  t.used = Date.now();
  // (the file wasn't there although it should be: that part is fetched again)
  if (url.searchParams.get("lost") && t.blocks.has(Math.floor(pos / BLOCK))) await dropBlock(t, Math.floor(pos / BLOCK));
  want(t, pos, rq);
  try { await until(t, pos, rq); } catch (e) { return new Response(String(e.message), { status: 502 }); }
  const k = Math.floor(pos / BLOCK);
  t.used = Date.now();
  if (t.blocks.has(k)) t.blocks.set(k, t.used);
  return Response.json({ path: blockPath(t, k), off: pos - k * BLOCK, n: Math.min(end + 1, onDisk(t, pos), (k + 1) * BLOCK, pos + PART) - pos,
    rq, start: a.start, end: end === Infinity ? null : end, length: a.length, type: a.mime, ranged: !!a.m });
}
const watched = (t) => { if (t.open > 0) return true; for (const r of readers.values()) if (r.t === t) return true; return false; };
setInterval(() => { for (const [id, r] of readers) if (r.t.dead || Date.now() - r.at > READER_MS) readers.delete(id); }, 30e3);

// a range of a format, fetched where it is missing
async function serveTrack(req, url) {
  const a = await asks(req, url);
  if (a instanceof Response) return a;
  const { t, m, start, end, length, mime } = a;
  let pos = start, fh = null, fk = -1;
  const rq = ++reqSeq;
  want(t, start, rq);
  try { await until(t, start, rq); } catch (e) { return new Response(String(e.message), { status: 502 }); }
  let open = true;
  t.open++;
  const shut = () => { if (open) { open = false; t.open--; try { fh?.close(); } catch { /* closed */ } fh = null; } };
  const body = new ReadableStream({
    async pull(c) {
      try {
        if (pos > end) { c.close(); shut(); return; }
        for (let tries = 0; ; tries++) {
          t.used = Date.now();
          want(t, pos, rq);
          await until(t, pos, rq);
          const k = Math.floor(pos / BLOCK);
          if (t.blocks.has(k)) t.blocks.set(k, Date.now());
          let got = 0;
          try {
            if (fk !== k) { fh?.close(); fh = null; fk = -1; fh = await Deno.open(blockPath(t, k), { read: true }); fk = k; }
            if (!open) { fh.close(); fh = null; return; }      // the player left just now
            const n = Math.min(end + 1, onDisk(t, pos), (k + 1) * BLOCK) - pos;
            if (n > 0) {
              const buf = new Uint8Array(Math.min(n, 256 * 1024));
              await fh.seek(pos - k * BLOCK, Deno.SeekMode.Start);
              got = await fh.read(buf) || 0;
              if (got) { pos += got; c.enqueue(buf.subarray(0, got)); return; }
            }
          } catch (e) { if (!open) return; if (tries >= 3) throw e; }
          // the file went away under it: that part is fetched again (a pull that brings nothing is never asked again)
          if (tries >= 3) throw new Error("nothing at " + pos);
          fh?.close(); fh = null; fk = -1;
          if (t.blocks.has(k)) await dropBlock(t, k);
        }
      } catch (e) { shut(); c.error(e); }
    },
    cancel() { shut(); },
  });
  const h = { "Content-Type": mime, "Accept-Ranges": "bytes", "Cache-Control": "private, max-age=3600" };
  if (length) {
    h["Content-Length"] = String(end - start + 1);
    if (m) h["Content-Range"] = `bytes ${start}-${end}/${length}`;
  }
  return new Response(body, { status: m && length ? 206 : 200, headers: h });
}

// ---------------------------------------------------------------- live: SABR segments kept in memory, served as HLS
// A live stream over SABR has no file to fill: YouTube sends numbered segments near the live edge. Each format
// that a player watches gets one SABR conversation; its newest LIVE_KEEP segments stay in memory and are listed in
// a live HLS playlist (fMP4: the init part once as EXT-X-MAP, then the media parts), so every player that plays
// HLS (Shaka, ExoPlayer, mpv, AVPlayer) plays it. A format nobody asked for in LIVE_IDLE_MS is stopped.
const LIVE_KEEP = 60;
const LIVE_IDLE_MS = 60e3;
const lives = new Map();   // "<vid>|<itag>" -> live track
const MEDIA_BOX = new Set(["moof", "styp", "sidx", "emsg", "prft"]);
function splitInit(b) {
  // an fMP4 segment that carries its own init (ftyp + moov): [init, media]; else [null, b]
  let o = 0, cut = -1;
  const dv = new DataView(b.buffer, b.byteOffset, b.byteLength);
  while (o + 8 <= b.length) {
    let size = dv.getUint32(o);
    const type = String.fromCharCode(b[o + 4], b[o + 5], b[o + 6], b[o + 7]);
    if (MEDIA_BOX.has(type)) { cut = o; break; }
    if (size === 1 && o + 16 <= b.length) size = Number(dv.getBigUint64(o + 8));
    if (size < 8) break;
    o += size;
  }
  if (cut <= 0) return [null, b];
  return [b.subarray(0, cut), b.subarray(cut)];
}
function codecsOf(f) { return ((f.mimeType || "").match(/codecs="([^"]+)"/) || [])[1] || ""; }
function liveFormats(s) {
  const all = [...s.formats.values()].filter((f) => (f.mimeType || "").includes("mp4"));
  const video = all.filter((f) => f.mimeType.startsWith("video/") && /avc1/.test(codecsOf(f)) && f.height)
    .sort((a, b) => a.height - b.height || (a.bitrate || 0) - (b.bitrate || 0));
  const byHeight = new Map(); for (const f of video) byHeight.set(f.height, f);   // the best one per height
  const audio = all.filter((f) => f.mimeType.startsWith("audio/") && /mp4a/.test(codecsOf(f))).sort((a, b) => (b.bitrate || 0) - (a.bitrate || 0));
  return { video: [...byHeight.values()], audio: audio[0] || null };
}
function liveTrack(vid, f) {
  const id = vid + "|" + f.itag;
  let L = lives.get(id);
  if (!L) {
    L = { id, vid, f, video: (f.mimeType || "").startsWith("video/"), init: null, segs: [], waiters: [], last: 0, used: Date.now(),
      running: false, runId: 0, fails: 0, failed: false, ended: false };
    lives.set(id, L);
  }
  L.used = Date.now();
  return L;
}
function liveWake(L) { const w = L.waiters; L.waiters = []; for (const f of w) f(); }
function liveAudio(vid) { for (const L of lives.values()) if (L.vid === vid && !L.video) return L; return null; }
function liveStart(vid, L, s) {
  // a video format runs one conversation for picture and sound together (YouTube answers a picture-only live
  // conversation with the same sound segment for ever); the sound goes to the stream's audio track. The audio
  // playlist asked alone starts the lowest picture with it.
  if (!L.video) {
    const anyRun = [...lives.values()].find((x) => x.vid === vid && x.video && x.running && Date.now() - x.used < LIVE_IDLE_MS);
    if (anyRun) return;
    const low = liveFormats(s).video[0];
    if (!low) return;
    L = liveTrack(vid, low);
  }
  if (!L.running && !L.failed && !L.ended) liveRun(L);
}
function livePush(T, h, value, state) {
  let b = value instanceof Uint8Array ? value : new Uint8Array(value.buffer, value.byteOffset, value.byteLength);
  if (h?.isInitializationSegment) { T.init ??= b.slice(); return; }
  const [init, media] = splitInit(b);
  if (init && !T.init) T.init = init.slice();
  const seq = h?.num != null && +h.num > 0 ? +h.num : state.n;
  const last = T.segs[T.segs.length - 1];
  if (last && seq <= last.seq) return;          // already have it
  state.n = seq + 1;
  const start = h?.start != null ? +h.start : null;
  // a live segment's header has no duration: the next one's start tells it (else the one before's)
  let dur = +h?.ms > 0 ? +h.ms / 1000 : 0;
  if (last && last.start != null && start != null && seq === last.seq + 1 && start > last.start) last.dur = (start - last.start) / 1000;
  if (!dur) dur = last?.dur || 2;
  T.segs.push({ seq, start, dur, b: media.slice() });
  if (T.segs.length > LIVE_KEEP) T.segs.splice(0, T.segs.length - LIVE_KEEP);
  T.fails = 0;
  liveWake(T);
}
async function liveRun(L) {
  L.running = true;
  const runId = ++L.runId;
  let stream = null, idle = null, left = false;
  try {
    const s = await prepare(L.vid);
    if (s.failed) throw new Error("not playable over SABR");
    const formats = [...s.formats.values()].map(buildSabrFormat);
    const { audio } = liveFormats(s);
    if (!audio) throw new Error("no mp4 sound");
    const A = liveTrack(L.vid, audio);
    const m = await getMinter();
    stream = new SabrStream({
      videoId: L.vid, formats, serverAbrStreamingUrl: s.sabrUrl, videoPlaybackUstreamerConfig: s.ustreamer,
      clientInfo: { clientName: 1, clientVersion: s.ver, osName: "Windows", osVersion: "10.0" },
      poToken: await m.m.mintAsWebsafeString(L.vid),
      callbacks: { onMintPoToken: async () => (await getMinter()).m.mint(L.vid), onReloadPlayerResponse: () => reloaded(L.vid) },
      fetchFunction: async (u, o = {}) => {
        // straight on after an answer with a new piece, as YouTube's own player (it holds the next one back until it is made); else at most one request a second
        const gap = 1000 - (Date.now() - L.last);
        if (gap > 0) await new Promise((r) => setTimeout(r, gap));
        L.last = Date.now();
        return fetch(u, { ...o, headers: { ...(o.headers || {}), "User-Agent": UA, Origin: "https://www.youtube.com", Referer: "https://www.youtube.com/" } });
      },
    });
    if (Deno.env.get("HT_SABR_DEBUG")) stream.logger.setLogLevels(99);
    let first = true, bad = false;
    stream.on("streamProtectionStatusUpdate", (p) => {
      if (p.status === 1) { if (first) m.good = true; }
      else if (p.status === 2) { if (first && !m.good) turnedDown(m); }
      else if (p.status === 3) { bad = true; m.good = false; turnedDown(m); stream.abort().catch(() => {}); }
      first = false;
    });
    stream.on("error", () => {});
    // each piece's header, in the order the pieces reach each track's stream
    const heads = { video: [], audio: [] };
    const sb = stream.segmentBuffer, fin = sb.finalizeSegment.bind(sb);
    let cur = null;
    sb.finalizeSegment = (id) => {
      const p = sb.pendingSegments.get(id);
      cur = p ? { ...p.mediaHeader, num: p.segmentNumber, ms: p.durationMs, start: p.startTimeMs, type: p.type } : null;
      if (p?.segmentNumber > 0) L.last = 0;   // a new piece: no pause before the next request (fetchFunction)
      try { return fin(id); } finally { cur = null; }
    };
    for (const kind of ["video", "audio"]) {
      const out = stream.trackCollection[kind].output, enq = out.controller.enqueue.bind(out.controller);
      out.controller.enqueue = (chunk) => { heads[kind].push(cur); enq(chunk); };
    }
    const { videoStream, audioStream } = stream.start({
      videoFormat: buildSabrFormat(L.f), audioFormat: buildSabrFormat(audio), enabledTrackTypes: 0,
      isPostLiveDvr: false, stallDetectionMs: 1e12,
    });
    const vs = { n: 0 }, as = { n: 0 };
    let got = 0;
    const watched = () => Date.now() - Math.max(L.used, A.used) < LIVE_IDLE_MS;
    // looked at on a clock too, not only as pieces arrive: a stream that sends none would go on with nobody there
    idle = setInterval(() => { if (L.runId !== runId || !watched()) { left = true; stream.abort().catch(() => {}); } }, 15e3);
    const pump = async (rs, kind, T, st) => {
      const rd = rs.getReader();
      for (;;) {
        if (L.runId !== runId) break;
        if (!watched()) { log("live", L.vid, L.f.itag, "nobody watching: stopped"); break; }
        const { done, value } = await rd.read();
        if (done) break;
        livePush(T, heads[kind].shift(), value, st);
        got++;
      }
      stream.abort().catch(() => {});
    };
    await Promise.all([pump(videoStream, "video", L, vs), pump(audioStream, "audio", A, as)]);
    if (bad) L.fails++;
    else if (!got) L.fails++;
  } catch (e) {
    if (!left) L.fails++;
    log("live", L.vid, L.f.itag, left ? "nobody watching: stopped" : "FAIL", left ? "" : String(e?.message || e).slice(0, 160));
    if (L.fails === 2) sessions.delete(L.vid);
  } finally {
    clearInterval(idle);
    stream?.abort().catch(() => {});
    if (L.runId === runId) L.running = false;
    if (L.fails >= 6) { L.failed = true; log("live", L.vid, L.f.itag, "gave up"); }
    liveWake(L);
    const A = liveAudio(L.vid); if (A) liveWake(A);
    // still watched: carry on with a new conversation
    const still = () => Date.now() - Math.max(L.used, liveAudio(L.vid)?.used || 0) < LIVE_IDLE_MS;
    if (L.runId === runId && !L.failed && !L.ended && still()) setTimeout(() => { if (!L.running) liveRun(L); }, 1000 * Math.max(1, L.fails));
  }
}
async function liveReady(L, ms = 25e3) {
  // the init part and a few segments, or a failure
  const end = Date.now() + ms;
  while ((!L.init || L.segs.length < 3) && !L.failed && !L.ended && Date.now() < end)
    await new Promise((r) => { L.waiters.push(r); setTimeout(r, 2e3); });
  if (!L.init || !L.segs.length) throw new Error(L.failed ? "live SABR failed" : "no live segments yet");
}
const M3U = { "Content-Type": "application/vnd.apple.mpegurl", "Cache-Control": "no-cache" };
async function serveLive(url) {
  const part = url.pathname.slice("/live/".length), vid = url.searchParams.get("v") || "";
  if (!/^[\w-]{11}$/.test(vid)) return new Response("bad id", { status: 400 });
  const s = await prepare(vid);
  if (s.failed) return new Response("not playable", { status: 404 });
  if (!/source=yt_(live|premiere)_broadcast/.test(s.sabrUrl)) return new Response("not a live stream", { status: 404 });
  const lf = liveFormats(s);
  if (!lf.audio || !lf.video.length) return new Response("no mp4 formats", { status: 404 });
  if (part === "master.m3u8") {
    const a = lf.audio, lines = ["#EXTM3U", "#EXT-X-VERSION:7", "#EXT-X-INDEPENDENT-SEGMENTS",
      `#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="audio",DEFAULT=YES,AUTOSELECT=YES,URI="media.m3u8?v=${vid}&itag=${a.itag}"`];
    for (const f of lf.video)
      lines.push(`#EXT-X-STREAM-INF:BANDWIDTH=${(f.bitrate || 1e6) + (a.bitrate || 128e3)},RESOLUTION=${f.width}x${f.height},` +
        `FRAME-RATE=${f.fps || 30},CODECS="${codecsOf(f)},${codecsOf(a)}",AUDIO="a"`, `media.m3u8?v=${vid}&itag=${f.itag}`);
    return new Response(lines.join("\n") + "\n", { headers: M3U });
  }
  const itag = url.searchParams.get("itag") || "";
  const f = [...lf.video, lf.audio].find((x) => String(x.itag) === itag);
  if (!f) return new Response("no such format", { status: 404 });
  const L = liveTrack(vid, f);
  liveStart(vid, L, s);
  if (part === "media.m3u8") {
    try { await liveReady(L); } catch (e) { return new Response(String(e.message), { status: 502 }); }
    const segs = L.segs.slice();
    const lines = ["#EXTM3U", "#EXT-X-VERSION:7", `#EXT-X-TARGETDURATION:${Math.ceil(Math.max(...segs.map((x) => x.dur)))}`,
      `#EXT-X-MEDIA-SEQUENCE:${segs[0].seq}`, `#EXT-X-MAP:URI="seg.mp4?v=${vid}&itag=${itag}&s=init"`];
    for (const x of segs) lines.push(`#EXTINF:${x.dur.toFixed(3)},`, `seg.mp4?v=${vid}&itag=${itag}&s=${x.seq}`);
    if (L.ended) lines.push("#EXT-X-ENDLIST");
    return new Response(lines.join("\n") + "\n", { headers: M3U });
  }
  if (part === "seg.mp4") {
    const want = url.searchParams.get("s") || "";
    const type = (f.mimeType || "video/mp4").split(";")[0];
    if (want === "init") {
      try { await liveReady(L); } catch (e) { return new Response(String(e.message), { status: 502 }); }
      return new Response(L.init, { headers: { "Content-Type": type, "Cache-Control": "private, max-age=3600" } });
    }
    const seq = +want;
    // a segment just past the newest one is waited for (a player a little ahead of the list)
    const end = Date.now() + 15e3;
    let x;
    while (!(x = L.segs.find((y) => y.seq === seq)) && Date.now() < end && !L.failed && L.segs.length && seq > L.segs[L.segs.length - 1].seq)
      await new Promise((r) => { L.waiters.push(r); setTimeout(r, 2e3); });
    if (!x) return new Response("gone", { status: 404 });
    return new Response(x.b, { headers: { "Content-Type": type, "Cache-Control": "private, max-age=3600" } });
  }
  return new Response("not found", { status: 404 });
}
setInterval(() => { for (const [k, L] of lives) if (!L.running && Date.now() - L.used > 5 * LIVE_IDLE_MS) lives.delete(k); }, 60e3);

// a thread whose viewers have left ends, and everything it held goes with it: the next viewer gets a new one in a moment
let asked = Date.now();
if (THREAD) setInterval(() => { if (!tracks.size && !lives.size && !preparing.size && Date.now() - asked > IDLE_MS) postMessage("left"); }, 5e3);

Deno.serve({ hostname: "127.0.0.1", port: PORT, onListen: ({ port }) => { log("listening on 127.0.0.1:" + port); setTimeout(() => getMinter().catch((e) => log("token minter:", String(e?.message || e))), THREAD ? 0 : 2000); setTimeout(warmPlayer, fast ? 3600e3 : 4000); if (THREAD) postMessage({ up: port }); } }, async (req) => {
  const url = new URL(req.url);
  if (url.pathname !== "/health") asked = Date.now();
  try {
    if (url.pathname === "/health" && SHARE && !minter) getMinter().catch(() => {});      // (box.py looks whether there is a token)
    if (url.pathname === "/health") return Response.json({ ok: true, tracks: tracks.size, sessions: sessions.size, minter: !!minter, good: !!minter?.good });
    if (url.pathname === "/prepare") {
      const vid = url.searchParams.get("v") || "";
      if (!/^[\w-]{11}$/.test(vid)) return new Response("bad id", { status: 400 });
      const s = await prepare(vid, url.searchParams.get("hl") || "en", url.searchParams.get("gl") || "US", true, url.searchParams.get("fresh") === "1");
      if (s.failed) return Response.json({ playabilityStatus: s.d.playabilityStatus || { status: "ERROR" } });
      return Response.json(await answer(vid, s));
    }
    if (url.pathname === "/track") return await serveTrack(req, url);
    if (url.pathname === "/where") return await where(req, url);
    if (url.pathname === "/left") { readers.delete(url.searchParams.get("r") || ""); return new Response("bye"); }
    if (url.pathname.startsWith("/live/")) return await serveLive(url);
    if (url.pathname === "/caption") return await caption(url.searchParams.get("u") || "", url.searchParams.get("v") || "");
    return new Response("not found", { status: 404 });
  } catch (e) {
    log("error", url.pathname, String(e?.message || e).slice(0, 200));
    return new Response(e?.code ? String(e.message || "error").slice(0, 200) : "internal error", { status: e?.code || 500 });   // our own errors say why; anything else stays in the log
  }
});
