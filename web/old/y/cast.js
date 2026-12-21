import { $t } from "./i18n.js";
import { lib, settings, local, toast, esc } from "./util.js";
import { player, navigate, popup, mi } from "./core.js";
const UA = navigator.userAgent;
const deviceId = local.get("devId", null) || (() => {
  const id = (crypto.randomUUID ? crypto.randomUUID() : Math.random().toString(36).slice(2) + Date.now().toString(36)).replace(/[^\w-]/g, "");
  local.set("devId", id);
  return id;
})();
function deviceName() {
  if (settings.deviceName && settings.deviceName.trim()) return settings.deviceName.trim().slice(0, 40);
  if (document.documentElement.classList.contains("tv")) return "TV";
  if (/iPad/.test(UA) || /Macintosh/.test(UA) && navigator.maxTouchPoints > 1) return $t("아이패드");
  if (/iPhone|Android.*Mobile/.test(UA)) return $t("폰");
  return $t("컴퓨터");
}
const isTVPage = () => document.documentElement.classList.contains("tv");
const receiving = () => isTVPage() || !!settings.castReceive;
let running = false;
function startReceiver() {
  if (running || !receiving()) return;
  running = true;
  let since = -1, fails = 0;
  const loop = async () => {
    if (!receiving()) {
      running = false;
      return;
    }
    try {
      const q = new URLSearchParams({ id: deviceId, since, name: deviceName(), tv: isTVPage() ? "1" : "0" });
      const r = await fetch(`/api/p/yt/cast/wait?${q}`, { credentials: "same-origin", cache: "no-store" });
      if (r.status === 401) {
        running = false;
        return;
      }
      const d = await r.json();
      since = d.seq;
      fails = 0;
      for (const c of d.cmds || []) run(c.cmd, c.from);
    } catch (e) {
      fails++;
      await new Promise((ok) => setTimeout(ok, Math.min(3e4, 2e3 * fails)));
    }
    loop();
  };
  loop();
}
function run(cmd, from) {
  var _a;
  if (cmd.type === "play") {
    const sameVideo = ((_a = player.info) == null ? void 0 : _a.videoId) === cmd.id;
    const url = `/watch?v=${cmd.id}${cmd.t ? `&t=${cmd.t}` : ""}${cmd.list ? `&list=${encodeURIComponent(cmd.list)}` : ""}`;
    if (sameVideo) {
      player.seek(cmd.t || 0);
      player.play();
    } else navigate(url);
    toast(`${$t("📱 {0}에서 보낸 영상을 재생해요", from || $t("다른 기기"))}`);
    setTimeout(() => player.play(), 1500);
  } else if (cmd.type === "toggle") player.toggle();
  else if (cmd.type === "seek") player.seek(cmd.d || 0, true);
  else if (cmd.type === "stop") player.video.pause();
}
async function castTo(v, anchor) {
  let list = [];
  try {
    list = (await lib("cast/devices", { quiet: true })).devices.filter((d) => d.id !== deviceId);
  } catch (e) {
  }
  if (!list.length) {
    toast($t("받을 수 있는 TV가 없어요 · TV에서 튜브하우스를 켜 두세요"), null, null, 6e3);
    return;
  }
  list.sort((a, b) => b.tv - a.tv);
  const go = async (dev) => {
    var _a;
    const here = ((_a = player.info) == null ? void 0 : _a.videoId) === v.id;
    const t = here ? Math.floor(player.video.currentTime) : 0;
    try {
      await lib("cast/send", { method: "POST", body: { to: dev.id, from: deviceName(), cmd: { type: "play", id: v.id, t } } });
    } catch (e) {
      toast(e.message);
      return;
    }
    if (here) player.video.pause();
    remote(dev);
  };
  if (list.length === 1 || !anchor) return go(list[0]);
  popup(anchor, `<div class="mi" style="pointer-events:none;color:var(--fg2)">${$t("어디로 보낼까요?")}</div>` + list.map((d, i) => mi("d" + i, "tv", esc(d.name) + (d.tv ? "" : $t(" (화면)")))).join(""), (a) => go(list[+a.slice(1)]));
}
function remote(dev) {
  const send = (cmd) => lib("cast/send", { method: "POST", body: { to: dev.id, from: deviceName(), cmd } }).catch((e) => toast(e.message));
  toast(`${$t("📺 {0}에서 재생해요", dev.name)}`, $t("정지 / 재생"), () => {
    send({ type: "toggle" });
    setTimeout(() => remote(dev), 300);
  }, 12e3);
}
export {
  castTo,
  deviceId,
  deviceName,
  receiving,
  startReceiver
};
