import { $t } from "./i18n.js";
import { $, $$, esc, icon, lib, local, thumb, ago } from "./util.js";
import { state, dialog, isWatched, loadPos } from "./core.js";
const seen = () => local.get("bellSeen", 0), read = () => local.get("bellRead", []);
const tv = () => document.documentElement.classList.contains("tv");
const unread = (x) => x.published > seen() && !read().includes(x.id) && !(tv() && isWatched(x.id));
const knowWatched = async (items) => {
  if (tv()) await loadPos(items.filter((x) => !x.short && unread(x)).slice(0, 100).map((x) => x.id));
};
const changed = () => dispatchEvent(new Event("bellread"));
function markRead(id) {
  local.set("bellRead", [...read().filter((x) => x !== id), id].slice(-200));
  changed();
}
function markAll() {
  local.set("bellSeen", Math.floor(Date.now() / 1e3));
  local.set("bellRead", []);
  changed();
}
async function bellDialog() {
  const back = document.activeElement;
  const { box, close } = dialog(
    `<div class="dlg-h"><b>${esc($t("알림"))}</b><button class="x" data-close aria-label="${esc($t("닫기"))}">${icon("close")}</button></div>
    <div class="bl"><div class="spinner"></div></div>`,
    { cls: "tvwide bell", onClose: () => {
      removeEventListener("bellcount", same);
      if (back == null ? void 0 : back.isConnected) back.focus({ preventScroll: true });
    } }
  );
  const list = $(".bl", box), x = $(".x", box);
  const at = /* @__PURE__ */ new Map(), same = () => $$(".bl-it", list).forEach((a) => a.classList.toggle("new", unread(at.get(a.dataset.id))));
  addEventListener("bellcount", same);
  x.focus({ preventScroll: true });
  const load = async () => {
    let feed;
    try {
      feed = (await lib("feed", { ttl: 12e4, quiet: true })).items.filter((v) => !v.short);
      await knowWatched(feed);
    } catch (e) {
    }
    if (feed) changed();
    if (!box.isConnected) return;
    const waiting = box.contains(document.activeElement);
    if (!feed) {
      list.innerHTML = `<div class="sub"><p>${esc($t("서버에 연결할 수 없어요. 네트워크를 확인하고 다시 시도하세요"))}</p><button class="pill again">${esc($t("다시 시도"))}</button></div>`;
      const again = $(".again", list);
      again.onclick = () => {
        x.focus({ preventScroll: true });
        list.innerHTML = `<div class="spinner"></div>`;
        load();
      };
      if (waiting) again.focus({ preventScroll: true });
      return;
    }
    feed.forEach((v) => at.set(v.id, v));
    list.innerHTML = feed.slice(0, 25).map((v) => {
      var _a;
      return `<a class="bl-it${unread(v) ? " new" : ""}" href="/watch?v=${esc(v.id)}" data-nav data-id="${esc(v.id)}">
      <img class="bl-th" src="${esc(thumb(v.id, "mqdefault"))}" alt=""><span class="bl-tx"><b dir="auto">${esc(v.title)}</b>
      <span class="bl-by"><img src="${esc(((_a = state.lib.subs[v.authorId]) == null ? void 0 : _a.thumb) || "")}" alt=""><span><bdi>${esc(v.author)}</bdi> · ${esc(ago(v.published))}</span></span></span><i class="dot"></i></a>`;
    }).join("") || `<p class="sub">${esc($t("새 소식이 없어요"))}</p>`;
    $$(".bl-it", list).forEach((a) => a.addEventListener("click", () => {
      markRead(a.dataset.id);
      setTimeout(close, 0);
    }));
    const first = () => ($(".bl-it.new", list) || $(".bl-it", list) || x).focus({ preventScroll: true });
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
export {
  bellDialog,
  knowWatched,
  unread
};
