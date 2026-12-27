var _a, _b;
import { $t } from "./i18n.js";
import { $, $$, esc, settings, toast, icon, local } from "./util.js";
import { initTvHome, toRail, fromRail, searchOpen, closeSearch } from "./tvhome.js";
import { whoOpen, whoBack } from "./people.js";
import { initTvWatch, watchKey, inTvBar, hideBar, scrubEnd, endBack, detailsOpen, closeDetails } from "./tvwatch.js";
import { player, state, prefetch, closePopup, popup, known, videoMenu } from "./core.js";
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
    if (root === document && el.closest("#guide, #modal, #popup, #mast, .ytp")) return false;
    if (root === document && el.closest(".post")) return el.matches(".post");
    if (el.matches(".h2-c-x")) return false;
    const card = el.closest(".card");
    return !card || card.classList.contains("chan") || el.matches(".th");
  });
}
const candidates = () => reachable().filter(visible);
const mid = (r) => ({ x: r.left + r.width / 2, y: r.top + r.height / 2 });
function move(dir, from, repeat = false) {
  var _a2;
  const list = reachable();
  const cur = from || document.activeElement;
  if (!cur || cur === document.body || !list.includes(cur)) {
    const inView = (el) => {
      const r = rectOf(el);
      return r.top >= 0 && r.bottom <= innerHeight && visible(el);
    };
    const first = list.find((el) => el.closest("#page") && inView(el)) || list.find(inView) || list.find(visible);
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
  const rail = $("#mguide"), inside = rail.contains(cur), side = document.documentElement.dir === "rtl" ? ["right", "left"] : ["left", "right"];
  if (inside && dir === side[0]) return true;
  if (inside && dir === side[1] && fromRail()) return true;
  const a = rectOf(cur), ac = mid(a);
  const row = (dir === "left" || dir === "right") && !inside && scope() === document;
  const rows = !!cur.closest(".tvwide");
  const found = [];
  for (const el of list) {
    if (el === cur || rail.contains(el) !== (inside && dir !== side[1])) continue;
    const b = rectOf(el), bc = mid(b);
    if (!b.width || !b.height) continue;
    if (row && (b.bottom <= a.top + 4 || b.top >= a.bottom - 4)) continue;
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
    if (inside && dir === side[1] && (b.top < 0 || b.bottom > innerHeight)) continue;
    if (rows) along *= 40;
    if (rows && (dir === "left" || dir === "right") && (b.bottom <= a.top + 4 || b.top >= a.bottom - 4)) continue;
    found.push([Math.max(0, along) + across * (dir === "left" || dir === "right" ? 3 : 1.2), el]);
  }
  found.sort((x, y) => x[0] - y[0]);
  const best = (_a2 = found.find(([, el]) => visible(el))) == null ? void 0 : _a2[1];
  if (best) {
    focusEl(best, repeat);
    return true;
  }
  if (dir === side[0] && !inside && scope() === document && state.route !== "watch") {
    toRail();
    return true;
  }
  return false;
}
function focusEl(el, repeat = false) {
  var _a2;
  el.focus({ preventScroll: true });
  const r = rectOf(el), strip = el.closest(".hrow, .chips, .sub-strip, .shorts-row, .m-hrow, .h2-cont-row"), s = strip && strip.getBoundingClientRect();
  if (el.closest("#modal, #popup")) {
    el.scrollIntoView({ block: "nearest", inline: "nearest" });
    return;
  }
  if (el.matches(".post") && r.height > innerHeight - 80) {
    scrollTo({ top: scrollY + r.top - 40, behavior: repeat ? "auto" : "smooth" });
    return;
  }
  if (r.top < 80 || r.bottom > innerHeight - 40 || s && (r.left < s.left + 8 || r.right > s.right - 8)) boxOf(el).scrollIntoView({ block: "center", inline: "nearest", behavior: repeat ? "auto" : "smooth" });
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
  if (whoOpen()) return whoBack();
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
  if (detailsOpen()) {
    closeDetails();
    return "ok";
  }
  if (player.root.querySelector(".ytp-menu.show") && player.mode !== "shorts") {
    player.closeMenu();
    player.showCtl();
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
  const cur = document.activeElement, rail = $("#mguide"), rtl = document.documentElement.dir === "rtl", video = () => player.root.focus({ preventScroll: true });
  if (rail.contains(cur)) {
    if (dir !== (rtl ? "left" : "right")) return false;
    video();
    return true;
  }
  const slide = player.root.closest(".short-slide"), bs = slide ? [...$$(".ss-act button", slide), ...$$(".ss-ch .subbtn, .ss-audio", slide)].filter(visible) : [], i = bs.indexOf(cur);
  if (i < 0) {
    if (ok) {
      if (!repeat) {
        if (player.autoMuted) player.unmute();
        else player.toggle();
      }
    } else if (dir === "right") (bs[0] || player.root).focus({ preventScroll: true });
    else if (dir === "left") toRail();
    else if (!repeat) (_a2 = $(dir === "up" ? ".sv-nav .up" : ".sv-nav .down")) == null ? void 0 : _a2.click();
  } else if (ok) {
    if (!repeat) cur.click();
  } else if (dir === "left") video();
  else if (dir !== "right") bs[Math.max(0, Math.min(bs.length - 1, i + (dir === "down" ? 1 : -1)))].focus({ preventScroll: true });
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
  const shown = () => setTimeout(() => document.documentElement.classList.remove("tv-wait"), 0);
  let css = $("#tvcss");
  if (on && !css) {
    css = document.createElement("link");
    css.id = "tvcss";
    css.rel = "stylesheet";
    css.href = "/y/tv.css";
    document.head.append(css);
  }
  if (!on) css == null ? void 0 : css.remove();
  if (on && !css.sheet) css.onload = css.onerror = shown;
  else shown();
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
  if (settings.miniplayer) settings.miniplayer = false;
  let press = null, drop = false;
  addEventListener("pointerdown", (e) => {
    var _a2, _b2;
    drop = false;
    clearTimeout(press == null ? void 0 : press.t);
    press = null;
    const card = e.button === 0 && ((_b2 = (_a2 = e.target).closest) == null ? void 0 : _b2.call(_a2, ".card[data-vid]"));
    if (!card || card.closest(".ytp-end")) return;
    press = { x: e.clientX, y: e.clientY, t: setTimeout(() => {
      press = null;
      if (card.isConnected) drop = openCardMenu(card);
    }, 450) };
  }, true);
  const letGo = () => {
    clearTimeout(press == null ? void 0 : press.t);
    press = null;
  };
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
    if (whoOpen()) return;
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
    const out = field && (field.matches("select") && (k === "ArrowLeft" || k === "ArrowRight") || typing && k === "ArrowLeft" && !searchOpen() && !field.selectionStart && !field.selectionEnd);
    if (field && !out && (typing || field.matches("select, input[type=range]"))) {
      if (searchOpen()) return;
      if (k === "ArrowDown" || k === "ArrowUp") {
        e.preventDefault();
        e.stopImmediatePropagation();
        if (!detailsOpen() || !watchKey(e)) move(arrows[k], field);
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
    if (state.route === "watch" && document.body.classList.contains("tvfull") && !((_e = $("#modal")) == null ? void 0 : _e.classList.contains("show")) && !((_f = $("#popup")) == null ? void 0 : _f.classList.contains("show")) && !player.root.querySelector(".ytp-menu.show") && watchKey(e)) {
      e.preventDefault();
      e.stopImmediatePropagation();
      return;
    }
    if (state.route === "shorts" && !field && (arrows[k] || isConfirm) && !((_g = $("#modal")) == null ? void 0 : _g.classList.contains("show")) && !((_h = $("#popup")) == null ? void 0 : _h.classList.contains("show")) && shortsKey(arrows[k], isConfirm, e.repeat)) {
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
    if (isConfirm && ((_n = t == null ? void 0 : t.matches) == null ? void 0 : _n.call(t, ".post"))) {
      e.preventDefault();
      if (!e.repeat) openPost(t);
      return;
    }
    if (isConfirm && !e.repeat && ((_o = t == null ? void 0 : t.matches) == null ? void 0 : _o.call(t, "[data-tvfocus], input[type=checkbox], input[type=radio]"))) {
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
  const left = /* @__PURE__ */ new Map(), same = (a) => {
    var _a2;
    return (_a2 = a.getAttribute("href")) == null ? void 0 : _a2.replace(/&t=\d+$/, "");
  };
  addEventListener("focusin", (e) => {
    var _a2, _b2, _c;
    const a = (_b2 = (_a2 = e.target).closest) == null ? void 0 : _b2.call(_a2, "#page a[href]"), k = (_c = history.state) == null ? void 0 : _c.k;
    if (a && k) left.set(k, same(a));
  });
  addEventListener("routed", () => {
    var _a2;
    const key = (_a2 = history.state) == null ? void 0 : _a2.k, was = left.get(key);
    state.leftAt = was;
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
        const el = candidates().find((x) => x.closest("#page") && same(x) === was);
        if (el) focusEl(el);
        else if (n) setTimeout(back2, 300, n - 1);
      };
      back2(10);
    }, 350);
  });
  if (!local.get("tvHold", false)) addEventListener("focusin", function hint(e) {
    var _a2, _b2;
    if (!((_b2 = (_a2 = e.target).matches) == null ? void 0 : _b2.call(_a2, "#page .card[data-vid] .th")) || whoOpen()) return;
    removeEventListener("focusin", hint);
    setTimeout(() => {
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
