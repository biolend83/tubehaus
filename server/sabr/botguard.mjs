// YouTube's BotGuard in JSDOM, as YouTube's page runs it: the home page's challenge, BotGuard's answer bound
// to it, sent to att/log, which hands back the integrity token. Used by sabr.mjs.
import { JSDOM, WebPoMinter, parseLooseJSON } from "./vendor.mjs";

// On an ARM processor a NaN made by arithmetic has its sign bit clear; on x86 (where a Windows browser runs)
// it is set. BotGuard writes NaNs into float arrays and reads the bytes, and with the ARM ones YouTube keeps
// every token waiting. So on ARM, while BotGuard runs, a NaN written into a float array or a DataView is
// stored as x86 stores it. Only then: the wrapped arrays are slow.
const ARM = Deno.build.arch === "aarch64";
let x86Depth = 0, saved = null;
function x86NanOn() {
  if (!ARM || x86Depth++) return;
  const g = globalThis, DV = DataView.prototype;
  saved = { F64: g.Float64Array, F32: g.Float32Array, s64: DV.setFloat64, s32: DV.setFloat32 };
  const wrap = (T, bytes) => {
    const neg = bytes === 8 ? [0, 0, 0, 0, 0, 0, 0xf8, 0xff] : [0, 0, 0xc0, 0xff];
    const put = (a, i, v) => { if (v !== v) new Uint8Array(a.buffer, a.byteOffset + i * bytes, bytes).set(neg); else a[i] = v; };
    const wrapped = (a) => new Proxy(a, {
      set(t, k, v) { if (typeof k === "string" && /^[0-9]+$/.test(k) && typeof v === "number" && v !== v) { if (+k < t.length) put(t, +k, v); return true; } t[k] = v; return true; },
      get(t, k) {
        if (k === "fill") return (v, a, b) => { t.fill(v, a, b); if (v !== v) for (let i = a ?? 0, e = b ?? t.length; i < e; i++) put(t, i < 0 ? t.length + i : i, v); return wrapped(t); };
        if (k === "set") return (src, off = 0) => { const arr = Array.from(src); arr.forEach((v, i) => put(t, off + i, v)); };
        const x = Reflect.get(t, k, t); return typeof x === "function" ? x.bind(t) : x;
      },
    });
    return new Proxy(T, { construct(t, args) {
      const a0 = args[0];
      if (a0 && typeof a0 === "object" && !(a0 instanceof ArrayBuffer) && !(typeof SharedArrayBuffer !== "undefined" && a0 instanceof SharedArrayBuffer)) {
        const src = Array.from(a0), a = new t(src.length);
        src.forEach((v, i) => put(a, i, v));
        return wrapped(a);
      }
      return wrapped(new t(...args));
    } });
  };
  g.Float64Array = wrap(saved.F64, 8); g.Float32Array = wrap(saved.F32, 4);
  DV.setFloat64 = function setFloat64(o, v, le) { if (v !== v) { this.setUint32(o + (le ? 4 : 0), 0xfff80000, le); this.setUint32(o + (le ? 0 : 4), 0, le); return; } return saved.s64.call(this, o, v, le); };
  DV.setFloat32 = function setFloat32(o, v, le) { if (v !== v) { this.setUint32(o, 0xffc00000, le); return; } return saved.s32.call(this, o, v, le); };
}
function x86NanOff() {
  if (!ARM || --x86Depth) return;
  const g = globalThis, DV = DataView.prototype;
  g.Float64Array = saved.F64; g.Float32Array = saved.F32; DV.setFloat64 = saved.s64; DV.setFloat32 = saved.s32;
}
async function asX86(f) { x86NanOn(); try { return await f(); } finally { x86NanOff(); } }

async function fetchPage(UA) {
  // SOCS: the cookie consent already answered (no answer: a redirect to consent.youtube.com, round and round)
  const html = await (await fetch("https://www.youtube.com", { headers: { accept: "*/*", "accept-language": "en-US,en;q=0.9", "user-agent": UA, cookie: "SOCS=CAI" } })).text();
  const at = html.match(/window\.ytAtN\(\s*({[\s\S]*?})\s*\)/);
  if (!at) throw new Error("no BotGuard challenge on YouTube's home page");
  let R = parseLooseJSON(at[1]).R; if (typeof R === "string") R = JSON.parse(R);
  const js = await (await fetch("https:" + R.bgChallenge.interpreterUrl.privateDoNotAccessOrElseTrustedResourceUrlWrappedValue)).text();
  return { html, R, js };
}
// page: the home page (fetchPage), fetched once for a few tries
export async function jsdomBotGuard(UA, page) {
  const dom = new JSDOM('<!DOCTYPE html><html lang="en"><head><title></title></head><body></body></html>',
    { url: "https://www.youtube.com/robots.txt", referrer: "https://www.youtube.com/", userAgent: UA, pretendToBeVisual: true });
  const { html, R, js } = page || await fetchPage(UA);
  const i = html.indexOf("ytcfg.set({");
  if (i < 0) throw new Error("no ytcfg on YouTube's home page");
  const cfg = JSON.parse(html.slice(i + 10, html.indexOf("});", i) + 1));
  dom.window.yt = { config_: cfg };
  // BotGuard draws on a canvas; JSDOM has none, so a 2D context that draws nothing
  const ctx2d = { fillRect() {}, clearRect() {}, getImageData: (_x, _y, w, h) => ({ data: new Uint8ClampedArray(w * h * 4) }), putImageData() {},
    createImageData: () => [], setTransform() {}, drawImage() {}, save() {}, fillText() {}, restore() {}, beginPath() {}, moveTo() {}, lineTo() {},
    closePath() {}, stroke() {}, translate() {}, scale() {}, rotate() {}, arc() {}, fill() {}, measureText: () => ({ width: 0 }), transform() {}, rect() {}, clip() {} };
  dom.window.HTMLCanvasElement.prototype.getContext = (id) => (id === "2d" ? ctx2d : null);
  Object.assign(globalThis, { yt: dom.window.yt, window: dom.window, document: dom.window.document, location: dom.window.location, origin: dom.window.origin });
  Object.defineProperty(globalThis, "navigator", { value: dom.window.navigator, configurable: true });
  const ch = R.bgChallenge, challenge = String(R.challenge).split(String.fromCharCode(92) + "u0026").join("&");
  new Function(js)();
  const snap = await new Promise((ok) => globalThis[ch.globalName].a(ch.program, (f) => ok(f), true, undefined, () => {}, [[], []]));
  const out = [];
  const resp = await new Promise((ok) => snap(ok, [{ e: "ENGAGEMENT_TYPE_INTEGRITY_GENERATION", c: challenge }, undefined, out, undefined]));
  const vd = cfg.VISITOR_DATA || "", ver = cfg.INNERTUBE_CLIENT_VERSION || "2.20261202.10.00";
  const j = await (await fetch("https://www.youtube.com/youtubei/v1/att/log?prettyPrint=false", { method: "POST",
    headers: { "Content-Type": "application/json", "User-Agent": UA, Origin: "https://www.youtube.com", Referer: "https://www.youtube.com/",
      "X-Goog-Visitor-Id": vd, "X-Youtube-Client-Name": "1", "X-Youtube-Client-Version": ver },
    body: JSON.stringify({ context: { client: { hl: "en", gl: "US", visitorData: vd, userAgent: UA, clientName: "WEB", clientVersion: ver, platform: "DESKTOP" } },
      challenge, engagementType: "ENGAGEMENT_TYPE_INTEGRITY_GENERATION", webResponse: resp, returnIntegrityToken: true }) })).json();
  const t = j.integrityToken;
  if (!t || !t.integrityToken) throw new Error("no integrity token from att/log");
  return { t, out };
}

// a minter. att/log judges each BotGuard answer afresh, and its verdict shows in the integrity token's size:
// 64 or 65 bytes when trusted, 66 or 68 when YouTube will keep a new visitor waiting (after about 70 seconds of a
// video). An untrusted one is asked for again, up to 40 times (the home page fetched again every 4), and
// failing that the smallest is used.
const bytes = (s) => atob(s.replace(/-/g, "+").replace(/_/g, "/")).length;
export async function makeJsdomMinter(UA, log = () => {}) {
  let best = null, page = null, n = 0;
  for (; n < 40; n++) {
    if (n % 4 === 0) page = await fetchPage(UA).catch((e) => { if (!page) throw e; return page; });
    const got = await asX86(() => jsdomBotGuard(UA, page));
    got.size = bytes(got.t.integrityToken);
    if (!best || got.size < best.size) best = got;
    if (got.size <= 65) break;
  }
  if (best.size > 65) log("no trusted integrity token in " + n + " tries (" + best.size + " bytes)");
  else if (n) log("trusted integrity token after " + (n + 1) + " tries");
  const { t, out } = best;
  const w = await asX86(() => WebPoMinter.create({ integrityToken: t.integrityToken, estimatedTtlSecs: t.estimatedTtlSecs, mintRefreshThreshold: t.mintRefreshThreshold }, out));
  const m = { mintAsWebsafeString: (id) => asX86(() => w.mintAsWebsafeString(id)), mint: (id) => asX86(() => w.mint(id)) };
  return { m, ttl: (t.estimatedTtlSecs || 3600) * 1000, trusted: best.size <= 65 };
}
