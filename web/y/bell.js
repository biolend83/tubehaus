// The header's bell: which new videos of the subscriptions count as unread, and on a TV its list as a dialog of its own.
import { $t } from "./i18n.js";
import { $, $$, esc, icon, lib, local, thumb, ago } from "./util.js";
import { state, dialog, isWatched, loadPos } from "./core.js";

const seen = () => local.get("bellSeen", 0), read = () => local.get("bellRead", []);
// (on a TV, where the list can be looked at without marking it, a video watched from somewhere else is not new either)
const tv = () => document.documentElement.classList.contains("tv");
export const unread = (x) => x.published > seen() && !read().includes(x.id) && !(tv() && isWatched(x.id));
/** on a TV: which of the newest ones were watched has to be known before they are counted */
export const knowWatched = async (items) => { if (tv()) await loadPos(items.filter((x) => !x.short && unread(x)).slice(0, 100).map((x) => x.id)); };
const changed = () => dispatchEvent(new Event("bellread"));
function markRead(id) { local.set("bellRead", [...read().filter((x) => x !== id), id].slice(-200)); changed(); }
function markAll() { local.set("bellSeen", Math.floor(Date.now() / 1000)); local.set("bellRead", []); changed(); }

/** on a TV: in the middle of the screen. Looking at it does not mark anything, opening a video or the button does */
export async function bellDialog() {
  const back = document.activeElement;
  // there at once, so that a slow answer never closes something opened meanwhile, and Back has something to close
  const { box, close } = dialog(`<div class="dlg-h"><b>${esc($t("알림"))}</b><button class="x" data-close aria-label="${esc($t("닫기"))}">${icon("close")}</button></div>
    <div class="bl"><div class="spinner"></div></div>`,
  { cls: "tvwide bell", onClose: () => { removeEventListener("bellcount", same); if (back?.isConnected) back.focus({ preventScroll: true }); } });
  const list = $(".bl", box), x = $(".x", box);
  // the bell has counted again and may know more of what was watched: the list shows the same
  const at = new Map(), same = () => $$(".bl-it", list).forEach((a) => a.classList.toggle("new", unread(at.get(a.dataset.id))));
  addEventListener("bellcount", same);
  x.focus({ preventScroll: true });
  const load = async () => {
    let feed;
    try {
      feed = (await lib("feed", { ttl: 120000, quiet: true })).items.filter((v) => !v.short);
      await knowWatched(feed);
    } catch { }
    if (feed) changed();      // what was learnt here counts at the bell too
    if (!box.isConnected) return;
    const waiting = box.contains(document.activeElement);
    if (!feed) {
      list.innerHTML = `<div class="sub"><p>${esc($t("서버에 연결할 수 없어요. 네트워크를 확인하고 다시 시도하세요"))}</p><button class="pill again">${esc($t("다시 시도"))}</button></div>`;
      const again = $(".again", list);
      again.onclick = () => { x.focus({ preventScroll: true }); list.innerHTML = `<div class="spinner"></div>`; load(); };
      if (waiting) again.focus({ preventScroll: true });
      return;
    }
    feed.forEach((v) => at.set(v.id, v));
    list.innerHTML = feed.slice(0, 25).map((v) => `<a class="bl-it${unread(v) ? " new" : ""}" href="/watch?v=${esc(v.id)}" data-nav data-id="${esc(v.id)}">
      <img class="bl-th" src="${esc(thumb(v.id, "mqdefault"))}" alt=""><span class="bl-tx"><b dir="auto">${esc(v.title)}</b>
      <span class="bl-by"><img src="${esc(state.lib.subs[v.authorId]?.thumb || "")}" alt=""><span><bdi>${esc(v.author)}</bdi> · ${esc(ago(v.published))}</span></span></span><i class="dot"></i></a>`).join("") || `<p class="sub">${esc($t("새 소식이 없어요"))}</p>`;
    $$(".bl-it", list).forEach((a) => a.addEventListener("click", () => { markRead(a.dataset.id); setTimeout(close, 0); }));
    const first = () => ($(".bl-it.new", list) || $(".bl-it", list) || x).focus({ preventScroll: true });
    // counted over all of them, as at the bell: an unread one may be further down than the list goes
    if (feed.some(unread)) {
      x.insertAdjacentHTML("beforebegin", `<button class="pill allread">${icon("check")}<span>${esc($t("모두 읽음으로 표시"))}</span></button>`);
      const all = $(".allread", box);
      all.onclick = () => {
        markAll();
        $$(".new", list).forEach((a) => a.classList.remove("new"));
        first();
        all.remove();
      };
    }
    if (waiting) first();
  };
  await load();
}
