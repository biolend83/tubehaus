import en from "./lang/en.js";
// Interface language. Messages are written in Korean in the code (the original language)
// and looked up in y/lang/<code>.js; anything missing falls back to English, then Korean.
// English until a language is chosen (asked on the first visit, changeable in Settings).

export const LANGS = [
  ["ko", "한국어"], ["en", "English"], ["ja", "日本語"], ["zh", "简体中文"], ["es", "Español"],
  ["pt", "Português"], ["fr", "Français"], ["de", "Deutsch"], ["ru", "Русский"], ["hi", "हिन्दी"], ["id", "Bahasa Indonesia"], ["tr", "Türkçe"], ["bn", "বাংলা"], ["vi", "Tiếng Việt"], ["pl", "Polski"], ["uk", "Українська"], ["it", "Italiano"], ["ar", "العربية"],
];
const CODES = LANGS.map(([c]) => c);
// country used for trending / search results, when the browser does not say
const REGIONS = { ko: "KR", en: "US", ja: "JP", zh: "TW", es: "ES", pt: "BR", fr: "FR", de: "DE", ru: "RU", hi: "IN", id: "ID", tr: "TR", bn: "BD", vi: "VN", pl: "PL", uk: "UA", it: "IT", ar: "SA" };

let saved;
try { saved = JSON.parse(localStorage.getItem("yt.settings") || "{}").lang; } catch { }
// the first of the browser's languages that the interface has (pt-BR -> pt), so most people are never asked
const browserLang = (navigator.languages || [navigator.language || ""])
  .map((l) => String(l).split("-")[0].toLowerCase()).find((l) => CODES.includes(l));
/** no language chosen yet on this device and none of the browser's: the app asks once, on the first screen */
export const FIRST_VISIT = !saved && !browserLang;

function choose() {
  return saved && CODES.includes(saved) ? saved : browserLang || "en";
}

export const LANG = choose();
// the country of the browser language that matches the interface language (ko-KR -> KR), else a default
const country = (navigator.languages || [navigator.language || ""]).map((l) => String(l).split("-"))
  .find(([l, c]) => l.toLowerCase() === LANG && c && /^[A-Za-z]{2}$/.test(c))?.[1];
export const REGION = (country || REGIONS[LANG] || "US").toUpperCase();
// Arabic: Latin digits as the apps and the durations (fmtTime) write them, so ar-SA doesn't put "١٫٢ ألف" next to
// "12:05"; and the Gregorian calendar, which older ICU builds (TV browsers) don't pick for ar-SA on their own
export const LOCALE = LANG === "zh" ? "zh-CN" : LANG === "ar" ? `ar-${REGION}-u-ca-gregory-nu-latn` : `${LANG}-${REGION}`;
document.documentElement.lang = LANG;
// Arabic is written right to left: the layout mirrors, the player's controls and progress bars stay as they are (#390)
document.documentElement.dir = LANG === "ar" ? "rtl" : "ltr";

// English is always loaded: it is the fallback, and the server speaks English. The interface language comes with
// [ready], which the pages wait for before they start (no top-level await: older TV browsers, Chromium < 89, #106)
let dict = LANG === "en" ? en : {};
export const ready = LANG === "en" || LANG === "ko" ? Promise.resolve()
  : import(`./lang/${LANG}.js`).then((m) => { dict = m.default; }, () => {});

/** "언어 · Language" - the English word stays, so a wrong language can always be found again */
export const langLabel = () => (LANG === "en" ? "Language" : $t("언어") + " · Language");

/** $t("{0}개 더보기", 12) -> "12 more" ... the Korean text is the key. */
export function $t(ko, ...args) {
  let s = LANG === "ko" ? ko : (dict[ko] ?? en[ko] ?? ko);
  if (args.length) s = s.replace(/\{(\d)\}/g, (m, i) => (args[i] ?? ""));
  return s;
}

/** A message from the server (English, maybe "message: detail") in the interface language. */
let fromEn;
export function $tMsg(msg) {
  msg = String(msg ?? "");
  const i = msg.indexOf(": ");
  const head = i > 0 ? msg.slice(0, i) : msg, tail = i > 0 ? msg.slice(i) : "";
  fromEn ||= Object.fromEntries(Object.entries(en).map(([k, v]) => [v, k]));
  const key = fromEn[head];
  return key ? $t(key) + tail : msg;
}

// ---------------------------------------------------------------- numbers and dates in the local style
const compact = new Intl.NumberFormat(LOCALE, { notation: "compact", maximumFractionDigits: 1 });
export const fmtShort = (n) => (n < 1000 ? String(n) : compact.format(n));
const rel = new Intl.RelativeTimeFormat(LOCALE, { numeric: "always" });
export function fmtAgo(seconds) {
  const u = [[31536000, "year"], [2592000, "month"], [604800, "week"], [86400, "day"], [3600, "hour"], [60, "minute"]];
  for (const [s, w] of u) if (seconds >= s) return rel.format(-Math.floor(seconds / s), w);
  return $t("방금 전");
}

/** index.html before the app loads: its text and the tab title in the interface language, then shown
 * (index.html hides it on devices that don't use Korean, so the Korean shell never flashes). */
export function translateShell() {
  translateDom(document.body);
  if (/[가-힣]/.test(document.title)) document.title = $t(document.title);
  // the country next to the logo is written KR in index.html: put the real one before the page shows
  const badge = document.getElementById("region");
  if (badge) badge.textContent = REGION;
  document.documentElement.classList.remove("i18n-wait");
}

/** Static text in index.html: translate text nodes and a few attributes in place. */
export function translateDom(root) {
  if (LANG === "ko") return;
  const w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
  const KO = /[가-힣]/;
  for (let n; (n = w.nextNode());) {
    const v = n.nodeValue, k = v.trim();
    // data-i18n gives a different key where the same Korean word means two things
    if (k && KO.test(k)) n.nodeValue = v.replace(k, $t(n.parentElement?.dataset.i18n || k));
  }
  for (const e of root.querySelectorAll("[title],[placeholder],[aria-label]")) {
    for (const a of ["title", "placeholder", "aria-label"]) {
      const v = e.getAttribute(a);
      if (v && KO.test(v)) e.setAttribute(a, $t(v));
    }
  }
}
