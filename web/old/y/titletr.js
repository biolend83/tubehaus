import { settings, api } from "./util.js";
import { LANG } from "./i18n.js";
const SEL = ".card[data-vid] a.t, .card.pl a.t, h1.w-title, .ytp-title, #mini .mp-t, .tvb-t > span, #tvd h1 > span";
const OWN = {
  ko: new RegExp("\\p{Script=Hangul}", "gu"),
  ja: /[\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Han}]/gu,
  zh: new RegExp("\\p{Script=Han}", "gu"),
  ru: new RegExp("\\p{Script=Cyrillic}", "gu"),
  uk: new RegExp("\\p{Script=Cyrillic}", "gu"),
  hi: new RegExp("\\p{Script=Devanagari}", "gu"),
  bn: new RegExp("\\p{Script=Bengali}", "gu"),
  ar: new RegExp("\\p{Script=Arabic}", "gu")
}[LANG];
const LETTER = new RegExp("\\p{L}", "gu"), LATIN = new RegExp("\\p{Script=Latin}", "gu");
const count = (re, t) => (t.match(re) || []).length;
function wants(text) {
  const all = count(LETTER, text);
  if (all < 2) return false;
  if (OWN) return count(OWN, text) / all < 0.3;
  return all - count(LATIN, text) >= 2;
}
const memo = /* @__PURE__ */ new Map();
const state = /* @__PURE__ */ new WeakMap();
let timer = 0, busy = false, again = false;
function put(el, src, out) {
  if (!out || out === src) {
    state.set(el, { src, out: src });
    return;
  }
  state.set(el, { src, out });
  el.textContent = out;
  el.dataset.tr = "1";
  if (!el.title || el.title === out) el.title = src;
}
async function scan() {
  if (!settings.trTitles) return;
  if (busy) {
    again = true;
    return;
  }
  busy = true;
  try {
    const need = /* @__PURE__ */ new Map();
    for (const el of document.querySelectorAll(SEL)) {
      const text = el.textContent.trim(), st = state.get(el);
      if (st && st.out === text) continue;
      if (!wants(text)) {
        state.set(el, { src: text, out: text });
        continue;
      }
      if (memo.has(text)) put(el, text, memo.get(text));
      else (need.get(text) || need.set(text, []).get(text)).push(el);
    }
    const all = [...need.keys()];
    for (let i = 0; i < all.length; i += 40) {
      const q = all.slice(i, i + 40);
      let t;
      try {
        t = (await api("/api/p/yt/tr", { method: "POST", body: { tl: LANG, q }, quiet: true })).t;
      } catch (e) {
        break;
      }
      q.forEach((src, k) => {
        const out = typeof t[k] === "string" ? t[k] : src;
        memo.set(src, out);
        for (const el of need.get(src)) if (el.isConnected && el.textContent.trim() === src) put(el, src, out);
      });
    }
  } finally {
    busy = false;
    if (again) {
      again = false;
      later();
    }
  }
}
function later() {
  clearTimeout(timer);
  timer = setTimeout(scan, 250);
}
function undo() {
  for (const el of document.querySelectorAll("[data-tr]")) {
    const st = state.get(el);
    if (st && el.textContent === st.out) el.textContent = st.src;
    delete el.dataset.tr;
    state.delete(el);
  }
}
function startTitleTr() {
  new MutationObserver(later).observe(document.body, { childList: true, subtree: true, characterData: true });
  addEventListener("settings", (e) => {
    if (e.detail === "trTitles") (settings.trTitles ? later : undo)();
  });
  later();
}
export {
  startTitleTr,
  wants
};
