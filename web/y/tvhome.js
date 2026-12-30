// The menu at the side on a TV: it opens with its names while the focus (or the pointer) is in it, and has search,
// notifications, settings and the account in it, so there is no header. The arrows themselves are in tv.js.
import { $t } from "./i18n.js";
import { $, icon } from "./util.js";
import { closePopup } from "./core.js";

const menu = () => $("#mguide");
const open = (on) => document.body.classList.toggle("railopen", on);
const popupShown = () => !!$("#popup")?.classList.contains("show");

let from = null;                // where in the page the focus was before it went into the menu
export function toMenu() {
  from = document.activeElement;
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
function openSearch() {
  document.body.classList.add("tvsearch");
  const q = $("#q");
  q.focus();
  q.setSelectionRange(q.value.length, q.value.length);
}
export function closeSearch() {
  document.body.classList.remove("tvsearch");
  $("#q").value = new URLSearchParams(location.search).get("search_query") || "";   // what was typed was not searched for
  $(".tv-search", menu()).focus({ preventScroll: true });
}

// ---------------------------------------------------------------- the menu
function item(tag, cls, ic, label) {
  const b = document.createElement(tag);
  b.className = cls;
  b.innerHTML = `${icon(ic, ic === "gear" || ic === "trending" ? "duo" : "")}<span>${label}</span>`;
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
  // it came late (the notifications are fetched) and the remote has moved on
  if (!menu().contains(document.activeElement) && !$("#popup").contains(document.activeElement)) return closePopup();
  const p = $("#popup"), m = menu().getBoundingClientRect(), b = button.getBoundingClientRect();
  p.style.left = (document.documentElement.dir === "rtl" ? m.left - p.offsetWidth - 12 : m.right + 12) + "px";
  p.style.top = Math.max(12, b.bottom - p.offsetHeight) + "px";
  ($(".mi[data-a]", p) || $("a.nt", p) || $("a", p))?.focus({ preventScroll: true });
}

export function initTvHome() {
  const m = menu();
  const search = item("button", "tv-search", "search", $t("검색"));
  search.onclick = openSearch;
  m.prepend(search);
  $('a[data-r="you"]', m).before(link("trending", "/feed/trending", "trending", $t("인기 급상승")));

  const bell = item("button", "end tv-bell", "bell", $t("알림")), count = document.createElement("i");
  bell.append(count);
  bell.onclick = () => headerPopup(bell, "#bell");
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
    if (a.pathname + a.search === location.pathname + location.search && fromMenu()) return;
    document.activeElement.blur();
  });
  // searched, or the pointer went elsewhere
  $("#sform").addEventListener("focusout", () => setTimeout(() => {
    if (!$("#sform").contains(document.activeElement)) document.body.classList.remove("tvsearch");
  }, 0));
  addEventListener("routed", () => { from = null; open(m.contains(document.activeElement)); });
}
