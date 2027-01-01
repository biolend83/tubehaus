import { $t } from "./i18n.js";
import { $, $$, local, toast } from "./util.js";
import { state } from "./core.js";
import { stopPlayer } from "./watch.js";
const box = () => $("#mini");
const miniOpen = () => box().classList.contains("show");
const inMini = () => box().contains(document.activeElement);
const closeMini = () => stopPlayer();
let from = null;
function toMini() {
  if (!miniOpen()) return false;
  from = document.activeElement === document.body ? null : document.activeElement;
  $(".mp-exp", box()).focus({ preventScroll: true });
  return true;
}
function fromMini() {
  const r = from && from.isConnected && from.getBoundingClientRect();
  if (r && r.width && r.bottom > 0 && r.top < innerHeight) {
    from.focus({ preventScroll: true });
    return;
  }
  document.activeElement.blur();
}
function miniKey(dir, ok, repeat) {
  const cur = document.activeElement;
  if (ok) {
    if (!repeat) cur.click();
    return;
  }
  if (dir === "up" || dir === "down") {
    if (!repeat) fromMini();
    return;
  }
  const bs = $$("button", box()).filter((b) => b.offsetParent).sort((a, b) => a.getBoundingClientRect().left - b.getBoundingClientRect().left);
  const n = bs[bs.indexOf(cur) + (dir === "right" ? 1 : -1)];
  if (n) n.focus({ preventScroll: true });
  else if (!repeat && dir === (document.documentElement.dir === "rtl" ? "right" : "left")) fromMini();
}
function aboveMini(el) {
  if (!miniOpen()) return null;
  const gap = innerHeight / 45, card = el.closest(".card"), end = box().getBoundingClientRect().top - gap, own = el.getBoundingClientRect();
  let r = card ? card.getBoundingClientRect() : own;
  if (r.height > end - gap) r = own;
  if (r.height > end) return null;
  return r.top < gap || r.bottom > end ? r.bottom - end : 0;
}
function initTvMini(docked) {
  let was = false;
  new MutationObserver(() => {
    const on = miniOpen();
    if (on === was) return;
    was = on;
    document.body.classList.toggle("tvmini", on);
    if (!on) {
      if (inMini() && state.route !== "watch") fromMini();
      return;
    }
    from = null;
    docked();
    if (local.get("tvMini", false)) return;
    local.set("tvMini", true);
    toast($t("동영상이 작은 화면으로 계속 재생돼요. 줄의 오른쪽 끝에서 오른쪽을 누르면 그리로 가요"), null, null, 8e3);
  }).observe(box(), { attributes: true, attributeFilter: ["class"] });
}
export {
  aboveMini,
  closeMini,
  fromMini,
  inMini,
  initTvMini,
  miniKey,
  miniOpen,
  toMini
};
