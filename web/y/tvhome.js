// The menu at the side on a TV: it opens with its names while the focus (or the pointer) is in it, and has search,
// notifications, settings and the account in it, so there is no header. The filters of a search are here too, as one
// dialog (the notifications are in bell.js). The arrows themselves are in tv.js.
import { $t } from "./i18n.js";
import { $, $$, esc, icon } from "./util.js";
import { closePopup, dialog } from "./core.js";
import { bellDialog } from "./bell.js";

const menu = () => $("#mguide");
const open = (on) => document.body.classList.toggle("railopen", on);
const popupShown = () => !!$("#popup")?.classList.contains("show");

let from = null;                // where in the page the focus was before it went into the menu
export function toMenu() {
  from = document.activeElement === document.body ? null : document.activeElement;
  ($("a.act", menu()) || $("a", menu())).focus({ preventScroll: true });
}
/** back into the page: to where it was, if that can still be seen */
export function fromMenu() {
  const r = from?.isConnected && from.getBoundingClientRect();
  if (!r || !r.width || r.bottom <= 0 || r.top >= innerHeight) return false;
  from.focus({ preventScroll: true });
  return true;
}

// ---------------------------------------------------------------- search: the header's own box, alone on the screen
export const searchOpen = () => document.body.classList.contains("tvsearch");
let opener = null;              // the words over the results, when the search was opened there
export function openSearch(at) {
  opener = at instanceof Element ? at : null;
  document.body.classList.add("tvsearch");
  const q = $("#q");
  q.focus();
  q.setSelectionRange(q.value.length, q.value.length);
}
export function closeSearch() {
  document.body.classList.remove("tvsearch");
  const u = new URLSearchParams(location.search);
  $("#q").value = u.get("search_query") || u.get("q") || "";   // what was typed was not searched for
  (opener?.isConnected ? opener : $(".tv-search", menu())).focus({ preventScroll: true });
}

// ---------------------------------------------------------------- the filters of a search: one dialog, applied at once
// not on a TV: what only glasses can show, and what YouTube lists by place or purchase
const NOT_HERE = ["360", "vr180", "3d", "location", "purchased"];
/** groups, views: the filters (pages.js); f: what is set now; rules(f, group, value): f with one changed; go(f): search with these */
export function filterDialog(groups, f, views, rules, go) {
  let now = f;
  const all = [...Object.entries(groups).map(([k, [t, o]]) => [k, t, k === "features" ? o.filter(([v]) => !NOT_HERE.includes(v) || f.features.includes(v)) : o]), ["min_views", ...views]];
  const on = (k, v) => (k === "features" ? now.features.includes(v) : String(now[k]) === v);
  const { box, close } = dialog(`<div class="dlg-h"><b>${esc($t("{0} 필터{1}", "", "").trim())}</b><button class="x" data-close aria-label="${esc($t("닫기"))}">${icon("close")}</button></div>
    <div class="tf">${all.map(([k, t, o]) => `<div class="tf-r"><h4>${esc(t)}</h4><div class="tf-c">${o.map(([v, l]) => `<button class="chip" data-k="${k}" data-v="${esc(v)}">${esc(l)}</button>`).join("")}</div></div>`).join("")}</div>
    <div class="tf-b"><button class="pill go">${esc($t("적용"))}</button><button class="pill ghost reset">${esc($t("처음대로"))}</button></div>`,
  { cls: "tvwide", onClose: () => $(".filt")?.focus({ preventScroll: true }) });
  const paint = () => $$(".chip", box).forEach((b) => { const x = on(b.dataset.k, b.dataset.v); b.classList.toggle("on", x); b.setAttribute("aria-pressed", x); });
  $$(".chip", box).forEach((b) => (b.onclick = () => { now = rules(now, b.dataset.k, b.dataset.v); paint(); }));
  $(".go", box).onclick = () => { close(); go(now); };
  $(".reset", box).onclick = () => { now = { date: "", type: "all", duration: "", features: [], sort: "relevance", min_views: "", max_views: "" }; paint(); };
  paint();
  ($(".chip.on", box) || $(".chip", box)).focus({ preventScroll: true });
}

// ---------------------------------------------------------------- the menu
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
/** a list of the header's, opened from the menu: beside it, not over it */
async function headerPopup(button, id) {
  await $(id).onclick({ currentTarget: button });
  if (!popupShown()) return;
  // the remote has moved on meanwhile
  if (!menu().contains(document.activeElement) && !$("#popup").contains(document.activeElement)) return closePopup();
  const p = $("#popup"), m = menu().getBoundingClientRect(), b = button.getBoundingClientRect();
  p.style.left = (document.documentElement.dir === "rtl" ? m.left - p.offsetWidth - 12 : m.right + 12) + "px";
  p.style.top = Math.max(12, b.bottom - p.offsetHeight) + "px";
  $(".mi[data-a]", p)?.focus({ preventScroll: true });
}

export function initTvHome() {
  const m = menu();
  const search = item("button", "tv-search", "search", $t("검색"));
  search.onclick = () => openSearch();
  m.prepend(search);
  $('a[data-r="you"]', m).before(link("trending", "/feed/trending", "trending", $t("인기 급상승")));

  const bell = item("button", "end tv-bell", "bell", $t("알림")), count = document.createElement("i");
  bell.append(count);
  bell.onclick = bellDialog;
  // incognito shows only while it is on, as in the header; a press ends it. It is switched on in the account's list
  const incog = item("button", "tv-incog", "incognito", $t("시크릿 모드 끄기"));
  incog.onclick = () => { $("#incog").onclick(); bell.focus({ preventScroll: true }); };
  const acct = item("button", "tv-acct", "account", $t("계정"));
  acct.onclick = () => headerPopup(acct, "#acct");
  m.append(bell, incog, link("settings", "/settings", "gear", $t("설정")), acct);

  // the header is not shown but still knows how many are new, and whether incognito is on
  const num = $("#bell .badge"), on = $("#incog");
  const same = () => { count.textContent = num.hidden ? "" : num.textContent; incog.hidden = on.hidden; };
  const watch = new MutationObserver(same);
  watch.observe(num, { attributes: true, childList: true, characterData: true, subtree: true });
  watch.observe(on, { attributes: true, attributeFilter: ["hidden"] });
  same();

  // open while the focus is in it, or in a list that was opened from it
  addEventListener("focusin", (e) => { if (!$("#popup").contains(e.target)) open(m.contains(e.target)); });
  m.addEventListener("focusout", (e) => { if (!e.relatedTarget && !popupShown()) open(false); });
  // a page was chosen: the focus goes on into it (tv.js); it is this page already: back to where it was
  m.addEventListener("click", (e) => {
    const a = e.target.closest("a");
    if (!a) return;
    if (a.pathname + a.search === location.pathname + location.search && fromMenu()) { e.preventDefault(); e.stopPropagation(); return; }      // (main.js would scroll to the top)
    document.activeElement.blur();
  });
  // searched, or the pointer went elsewhere
  $("#sform").addEventListener("focusout", () => setTimeout(() => {
    if (!$("#sform").contains(document.activeElement)) document.body.classList.remove("tvsearch");
  }, 0));
  addEventListener("routed", () => { from = null; open(m.contains(document.activeElement)); });
}
