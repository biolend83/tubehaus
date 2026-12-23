var _a;
import en from "./lang/en.js";
const LANGS = [
  ["ko", "한국어"],
  ["en", "English"],
  ["ja", "日本語"],
  ["zh", "简体中文"],
  ["es", "Español"],
  ["pt", "Português"],
  ["fr", "Français"],
  ["de", "Deutsch"],
  ["ru", "Русский"],
  ["hi", "हिन्दी"],
  ["id", "Bahasa Indonesia"],
  ["tr", "Türkçe"],
  ["bn", "বাংলা"],
  ["vi", "Tiếng Việt"],
  ["pl", "Polski"],
  ["uk", "Українська"],
  ["it", "Italiano"],
  ["ar", "العربية"]
];
const CODES = LANGS.map(([c]) => c);
const REGIONS = { ko: "KR", en: "US", ja: "JP", zh: "TW", es: "ES", pt: "BR", fr: "FR", de: "DE", ru: "RU", hi: "IN", id: "ID", tr: "TR", bn: "BD", vi: "VN", pl: "PL", uk: "UA", it: "IT", ar: "SA" };
let saved;
try {
  saved = JSON.parse(localStorage.getItem("yt.settings") || "{}").lang;
} catch (e) {
}
const browserLang = (navigator.languages || [navigator.language || ""]).map((l) => String(l).split("-")[0].toLowerCase()).find((l) => CODES.includes(l));
const FIRST_VISIT = !saved && !browserLang;
function choose() {
  return saved && CODES.includes(saved) ? saved : browserLang || "en";
}
const LANG = choose();
const country = (_a = (navigator.languages || [navigator.language || ""]).map((l) => String(l).split("-")).find(([l, c]) => l.toLowerCase() === LANG && c && /^[A-Za-z]{2}$/.test(c))) == null ? void 0 : _a[1];
const REGION = (country || REGIONS[LANG] || "US").toUpperCase();
const LOCALE = LANG === "zh" ? "zh-CN" : LANG === "ar" ? `ar-${REGION}-u-ca-gregory-nu-latn` : `${LANG}-${REGION}`;
document.documentElement.lang = LANG;
document.documentElement.dir = LANG === "ar" ? "rtl" : "ltr";
let dict = LANG === "en" ? en : {};
const ready = LANG === "en" || LANG === "ko" ? Promise.resolve() : import(`./lang/${LANG}.js`).then((m) => {
  dict = m.default;
}, () => {
});
const langLabel = () => LANG === "en" ? "Language" : $t("언어") + " · Language";
function $t(ko, ...args) {
  var _a2, _b;
  let s = LANG === "ko" ? ko : (_b = (_a2 = dict[ko]) != null ? _a2 : en[ko]) != null ? _b : ko;
  if (args.length) s = s.replace(/\{(\d)\}/g, (m, i) => {
    var _a3;
    return (_a3 = args[i]) != null ? _a3 : "";
  });
  return s;
}
let fromEn;
function $tMsg(msg) {
  msg = String(msg != null ? msg : "");
  const i = msg.indexOf(": ");
  const head = i > 0 ? msg.slice(0, i) : msg, tail = i > 0 ? msg.slice(i) : "";
  fromEn || (fromEn = Object.fromEntries(Object.entries(en).map(([k, v]) => [v, k])));
  const key = fromEn[head];
  return key ? $t(key) + tail : msg;
}
const compact = new Intl.NumberFormat(LOCALE, { notation: "compact", maximumFractionDigits: 1 });
const fmtShort = (n) => n < 1e3 ? String(n) : compact.format(n);
const rel = new Intl.RelativeTimeFormat(LOCALE, { numeric: "always" });
function fmtAgo(seconds) {
  const u = [[31536e3, "year"], [2592e3, "month"], [604800, "week"], [86400, "day"], [3600, "hour"], [60, "minute"]];
  for (const [s, w] of u) if (seconds >= s) return rel.format(-Math.floor(seconds / s), w);
  return $t("방금 전");
}
function translateShell() {
  translateDom(document.body);
  if (/[가-힣]/.test(document.title)) document.title = $t(document.title);
  const badge = document.getElementById("region");
  if (badge) badge.textContent = REGION;
  document.documentElement.classList.remove("i18n-wait");
}
function translateDom(root) {
  var _a2;
  if (LANG === "ko") return;
  const w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
  const KO = /[가-힣]/;
  for (let n; n = w.nextNode(); ) {
    const v = n.nodeValue, k = v.trim();
    if (k && KO.test(k)) n.nodeValue = v.replace(k, $t(((_a2 = n.parentElement) == null ? void 0 : _a2.dataset.i18n) || k));
  }
  for (const e of root.querySelectorAll("[title],[placeholder],[aria-label]")) {
    for (const a of ["title", "placeholder", "aria-label"]) {
      const v = e.getAttribute(a);
      if (v && KO.test(v)) e.setAttribute(a, $t(v));
    }
  }
}
export {
  $t,
  $tMsg,
  FIRST_VISIT,
  LANG,
  LANGS,
  LOCALE,
  REGION,
  fmtAgo,
  fmtShort,
  langLabel,
  ready,
  translateDom,
  translateShell
};
