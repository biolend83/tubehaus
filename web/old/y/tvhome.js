import { $t } from "./i18n.js";
import { $, $$, esc, icon } from "./util.js";
import { closePopup, dialog } from "./core.js";
import { bellDialog } from "./bell.js";
const menu = () => $("#mguide");
const open = (on) => document.body.classList.toggle("railopen", on);
const popupShown = () => {
  var _a;
  return !!((_a = $("#popup")) == null ? void 0 : _a.classList.contains("show"));
};
let from = null;
function toMenu() {
  from = document.activeElement === document.body ? null : document.activeElement;
  ($("a.act", menu()) || $("a", menu())).focus({ preventScroll: true });
}
function fromMenu() {
  const r = (from == null ? void 0 : from.isConnected) && from.getBoundingClientRect();
  if (!r || !r.width || r.bottom <= 0 || r.top >= innerHeight) return false;
  from.focus({ preventScroll: true });
  return true;
}
const searchOpen = () => document.body.classList.contains("tvsearch");
let opener = null;
function openSearch(at) {
  opener = at instanceof Element ? at : null;
  document.body.classList.add("tvsearch");
  const q = $("#q");
  q.focus();
  q.setSelectionRange(q.value.length, q.value.length);
}
function closeSearch() {
  document.body.classList.remove("tvsearch");
  const u = new URLSearchParams(location.search);
  $("#q").value = u.get("search_query") || u.get("q") || "";
  ((opener == null ? void 0 : opener.isConnected) ? opener : $(".tv-search", menu())).focus({ preventScroll: true });
}
const NOT_HERE = ["360", "vr180", "3d", "location", "purchased"];
function filterDialog(groups, f, views, rules, go) {
  let now = f;
  const all = [...Object.entries(groups).map(([k, [t, o]]) => [k, t, k === "features" ? o.filter(([v]) => !NOT_HERE.includes(v) || f.features.includes(v)) : o]), ["min_views", ...views]];
  const on = (k, v) => k === "features" ? now.features.includes(v) : String(now[k]) === v;
  const { box, close } = dialog(
    `<div class="dlg-h"><b>${esc($t("{0} 필터{1}", "", "").trim())}</b><button class="x" data-close aria-label="${esc($t("닫기"))}">${icon("close")}</button></div>
    <div class="tf">${all.map(([k, t, o]) => `<div class="tf-r"><h4>${esc(t)}</h4><div class="tf-c">${o.map(([v, l]) => `<button class="chip" data-k="${k}" data-v="${esc(v)}">${esc(l)}</button>`).join("")}</div></div>`).join("")}</div>
    <div class="tf-b"><button class="pill go">${esc($t("적용"))}</button><button class="pill ghost reset">${esc($t("처음대로"))}</button></div>`,
    { cls: "tvwide", onClose: () => {
      var _a;
      return (_a = $(".filt")) == null ? void 0 : _a.focus({ preventScroll: true });
    } }
  );
  const paint = () => $$(".chip", box).forEach((b) => {
    const x = on(b.dataset.k, b.dataset.v);
    b.classList.toggle("on", x);
    b.setAttribute("aria-pressed", x);
  });
  $$(".chip", box).forEach((b) => b.onclick = () => {
    now = rules(now, b.dataset.k, b.dataset.v);
    paint();
  });
  $(".go", box).onclick = () => {
    close();
    go(now);
  };
  $(".reset", box).onclick = () => {
    now = { date: "", type: "all", duration: "", features: [], sort: "relevance", min_views: "", max_views: "" };
    paint();
  };
  paint();
  ($(".chip.on", box) || $(".chip", box)).focus({ preventScroll: true });
}
function item(tag, cls, ic, label) {
  const b = document.createElement(tag);
  b.className = cls;
  b.innerHTML = `${icon(ic, ic === "gear" || ic === "trending" ? "duo" : "")}<span>${esc(label)}</span>`;
  return b;
}
function link(route, href, ic, label) {
  const a = item("a", "", ic, label);
  a.href = href;
  a.dataset.nav = "";
  a.dataset.r = route;
  return a;
}
async function headerPopup(button, id) {
  var _a;
  await $(id).onclick({ currentTarget: button });
  if (!popupShown()) return;
  if (!menu().contains(document.activeElement) && !$("#popup").contains(document.activeElement)) return closePopup();
  const p = $("#popup"), m = menu().getBoundingClientRect(), b = button.getBoundingClientRect();
  p.style.left = (document.documentElement.dir === "rtl" ? m.left - p.offsetWidth - 12 : m.right + 12) + "px";
  p.style.top = Math.max(12, b.bottom - p.offsetHeight) + "px";
  (_a = $(".mi[data-a]", p)) == null ? void 0 : _a.focus({ preventScroll: true });
}
function initTvHome() {
  const m = menu();
  const search = item("button", "tv-search", "search", $t("검색"));
  search.onclick = () => openSearch();
  m.prepend(search);
  $('a[data-r="you"]', m).before(link("trending", "/feed/trending", "trending", $t("인기 급상승")));
  const bell = item("button", "end tv-bell", "bell", $t("알림")), count = document.createElement("i");
  bell.append(count);
  bell.onclick = bellDialog;
  const incog = item("button", "tv-incog", "incognito", $t("시크릿 모드 끄기"));
  incog.onclick = () => {
    $("#incog").onclick();
    bell.focus({ preventScroll: true });
  };
  const acct = item("button", "tv-acct", "account", $t("계정"));
  acct.onclick = () => headerPopup(acct, "#acct");
  m.append(bell, incog, link("settings", "/settings", "gear", $t("설정")), acct);
  const num = $("#bell .badge"), on = $("#incog");
  const same = () => {
    count.textContent = num.hidden ? "" : num.textContent;
    incog.hidden = on.hidden;
  };
  const watch = new MutationObserver(same);
  watch.observe(num, { attributes: true, childList: true, characterData: true, subtree: true });
  watch.observe(on, { attributes: true, attributeFilter: ["hidden"] });
  same();
  addEventListener("focusin", (e) => {
    if (!$("#popup").contains(e.target)) open(m.contains(e.target));
  });
  m.addEventListener("focusout", (e) => {
    if (!e.relatedTarget && !popupShown()) open(false);
  });
  m.addEventListener("click", (e) => {
    const a = e.target.closest("a");
    if (!a) return;
    if (a.pathname + a.search === location.pathname + location.search && fromMenu()) {
      e.preventDefault();
      e.stopPropagation();
      return;
    }
    document.activeElement.blur();
  });
  $("#sform").addEventListener("focusout", () => setTimeout(() => {
    if (!$("#sform").contains(document.activeElement)) document.body.classList.remove("tvsearch");
  }, 0));
  addEventListener("routed", () => {
    from = null;
    open(m.contains(document.activeElement));
  });
}
export {
  closeSearch,
  filterDialog,
  fromMenu,
  initTvHome,
  openSearch,
  searchOpen,
  toMenu
};
