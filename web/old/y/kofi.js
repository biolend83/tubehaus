import { dialog } from "./core.js";
import { $ } from "./util.js";
import { LANG } from "./i18n.js";
const URL_ = "https://ko-fi.com/tubehaus_official";
const MONTH = 30 * 24 * 3600 * 1e3;
const LATER = 2 * 24 * 3600 * 1e3;
const ko = LANG === "ko";
const T = ko ? ["TubeHaus 후원하기", "TubeHaus는 광고도 추적도 없는 무료 프로젝트이고, 한 사람이 만들고 있어요. 도움이 됐다면 Ko-fi에서 커피 한 잔으로 응원해 주세요.", "Ko-fi에서 후원하기", "나중에", "다시 보지 않기"] : ["Support TubeHaus", "TubeHaus is free, with no ads and no tracking, made by one person. If it's useful to you, a coffee on Ko-fi keeps it going.", "Support on Ko-fi", "Later", "Don't show again"];
function kofiMaybe() {
  try {
    if (localStorage.kofiNever) return;
    if (Date.now() - (+localStorage.kofiShown || 0) < MONTH) return;
  } catch (e) {
    return;
  }
  const tick = () => {
    var _a;
    if (((_a = $("#modal")) == null ? void 0 : _a.className) === "show") return setTimeout(tick, 1e3);
    let later = true;
    const seen = (never) => {
      try {
        localStorage.kofiShown = later ? Date.now() - MONTH + LATER : Date.now();
        if (never) localStorage.kofiNever = "1";
      } catch (e) {
      }
    };
    const { box, close } = dialog(`<div class="dh"><b>☕ ${T[0]}</b></div>
      <p style="margin:12px 0 18px;line-height:1.5">${T[1]}</p>
      <div style="display:flex;gap:8px;flex-wrap:wrap;justify-content:flex-end">
        <button class="pill ghost" data-k="never">${T[4]}</button>
        <button class="pill ghost" data-k="later">${T[3]}</button>
        <button class="pill" data-k="go">${T[2]}</button></div>`, { cls: "narrow", onClose: () => seen(false) });
    if (!ko) {
      box.lang = "en";
      box.dir = "ltr";
    }
    box.querySelector('[data-k="go"]').onclick = () => {
      window.open(URL_, "_blank", "noopener");
      later = false;
      close();
    };
    box.querySelector('[data-k="later"]').onclick = () => close();
    box.querySelector('[data-k="never"]').onclick = () => {
      later = false;
      seen(true);
      close();
    };
    setTimeout(() => {
      var _a2;
      return (_a2 = box.querySelector('[data-k="go"]')) == null ? void 0 : _a2.focus();
    }, 50);
  };
  setTimeout(tick, 1500);
}
export {
  kofiMaybe
};
