// Marking a part of a video for SponsorBlock's other users: where it begins and ends, what it is, a look at how it
// skips, and only then is it sent, straight from this browser to sponsor.ajay.app.
import { el, esc, icon, fmtTime, local, toast, SERVER_VERSION } from "./util.js";
import { SB_CATS } from "./player.js";
import { $t } from "./i18n.js";

const HIGHLIGHT = "poi_highlight";

// who sent it, as SponsorBlock knows people: a random word nobody else learns, made the first time
function user() {
  let u = local.get("sbUser", "");
  if (!/^[a-zA-Z0-9]{36}$/.test(u)) {
    const from = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    u = [...crypto.getRandomValues(new Uint32Array(36))].map((n) => from[n % from.length]).join("");
    local.set("sbUser", u);
  }
  return u;
}

/** "1:02.5" or "62.5" as seconds; NaN when it is neither */
export function seconds(text) {
  const t = String(text).trim();
  if (!/^(\d+:){0,2}\d+([.,]\d+)?$/.test(t)) return NaN;
  return t.replace(",", ".").split(":").reduce((n, x) => n * 60 + +x, 0);
}
const said = (t) => fmtTime(Math.floor(t)) + (t % 1 ? "." + String(Math.round((t % 1) * 100)).padStart(2, "0").replace(/0$/, "") : "");
const round = (t) => Math.floor(t * 100) / 100;

export function submitPart(player) {
  const v = player.video, id = player.info?.videoId;
  if (!id || player.live || !v.duration) return;
  player.root.querySelector(".sbs")?.stop?.();
  const box = el(`<div class="sbs" role="dialog" aria-label="${esc($t("SponsorBlock에 구간 알리기"))}">
    <div class="sbs-h"><b>${$t("SponsorBlock에 구간 알리기")}</b><button class="x" aria-label="${esc($t("닫기"))}">${icon("close")}</button></div>
    <label class="sbs-c"><span>${$t("종류")}</span><select>${Object.entries(SB_CATS).map(([k, [l]]) => `<option value="${k}">${esc(l)}</option>`).join("")}<option value="${HIGHLIGHT}">${esc($t("하이라이트"))}</option></select></label>
    <div class="sbs-t"><span>${$t("시작")}</span><input class="a" inputmode="decimal" autocomplete="off"><button class="na">${$t("지금 위치")}</button></div>
    <div class="sbs-t to"><span>${$t("끝")}</span><input class="b" inputmode="decimal" autocomplete="off"><button class="nb">${$t("지금 위치")}</button></div>
    <p class="sbs-e" role="status"></p>
    <div class="sbs-b"><button class="try">${$t("미리 보기")}</button><button class="go">${$t("보내기")}</button></div>
    <p class="sbs-n">${$t("영상 ID와 이 구간이 sponsor.ajay.app으로 가서 다른 사람들에게도 쓰여요")}</p></div>`);
  const q = (s) => box.querySelector(s), a = q(".a"), b = q(".b"), cat = q("select"), says = q(".sbs-e");
  const point = () => cat.value === HIGHLIGHT;
  a.value = said(round(v.currentTime));
  // the player behind hears nothing of what is pressed here
  for (const t of ["click", "dblclick", "mousedown", "mouseup", "pointerdown", "pointerup", "touchstart", "touchend", "contextmenu", "wheel"]) box.addEventListener(t, (e) => e.stopPropagation());
  box.addEventListener("keydown", (e) => { e.stopPropagation(); if (e.key === "Escape") stop(); });

  let trying = null;
  const over = () => { if (trying) v.removeEventListener("timeupdate", trying); trying = null; };
  const gone = () => { if (player.info?.videoId !== id) stop(); };
  const stop = () => { over(); v.removeEventListener("loadedmetadata", gone); box.remove(); };
  box.stop = stop;
  v.addEventListener("loadedmetadata", gone);       // another video: this one's part is not of it

  const read = () => {
    const s = seconds(a.value), e = point() ? s : seconds(b.value);
    const bad = isNaN(s) || isNaN(e) ? $t("시간을 1:23 처럼 적어 주세요") : e > v.duration + 0.5 || s > v.duration ? $t("영상보다 뒤에 있어요") : !point() && e - s < 0.5 ? $t("끝이 시작보다 뒤여야 해요") : "";
    says.textContent = bad;
    return bad ? null : [round(s), round(Math.min(e, v.duration))];
  };
  q(".x").onclick = stop;
  q(".na").onclick = () => { a.value = said(round(v.currentTime)); says.textContent = ""; };
  q(".nb").onclick = () => { b.value = said(round(v.currentTime)); says.textContent = ""; };
  cat.onchange = () => { q(".to").hidden = point(); says.textContent = ""; };
  q(".try").onclick = () => {
    const p = read();
    if (!p) return;
    over();
    if (point()) { player.seek(p[0]); player.play(); return; }
    player.seek(Math.max(0, p[0] - 2));
    trying = () => { if (v.currentTime >= p[0] && v.currentTime < p[1]) { over(); player.seek(p[1]); } else if (v.currentTime >= p[1]) over(); };
    v.addEventListener("timeupdate", trying);
    player.play();
  };
  q(".go").onclick = async () => {
    const p = read(), go = q(".go");
    if (!p) return;
    go.disabled = true;
    says.textContent = "";
    let why = $t("보내지 못했어요. 잠시 뒤 다시 시도해 주세요");
    try {
      const r = await fetch("https://sponsor.ajay.app/api/skipSegments", {
        method: "POST", referrerPolicy: "no-referrer", headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ videoID: id, userID: user(), userAgent: "TubeHaus/" + (SERVER_VERSION || "0"), service: "YouTube", videoDuration: v.duration,
          segments: [{ segment: p, category: cat.value, actionType: point() ? "poi" : "skip" }] }),
      });
      if (r.ok) {
        // here it counts at once
        if (player.info?.videoId === id) player.addPart?.({ start: p[0], end: p[1], cat: cat.value });
        stop();
        toast($t("보냈어요. 고마워요!"));
        return;
      }
      const words = (await r.text().catch(() => "")).trim().slice(0, 300);
      why = r.status === 409 ? $t("이미 있는 구간이에요") : r.status === 429 ? $t("잠시 동안 너무 많이 보냈어요. 나중에 다시 해 주세요") : words && !words.startsWith("<") ? words : why;
    } catch { }
    says.textContent = why;
    go.disabled = false;
  };
  player.root.append(box);
}
