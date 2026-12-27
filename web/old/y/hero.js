import { el, esc, fmtTime, thumb, lib, icon, settings, normVideo } from "./util.js";
import { $t } from "./i18n.js";
import { dropPos, confirmDialog, card, remember, fillProgress } from "./core.js";
function greeting() {
  const h = (/* @__PURE__ */ new Date()).getHours();
  return h < 5 ? $t("늦은 밤이에요") : h < 12 ? $t("좋은 아침이에요") : h < 18 ? $t("좋은 오후예요") : $t("좋은 저녁이에요");
}
function hero(before) {
  if (!before) return Promise.resolve();
  before.before(el(`<section class="h2"><div class="h2-hello"><h1>${greeting()}</h1><p>${$t("오늘 고른 영상이에요")}</p></div></section>`));
  return settings.homeContinue !== false ? continueRow(before) : Promise.resolve();
}
async function continueRow(before, tv = false) {
  if (!before) return;
  let items = [];
  try {
    items = (await lib("hist?n=30", { ttl: 3e4, quiet: true })).items || [];
  } catch (e) {
    return;
  }
  items = items.filter((h) => h.id && !h.live);
  if (!items.length) return;
  let pos = {};
  try {
    pos = await lib("pos?ids=" + items.map((h) => h.id).join(","), { quiet: true });
  } catch (e) {
    return;
  }
  const left = items.map((h) => ({ h, p: pos[h.id] })).filter(({ p }) => p && p[1] && p[0] > 30 && p[0] / p[1] < 0.93).slice(0, 10);
  if (left.length < 1 || !before.isConnected) return;
  const small = ({ h, p }) => `
    <div class="h2-ci" data-id="${esc(h.id)}"><a class="h2-c" href="/watch?v=${esc(h.id)}&t=${Math.floor(p[0])}" data-nav>
      <span class="h2-c-th"><img src="${thumb(h.id, "mqdefault")}" alt="" loading="lazy"><i style="width:${p[0] / p[1] * 100}%"></i></span>
      <b dir="auto">${esc(h.title)}</b><small>${$t("{0} 남음", fmtTime(p[1] - p[0]))}</small></a>
      <button class="h2-c-x" title="${$t("삭제")}" aria-label="${$t("삭제")}">${icon("close")}</button></div>`;
  const large = ({ h, p }) => {
    const c = card(remember([normVideo(h)])[0], "grid", `&t=${Math.floor(p[0])}`);
    return c && `<div class="h2-ci" data-id="${esc(h.id)}">${c}</div>`;
  };
  const cards = left.map(tv ? large : small).join("");
  if (!cards) return;
  const row = el(`<section class="h2-cont"><div class="shelf-h"><b>${$t("이어서 보기")}</b>
      <button class="h2-cont-clear">${icon("trash")}<span>${$t("지우기")}</span></button></div><div class="h2-cont-row">${cards}</div></section>`);
  const forget = (body) => lib("pos/del", { method: "POST", body });
  row.querySelectorAll(".h2-c-x").forEach((b) => b.onclick = async () => {
    const it = b.closest(".h2-ci"), id = it.dataset.id;
    try {
      await forget({ ids: [id] });
    } catch (e) {
      return;
    }
    dropPos(id);
    it.remove();
    if (!row.querySelector(".h2-ci")) row.remove();
  });
  row.querySelector(".h2-cont-clear").onclick = async () => {
    if (!await confirmDialog($t("모든 기기의 이어보기 위치를 지울까요? (시청 기록은 그대로예요)"), $t("지우기"))) return;
    try {
      await forget({ all: true });
    } catch (e) {
      return;
    }
    dropPos();
    row.remove();
  };
  before.before(row);
  if (tv) fillProgress(row);
}
export {
  continueRow,
  hero
};
