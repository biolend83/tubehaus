// The 2.0 home's top, as in the apps: a greeting for the time of day, then the videos left half-watched.
import { $, el, esc, fmtTime, thumb, lib, icon, settings, normVideo } from "./util.js";
import { $t } from "./i18n.js";
import { player, dropPos, forgetPos, confirmDialog, card, videoVisible, remember, fillProgress } from "./core.js";

function greeting() {
  const h = new Date().getHours();
  return h < 5 ? $t("늦은 밤이에요") : h < 12 ? $t("좋은 아침이에요") : h < 18 ? $t("좋은 오후예요") : $t("좋은 저녁이에요");
}

/** put the greeting (and, under it, what was left half-watched) before `before`; returns a promise that settles
    once the half-watched row is in (or isn't coming) */
export function hero(before) {
  if (!before) return Promise.resolve();
  before.before(el(`<section class="h2"><div class="h2-hello"><h1>${greeting()}</h1><p>${$t("오늘 고른 영상이에요")}</p></div></section>`));
  return settings.homeContinue !== false ? continueRow(before) : Promise.resolve();
}

/** under the greeting: the videos left half-watched, each from where it stopped (as the apps' "Continue watching").
    On a TV as the cards of the lists there, so that the remote, its menu (OK held) and the way back work as in those;
    tv is then a function that says whether the row may still be put in */
export async function continueRow(before, tv = null) {
  if (!before) return;
  let items = [];
  try { items = (await lib("hist?n=30", { ttl: 30000, quiet: true })).items || []; } catch { return; }
  items = items.filter((h) => h.id && !h.live);
  if (!items.length) return;
  let pos = {};
  try { pos = await lib("pos?ids=" + items.map((h) => h.id).join(","), { quiet: true }); } catch { return; }
  const left = items.map((h) => ({ h, p: pos[h.id] })).filter(({ p }) => p && p[1] && p[0] > 30 && p[0] / p[1] < 0.93)
    .filter(({ h }) => !tv || videoVisible(normVideo(h))).slice(0, 10);      // no card below for a hidden one: the next takes its place
  if (left.length < 1 || !before.isConnected) return;
  const x = `<button class="h2-c-x" title="${esc($t("삭제"))}" aria-label="${esc($t("삭제"))}">${icon("close")}</button>`;
  const small = ({ h, p }) => `
    <div class="h2-ci" data-id="${esc(h.id)}"><a class="h2-c" href="/watch?v=${esc(h.id)}&t=${Math.floor(p[0])}" data-nav>
      <span class="h2-c-th"><img src="${thumb(h.id, "mqdefault")}" alt="" loading="lazy"><i style="width:${(p[0] / p[1]) * 100}%"></i></span>
      <b dir="auto">${esc(h.title)}</b><small>${esc($t("{0} 남음", fmtTime(p[1] - p[0])))}</small></a>
      ${x}</div>`;
  const large = ({ h, p }) => {
    const c = card(remember([normVideo(h)])[0], "grid", `&t=${Math.floor(p[0])}`);
    return c && `<div class="h2-ci" data-id="${esc(h.id)}">${c}${x}</div>`;
  };
  const cards = left.map(tv ? large : small).join("");
  if (!cards || (tv && !tv())) return;
  const row = el(`<section class="h2-cont"><div class="shelf-h"><b>${esc($t("이어서 보기"))}</b>
      <button class="h2-cont-clear">${icon("trash")}<span>${esc($t("지우기"))}</span></button></div><div class="h2-cont-row">${cards}</div></section>`);
  // playing on in the mini player it is further by now: opened as it is, not back to where it stood when the row came
  row.addEventListener("click", (e) => {
    const a = e.target.closest("a[href*='&t=']");
    if (a && player.mode === "mini" && player.info?.videoId === a.closest(".h2-ci").dataset.id) a.setAttribute("href", a.getAttribute("href").replace(/&t=\d+$/, ""));
  });
  // clearing drops only the resume points: the videos stay in the watch history
  row.querySelectorAll(".h2-c-x").forEach((b) => b.onclick = () => forgetPos(b.closest(".h2-ci").dataset.id));
  row.querySelector(".h2-cont-clear").onclick = async () => {
    if (!(await confirmDialog($t("모든 기기의 이어보기 위치를 지울까요? (시청 기록은 그대로예요)"), $t("지우기")))) return;
    try { await lib("pos/del", { method: "POST", body: { all: true } }); } catch { return; }
    // the button that had the focus goes: on to the list, unless the remote (or the page) has moved on meanwhile
    const at = document.activeElement, had = row.isConnected && (at === document.body || row.contains(at));
    dropPos();
    row.remove();
    if (tv && had) $("#page .vgrid .card .th")?.focus({ preventScroll: true });
  };
  before.before(row);
  if (tv) fillProgress(row);
}
