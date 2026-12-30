import vm from "node:vm";
// YouTube's BotGuard in JSDOM, as YouTube's page runs it: the home page's challenge, BotGuard's answer bound
// to it, sent to att/log, which hands back the integrity token. Used by sabr.mjs.
import { JSDOM, WebPoMinter, parseLooseJSON } from "./vendor.mjs";
import { fetch } from "./way.mjs";
// the browser's language and region follow the server's own settings (HT_HL, HT_REGION), as its other
// requests to YouTube do: a page in Korean from an American address would stand out. With no HT_HL, the
// region's main language
const GL = (Deno.env.get("HT_REGION") || "US").toUpperCase();
const REGION_LANG = { KR: "ko", JP: "ja", CN: "zh", TW: "zh", HK: "zh", VN: "vi", TH: "th", ID: "id", IN: "hi", TR: "tr", RU: "ru", UA: "uk",
  PL: "pl", DE: "de", AT: "de", CH: "de", FR: "fr", BE: "fr", ES: "es", MX: "es", AR: "es", CO: "es", CL: "es", PE: "es", BR: "pt", PT: "pt",
  IT: "it", NL: "nl", SE: "sv", NO: "no", DK: "da", FI: "fi", CZ: "cs", GR: "el", HU: "hu", RO: "ro", IL: "he", SA: "ar", AE: "ar", EG: "ar", BD: "bn" };
const HL = (Deno.env.get("HT_HL") || REGION_LANG[GL] || "en").split(/[-_]/)[0].toLowerCase();
// what Chrome sends for it: "ko-KR,ko;q=0.9" (English alone for an English one)
const ACCEPT_LANG = HL === "en" && GL === "US" ? "en-US,en;q=0.9" : `${HL}-${GL},${HL};q=0.9`;
const LANGS = HL === "en" && GL === "US" ? ["en-US", "en"] : [`${HL}-${GL}`, HL];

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
  const html = await (await fetch("https://www.youtube.com", { headers: { accept: "*/*", "accept-language": ACCEPT_LANG, "user-agent": UA, cookie: "SOCS=CAI" } })).text();
  const at = html.match(/window\.ytAtN\(\s*({[\s\S]*?})\s*\)/);
  if (!at) throw new Error("no BotGuard challenge on YouTube's home page");
  let R = parseLooseJSON(at[1]).R; if (typeof R === "string") R = JSON.parse(R);
  const js = await (await fetch("https:" + R.bgChallenge.interpreterUrl.privateDoNotAccessOrElseTrustedResourceUrlWrappedValue)).text();
  return { html, R, js };
}
// jsdom answers as itself where BotGuard asks the browser: its own user agent ("jsdom/31"), no platform,
// no plugins, no connection (reading .type then throws, and the stack, with this server's file paths, goes
// into the answer). Make those answers those of the desktop Chrome whose user agent the requests carry.

// BotGuard's global object is this process's, not the JSDOM window: everything a page's window has and this
// global lacks (screen, history, Image, HTMLAnchorElement, matchMedia, innerWidth...) is missing to it, and the
// TypeErrors that follows go into its answer. So each such name here reads the current JSDOM window's; a
// method called on this global runs on that window.
const forwarded = new Set();
let currentWin = null;
function exposeWindow(w) {
  currentWin = w;
  const names = new Set();
  for (let o = w; o && o !== Object.prototype; o = Object.getPrototypeOf(o)) for (const k of Object.getOwnPropertyNames(o)) names.add(k);
  const fwd = new WeakMap();
  for (const k of names) {
    if (forwarded.has(k) || k in globalThis || /^(constructor|__proto__|_.*|window|self|document|location|navigator|origin|yt|top|parent|frames|globalThis)$/.test(k)) continue;
    forwarded.add(k);
    Object.defineProperty(globalThis, k, { configurable: true, enumerable: false,
      get() {
        const win = currentWin, v = win && win[k];
        if (typeof v !== "function" || /^[A-Z]/.test(k)) return v;
        let p = fwd.get(v);
        if (!p) { p = new Proxy(v, { apply: (t, th, a) => Reflect.apply(t, th === globalThis ? currentWin : th, a) }); nativeSrc(p, v.name); fwd.set(v, p); }
        return p;
      },
      set(v) { if (currentWin) currentWin[k] = v; } });
  }
  // a page's window is its own parent, top and frames
  for (const k of ["parent", "top", "frames"]) if (!(k in globalThis)) Object.defineProperty(globalThis, k, { configurable: true, get: () => globalThis });
}

// what is put in for the page reads as built in: "function x() { [native code] }", toString itself included
const natives = new WeakMap();
const nativeSrc = (f, name) => { natives.set(f, "function " + (name ?? f.name) + "() { [native code] }"); return f; };
function nativeToString(F) {
  const ts = F.prototype.toString;
  const toString = { toString() { return natives.has(this) ? natives.get(this) : ts.call(this); } }.toString;
  nativeSrc(toString, "toString");
  Object.defineProperty(F.prototype, "toString", { value: toString, writable: true, configurable: true, enumerable: false });
}
nativeToString(Function);
// a getter of Navigator or Screen, called on anything but a navigator or screen, fails as Chrome's does
const branded = { Navigator: new WeakSet(), Screen: new WeakSet() };

function browserLike(w, UA, top = true) {
  const N = w.Navigator.prototype;
  branded.Navigator.add(w.navigator); if (w.screen) branded.Screen.add(w.screen);
  const ver = (UA.match(/Chrome\/([\d.]+)/) || [])[1] || "143.0.0.0";
  const def = (o, k, v) => {
    const brand = o === N ? branded.Navigator : w.Screen && o === w.Screen.prototype ? branded.Screen : null;
    const get = Object.getOwnPropertyDescriptor({ get [k]() { if (brand && !brand.has(this)) throw new TypeError("Illegal invocation"); return v; } }, k).get;
    Object.defineProperty(o, k, { get: nativeSrc(get, "get " + k), configurable: true, enumerable: true });
  };
  const named = (name, len, f) => { const g = { [name](...a) { return f.apply(this, a); } }[name]; Object.defineProperty(g, "length", { value: len }); return nativeSrc(g); };
  const mk = (proto, props) => { const o = Object.create(proto); for (const k in props) Object.defineProperty(o, k, { value: props[k], enumerable: true }); return o; };
  const pdf = ["PDF Viewer", "Chrome PDF Viewer", "Chromium PDF Viewer", "Microsoft Edge PDF Viewer", "WebKit built-in PDF"]
    .map((name) => mk(w.Plugin ? w.Plugin.prototype : Object.prototype, { name, description: "Portable Document Format", filename: "internal-pdf-viewer", length: 2 }));
  const plugins = mk(w.PluginArray ? w.PluginArray.prototype : Object.prototype, { length: pdf.length, item: (i) => pdf[i] || null, namedItem: (n) => pdf.find((p) => p.name === n) || null, refresh() {} });
  pdf.forEach((p, i) => Object.defineProperty(plugins, i, { value: p, enumerable: true }));
  const mimes = ["application/pdf", "text/pdf"].map((type) => mk(w.MimeType ? w.MimeType.prototype : Object.prototype, { type, suffixes: "pdf", description: "Portable Document Format", enabledPlugin: pdf[0] }));
  const mimeTypes = mk(w.MimeTypeArray ? w.MimeTypeArray.prototype : Object.prototype, { length: 2, item: (i) => mimes[i] || null, namedItem: (n) => mimes.find((m) => m.type === n) || null });
  mimes.forEach((m, i) => Object.defineProperty(mimeTypes, i, { value: m, enumerable: true }));
  const connection = { effectiveType: "4g", rtt: 50, downlink: 10, saveData: false, onchange: null, addEventListener() {}, removeEventListener() {} };
  const vals = { userAgent: UA, appVersion: UA.replace(/^Mozilla\//, ""), platform: "Win32", vendor: "Google Inc.", language: LANGS[0], languages: Object.freeze(LANGS.slice()),
    hardwareConcurrency: 8, deviceMemory: 8, maxTouchPoints: 0, webdriver: false, doNotTrack: null, cookieEnabled: true, pdfViewerEnabled: true,
    plugins, mimeTypes, connection, userActivation: { hasBeenActive: false, isActive: false },
    userAgentData: { brands: [{ brand: "Google Chrome", version: ver.split(".")[0] }, { brand: "Chromium", version: ver.split(".")[0] }, { brand: "Not_A Brand", version: "24" }], mobile: false, platform: "Windows" } };
  for (const k in vals) def(N, k, vals[k]);
  const S = w.Screen && w.Screen.prototype;
  if (S) for (const [k, v] of Object.entries({ width: 1920, height: 1080, availWidth: 1920, availHeight: 1032, availLeft: 0, availTop: 0, colorDepth: 24, pixelDepth: 24 })) def(S, k, v);
  for (const [k, v] of Object.entries({ outerWidth: 1920, outerHeight: 1032, innerWidth: 1920, innerHeight: 945, screenX: 0, screenY: 0, devicePixelRatio: 1 })) Object.defineProperty(w, k, { value: v, configurable: true, writable: true });
  try { def(Object.getPrototypeOf(w.location), "ancestorOrigins", mk(Object.prototype, { length: 0 })); } catch {}
  if (!w.matchMedia) w.matchMedia = named("matchMedia", 1, (q) => ({ matches: /pointer:\s*fine|hover:\s*hover/.test(q), media: q, onchange: null, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }));
  // the rest a desktop Chrome page has and JSDOM has not
  w.requestIdleCallback = named("requestIdleCallback", 1, (f) => +w.setTimeout(() => f({ didTimeout: false, timeRemaining: () => 40 }), 1));
  w.cancelIdleCallback = named("cancelIdleCallback", 1, (id) => w.clearTimeout(id));
  if (w.requestAnimationFrame && !natives.has(w.requestAnimationFrame)) { const raf = w.requestAnimationFrame, caf = w.cancelAnimationFrame;
    w.requestAnimationFrame = named("requestAnimationFrame", 1, (f) => raf.call(w, f)); if (caf) w.cancelAnimationFrame = named("cancelAnimationFrame", 1, (id) => caf.call(w, id)); }
  const CV = w.HTMLCanvasElement && w.HTMLCanvasElement.prototype;
  if (CV && CV.getContext && !natives.has(CV.getContext)) { const gc = CV.getContext; Object.defineProperty(CV, "getContext", { value: named("getContext", 1, function (t) { return /webgl/i.test(t) ? null : gc.apply(this, arguments); }), writable: true, configurable: true, enumerable: true }); }
  // Chrome's heap figures (performance.memory), on this window's performance and the process's
  const mem = { jsHeapSizeLimit: 4395630592, totalJSHeapSize: 60e6 + Math.floor(Math.random() * 50e6), usedJSHeapSize: 0 };
  mem.usedJSHeapSize = Math.floor(mem.totalJSHeapSize * (0.8 + Math.random() * 0.15));
  for (const P of [w.performance, globalThis.performance]) if (P && !("memory" in P)) try { def(Object.getPrototypeOf(P), "memory", Object.freeze({ ...mem })); } catch {}
  // Trusted Types: the factory, its empty HTML, and policies that hand strings through
  if (!w.trustedTypes) {
    class TrustedHTML { toString() { return ""; } toJSON() { return ""; } }
    class TrustedTypePolicyFactory {}
    const policy = (name, r = {}) => ({ name, createHTML: (s, ...a) => r.createHTML ? r.createHTML(s, ...a) : s, createScript: (s, ...a) => r.createScript ? r.createScript(s, ...a) : s, createScriptURL: (s, ...a) => r.createScriptURL ? r.createScriptURL(s, ...a) : s });
    const tt = Object.create(TrustedTypePolicyFactory.prototype);
    Object.assign(tt, { emptyHTML: new TrustedHTML(), emptyScript: "", defaultPolicy: null });
    for (const [k, f] of Object.entries({ createPolicy: policy, isHTML: (v) => v instanceof TrustedHTML, isScript: () => false, isScriptURL: () => false, getAttributeType: () => null, getPropertyType: () => null })) tt[k] = named(k, f.length, f);
    Object.defineProperty(w, "trustedTypes", { value: tt, configurable: true, writable: true });
  }
  if (!w.IntersectionObserver) w.IntersectionObserver = class IntersectionObserver { constructor(cb) { this.cb = cb; } observe() {} unobserve() {} disconnect() {} takeRecords() { return []; } };
  if (!w.Permissions) {
    w.Permissions = class Permissions { query(d) { return Promise.resolve({ name: d && d.name, state: "prompt", onchange: null }); } };
    def(N, "permissions", new w.Permissions());
  }
  def(N, "keyboard", { getLayoutMap: () => Promise.resolve(new Map()), lock: () => Promise.resolve(), unlock() {} });
  for (const [k, v] of Object.entries({ isSecureContext: true, opener: null, chrome: {} })) Object.defineProperty(w, k, { value: v, configurable: true, writable: true });
  if (top) exposeWindow(w);
}

// A fresh window in desktop Chrome has 1225 names; JSDOM's has about 500. BotGuard lists an iframe's window
// and looks at a few of its interfaces chosen at random (their prototypes' member names), so each JSDOM
// window gets the rest, as Chrome has them: same names, same order, same inheritance and members.
// chrome-globals.json: taken from a fresh iframe in desktop Chrome (names, types, interfaces).
const CHROME = JSON.parse(Deno.readTextFileSync(new URL("./chrome-globals.json", import.meta.url)));
const chromeDone = new WeakSet();
const plainNames = Object.getOwnPropertyNames;
function chromeRealm(win, UA) {
  if (!win || chromeDone.has(win)) return; chromeDone.add(win);
  const D = CHROME, O = win.Object;
  const hide = (o, k, v) => O.defineProperty(o, k, { value: v, writable: true, configurable: true, enumerable: false });
  const fn = (name, len, body) => { const f = { [name]: function () { return body ? body.apply(this, arguments) : undefined; } }[name]; O.defineProperty(f, "length", { value: len }); return nativeSrc(f); };
  const getter = (k) => nativeSrc(O.getOwnPropertyDescriptor({ get [k]() { return undefined; } }, k).get, "get " + k);
  const fill = (proto, props) => {
    for (const [k, t] of Object.entries(props)) {
      if (k === "constructor" || O.prototype.hasOwnProperty.call(proto, k)) continue;
      try {
        if (t[0] === "m") hide(proto, k, fn(k, +t.slice(1)));
        else if (t[0] === "g") O.defineProperty(proto, k, { get: getter(k), set: t === "gs" ? function () {} : undefined, configurable: true, enumerable: true });
        else O.defineProperty(proto, k, { value: undefined, configurable: true, enumerable: true });
      } catch {}
    }
  };
  const made = new Set();
  const make = (n) => {
    if (O.prototype.hasOwnProperty.call(win, n)) { const C = win[n]; if (!made.has(n) && typeof C === "function" && C.prototype && D.ifaces[n]) { made.add(n); fill(C.prototype, D.ifaces[n].props); } return C; }
    const I = D.ifaces[n]; if (!I) return undefined;
    made.add(n);
    const parent = I.parent && I.parent !== "Object" ? make(I.parent) : null;
    const C = fn(n, I.len, () => { throw new win.TypeError("Illegal constructor"); });
    const proto = O.create(parent && parent.prototype ? parent.prototype : O.prototype);
    hide(proto, "constructor", C);
    O.defineProperty(C, "prototype", { value: proto, writable: false, enumerable: false, configurable: false });
    if (parent) O.setPrototypeOf(C, parent);
    fill(proto, I.props);
    hide(win, n, C);
    return C;
  };
  for (const n of D.names) {
    if (D.ifaces[n]) { make(n); continue; }
    if (O.prototype.hasOwnProperty.call(win, n) || n in win) continue;
    const t = D.types[n] || "v:undefined", kind = t.split(":")[1];
    try {
      if (kind === "function") {
        // timers and the like must really run their callbacks; the rest only need to exist
        const real = n === "requestIdleCallback" ? (cb) => win.setTimeout(() => cb({ didTimeout: false, timeRemaining: () => 40 }), 1)
          : n === "cancelIdleCallback" ? (id) => win.clearTimeout(id)
          : typeof globalThis[n] === "function" && !/^[A-Z]|^webkit/.test(n) ? globalThis[n].bind(globalThis) : null;
        hide(win, n, fn(n, +t.split(":")[2] || 0, real));
      }
      else if (kind === "object") hide(win, n, {});
      else if (kind === "null") O.defineProperty(win, n, { value: null, writable: true, configurable: true, enumerable: true });
      else if (kind === "boolean") hide(win, n, false);
      else if (kind === "number") hide(win, n, 0);
      else if (kind === "string") hide(win, n, "");
    } catch {}
  }
  // an interface's members, too, are listed in Chrome's order (and only those Chrome has)
  const protoOf = new WeakMap();
  for (const n of D.names) if (D.ifaces[n] && O.prototype.hasOwnProperty.call(win, n)) { const C = win[n]; if (typeof C === "function" && C.prototype) protoOf.set(C.prototype, n); }
  // the window's own names, listed in Chrome's order
  const gopn = O.getOwnPropertyNames, order = D.names;
  O.getOwnPropertyNames = new Proxy(gopn, { apply: (t, th, a) => {
    const r = Reflect.apply(t, th, a);
    const iface = a[0] && typeof a[0] === "object" && protoOf.get(a[0]);
    if (iface) { const have = new Set(r); return win.Array.from(Object.keys(D.ifaces[iface].props).filter((k) => have.has(k))); }
    if (a[0] !== win) return r;
    const have = new Set(r), out = order.filter((k) => have.has(k));
    return win.Array.from(out.length >= order.length * 0.9 ? out : r);
  } });
  nativeSrc(O.getOwnPropertyNames, "getOwnPropertyNames");
  // and so is every window an iframe of this one opens
  const IF = win.HTMLIFrameElement && win.HTMLIFrameElement.prototype, d = IF && O.getOwnPropertyDescriptor(IF, "contentWindow");
  if (d && d.get) { const g = d.get; O.defineProperty(IF, "contentWindow", { ...d, get: nativeSrc(O.getOwnPropertyDescriptor({ get contentWindow() { const cw = g.call(this); if (cw && !chromeDone.has(cw)) { try { ownRealm(cw); } catch {} try { browserLike(cw, UA, false); } catch {} chromeRealm(cw, UA); } return cw; } }, "contentWindow").get, "get contentWindow") }); }
}

// In Chrome an iframe's window is a realm of its own: its String, Object, Function... are not the page's.
// BotGuard reads its own code through the iframe's String.prototype.replace.toString, so the iframe gets
// a fresh V8 context's built-ins, with the same toString that hides what was put in.
function ownRealm(win) {
  const g = vm.runInContext("globalThis", vm.createContext({}));
  for (const k of Object.getOwnPropertyNames(g)) {
    if (k === "globalThis" || k === "undefined" || k === "NaN" || k === "Infinity") continue;
    try { Object.defineProperty(win, k, { value: g[k], writable: true, configurable: true, enumerable: false }); } catch {}
  }
  nativeToString(g.Function);
}

// what a page that has loaded shows: its scripts, its navigation timing, and text that takes up room
function pageLike(w, html) {
  const doc = w.document;
  for (const m of html.matchAll(/<script\b([^>]*)>/gi)) {
    const s = doc.createElement("script"), src = (m[1].match(/\bsrc="([^"]+)"/) || [])[1];
    if (src) s.setAttribute("src", src.replace(/&amp;/g, "&"));
    (doc.head || doc.documentElement).appendChild(s);
  }
  const nav = { ...CHROME.nav, name: w.location.href };
  const j = (x) => Math.round(x * (0.8 + Math.random() * 0.4) * 10) / 10;
  for (const k of Object.keys(nav)) if (typeof nav[k] === "number" && nav[k] > 0) nav[k] = j(nav[k]);
  const entry = { ...nav, toJSON() { return nav; } };
  for (const P of [globalThis.performance, w.performance]) {
    if (!P || P.__navDone) continue;
    const orig = P.getEntriesByType && P.getEntriesByType.bind(P);
    Object.defineProperty(P, "__navDone", { value: true });
    P.getEntriesByType = new Proxy(P.getEntriesByType || function getEntriesByType() { return []; }, { apply: (t, th, a) => a[0] === "navigation" ? [entry] : (orig ? orig(...a) : []) });
    nativeSrc(P.getEntriesByType, "getEntriesByType");
  }
  const H = w.HTMLElement.prototype;
  const lines = (el) => (el.isConnected && el.textContent ? Math.max(1, Math.ceil(el.textContent.length / 80)) : 0);
  Object.defineProperty(H, "offsetHeight", { configurable: true, get: nativeSrc(Object.getOwnPropertyDescriptor({ get offsetHeight() { return lines(this) * 20; } }, "offsetHeight").get, "get offsetHeight") });
  Object.defineProperty(H, "offsetWidth", { configurable: true, get: nativeSrc(Object.getOwnPropertyDescriptor({ get offsetWidth() { return this.isConnected && this.textContent ? Math.min(1904, this.textContent.length * 8) : 0; } }, "offsetWidth").get, "get offsetWidth") });
}

// page: the home page (fetchPage), fetched once for a few tries
// what Chrome sends with every request (client hints included)
function chromeHeaders(UA) {
  const v = (UA.match(/Chrome\/(\d+)/) || [])[1] || "156";
  return { "User-Agent": UA, accept: "*/*", "accept-language": ACCEPT_LANG, "sec-ch-ua": `"Google Chrome";v="${v}", "Chromium";v="${v}", "Not_A Brand";v="24"`,
    "sec-ch-ua-mobile": "?0", "sec-ch-ua-platform": '"Windows"', priority: "u=1, i" };
}
// the Chrome every answer is made as: the version whose window chrome-globals.json is taken from
const CHROME_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/156.0.0.0 Safari/537.36";
export async function jsdomBotGuard(UA, page) {
  UA = CHROME_UA;
  // JSDOM's window shares this process's Object, and chromeRealm wraps its getOwnPropertyNames: without starting from
  // the plain one, each try's held the one before it and so every window so far, 10 MB a try (#744)
  Object.getOwnPropertyNames = plainNames;
  const dom = new JSDOM(`<!DOCTYPE html><html lang="${HL}"><head><title></title></head><body></body></html>`,
    { url: "https://www.youtube.com/", referrer: "https://www.youtube.com/", userAgent: UA, pretendToBeVisual: true });
  // a try nobody needs any more: its window's timers stop, and it can be cleared away
  const close = () => { try { dom.window.close(); } catch { /* closed already */ } };
  try {
  const { html, R, js } = page || await fetchPage(UA);
  const i = html.indexOf("ytcfg.set({");
  if (i < 0) throw new Error("no ytcfg on YouTube's home page");
  const cfg = JSON.parse(html.slice(i + 10, html.indexOf("});", i) + 1));
  dom.window.yt = { config_: cfg };
  // BotGuard draws on a canvas; JSDOM has none, so a 2D context that draws nothing
  const ctx2d = { fillRect() {}, clearRect() {}, getImageData: (_x, _y, w, h) => ({ data: new Uint8ClampedArray(w * h * 4) }), putImageData() {},
    createImageData: () => [], setTransform() {}, drawImage() {}, save() {}, fillText() {}, restore() {}, beginPath() {}, moveTo() {}, lineTo() {},
    closePath() {}, stroke() {}, translate() {}, scale() {}, rotate() {}, arc() {}, fill() {}, measureText: () => ({ width: 0 }), transform() {}, rect() {}, clip() {} };
  dom.window.HTMLCanvasElement.prototype.getContext = nativeSrc({ getContext(id) { return id === "2d" ? ctx2d : null; } }.getContext);
  browserLike(dom.window, UA);
  chromeRealm(dom.window, UA);
  pageLike(dom.window, html);
  // this process's globals are this try's page; again when its tokens are made, if others were tried after it
  const w = dom.window, names = Object.getOwnPropertyNames;
  const show = () => {
    currentWin = w; Object.getOwnPropertyNames = names;
    Object.assign(globalThis, { yt: w.yt, window: w, document: w.document, location: w.location, origin: w.origin });
    Object.defineProperty(globalThis, "navigator", { value: w.navigator, configurable: true });
    // Deno has classes of its own by these names: BotGuard must see the page's (Navigator.prototype.plugins...)
    for (const k of ["Navigator", "Window", "Location", "Storage"]) if (w[k]) Object.defineProperty(globalThis, k, { value: w[k], writable: true, configurable: true, enumerable: false });
  };
  show();
  const ch = R.bgChallenge, challenge = String(R.challenge).split(String.fromCharCode(92) + "u0026").join("&");
  new Function(js)();
  const snap = await new Promise((ok) => globalThis[ch.globalName].a(ch.program, (f) => ok(f), true, undefined, () => {}, [[], []]));
  const out = [];
  const resp = await new Promise((ok) => snap(ok, [{ e: "ENGAGEMENT_TYPE_INTEGRITY_GENERATION", c: challenge }, undefined, out, undefined]));
  const vd = cfg.VISITOR_DATA || "", ver = cfg.INNERTUBE_CLIENT_VERSION || "2.20261202.10.00";
  const j = await (await fetch("https://www.youtube.com/youtubei/v1/att/log?prettyPrint=false", { method: "POST",
    headers: { ...chromeHeaders(UA), "Content-Type": "application/json", Origin: "https://www.youtube.com", Referer: "https://www.youtube.com/",
      "X-Goog-Visitor-Id": vd, "X-Youtube-Client-Name": "1", "X-Youtube-Client-Version": ver, "sec-fetch-dest": "empty", "sec-fetch-mode": "same-origin", "sec-fetch-site": "same-origin" },
    body: JSON.stringify({ context: { client: { hl: HL, gl: GL, visitorData: vd, userAgent: UA, clientName: "WEB", clientVersion: ver, platform: "DESKTOP" } },
      challenge, engagementType: "ENGAGEMENT_TYPE_INTEGRITY_GENERATION", webResponse: resp, returnIntegrityToken: true }) })).json();
  const t = j.integrityToken;
  if (!t || !t.integrityToken) throw new Error("no integrity token from att/log");
  return { t, out, close, show };
  } catch (e) { close(); throw e; }
}

// a minter. att/log judges each BotGuard answer afresh, and its verdict shows in the integrity token's size:
// 64 or 65 bytes when trusted, 66 or 68 when YouTube will keep a new visitor waiting (after about 70 seconds of a
// video). An untrusted one is asked for again, up to 40 times (the home page fetched again every 4), and
// failing that the smallest is used.
const bytes = (s) => atob(s.replace(/-/g, "+").replace(/_/g, "/")).length;
// one run on a home page fetched before; for bgproc.mjs
export const jsdomOnce = (page) => asX86(() => jsdomBotGuard(CHROME_UA, page));
export async function mintFrom({ t, out, show }) {
  show();
  const w = await asX86(() => WebPoMinter.create({ integrityToken: t.integrityToken, estimatedTtlSecs: t.estimatedTtlSecs, mintRefreshThreshold: t.mintRefreshThreshold }, out));
  return { mintAsWebsafeString: (id) => asX86(() => w.mintAsWebsafeString(id)), mint: (id) => asX86(() => w.mint(id)) };
}
export { bytes };

// A trusted token can take a dozen runs, one after another half a second each. Three processes try at once
// (HT_SABR_PAR), the first trusted one is kept and mints; the others stop. Without them (no subprocesses
// allowed), one run after another in this process as before.
// (what a try leaves behind is cleared away in time, not when there's no memory left: #744)
const HEAP = "--v8-flags=--max-old-space-size=256";
const PAR = Math.max(1, +(Deno.env.get("HT_SABR_PAR") || 3));
// The smaller the token, the more YouTube trusts it (a browser's is about 62): the processes go on for a
// while for one this small (HT_SABR_WANT, e.g. 63; 64 by default: on 2026-12-13 three 65-byte ones in a row were kept
// pending through WARP and a 64-byte one was taken at once, 20 MB in 7 s), then take the best trusted one they have
const WANT = +(Deno.env.get("HT_SABR_WANT") || 64), WAIT = 10e3;
async function parallelMinter(log) {
  const page = await fetchPage(CHROME_UA);
  const me = new URL(import.meta.url), script = new URL("./bgproc.mjs", me);
  const procs = [...Array(PAR)].map(() => {
    const c = new Deno.Command(Deno.execPath(), { args: ["run", "-A", "--quiet", HEAP, script.href], stdin: "piped", stdout: "piped", stderr: "null" }).spawn();
    const w = c.stdin.getWriter(), enc = new TextEncoder();
    const send = (o) => w.write(enc.encode(JSON.stringify(o) + "\n"));
    const r = c.stdout.pipeThrough(new TextDecoderStream()).getReader();
    let buf = "";
    const read = async () => { for (;;) { const i = buf.indexOf("\n"); if (i >= 0) { const l = buf.slice(0, i); buf = buf.slice(i + 1); return JSON.parse(l); } const { value, done } = await r.read(); if (done) throw new Error("BotGuard process ended"); buf += value; } };
    send({ page, tries: Math.ceil(60 / PAR), want: WANT, until: Date.now() + WAIT });
    return { c, send, read, first: read() };
  });
  // the first answer as small as wanted; else, once all have answered, the smallest
  const t0 = Date.now();
  const win = await new Promise((done) => {
    let left = procs.length, best = null;
    for (const p of procs) p.first.then((a) => {
      p.size = a.size; p.ttl = a.ttl;
      if (a.size && a.size <= WANT) return done(p);
      if (a.size && (!best || a.size < best.size)) best = p;
      if (--left === 0) done(best);
    }, () => { if (--left === 0) done(best); });
  });
  for (const p of procs) if (p !== win) { try { p.c.kill(); } catch { /* gone */ } }
  if (!win) throw new Error("no BotGuard answer from " + PAR + " processes");
  win.send({ win: true });
  log((win.size <= 65 ? "trusted" : "no trusted") + " integrity token (" + win.size + " bytes) from " + PAR + " at once in " + (Date.now() - t0) + " ms");
  let id = 0; const waiting = new Map();
  (async () => { try { for (;;) { const a = await win.read(); const w = waiting.get(a.id); waiting.delete(a.id); if (w) a.err ? w[1](new Error(a.err)) : w[0](a.tok); } }
    catch (e) { for (const w of waiting.values()) w[1](e); waiting.clear(); } })();
  const mintStr = (vid) => new Promise((ok, no) => { const k = ++id; waiting.set(k, [ok, no]); win.send({ id: k, vid }).catch(no); });
  const m = { close: () => { try { win.c.kill(); } catch { /* gone */ } }, mintAsWebsafeString: mintStr, mint: async (vid) => Uint8Array.from(atob((await mintStr(vid)).replace(/-/g, "+").replace(/_/g, "/")), (x) => x.charCodeAt(0)) };
  return { m, ttl: (win.ttl || 3600) * 1000, trusted: win.size <= 65 };
}

export async function makeJsdomMinter(UA, log = () => {}) {
  if (PAR > 1) {
    try { return await parallelMinter(log); }
    catch (e) { log("parallel BotGuard: " + (e.message || e) + "; one at a time"); }
  }
  UA = CHROME_UA;
  let best = null, page = null, n = 0;
  for (; n < 40; n++) {
    if (n % 4 === 0) page = await fetchPage(UA).catch((e) => { if (!page) throw e; return page; });
    const got = await asX86(() => jsdomBotGuard(UA, page));
    got.size = bytes(got.t.integrityToken);
    if (!best || got.size < best.size) { best?.close(); best = got; } else got.close();
    if (got.size <= 65) break;
  }
  if (best.size > 65) log("no trusted integrity token in " + n + " tries (" + best.size + " bytes)");
  else if (n) log("trusted integrity token after " + (n + 1) + " tries");
  const { m } = { m: await mintFrom(best) };
  return { m, ttl: (best.t.estimatedTtlSecs || 3600) * 1000, trusted: best.size <= 65 };
}
