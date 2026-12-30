// What only the desktop app has (app/src/desk.rs): where saves go and how they stand, a server of one's own, the icon beside the clock, what it
// says by itself, the way out, its updates. Loaded only in its own window (DESK in util.js).
import { $, el, esc, icon, api, local, toast, kept } from "./util.js";
import { dialog, navigate, player } from "./core.js";
import { together } from "./music.js";
import { $t, $tMsg } from "./i18n.js";

const say = (w) => window.ipc?.postMessage(w);
const MAC = /Mac/.test(navigator.platform);
const post = (what, body = {}) => api("/api/p/" + what, { method: "POST", body });
const line = (s) => String(s || "").replace(/\s+/g, " ").trim();

// ---------------------------------------------------------------- what the window says
const HEARS = {
  do: (w) => {
    if (w === "play") together.mine() ? together.begin() : player.info && player.toggle();
    if (w === "next") together.mine() ? together.next() : player.on.next?.();
  },
  folder: () => dispatchEvent(new Event("desk")),
  notray: () => { toast($t("이 시스템에는 시계 옆 아이콘 자리가 없어요")); post("desk", { tray: false }).catch(() => { }).then(() => dispatchEvent(new Event("desk"))); },
  updated: (u) => {
    dispatchEvent(new Event("desk"));
    // each version once
    if (!u.new || local.get("deskTold", "") === u.new) return;
    local.set("deskTold", u.new);
    toast($t("새 버전 {0}이 나왔어요", u.new), $t("업데이트"), () => update(u), 15000);
  },
  news: (all) => {
    if (all.length > 3) return note($t("새 영상 {0}개", all.length), line(all.map((v) => v.author).filter((a, i, l) => l.indexOf(a) === i).join(", ")), "/feed/subscriptions");
    for (const v of all) note(line(v.author), line(v.title), "/watch?v=" + v.id, `/vi/${v.id}/mqdefault.jpg`);
  },
  soon: (v) => {
    dispatchEvent(new Event("desk"));
    note($t("곧 시작해요"), line(v.title), "/watch?v=" + v.id, `/vi/${v.id}/mqdefault.jpg`);
    toast($t("곧 시작해요") + " · " + line(v.title), $t("보기"), () => navigate("/watch?v=" + v.id), 15000);
  },
};

// ---------------------------------------------------------------- notifications
// (WebKit on a Mac has none for a page: the window shows them there)
const NOTES = "Notification" in window;
async function mayNote() {
  if (!NOTES || Notification.permission === "granted") return true;
  const ok = (await Notification.requestPermission().catch(() => "")) === "granted";
  if (!ok) toast($t("이 시스템이 알림을 막아 두었어요"));
  return ok;
}
function note(title, text, url, pic) {
  if (!NOTES) return say(`note\n${title}\n${text}`);
  try {
    const n = new Notification(title, { body: text, icon: pic, tag: url });
    n.onclick = () => { n.close(); say("show"); navigate(url); };
  } catch { }
}

/** A stream or premiere that hasn't begun: its message, with a button to hear when it does. */
export async function upcoming(id, msg) {
  const on = await api("/api/p/desk", { quiet: true }).then((d) => d.remind.includes(id), () => false);
  if (!player.q(".ytp-err")) return;
  player.showErr(msg, on ? $t("알림 끄기") : $t("시작하면 알림 받기"), async () => {
    try {
      if (!on && !(await mayNote())) return upcoming(id, msg);
      await post("desk/remind", { id, on: !on });
      toast(on ? $t("알림을 껐어요") : $t("시작할 때 알려 줄게요. 앱이 켜져 있어야 해요"));
    } catch (e) { toast(e.message); }
    upcoming(id, msg);
  });
}

// ---------------------------------------------------------------- saves
const BUSY = ["wait", "download", "merge"];
const was = new Map();          // each one's state at the last look
let timer = 0, seq = 0, shown = null;
const words = (j) => ({
  wait: () => $t("차례를 기다리는 중"), download: () => $t("받는 중 {0}%", Math.floor(j.pct)), merge: () => $t("영상과 소리를 합치는 중..."), paused: () => $t("멈춤 · {0}%", Math.floor(j.pct)),
  done: () => (j.keep ? $t("이 컴퓨터에 보관했어요") : $t("저장했어요")), error: () => $t("저장 실패: ") + $tMsg(j.err || ""),
})[j.status]?.() || "";
const buttons = (j) => [
  ["wait", "download"].includes(j.status) ? ["pause", "pause", $t("멈추기")] : ["paused", "error"].includes(j.status) ? ["resume", "play", $t("이어받기")] : null,
  j.saved ? ["show", "open", $t("폴더에서 보기")] : null,
  j.status === "merge" ? null : ["remove", "close", j.status === "done" ? $t("목록에서 지우기") : $t("취소")],
].filter(Boolean).map(([a, ic, l]) => `<button class="ib" data-dl="${a}" title="${esc(l)}" aria-label="${esc(l)}">${icon(ic)}</button>`).join("");

async function act(job, what) {
  try { await post("yt/dl/" + what, { job }); } catch (e) { toast(e.message); }
  if (what === "remove") was.delete(job);
  if (what !== "show") pulse();
}

/** One look at all of them, and again while something is on its way. */
async function pulse() {
  clearTimeout(timer);
  const mine = ++seq;
  let all;
  try { all = (await api("/api/p/yt/dl/all", { quiet: true })).items; } catch { if (mine === seq) timer = setTimeout(pulse, 3000); return; }
  if (mine !== seq) return;
  for (const j of all) {
    const before = was.get(j.job);
    was.set(j.job, j.status);
    if (!before || before === j.status) continue;
    if (j.status === "error") toast($t("저장 실패: ") + $tMsg(j.err || ""), $t("다시 시도"), () => act(j.job, "resume"), 10000);
    if (j.status !== "done") continue;
    if (j.warn) toast($tMsg(j.warn));
    else if (j.keep) toast($t("이 컴퓨터에 보관했어요"), $t("보기"), () => navigate("/feed/saved"), 8000);
    else toast($t("{0} 저장했어요", j.name), $t("폴더에서 보기"), () => act(j.job, "show"), 10000);
    if (j.keep) kept(true);
  }
  if (shown && !shown.box.isConnected) shown = null;
  if (shown) {
    const j = all.find((x) => x.job === shown.job), b = shown.box;
    if (!j || j.status === "done") { shown = null; const m = $("#modal"); if (m.firstElementChild === b) m.dismiss?.(); }
    else {
      b.querySelector(".dlbar i").style.width = j.pct + "%";
      b.querySelector(".dltxt").textContent = words(j);
      b.querySelector(".dlact").innerHTML = buttons(j);
    }
  }
  pill(all.filter((j) => BUSY.includes(j.status) && j.job !== shown?.job));
  dispatchEvent(new CustomEvent("desksaves", { detail: all }));
  if (all.some((j) => BUSY.includes(j.status))) timer = setTimeout(pulse, 1200);
}

function pill(on) {
  let p = $("#dlpill");
  if (!on.length) { p?.remove(); return; }
  if (!p) {
    p = el(`<div id="dlpill" role="status"></div>`);
    p.onclick = savesDialog;
    document.body.append(p);
  }
  const j = on.find((x) => x.status !== "wait") || on[0];
  p.innerHTML = `${icon("download", "sm")}<span dir="auto">${esc(j.name)}</span><b>${esc(j.status === "download" ? Math.floor(j.pct) + "%" : words(j))}</b>${on.length > 1 ? `<i>+${on.length - 1}</i>` : ""}<em style="width:${+j.pct || 0}%"></em>`;
}

/** A save that was just begun, shown in the dialog it was begun from. */
export function follow(job, box) {
  const prog = box.querySelector(".dlprog");
  prog.hidden = false;
  if (!prog.querySelector(".dlact")) prog.append(el(`<div class="dlact"></div>`));
  prog.querySelector(".dlact").onclick = (e) => { const b = e.target.closest("[data-dl]"); if (b) { act(job, b.dataset.dl); if (b.dataset.dl === "remove") $("#modal").dismiss?.(); } };
  if (!was.has(job)) was.set(job, "new");
  shown = { job, box };
  pulse();
}

export function savesDialog() {
  const { box } = dialog(`<div class="dh"><b>${$t("저장 목록")}</b><button data-close>${icon("close")}</button></div><div class="saves"><div class="spinner"></div></div>`,
    { cls: "dlsaves", onClose: () => removeEventListener("desksaves", paint) });
  const at = box.querySelector(".saves");
  let last = "";
  function paint(e) {
    const html = e.detail.map((j) => `<div class="save" data-job="${esc(j.job)}"><div class="save-t"><b dir="auto">${esc(j.name)}</b><small>${esc(words(j))}</small>${j.status === "done" ? "" : `<div class="dlbar"><i style="width:${+j.pct || 0}%"></i></div>`}</div>${buttons(j)}</div>`).join("")
      || `<p class="hint">${$t("저장한 파일이 없어요")}</p>`;
    if (html !== last) at.innerHTML = last = html;
  }
  addEventListener("desksaves", paint);
  at.onclick = (e) => { const b = e.target.closest("[data-dl]"); if (b) act(b.closest("[data-job]").dataset.job, b.dataset.dl); };
  pulse();
}

// ---------------------------------------------------------------- updates
async function update(u) {
  if (!u.can) { if (u.page) window.open(u.page, "_blank", "noopener"); return; }
  toast($t("업데이트를 받고 있어요. 다 되면 앱이 다시 시작돼요"), "", null, 10000);
  const seen = setInterval(() => dispatchEvent(new Event("desk")), 1000);
  try { await post("desk/update", { go: "install" }); }
  catch (e) { toast($t("업데이트하지 못했어요: ") + e.message, u.page ? $t("직접 받기") : "", () => window.open(u.page, "_blank", "noopener"), 15000); }
  clearInterval(seen);
  dispatchEvent(new Event("desk"));
}

// ---------------------------------------------------------------- Settings
/** Its part of the settings page. `row`: as the page draws one. */
export function settings(page, row) {
  const at = page.querySelector(".desk-set");
  if (!at) return;
  let d;
  const sw = (k, label, s) => `<label class="sx-row"><span class="sx-tx"><b>${label}</b><small>${s}</small></span><input type="checkbox" class="sw" data-d="${k}" ${d[k] ? "checked" : ""}></label>`;
  const btn = (a, l) => `<button class="pill ghost" data-a="${a}">${l}</button>`;
  const news = () => {
    const u = d.updated;
    if (u.pct != null) return row($t("버전 {0}", esc(u.mine)), "", $t("새 버전을 받는 중 {0}%", u.pct));
    if (u.new) return row($t("버전 {0}", esc(u.mine)), btn("update", u.can ? $t("업데이트") : $t("직접 받기")), $t("새 버전 {0}이 나왔어요", esc(u.new)));
    return row($t("버전 {0}", esc(u.mine)), btn("look", $t("지금 확인")), u.looked ? $t("최신 버전이에요") : "");
  };
  const draw = async () => {
    if (!at.isConnected) return removeEventListener("desk", draw);
    try { d = await api("/api/p/desk", { quiet: true }); } catch { return; }
    if (at.contains(document.activeElement) && document.activeElement.matches("input.sx-in")) return;     // someone is typing there
    at.innerHTML = [
      d.again ? row($t("다시 시작해야 적용돼요"), `<button class="pill blue" data-a="again">${$t("다시 시작")}</button>`, "", "desk-again") : "",
      row($t("저장 폴더"), `<span class="desk-two">${btn("folder", $t("바꾸기"))}${btn("saves", $t("저장 목록"))}</span>`, `<span dir="ltr">${esc(d.folder)}</span>`),
      row($t("내 서버"), `<span class="desk-two"><input class="sx-in" data-server dir="ltr" spellcheck="false" autocomplete="off" placeholder="https://tube.example.com" value="${esc(d.server)}">${btn("server", $t("열기"))}</span>`,
        $t("내 TubeHaus 서버를 이 창에서 열어요. 라이브러리와 재생은 그 서버 것이 되고, 창 위의 컴퓨터 버튼으로 돌아와요")),
      sw("tray", $t("창을 닫아도 계속 켜 두기"), $t("시계 옆 아이콘으로 남아서 소리와 저장, 알림이 이어져요")),
      sw("news", $t("새 영상 알림"), $t("구독한 채널에 새 영상이 올라오면 알려 줘요. 쇼츠는 빼고요")),
      row($t("프록시"), `<input class="sx-in" data-d="proxy" dir="ltr" spellcheck="false" autocomplete="off" placeholder="socks5://127.0.0.1:1080" value="${esc(d.proxy)}">`,
        $t("http://주소:포트 또는 socks5://주소:포트. 비워 두면 쓰지 않아요") + (MAC ? "<br>" + $t("맥에서는 SponsorBlock과 DeArrow 요청이 프록시를 거치지 않아요") : "")),
      sw("v4", $t("IPv4만 쓰기"), $t("IPv6 연결이 느리거나 막힐 때 켜 보세요")),
      sw("update", $t("새 버전 확인"), $t("하루에 한 번 GitHub에 물어봐요")),
      news(),
    ].join("");
  };
  at.addEventListener("change", async (e) => {
    const t = e.target, k = t.dataset.d;
    if (!k) return;
    e.stopPropagation();
    if (k === "news" && t.checked && !(await mayNote())) { t.checked = false; return; }
    try {
      await post("desk", { [k]: t.type === "checkbox" ? t.checked : t.value.trim() });
      toast($t("저장됨"));
    } catch (err) { toast(err.message); if (t.type !== "checkbox") return; }
    t.blur();
    draw();
  });
  at.addEventListener("click", async (e) => {
    const b = e.target.closest("[data-a]");
    if (!b) return;
    const a = b.dataset.a;
    if (a === "saves") return savesDialog();
    if (a === "update") return update(d.updated);
    b.disabled = true;
    try {
      if (a === "server") { await post("desk/server", { address: at.querySelector("[data-server]").value.trim() }); return; }     // (the window goes there)
      if (a === "folder") await post("desk/folder");
      if (a === "again") await post("desk/again");
      if (a === "look") { const r = await post("desk/update", { go: "look" }); if (!r.updated.looked) toast($t("새 버전을 확인하지 못했어요")); }
    } catch (err) { toast(err.message); if (a === "server") { b.disabled = false; return; } }     // (what was typed stays)
    draw();
  });
  at.addEventListener("keydown", (e) => { if (e.key === "Enter" && e.target.matches("[data-server]")) at.querySelector('[data-a="server"]').click(); });
  addEventListener("desk", draw);
  draw();
}

// ---------------------------------------------------------------- start
export function start() {
  window.deskHears = (m) => { for (const [k, v] of Object.entries(m)) HEARS[k]?.(v); };
  say("words\n" + [$t("TubeHaus 열기"), $t("재생 / 일시중지"), $t("다음 동영상"), $t("끝내기")].map(line).join("\n"));
  // the window was to open the person's server, and it didn't answer (desk.rs)
  if (location.hash === "#noserver") {
    history.replaceState(history.state, "", location.pathname + location.search);
    toast($t("내 서버가 응답하지 않아서 이 컴퓨터로 열었어요"), $t("다시 시도"),
      async () => { try { await post("desk/server", { address: (await api("/api/p/desk", { quiet: true })).server }); } catch (e) { toast(e.message); } }, 15000);
  }
  // what the last run didn't finish goes on by itself, and is shown
  pulse();
}
