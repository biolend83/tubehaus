var _a, _b;
import { $t } from "./i18n.js";
import { $, $$, esc, settings, toast, icon, local } from "./util.js";
import { player, state, prefetch, closePopup, popup, known, videoMenu } from "./core.js";
import { initTvHome, toMenu, fromMenu, searchOpen, closeSearch } from "./tvhome.js";
import { miniOpen, inMini, toMini, fromMini, miniKey, aboveMini, closeMini, initTvMini } from "./tvmini.js";
import { initTvWatch, watchKey, inTvBar, hideBar, scrubEnd, detailsOpen, closeDetails, stopNext, endBack } from "./tvwatch.js";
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
function reachable() {
  const root = scope();
  return $$(FOCUSABLE, root).filter((el) => {
    if (root === document && el.closest("#guide, #modal, #popup, #mast, #mini")) return false;
    if (root === document && el.closest(".post")) return el.matches(".post");
    if (el.matches(".h2-c-x")) return false;
    const card = el.closest(".card");
    if (card && !card.classList.contains("chan") && !el.matches(".th")) return false;
    if (el.closest(".ytp") && root === document) return false;
    return true;
  });
}
const candidates = () => reachable().filter(visible);
const STRIPS = ".chips, .h2-cont-row, .hrow, .m-hrow, .sub-strip, .shorts-row, .ctabs";
const mid = (r) => ({ x: r.left + r.width / 2, y: r.top + r.height / 2 });
function move(dir, from, repeat = false) {
  var _a2;
  const list = reachable(), sideways = dir === "left" || dir === "right", out = document.documentElement.dir === "rtl" ? "right" : "left";
  const inward = sideways && dir !== out && !repeat && scope() === document && state.route !== "watch";
  const cur = from || document.activeElement;
  if (!cur || cur === document.body || !list.includes(cur)) {
    const inView = (el) => {
      const r = rectOf(el);
      return r.top >= 0 && r.bottom <= innerHeight && visible(el);
    };
    const own = list.find((el) => el.closest("#page") && inView(el));
    if (!own && inward && toMini()) return true;
    const first = own || list.find(inView) || list.find(visible);
    if (!first) return false;
    focusEl(first);
    return true;
  }
  if (cur.matches(".post") && (dir === "down" || dir === "up")) {
    const r = cur.getBoundingClientRect(), more = dir === "down" ? r.bottom - innerHeight + 40 : 40 - r.top;
    if (r.height > innerHeight - 80 && more > 8) {
      scrollBy({ top: Math.min(more, innerHeight * 0.6) * (dir === "down" ? 1 : -1), behavior: repeat ? "auto" : "smooth" });
      return true;
    }
  }
  const menu = $("#mguide"), inside = menu.contains(cur);
  if (inside && sideways) {
    if (dir === out || fromMenu()) return true;
  }
  const a = rectOf(cur), ac = mid(a), rows = !!cur.closest(".tvwide"), inRow = sideways && !inside && (rows || scope() === document);
  const found = [];
  for (const el of list) {
    if (el === cur || menu.contains(el) !== (inside && !sideways)) continue;
    const b = rectOf(el), bc = mid(b);
    if (!b.width || !b.height) continue;
    if (inside && sideways && (b.top < 0 || b.bottom > innerHeight)) continue;
    if (inRow && (b.bottom <= a.top + 4 || b.top >= a.bottom - 4)) continue;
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
    found.push([Math.max(0, along) * (rows ? 40 : 1) + across * (sideways ? 3 : 1.2), el]);
  }
  found.sort((x, y) => x[0] - y[0]);
  const best = (_a2 = found.find(([, el]) => visible(el))) == null ? void 0 : _a2[1];
  if (!best && dir === out && !inside && scope() === document && state.route !== "watch") {
    toMenu();
    return true;
  }
  if (!best && inward) return toMini();
  if (!best) return false;
  focusEl(best, repeat);
  return true;
}
function focusEl(el, repeat = false) {
  var _a2;
  el.focus({ preventScroll: true });
  if (el.closest("#mguide")) return;
  if (el.closest("#modal, #popup")) {
    boxOf(el).scrollIntoView({ block: "nearest", inline: "nearest" });
    return;
  }
  const behavior = repeat ? "auto" : "smooth";
  const r = rectOf(el);
  if (el.matches(".post") && r.height > innerHeight - 80) {
    scrollTo({ top: scrollY + r.top - 40, behavior });
    return;
  }
  const strip = el.closest(STRIPS), row = strip == null ? void 0 : strip.getBoundingClientRect();
  const aside = row && (r.left < row.left + 8 || r.right > row.right - 8), up = aboveMini(boxOf(el));
  if (up != null) {
    if (up) scrollTo({ top: scrollY + up, behavior });
    if (aside) strip.scrollBy({ left: r.left < row.left + 8 ? r.left - row.left - innerWidth / 80 : r.right - row.right + innerWidth / 80, behavior });
  } else if (r.top < 80 || r.bottom > innerHeight - 40 || aside) boxOf(el).scrollIntoView({ block: "center", inline: "nearest", behavior });
  const id = (_a2 = el.closest("[data-vid]")) == null ? void 0 : _a2.dataset.vid;
  if (id) prefetch(id);
}
function openPost(post) {
  var _a2;
  const to = $$(".card .th, .pc a[href]", post);
  if (to.length < 2) {
    (_a2 = to[0]) == null ? void 0 : _a2.click();
    return;
  }
  popup(
    post,
    to.map((a, i) => `<div class="mi" data-a="${i}">${icon(a.matches(".th") ? "play" : "link")}<span dir="auto">${esc((a.matches(".th") ? $(".t", a.closest(".card")).textContent : a.textContent).trim())}</span></div>`).join(""),
    (i) => to[i].click(),
    { align: "left" }
  );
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
  if (inMini()) {
    fromMini();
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
  if (state.route === "watch" && endBack()) return "ok";
  if ($(".sheet")) {
    $(".sheet button").click();
    return "ok";
  }
  if (state.route === "shorts" && $(".short-slide :focus:not(.ytp)")) {
    player.root.focus({ preventScroll: true });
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
  if (miniOpen()) {
    closeMini();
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
  videoMenu(card.querySelector(".th") || card, v, { home: ctx.ctx === "home", hist: ctx.ctx === "hist", pl: ctx.pl || null, cont: !!card.closest(".h2-ci") });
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
function shortsKey(dir, ok, repeat) {
  var _a2;
  const sheet = $(".sheet");
  if (sheet) {
    if (ok) {
      if (!repeat) sheet.querySelector("button").click();
    } else if (dir === "up" || dir === "down") sheet.querySelector(".sheet-body").scrollBy({ top: (dir === "up" ? -1 : 1) * innerHeight * 0.4, behavior: repeat ? "auto" : "smooth" });
    return true;
  }
  const cur = document.activeElement, menu = $("#mguide"), video = () => player.root.focus({ preventScroll: true });
  const [on, out] = document.documentElement.dir === "rtl" ? ["left", "right"] : ["right", "left"];
  if (menu.contains(cur)) {
    if (dir !== on) return false;
    video();
    return true;
  }
  const slide = player.root.closest(".short-slide");
  const bs = slide ? [...$$(".ss-act button", slide), ...$$(".ss-ch .subbtn, .ss-audio", slide)].filter(visible) : [], i = bs.indexOf(cur);
  if (i < 0) {
    if (ok) {
      if (!repeat) {
        if (player.autoMuted) player.unmute();
        else player.toggle();
      }
    } else if (dir === on) (bs[0] || player.root).focus({ preventScroll: true });
    else if (dir === out) toMenu();
    else if (!repeat) (_a2 = $(dir === "up" ? ".sv-nav .up" : ".sv-nav .down")) == null ? void 0 : _a2.click();
  } else if (ok) {
    if (!repeat) cur.click();
  } else if (dir === out) video();
  else if (dir !== on) bs[Math.max(0, Math.min(bs.length - 1, i + (dir === "down" ? 1 : -1)))].focus({ preventScroll: true });
  return true;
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
  new MutationObserver(() => document.body.classList.toggle("tvctl", player.root.classList.contains("ctl"))).observe(player.root, { attributes: true, attributeFilter: ["class"] });
  new MutationObserver(tvifyMenu).observe(player.root.querySelector(".ytp-menu"), { childList: true, attributes: true, attributeFilter: ["class"] });
  if (!settings.tvThemed) {
    settings.tvThemed = true;
    settings.theme = "dark";
  }
  if (!settings.theater) settings.theater = true;
  if (!settings.tvMini) {
    settings.tvMini = true;
    settings.miniplayer = true;
  }
  initTvMini(() => setFull(false));
  let press = null, drop = false;
  const letGo = () => {
    clearTimeout(press == null ? void 0 : press.t);
    press = null;
  };
  addEventListener("pointerdown", (e) => {
    var _a2, _b2;
    drop = false;
    letGo();
    const card = e.button === 0 && ((_b2 = (_a2 = e.target).closest) == null ? void 0 : _b2.call(_a2, ".card[data-vid]"));
    if (!card || card.closest(".ytp-end")) return;
    press = { x: e.clientX, y: e.clientY, t: setTimeout(() => {
      press = null;
      if (card.isConnected) drop = openCardMenu(card);
    }, 450) };
  }, true);
  addEventListener("pointerup", letGo, true);
  addEventListener("pointercancel", letGo, true);
  addEventListener("pointermove", (e) => {
    if (press && Math.hypot(e.clientX - press.x, e.clientY - press.y) > innerWidth / 40) letGo();
  }, true);
  addEventListener("dragstart", (e) => {
    var _a2, _b2;
    if ((_b2 = (_a2 = e.target).closest) == null ? void 0 : _b2.call(_a2, ".card")) e.preventDefault();
  }, true);
  addEventListener("click", (e) => {
    if (drop) {
      drop = false;
      e.preventDefault();
      e.stopImmediatePropagation();
    }
  }, true);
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
    var _a2, _b2, _c, _d, _e, _f, _g, _h, _i, _j, _k, _l, _m, _n, _o;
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
    if (inMini() && scope() === document && (arrows[k] || isConfirm || k === " ")) {
      e.preventDefault();
      e.stopImmediatePropagation();
      miniKey(arrows[k], !arrows[k], e.repeat);
      return;
    }
    const rtl = document.documentElement.dir === "rtl";
    const out = field && (field.matches("select") && (k === "ArrowLeft" || k === "ArrowRight") || typing && k === (rtl ? "ArrowRight" : "ArrowLeft") && !searchOpen() && !field.selectionStart && !field.selectionEnd);
    if (field && !out && (typing || field.matches("select, input[type=range]"))) {
      if (searchOpen()) return;
      if (k === "ArrowDown" || k === "ArrowUp") {
        e.preventDefault();
        e.stopImmediatePropagation();
        if (!detailsOpen() || !watchKey(e)) move(arrows[k], field, e.repeat);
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
      if (player.info && player.mode !== "mini") {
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
    if (state.route === "shorts" && !field && (arrows[k] || isConfirm) && !((_g = $("#modal")) == null ? void 0 : _g.classList.contains("show")) && !((_h = $("#popup")) == null ? void 0 : _h.classList.contains("show")) && !player.menuOpen && shortsKey(arrows[k], isConfirm, e.repeat)) {
      e.preventDefault();
      e.stopImmediatePropagation();
      return;
    }
    if (state.route === "watch" && document.body.classList.contains("tvfull") && !detailsOpen() && player.info && !player.root.contains(document.activeElement) && !((_i = $("#modal")) == null ? void 0 : _i.classList.contains("show")) && !((_j = $("#popup")) == null ? void 0 : _j.classList.contains("show"))) {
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
      if (!move(arrows[k], null, e.repeat) && k === "ArrowUp") {
        scrollTo({ top: 0, behavior: e.repeat ? "auto" : "smooth" });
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
    if (isConfirm && !((_k = $("#modal")) == null ? void 0 : _k.classList.contains("show")) && !((_l = $("#popup")) == null ? void 0 : _l.classList.contains("show")) && !document.body.classList.contains("tvfull") && ((_m = t == null ? void 0 : t.matches) == null ? void 0 : _m.call(t, ".card[data-vid] .th"))) {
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
    if (isConfirm && !e.repeat && ((_n = t == null ? void 0 : t.matches) == null ? void 0 : _n.call(t, ".post"))) {
      e.preventDefault();
      e.stopImmediatePropagation();
      openPost(t);
      return;
    }
    if (isConfirm && !e.repeat && ((_o = t == null ? void 0 : t.matches) == null ? void 0 : _o.call(t, "[data-tvfocus], input[type=checkbox], input[type=radio]"))) {
      e.preventDefault();
      t.click();
    }
  }, true);
  player.fullscreen = () => setFull(true);
  document.addEventListener("click", (e) => {
    var _a2, _b2, _c;
    const a = (_b2 = (_a2 = e.target).closest) == null ? void 0 : _b2.call(_a2, 'a[href^="/watch"]');
    if (!a) return;
    if (player.mode === "mini" && new URL(a.href).searchParams.get("v") !== ((_c = player.info) == null ? void 0 : _c.videoId)) {
      if (settings.miniStay) return;
      closeMini();
    }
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
  const left = /* @__PURE__ */ new Map(), same = (a) => {
    var _a2;
    return (a.closest(".h2-ci") ? "half " : "") + ((_a2 = a.getAttribute("href")) == null ? void 0 : _a2.replace(/&t=\d+$/, ""));
  };
  let landT = 0;
  addEventListener("focusin", (e) => {
    var _a2, _b2, _c;
    const a = (_b2 = (_a2 = e.target).closest) == null ? void 0 : _b2.call(_a2, "#page a[href]"), k = (_c = history.state) == null ? void 0 : _c.k;
    if (a && k) left.set(k, same(a));
  });
  addEventListener("routed", () => {
    var _a2;
    const key = (_a2 = history.state) == null ? void 0 : _a2.k, was = left.get(key);
    if (state.route !== "watch") setFull(false);
    if (state.route === "watch") {
      setFull(true);
      player.root.focus({ preventScroll: true });
    }
    clearTimeout(landT);
    const none = () => {
      const a = document.activeElement;
      return !a || a === document.body || !!a.closest(".ytp");
    };
    const land = (tries) => {
      if (state.route === "watch" || state.route === "shorts") {
        player.root.focus({ preventScroll: true });
        return;
      }
      if (searchOpen() || scope() !== document) return;
      const list = candidates().filter((el) => el.closest("#page")), whole = tries > 8 || /^(you|settings|channels|music)$/.test(state.route);
      const first = list.find((el) => el.matches(".again")) || (whole ? list.find((el) => !el.matches(".clear, .shreset, .del, .logout")) : list.find((el) => el.closest(".card, .post")));
      if (none()) {
        if (first) focusEl(first, !!was);
        else if (tries > 8) toMenu();
        else {
          landT = setTimeout(land, 300, tries + 1);
          return;
        }
      }
      if (!was) return;
      const at = document.activeElement;
      const back2 = (n) => {
        var _a3;
        if (((_a3 = history.state) == null ? void 0 : _a3.k) !== key || document.activeElement !== at && !none()) return;
        const on2 = (k) => candidates().find((x) => x.closest("#page") && same(x) === k), el = on2(was) || was.startsWith("half ") && on2(was.slice(5));
        if (el) return focusEl(el, true);
        const y = JSON.parse(sessionStorage.getItem("yt.scroll") || "{}")[key] || 0;
        if (n) {
          if (y > scrollY) scrollTo(0, y);
          setTimeout(back2, 300, n - 1);
        } else if (!none()) focusEl(document.activeElement);
      };
      back2(10);
    };
    landT = setTimeout(land, 350, 0);
  });
  if (!local.get("tvHold", false)) addEventListener("focusin", function hint(e) {
    var _a2, _b2;
    if (!((_b2 = (_a2 = e.target).matches) == null ? void 0 : _b2.call(_a2, "#page .card[data-vid] .th"))) return;
    removeEventListener("focusin", hint);
    setTimeout(() => {
      if (state.route === "watch" || state.route === "shorts" || scope() !== document) {
        addEventListener("focusin", hint);
        return;
      }
      local.set("tvHold", true);
      toast($t("동영상에서 확인을 길게 누르면 메뉴가 열려요"), null, null, 7e3);
    }, 6e3);
  });
  if (local.get("tvKeys", false)) return;
  local.set("tvKeys", true);
  toast($t("TV 모드: 방향키로 이동 · 확인으로 선택 · 뒤로로 돌아가기"), null, null, 5e3);
}
export {
  initTV,
  isTV
};
