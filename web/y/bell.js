// The header's bell: which new videos of the subscriptions count as unread, and on a TV its list as a dialog of its own.
import { $t } from "./i18n.js";
import { $, $$, esc, icon, lib, local, thumb, ago } from "./util.js";
import { state, dialog, isWatched } from "./core.js";

const seen = () => local.get("bellSeen", 0), read = () => local.get("bellRead", []);
// (on a TV, where the list can be looked at without marking it, a video watched from somewhere else is not new either)
const tv = () => document.documentElement.classList.contains("tv");
export const unread = (x) => x.published > seen() && !read().includes(x.id) && !(tv() && isWatched(x.id));
const changed = () => dispatchEvent(new Event("bellread"));
function markRead(id) { local.set("bellRead", [...read().filter((x) => x !== id), id].slice(-200)); changed(); }
function markAll() { local.set("bellSeen", Math.floor(Date.now() / 1000)); local.set("bellRead", []); changed(); }

/** on a TV: in the middle of the screen. Looking at it does not mark anything, opening a video or the button does */
export async function bellDialog() {
  const back = document.activeElement;
  let items = [];
  try { items = (await lib("feed", { ttl: 120000, quiet: true })).items.filter((x) => !x.short).slice(0, 25); } catch { }
  const some = items.some(unread);
  const { box, close } = dialog(`<div class="dlg-h"><b>${$t("알림")}</b>${some ? `<button class="pill allread">${icon("check")}<span>${$t("모두 읽음으로 표시")}</span></button>` : ""}<button class="x" data-close aria-label="${$t("닫기")}">${icon("close")}</button></div>
    <div class="bl">${items.map((x) => `<a class="bl-it${unread(x) ? " new" : ""}" href="/watch?v=${esc(x.id)}" data-nav data-id="${esc(x.id)}">
      <img class="bl-th" src="${thumb(x.id, "mqdefault")}" alt=""><span class="bl-tx"><b dir="auto">${esc(x.title)}</b>
      <span class="bl-by"><img src="${esc(state.lib.subs[x.authorId]?.thumb || "")}" alt=""><span><bdi>${esc(x.author)}</bdi> · ${ago(x.published)}</span></span></span><i class="dot"></i></a>`).join("") || `<p class="sub">${$t("새 소식이 없어요")}</p>`}</div>`,
  { cls: "tvwide bell", onClose: () => { if (back?.isConnected) back.focus({ preventScroll: true }); } });
  $$(".bl-it", box).forEach((a) => a.addEventListener("click", () => { markRead(a.dataset.id); setTimeout(close, 0); }));
  const all = $(".allread", box);
  if (all) all.onclick = () => {
    markAll();
    $$(".new", box).forEach((a) => a.classList.remove("new"));
    ($(".bl-it", box) || $(".x", box)).focus({ preventScroll: true });
    all.remove();
  };
  ($(".bl-it.new", box) || $(".bl-it", box) || $(".x", box)).focus({ preventScroll: true });
}
