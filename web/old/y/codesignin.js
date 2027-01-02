import { $t, $tMsg } from "/y/i18n.js";
import { qrMatrix, qrSvg } from "/y/qr.js";
const CSS = `
  .card.cvwide { max-width: 560px; }
  .card.cvwide.cvtv { max-width: 920px; }
  .cv h1 { outline: 0; }
  .cvsteps { margin: 8px 0 0; padding-left: 20px; color: var(--fg2); }
  .cvsteps li { margin: 4px 0; }
  .cvsteps b { color: var(--fg); word-break: break-all; }
  .cvcode { margin: 18px 0 4px; font: 700 34px/1.2 ui-monospace, "DejaVu Sans Mono", Menlo, Consolas, monospace; letter-spacing: 4px; white-space: nowrap; }
  .cvleft { margin: 0; color: var(--fg2); font-size: 14px; min-height: 21px; }
  .cvst { margin: 10px 0 0; min-height: 22px; font-weight: 500; }
  .cvst.bad { color: var(--bad); }
  .cvst.ok { color: var(--ok); }
  .cvqr { width: 240px; max-width: 100%; margin: 18px auto 0; padding: 6px; background: #fff; border-radius: 12px; }
  .cvqr svg { display: block; width: 100%; height: auto; }
  .cv.off .cvcode { opacity: .35; text-decoration: line-through; }
  .cv.off .cvqr { visibility: hidden; }
  .cvbtns { display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); grid-gap: 10px; margin-top: 22px; }
  .cvbtns button { margin: 0; min-height: 44px; height: auto; padding: 8px 14px; border: 1px solid var(--line); background: transparent; color: var(--fg); }
  .cvbtns button:focus { outline: 3px solid var(--blue); outline-offset: 2px; border-color: var(--blue); }
  .cv .sr { position: absolute; width: 1px; height: 1px; overflow: hidden; clip: rect(0 0 0 0); white-space: nowrap; }
  @media (min-width: 720px) {
    .cvgrid { display: grid; grid-template-columns: 1fr auto; grid-gap: 24px; align-items: center; }
    .cvqr { margin: 0; }
  }
  .cvtv .cv h1 { font-size: 30px; }
  .cvtv .cvsteps { font-size: 20px; }
  .cvtv .cvcode { font-size: 56px; }
  .cvtv .cvleft, .cvtv .cvst { font-size: 18px; }
  .cvtv .cvqr { width: 300px; }
  .cvtv .cvbtns button { min-height: 56px; font-size: 18px; }
`;
const el = (tag, attrs, ...kids) => {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs || {})) {
    if (k === "class") e.className = v;
    else e.setAttribute(k, v);
  }
  e.append(...kids.filter((k) => k != null));
  return e;
};
const post = (what, body) => {
  const stop = new AbortController();
  setTimeout(() => stop.abort(), 15e3);
  return fetch("/api/p/auth/code/" + what, {
    method: "POST",
    credentials: "same-origin",
    cache: "no-store",
    signal: stop.signal,
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body || {})
  });
};
const shown = (c) => c.slice(0, 4) + "-" + c.slice(4);
function codeView(card, { back = "/", tv = false, onClose } = {}) {
  if (!document.getElementById("cvcss")) document.head.append(el("style", { id: "cvcss" }, CSS));
  const [before, after] = $t("또는 로그인된 휴대폰이나 컴퓨터에서 {0} 에 들어가서 이 코드를 입력하세요", "").split("");
  const codeText = el("span", { "aria-hidden": "true" }), spoken = el("span", { class: "sr" });
  const leftLine = el("p", { class: "cvleft" }), status = el("p", { class: "cvst", role: "status", "aria-live": "polite" });
  const qrBox = el("div", { class: "cvqr", role: "img", "aria-label": $t("로그인 QR 코드") });
  const newBtn = el("button", { type: "button" }, $t("새 코드 받기"));
  const copyBtn = tv ? null : el("button", { type: "button" }, $t("링크 복사"));
  const otherBtn = el("button", { type: "button" }, $t("다른 방법으로 로그인"));
  const heading = el("h1", { tabindex: "-1" }, $t("코드로 로그인"));
  const box = el(
    "section",
    { class: "cv" },
    heading,
    el(
      "div",
      { class: "cvgrid" },
      el(
        "div",
        null,
        el(
          "ol",
          { class: "cvsteps" },
          el("li", null, $t("휴대폰으로 QR 코드를 스캔하세요")),
          el("li", null, before, el("b", null, location.host + "/activate"), after || "")
        ),
        el("p", { class: "cvcode" }, codeText, spoken),
        leftLine,
        status
      ),
      qrBox
    ),
    el("div", { class: "cvbtns" }, newBtn, copyBtn, otherBtn)
  );
  card.classList.add("cvwide");
  card.classList.toggle("cvtv", !!tv);
  card.append(box);
  const WAITING = $t("허용을 기다리는 중…"), LOST = $t("연결이 끊겼어요. 다시 연결하는 중…");
  let run = 0, timer = 0, code = "", deadline = 0, interval = 3, extra = 0, fails = 0, renewed = 0, last = 0, due = false, closed = false;
  let starting = false, again = false;
  const say = (text, cls) => {
    status.textContent = text || "";
    status.className = "cvst" + (cls ? " " + cls : "");
  };
  const isOff = () => box.classList.contains("off");
  const pace = () => document.hidden ? 1e4 : (interval + extra) * 1e3;
  const schedule = (ms) => {
    clearTimeout(timer);
    timer = setTimeout(poll, Math.max(0, ms));
  };
  const left = () => {
    const s = Math.max(0, Math.round((deadline - Date.now()) / 1e3));
    leftLine.textContent = code && !isOff() ? $t("{0} 후에 코드가 만료돼요", Math.floor(s / 60) + ":" + String(s % 60).padStart(2, "0")) : "";
    if (!s && code && !due && !isOff()) {
      due = true;
      schedule(1e3 - (Date.now() - last));
    }
  };
  const tick = setInterval(left, 1e3);
  const show = (c, secs) => {
    deadline = Date.now() + secs * 1e3;
    due = false;
    if (c !== code) {
      code = c;
      codeText.textContent = shown(c);
      spoken.textContent = c.split("").join(" ").replace(/^(.{7}) /, "$1, ");
      const svg = new DOMParser().parseFromString(qrSvg(qrMatrix(location.origin + "/activate?c=" + c)), "image/svg+xml").documentElement;
      qrBox.textContent = "";
      qrBox.append(document.importNode(svg, true));
    }
    box.classList.remove("off");
    left();
  };
  const end = (msg, cls) => {
    run++;
    clearTimeout(timer);
    box.classList.add("off");
    left();
    say(msg, cls);
    newBtn.focus();
  };
  async function start(fresh, note) {
    if (starting) {
      if (fresh && starting !== "new") again = true;
      return;
    }
    starting = fresh ? "new" : "same";
    const n = ++run, was = code;
    clearTimeout(timer);
    let r = null, d = {};
    try {
      r = await post("start", fresh ? { new: true } : {});
      d = await r.json().catch(() => ({}));
    } catch (e) {
    }
    starting = false;
    const queued = again;
    again = false;
    if (n !== run || closed) return;
    if (queued) return start(true);
    if (!r || !r.ok || !d.code) return end(r && d.error ? $tMsg(d.error) : $t("코드를 받지 못했어요. 다시 해 보세요"), "bad");
    interval = d.interval || 3;
    extra = fails = 0;
    show(d.code, d.expires_in || 600);
    if (d.code === was) note = "";
    say(note || WAITING, note ? "bad" : "");
    schedule(pace());
  }
  async function poll() {
    if (starting) return;
    const n = run;
    last = Date.now();
    let r = null, d = {};
    try {
      r = await post("poll");
      d = await r.json().catch(() => ({}));
    } catch (e) {
    }
    if (n !== run || closed) return;
    if (r && r.status === 404) {
      const me = await fetch("/api/p/auth/me", { credentials: "same-origin", cache: "no-store" }).then((x) => x.json()).catch(() => ({}));
      if (n !== run || closed) return;
      if (me.user) return signedIn(me.user);
      if (renewed < 3) {
        renewed++;
        return start(false, $t("코드가 만료되어 새 코드를 만들었어요"));
      }
      return end($t("코드가 만료됐어요"), "bad");
    }
    if (r && r.status === 429) {
      extra++;
      return schedule(pace());
    }
    if (!r || !r.ok || !["waiting", "denied", "ok"].includes(d.state)) {
      fails++;
      say(LOST, "bad");
      return schedule(Math.min(15e3, 2e3 * fails));
    }
    if (fails) {
      fails = 0;
      say(WAITING);
    }
    if (d.state === "waiting") {
      show(d.code || code, d.expires_in || 0);
      return schedule(pace());
    }
    if (d.state === "denied") return end($t("다른 기기에서 로그인을 거부했어요"), "bad");
    if (d.state === "ok") return signedIn(d.user);
  }
  const onVis = () => {
    if (!closed && !document.hidden && !isOff() && code) schedule(1100 - (Date.now() - last));
  };
  const stopView = () => {
    closed = true;
    run++;
    clearTimeout(timer);
    clearInterval(tick);
    document.removeEventListener("visibilitychange", onVis);
  };
  function signedIn(user) {
    stopView();
    leftLine.textContent = "";
    say($t("{0} 으로 로그인했어요", user), "ok");
    setTimeout(() => location.replace(new URL(back, location.origin).href), 1500);
  }
  document.addEventListener("visibilitychange", onVis);
  newBtn.onclick = () => {
    renewed = 0;
    start(true);
  };
  if (copyBtn) copyBtn.onclick = async () => {
    if (!code || isOff()) return;
    const text = location.origin + "/activate?c=" + code;
    let ok = false;
    try {
      await navigator.clipboard.writeText(text);
      ok = true;
    } catch (e) {
    }
    if (!ok) {
      const t = el("textarea", { readonly: "", style: "position:fixed;top:0;left:0;opacity:0" });
      t.value = text;
      document.body.append(t);
      t.select();
      try {
        ok = document.execCommand("copy");
      } catch (e) {
      }
      t.remove();
    }
    if (ok) say($t("링크를 복사했어요"), "ok");
  };
  otherBtn.onclick = () => {
    stopView();
    post("cancel").catch(() => {
    });
    box.remove();
    card.classList.remove("cvwide", "cvtv");
    if (onClose) onClose();
  };
  box.addEventListener("keydown", (e) => {
    const left2 = document.documentElement.dir === "rtl" ? 1 : -1;
    const step = { ArrowUp: -1, ArrowLeft: left2, ArrowDown: 1, ArrowRight: -left2 }[e.key];
    if (!step) return;
    const bs = [...box.querySelectorAll("button:not([disabled])")];
    const i = bs.indexOf(document.activeElement);
    e.preventDefault();
    bs[i < 0 ? 0 : Math.max(0, Math.min(bs.length - 1, i + step))].focus();
  });
  if (tv) newBtn.focus();
  else heading.focus();
  start(false);
}
export {
  codeView
};
