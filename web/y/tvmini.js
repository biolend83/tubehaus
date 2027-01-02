// The mini player on a TV: a video that is left while it plays goes on at the bottom right, as on a computer. For the
// remote it is a place of its own across from the menu (tvhome.js), so the arrows never stray into it while browsing:
// right, where a row ends, goes to it (right to left it is on the other side, and so are the keys); left, up, down or
// Back returns into the page. What it does is in watch.js.
import { $t } from "./i18n.js";
import { $, $$, local, toast } from "./util.js";
import { state } from "./core.js";
import { stopPlayer } from "./watch.js";

const box = () => $("#mini");
export const miniOpen = () => box().classList.contains("show");
export const inMini = () => box().contains(document.activeElement);
export const closeMini = () => stopPlayer();

let from = null;                // where in the page the focus was before
/** to its "large again" button; false when there is no mini player */
export function toMini() {
  if (!miniOpen()) return false;
  from = document.activeElement === document.body ? null : document.activeElement;
  $(".mp-exp", box()).focus({ preventScroll: true });
  return true;
}
/** back into the page: to where it was, if that can still be seen (else the next arrow finds a place) */
export function fromMini() {
  const r = from && from.isConnected && from.getBoundingClientRect();
  if (r && r.width && r.bottom > 0 && r.top < innerHeight) { from.focus({ preventScroll: true }); return; }
  document.activeElement.blur();
}
/** a key while the focus is in it */
export function miniKey(dir, ok, repeat) {
  const cur = document.activeElement;
  if (ok) { if (!repeat) cur.click(); return; }
  if (dir === "up" || dir === "down") { if (!repeat) fromMini(); return; }
  // by their places on the screen: right-to-left languages have them the other way round
  const bs = $$("button", box()).filter((b) => b.offsetParent).sort((a, b) => a.getBoundingClientRect().left - b.getBoundingClientRect().left);
  const n = bs[bs.indexOf(cur) + (dir === "right" ? 1 : -1)];
  if (n) n.focus({ preventScroll: true });
  else if (!repeat && dir === (document.documentElement.dir === "rtl" ? "right" : "left")) fromMini();
}
/** how far the page has to scroll for an element to be on the screen and not under the mini player: the whole row stands
    just above it, in every column, so that going right along a row never moves the page. null: no mini player */
export function aboveMini(el) {
  if (!miniOpen()) return null;
  const gap = innerHeight / 45, card = el.closest(".card"), end = box().getBoundingClientRect().top - gap, own = el.getBoundingClientRect();
  let r = card ? card.getBoundingClientRect() : own;
  if (r.height > end - gap) r = own;                        // a high picture with a long title: at least the picture
  if (r.height > end) return null;
  return r.top < gap || r.bottom > end ? r.bottom - end : 0;
}

/** docked: called when a video has just moved into it */
export function initTvMini(docked) {
  let was = false;
  new MutationObserver(() => {
    const on = miniOpen();
    if (on === was) return;
    was = on;
    document.body.classList.toggle("tvmini", on);
    if (!on) { if (inMini() && state.route !== "watch") fromMini(); return; }
    from = null;
    docked();
    if (local.get("tvMini", false)) return;               // how to get there, said once on this TV
    local.set("tvMini", true);
    toast($t("동영상이 작은 화면으로 계속 재생돼요. 줄의 오른쪽 끝에서 오른쪽을 누르면 그리로 가요"), null, null, 8000);
  }).observe(box(), { attributes: true, attributeFilter: ["class"] });
}
