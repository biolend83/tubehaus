var _a, _b;
import { $t } from "./i18n.js";
import { $, $$, settings, toast, icon } from "./util.js";
import { player, state, prefetch, closePopup, known, videoMenu } from "./core.js";
import { initTvHome, toMenu, fromMenu, searchOpen, closeSearch } from "./tvhome.js";
import { initTvWatch, watchKey, inTvBar, hideBar, scrubEnd, detailsOpen, closeDetails, stopNext } from "./tvwatch.js";
const UA = navigator.userAgent;
function isTV() {
  const s = settings.tv || "auto";
  if (s === "on") return true;
  if (s === "off") return false;
  if (/TubeHausTV|HomeTubeTV|Android TV|GoogleTV|Google TV|AFT[A-Z]|BRAVIA|SMART-TV|SmartTV|HbbTV|Tizen|Web0S|webOS|TV Bro|Puffin.*TV|CrKey|AndroidTV/i.test(UA)) return true;
  return /Android/i.test(UA) && !/Mobile/i.test(UA) && matchMedia("(pointer: none)").matches && screen.width >= 960;
}
const TEXTY = "input:not([type=checkbox]):not([type=radio]):not([type=range]):not([type=button]):not([type=submit]):not([type=reset]):not([type=file]):not([type=color]):not([type=image]), textarea";
const FOCUSABLE = "a[href], button:not([disabled]), input:not([type=hidden]), select, [data-tvfocus]";
function visible(el) {
  const box = boxOf(el);
  if (box !== el) return visible(box);
  const r = el.getBoundingClientRect();
  if (r.width < 4 || r.height < 4) return false;
  const cs = getComputedStyle(el);
  return cs.visibility !== "hidden" && cs.display !== "none" && cs.opacity !== "0";
}
function boxOf(el) {
  var _a2;
  if ((_a2 = el.matches) == null ? void 0 : _a2.call(el, "input[type=checkbox], input[type=radio]")) {
    const r = el.getBoundingClientRect();
    const cs = getComputedStyle(el);
    if (r.width < 4 || r.height < 4 || cs.opacity === "0") return el.closest("label") || el;
  }
  return el;
}
const rectOf = (el) => boxOf(el).getBoundingClientRect();
function scope() {
  var _a2, _b2;
  if ((_a2 = $("#modal")) == null ? void 0 : _a2.classList.contains("show")) return $("#modal");
  if ((_b2 = $("#popup")) == null ? void 0 : _b2.classList.contains("show")) return $("#popup");
  if (document.body.classList.contains("guide-open")) return $("#guide");
  const pm = player.root.querySelector(".ytp-menu.show");
  if (pm) return pm;
  return document;
}
function candidates() {
  const root = scope();
  return $$(FOCUSABLE, root).filter((el) => {
    if (!visible(el)) return false;
    if (root === document && el.closest("#guide, #modal, #popup, #mast")) return false;
    const card = el.closest(".card");
    if (card && !card.classList.contains("chan") && !el.matches(".th")) return false;
    if (el.closest(".ytp") && root === document) return false;
    return true;
  });
}
const STRIPS = ".chips, .hrow, .m-hrow, .sub-strip, .shorts-row, .ctabs";
const mid = (r) => ({ x: r.left + r.width / 2, y: r.top + r.height / 2 });
function move(dir, from) {
  const list = candidates();
  if (!list.length) return false;
  let cur = from || document.activeElement;
  if (!cur || cur === document.body || !list.includes(cur)) {
    const inView = (el) => {
      const r = rectOf(el);
      return r.top >= 0 && r.bottom <= innerHeight;
    };
    const first = list.find((el) => el.closest("#page") && inView(el)) || list.find(inView) || list[0];
    focusEl(first);
    return true;
  }
  const menu = $("#mguide"), inside = menu.contains(cur), sideways = dir === "left" || dir === "right";
  const out = document.documentElement.dir === "rtl" ? "right" : "left";
  if (inside && sideways) {
    if (dir === out || fromMenu()) return true;
  }
  const a = rectOf(cur), ac = mid(a), inRow = sideways && !!cur.closest(`.vgrid, ${STRIPS}`);
  let best = null, bestScore = Infinity;
  for (const el of list) {
    if (el === cur || menu.contains(el) !== (inside && !sideways)) continue;
    const b = rectOf(el), bc = mid(b);
    if (inside && sideways && (b.top < 0 || b.bottom > innerHeight)) continue;
    if (inRow && (b.bottom <= a.top || b.top >= a.bottom)) continue;
    let along, across;
    if (dir === "right") {
      if (b.left < a.right - 8) continue;
      along = b.left - a.right;
      across = Math.abs(bc.y - ac.y);
    } else if (dir === "left") {
      if (b.right > a.left + 8) continue;
      along = a.left - b.right;
      across = Math.abs(bc.y - ac.y);
    } else if (dir === "down") {
      if (b.top < a.bottom - 8) continue;
      along = b.top - a.bottom;
      across = Math.abs(bc.x - ac.x);
    } else {
      if (b.bottom > a.top + 8) continue;
      along = a.top - b.bottom;
      across = Math.abs(bc.x - ac.x);
    }
    const score = Math.max(0, along) + across * (dir === "left" || dir === "right" ? 3 : 1.2);
    if (score < bestScore) {
      bestScore = score;
      best = el;
    }
  }
  if (!best && dir === out && !inside && scope() === document && state.route !== "watch") {
    toMenu();
    return true;
  }
  if (!best) return false;
  focusEl(best);
  return true;
}
function focusEl(el) {
  var _a2, _b2;
  el.focus({ preventScroll: true });
  if (el.closest("#mguide")) return;
  const r = rectOf(el), row = (_a2 = el.closest(STRIPS)) == null ? void 0 : _a2.getBoundingClientRect();
  if (r.top < 80 || r.bottom > innerHeight - 40 || row && (r.left < row.left + 8 || r.right > row.right - 8)) boxOf(el).scrollIntoView({ block: "center", inline: "nearest", behavior: "smooth" });
  const id = (_b2 = el.closest("[data-vid]")) == null ? void 0 : _b2.dataset.vid;
  if (id) prefetch(id);
}
function back() {
  var _a2, _b2, _c;
  if (searchOpen()) {
    closeSearch();
    return "ok";
  }
  if ((_a2 = $("#modal")) == null ? void 0 : _a2.classList.contains("show")) {
    const m = $("#modal");
    if (m.dismiss) m.dismiss();
    else {
      m.className = "";
      m.innerHTML = "";
    }
    return "ok";
  }
  if ((_b2 = $("#popup")) == null ? void 0 : _b2.classList.contains("show")) {
    closePopup(true);
    return "ok";
  }
  if (detailsOpen() && !player.menuOpen) {
    if (!stopNext()) closeDetails();
    return "ok";
  }
  if (player.menuOpen && player.mode !== "shorts") {
    player.closeMenu();
    player.showCtl(detailsOpen());
    return "ok";
  }
  if (inTvBar()) {
    if (!scrubEnd(false)) hideBar();
    return "ok";
  }
  if (player.root.querySelector(".ytp-menu.show")) {
    player.closeMenu();
    (player.root.querySelector(".b-set") || player.root).focus();
    stayCtl();
    return "ok";
  }
  if (inBar()) {
    player.root.focus();
    player.autoHide();
    return "ok";
  }
  if (document.body.classList.contains("guide-open")) {
    document.body.classList.remove("guide-open");
    return "ok";
  }
  if (document.fullscreenElement) {
    document.exitFullscreen();
    return "ok";
  }
  if (((_c = history.state) == null ? void 0 : _c.k) && history.state.k !== "first") {
    history.back();
    return "ok";
  }
  return "exit";
}
function openCardMenu(el) {
  var _a2, _b2;
  const card = (_a2 = el == null ? void 0 : el.closest) == null ? void 0 : _a2.call(el, ".card[data-vid]");
  if (!card) return false;
  const v = known.get(card.dataset.vid);
  if (!v) return false;
  const ctx = ((_b2 = card.closest("[data-ctx]")) == null ? void 0 : _b2.dataset) || {};
  videoMenu(card.querySelector(".th") || card, v, { home: ctx.ctx === "home", hist: ctx.ctx === "hist", pl: ctx.pl || null });
  return true;
}
window.__tvBack = back;
try {
  (_b = (_a = window.tizen) == null ? void 0 : _a.tvinputdevice) == null ? void 0 : _b.registerKeyBatch(["MediaPlayPause", "MediaPlay", "MediaPause", "MediaFastForward", "MediaRewind"]);
} catch (e) {
}
function tvExit() {
  try {
    window.tizen.application.getCurrentApplication().exit();
    return;
  } catch (e) {
  }
  if (window.webOSSystem || window.PalmSystem) {
    try {
      window.close();
    } catch (e) {
    }
    return;
  }
  try {
    window.close();
  } catch (e) {
  }
  setTimeout(() => {
    if (!document.hidden && history.length > 1) history.go(-(history.length - 1));
  }, 200);
}
const bar = () => player.root.querySelector(".ytp-bar");
const inBar = () => {
  var _a2;
  return !!((_a2 = bar()) == null ? void 0 : _a2.contains(document.activeElement));
};
const barButtons = () => [...bar().querySelectorAll("button")].filter(visible);
let restT = 0;
function stayCtl() {
  player.showCtl(true);
  clearTimeout(restT);
  restT = setTimeout(() => {
    if (!inBar() || player.video.paused) return;
    if (player.menuOpen || player.scrubbing) return stayCtl();
    player.root.focus({ preventScroll: true });
    player.hideCtl();
  }, 6e3);
}
function focusBar() {
  stayCtl();
  const bs = barButtons();
  const b = bs.find((x) => x.matches(".b-set")) || bs[0];
  if (b) b.focus({ preventScroll: true });
}
function leaveBarDown() {
  if (document.body.classList.contains("tvfull")) setFull(false);
  player.autoHide();
  setTimeout(() => {
    const below = candidates().filter((el) => el.getBoundingClientRect().top > player.root.getBoundingClientRect().bottom - 8)[0];
    if (below) focusEl(below);
    else player.root.focus();
  }, 50);
}
function setFull(on) {
  document.body.classList.toggle("tvfull", on);
  player.root.classList.toggle("fs", on);
  const b = player.root.querySelector(".b-fs");
  if (b) b.innerHTML = icon(on ? "fsx" : "fs");
}
function tvifyMenu() {
  const m = player.root.querySelector(".ytp-menu");
  if (!m || !m.classList.contains("show")) return;
  $$("[data-a]", m).forEach((x) => {
    x.tabIndex = 0;
    x.dataset.tvfocus = "";
  });
  const f = m.querySelector(".sel[data-a]") || m.querySelector("[data-a]");
  if (f && !m.contains(document.activeElement)) f.focus();
}
function playerKey(e) {
  const k = e.key;
  if (k === "Enter" || k === " ") {
    if (player.autoMuted) player.unmute();
    else player.toggle();
    return true;
  }
  if (k === "ArrowRight") {
    player.seek(10, true);
    player.seekFx(1, 10);
    return true;
  }
  if (k === "ArrowLeft") {
    player.seek(-10, true);
    player.seekFx(-1, 10);
    return true;
  }
  if (k === "ArrowUp") {
    player.showCtl(true);
    player.openMenu("main");
    return true;
  }
  if (k === "ArrowDown") {
    focusBar();
    return true;
  }
  return false;
}
function initTV() {
  const on = isTV();
  document.documentElement.classList.toggle("tv", on);
  try {
    if (on) localStorage.setItem("yt.isTV", "1");
    else localStorage.removeItem("yt.isTV");
  } catch (e) {
  }
  if (!on) return;
  if (/web0s|webos/i.test(navigator.userAgent)) addEventListener("wheel", (e) => {
    if (e.defaultPrevented || e.ctrlKey) return;
    e.preventDefault();
    for (let el = e.target; el && el !== document.body; el = el.parentElement) {
      const oy = getComputedStyle(el).overflowY;
      if ((oy === "auto" || oy === "scroll") && el.scrollHeight > el.clientHeight) return el.scrollBy({ top: e.deltaY * 5 });
    }
    scrollBy({ top: e.deltaY * 5 });
  }, { passive: false });
  player.root.setAttribute("tabindex", "0");
  player.root.insertAdjacentHTML("beforeend", `<div class="ytp-tvhint">${$t("↑ 설정 · ↓ 버튼 · ←/→ 10초 · 확인 재생/정지")}</div>`);
  initTvWatch();
  initTvHome();
  new MutationObserver(tvifyMenu).observe(player.root.querySelector(".ytp-menu"), { childList: true, attributes: true, attributeFilter: ["class"] });
  if (!settings.tvThemed) {
    settings.tvThemed = true;
    settings.theme = "dark";
  }
  if (!settings.theater) settings.theater = true;
  if (settings.miniplayer) settings.miniplayer = false;
  let holdTimer = 0, holdEl = null, holdOpened = false;
  const clearHold = () => {
    clearTimeout(holdTimer);
    holdTimer = 0;
    holdEl = null;
    holdOpened = false;
  };
  addEventListener("blur", (e) => {
    if (e.target === window || !holdOpened) clearHold();
  }, true);
  addEventListener("keyup", (e) => {
    var _a2, _b2;
    const k = e.key;
    if (k !== "Enter" && k !== "Accept" && k !== "Select") return;
    if (!holdEl && !holdOpened) return;
    const t = holdEl, opened = holdOpened;
    clearHold();
    e.preventDefault();
    e.stopImmediatePropagation();
    if (!opened && t && document.activeElement === t && !((_a2 = $("#modal")) == null ? void 0 : _a2.classList.contains("show")) && !((_b2 = $("#popup")) == null ? void 0 : _b2.classList.contains("show"))) t.click();
  }, true);
  addEventListener("keydown", (e) => {
    var _a2, _b2, _c, _d, _e, _f, _g, _h, _i, _j, _k, _l;
    const k = e.key;
    const isConfirm = k === "Enter" || k === "Accept" || k === "Select";
    if (!isConfirm) clearHold();
    const field = (_b2 = (_a2 = e.target).closest) == null ? void 0 : _b2.call(_a2, "input,textarea,select");
    const typing = !!field && field.matches(TEXTY);
    if (k === "GoBack" || k === "BrowserBack" || k === "XF86Back" || k === "Escape" || k === "Backspace" && !typing || e.keyCode === 10009 || e.keyCode === 461) {
      e.preventDefault();
      e.stopImmediatePropagation();
      if (back() === "exit") tvExit();
      return;
    }
    const byCode = { 415: "MediaPlay", 19: "MediaPause", 10252: "MediaPlayPause", 417: "MediaFastForward", 412: "MediaRewind" }[e.keyCode];
    const mk = byCode || k;
    const media = {
      MediaPlayPause: () => player.toggle(),
      MediaPlay: () => player.play(),
      MediaPause: () => player.video.pause(),
      MediaFastForward: () => player.seek(10, true),
      MediaRewind: () => player.seek(-10, true),
      MediaTrackNext: () => {
        var _a3, _b3;
        return (_b3 = (_a3 = player.on).next) == null ? void 0 : _b3.call(_a3);
      },
      MediaTrackPrevious: () => {
        var _a3, _b3;
        return (_b3 = (_a3 = player.on).prev) == null ? void 0 : _b3.call(_a3);
      }
    }[mk];
    if (media && player.info) {
      e.preventDefault();
      e.stopImmediatePropagation();
      media();
      return;
    }
    const arrows = { ArrowUp: "up", ArrowDown: "down", ArrowLeft: "left", ArrowRight: "right" };
    if (field && (typing || field.matches("select, input[type=range]"))) {
      if (searchOpen()) return;
      if (k === "ArrowDown" || k === "ArrowUp") {
        e.preventDefault();
        e.stopImmediatePropagation();
        move(arrows[k], field);
      }
      return;
    }
    if (k === "PageDown" || k === "PageUp" || e.keyCode === 427 || e.keyCode === 428) {
      if (state.route !== "watch" && !document.body.classList.contains("tvfull")) {
        e.preventDefault();
        e.stopImmediatePropagation();
        scrollBy({ top: (k === "PageUp" || e.keyCode === 427 ? -1 : 1) * innerHeight * 0.8, behavior: "smooth" });
        return;
      }
    }
    if (k === "ContextMenu" || k === "Menu" || e.keyCode === 457) {
      if (!((_c = $("#modal")) == null ? void 0 : _c.classList.contains("show")) && !((_d = $("#popup")) == null ? void 0 : _d.classList.contains("show")) && !document.body.classList.contains("tvfull") && openCardMenu(document.activeElement)) {
        e.preventDefault();
        e.stopImmediatePropagation();
        return;
      }
      if (player.info) {
        e.preventDefault();
        e.stopImmediatePropagation();
        player.showCtl(true);
        player.openMenu("main");
        return;
      }
    }
    if (state.route === "watch" && document.body.classList.contains("tvfull") && !((_e = $("#modal")) == null ? void 0 : _e.classList.contains("show")) && !((_f = $("#popup")) == null ? void 0 : _f.classList.contains("show")) && !player.menuOpen && watchKey(e)) {
      e.preventDefault();
      e.stopImmediatePropagation();
      return;
    }
    if (state.route === "watch" && document.body.classList.contains("tvfull") && !detailsOpen() && player.info && !player.root.contains(document.activeElement) && !((_g = $("#modal")) == null ? void 0 : _g.classList.contains("show")) && !((_h = $("#popup")) == null ? void 0 : _h.classList.contains("show"))) {
      player.root.focus({ preventScroll: true });
    }
    if (inBar() && !player.root.querySelector(".ytp-menu.show")) {
      if (k === "ArrowLeft" || k === "ArrowRight") {
        e.preventDefault();
        e.stopImmediatePropagation();
        const bs = barButtons(), i = bs.indexOf(document.activeElement);
        const n = bs[Math.max(0, Math.min(bs.length - 1, i + (k === "ArrowRight" ? 1 : -1)))];
        if (n) n.focus({ preventScroll: true });
        stayCtl();
        return;
      }
      if (k === "ArrowUp") {
        e.preventDefault();
        e.stopImmediatePropagation();
        player.root.focus({ preventScroll: true });
        player.autoHide();
        return;
      }
      if (k === "ArrowDown") {
        e.preventDefault();
        e.stopImmediatePropagation();
        stayCtl();
        return;
      }
      if (k === "Enter" || k === " ") {
        setTimeout(stayCtl, 0);
        return;
      }
    }
    if (document.activeElement === player.root && player.info && !player.root.querySelector(".ytp-menu.show")) {
      if (playerKey(e)) {
        e.preventDefault();
        e.stopImmediatePropagation();
      } else if (arrows[k]) {
        e.preventDefault();
        e.stopImmediatePropagation();
        move(arrows[k]);
      }
      return;
    }
    if (arrows[k]) {
      e.preventDefault();
      e.stopImmediatePropagation();
      if (!move(arrows[k]) && k === "ArrowUp") {
        scrollTo({ top: 0, behavior: "smooth" });
      }
      return;
    }
    if (isConfirm && holdOpened) {
      if (e.repeat) {
        e.preventDefault();
        e.stopImmediatePropagation();
        return;
      }
      clearHold();
    }
    const t = document.activeElement;
    if (isConfirm && !((_i = $("#modal")) == null ? void 0 : _i.classList.contains("show")) && !((_j = $("#popup")) == null ? void 0 : _j.classList.contains("show")) && !document.body.classList.contains("tvfull") && ((_k = t == null ? void 0 : t.matches) == null ? void 0 : _k.call(t, ".card[data-vid] .th"))) {
      e.preventDefault();
      e.stopImmediatePropagation();
      if (!e.repeat) {
        clearHold();
        holdEl = t;
        holdTimer = setTimeout(() => {
          holdTimer = 0;
          if (document.activeElement === t) {
            holdOpened = true;
            if (!openCardMenu(t)) holdOpened = false;
          }
        }, 450);
      }
      return;
    }
    if (isConfirm && !e.repeat && ((_l = t == null ? void 0 : t.matches) == null ? void 0 : _l.call(t, "[data-tvfocus], input[type=checkbox], input[type=radio]"))) {
      e.preventDefault();
      t.click();
    }
  }, true);
  player.fullscreen = () => setFull(true);
  document.addEventListener("click", (e) => {
    var _a2, _b2;
    const a = (_b2 = (_a2 = e.target).closest) == null ? void 0 : _b2.call(_a2, 'a[href^="/watch"]');
    if (!a) return;
    setFull(true);
    player.root.classList.remove("ctl");
  }, true);
  player.video.addEventListener("playing", () => {
    if (!document.body.classList.contains("tvfull") || inBar() || inTvBar() || detailsOpen()) return;
    clearTimeout(player.__tvHide);
    player.__tvHide = setTimeout(() => {
      if (!inBar() && !inTvBar() && !detailsOpen() && !player.menuOpen) player.root.classList.remove("ctl");
    }, 1500);
  });
  const left = /* @__PURE__ */ new Map();
  addEventListener("focusin", (e) => {
    var _a2, _b2, _c;
    const a = (_b2 = (_a2 = e.target).closest) == null ? void 0 : _b2.call(_a2, "#page a[href]"), k = (_c = history.state) == null ? void 0 : _c.k;
    if (a && k) left.set(k, a.getAttribute("href"));
  });
  addEventListener("routed", () => {
    var _a2;
    const key = (_a2 = history.state) == null ? void 0 : _a2.k, was = left.get(key);
    if (state.route !== "watch") setFull(false);
    if (state.route === "watch") {
      setFull(true);
      player.root.focus({ preventScroll: true });
    }
    setTimeout(() => {
      if (state.route === "watch") {
        player.root.focus({ preventScroll: true });
        return;
      }
      if (state.route === "shorts") {
        player.root.focus({ preventScroll: true });
        return;
      }
      const list = candidates();
      const first = list.find((el) => el.closest(".card")) || (state.route === "settings" ? list.find((el) => el.closest("#page")) : null);
      const none = () => !document.activeElement || document.activeElement === document.body;
      if (first && none()) focusEl(first);
      if (!was) return;
      const at = document.activeElement;
      const back2 = (n) => {
        var _a3;
        if (((_a3 = history.state) == null ? void 0 : _a3.k) !== key || document.activeElement !== at && !none()) return;
        const el = candidates().find((x) => x.closest("#page") && x.getAttribute("href") === was);
        if (el) focusEl(el);
        else if (n) setTimeout(back2, 300, n - 1);
      };
      back2(10);
    }, 350);
  });
  toast($t("TV 모드: 방향키로 이동 · 확인으로 선택 · 뒤로로 돌아가기"), null, null, 5e3);
}
export {
  initTV,
  isTV
};
