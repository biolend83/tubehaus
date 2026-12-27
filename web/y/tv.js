// TV mode: use it with nothing but an Android TV remote (arrows, OK, back)
// Arrows = move to the nearest item (spatial navigation), OK = click, Back = previous screen.
// On the watch page the player fills the screen: left/right = 10 s, OK = play/pause, down = into the control bar.
import { $t } from "./i18n.js";
import { $, $$, esc, settings, toast, icon, local } from "./util.js";
import { initTvHome, toRail, fromRail, searchOpen, closeSearch } from "./tvhome.js";
import { whoOpen, whoBack } from "./people.js";
import { initTvWatch, watchKey, inTvBar, hideBar, scrubEnd, endBack, detailsOpen, closeDetails } from "./tvwatch.js";
import { player, state, prefetch, closePopup, popup, known, videoMenu } from "./core.js";

const UA = navigator.userAgent;
export function isTV() {
  const s = settings.tv || "auto";
  if (s === "on") return true;
  if (s === "off") return false;
  if (/TubeHausTV|HomeTubeTV|Android TV|GoogleTV|Google TV|AFT[A-Z]|BRAVIA|SMART-TV|SmartTV|HbbTV|Tizen|Web0S|webOS|TV Bro|Puffin.*TV|CrKey|AndroidTV/i.test(UA)) return true;
  // a large-screen Android with neither touch nor mouse = a TV
  return /Android/i.test(UA) && !/Mobile/i.test(UA) && matchMedia("(pointer: none)").matches && screen.width >= 960;
}

// fields where the arrow keys belong to the field: text boxes (caret). Drop-downs and sliders keep left/right too.
const TEXTY = "input:not([type=checkbox]):not([type=radio]):not([type=range]):not([type=button]):not([type=submit]):not([type=reset]):not([type=file]):not([type=color]):not([type=image]), textarea";
const FOCUSABLE = 'a[href], button:not([disabled]), input:not([type=hidden]), select, [data-tvfocus]';
function visible(el) {
  const box = boxOf(el);
  if (box !== el) return visible(box);
  const r = el.getBoundingClientRect();
  if (r.width < 4 || r.height < 4) return false;
  const cs = getComputedStyle(el);
  return cs.visibility !== "hidden" && cs.display !== "none" && cs.opacity !== "0";
}
// a tick-box drawn by its <label> (the input itself is invisible): the label is what the eye and the remote see
function boxOf(el) {
  if (el.matches?.("input[type=checkbox], input[type=radio]")) {
    const r = el.getBoundingClientRect();
    const cs = getComputedStyle(el);
    if (r.width < 4 || r.height < 4 || cs.opacity === "0") return el.closest("label") || el;
  }
  return el;
}
const rectOf = (el) => boxOf(el).getBoundingClientRect();
function scope() {
  // stay inside an open dialog, popup or menu
  if ($("#modal")?.classList.contains("show")) return $("#modal");
  if ($("#popup")?.classList.contains("show")) return $("#popup");
  if (document.body.classList.contains("guide-open")) return $("#guide");
  const pm = player.root.querySelector(".ytp-menu.show");
  if (pm) return pm;
  return document;
}
// everything the arrows could reach; whether it can really be seen is asked later, only of the ones that would be
// chosen (visible() is the expensive part, and a long list has hundreds)
function reachable() {
  const root = scope();
  return $$(FOCUSABLE, root).filter((el) => {
    if (root === document && el.closest("#guide, #modal, #popup, #mast, .ytp")) return false;   // the player has its own keys
    // one stop per card, on the thumbnail (stopping on title and channel links too means far too many presses)
    // a post of a channel is one stop too; OK opens what it links to (openPost)
    if (root === document && el.closest(".post")) return el.matches(".post");
    if (el.matches(".h2-c-x")) return false;      // for the pointer; with the arrows it is in the menu (OK held)
    const card = el.closest(".card");
    return !card || card.classList.contains("chan") || el.matches(".th");
  });
}
const candidates = () => reachable().filter(visible);
const mid = (r) => ({ x: r.left + r.width / 2, y: r.top + r.height / 2 });
function move(dir, from, repeat = false) {
  const list = reachable();
  // "from": the element the key was pressed in (text box, drop-down), so the search starts there
  const cur = from || document.activeElement;
  if (!cur || cur === document.body || !list.includes(cur)) {
    const inView = (el) => { const r = rectOf(el); return r.top >= 0 && r.bottom <= innerHeight && visible(el); };
    // nothing focused yet: start in the page itself (settings, lists), not on the rail
    const first = list.find((el) => el.closest("#page") && inView(el)) || list.find(inView) || list.find(visible);
    if (!first) return false;
    focusEl(first);
    return true;
  }
  // a post higher than the screen: first through it, then on to the next one
  if (cur.matches(".post") && (dir === "down" || dir === "up")) {
    const r = cur.getBoundingClientRect(), more = dir === "down" ? r.bottom - innerHeight + 40 : 40 - r.top;
    if (r.height > innerHeight - 80 && more > 8) {
      scrollBy({ top: Math.min(more, innerHeight * .6) * (dir === "down" ? 1 : -1), behavior: repeat ? "auto" : "smooth" });
      return true;
    }
  }
  // the rail at the side is a place of its own: up and down stay in it, right goes back into the page
  const rail = $("#mguide"), inside = rail.contains(cur), side = document.documentElement.dir === "rtl" ? ["right", "left"] : ["left", "right"];
  if (inside && dir === side[0]) return true;
  if (inside && dir === side[1] && fromRail()) return true;
  const a = rectOf(cur), ac = mid(a);
  // left and right mean the same row, on every page (what is beside nothing leads into the rail, below)
  const row = (dir === "left" || dir === "right") && !inside && scope() === document;
  const rows = !!cur.closest(".tvwide");
  const found = [];
  for (const el of list) {
    if (el === cur || rail.contains(el) !== (inside && dir !== side[1])) continue;
    const b = rectOf(el), bc = mid(b);
    if (!b.width || !b.height) continue;
    if (row && (b.bottom <= a.top + 4 || b.top >= a.bottom - 4)) continue;
    let along, across;
    if (dir === "right") { if (b.left < a.right - 8) continue; along = b.left - a.right; across = Math.abs(bc.y - ac.y); }
    else if (dir === "left") { if (b.right > a.left + 8) continue; along = a.left - b.right; across = Math.abs(bc.y - ac.y); }
    else if (dir === "down") { if (b.top < a.bottom - 8) continue; along = b.top - a.bottom; across = Math.abs(bc.x - ac.x); }
    else { if (b.bottom > a.top + 8) continue; along = a.top - b.bottom; across = Math.abs(bc.x - ac.x); }
    // out of the rail: the first thing beside it that is on the screen
    if (inside && dir === side[1] && (b.top < 0 || b.bottom > innerHeight)) continue;
    // strongly prefer items in the same row / column
    // in a dialog of rows (the filters) up and down never leave one out, left and right stay in theirs
    if (rows) along *= 40;
    if (rows && (dir === "left" || dir === "right") && (b.bottom <= a.top + 4 || b.top >= a.bottom - 4)) continue;
    found.push([Math.max(0, along) + across * (dir === "left" || dir === "right" ? 3 : 1.2), el]);
  }
  found.sort((x, y) => x[0] - y[0]);
  const best = found.find(([, el]) => visible(el))?.[1];
  if (best) { focusEl(best, repeat); return true; }
  if (dir === side[0] && !inside && scope() === document && state.route !== "watch") { toRail(); return true; }
  return false;
}
function focusEl(el, repeat = false) {
  el.focus({ preventScroll: true });
  const r = rectOf(el), strip = el.closest(".hrow, .chips, .sub-strip, .shorts-row, .m-hrow, .h2-cont-row"), s = strip && strip.getBoundingClientRect();
  // in a dialog or a menu that scrolls by itself
  if (el.closest("#modal, #popup")) { el.scrollIntoView({ block: "nearest", inline: "nearest" }); return; }
  if (el.matches(".post") && r.height > innerHeight - 80) { scrollTo({ top: scrollY + r.top - 40, behavior: repeat ? "auto" : "smooth" }); return; }
  // scroll it to about the middle (so the header does not cover it)
  // (held down it jumps: an animation started anew at every step only stutters)
  if (r.top < 80 || r.bottom > innerHeight - 40 || (s && (r.left < s.left + 8 || r.right > s.right - 8))) boxOf(el).scrollIntoView({ block: "center", inline: "nearest", behavior: repeat ? "auto" : "smooth" });
  const id = el.closest("[data-vid]")?.dataset.vid;
  if (id) prefetch(id);
}

// OK on a post: its video or its link; with several of them a menu to choose from
function openPost(post) {
  const to = $$(".card .th, .pc a[href]", post);
  if (to.length < 2) { to[0]?.click(); return; }
  popup(post, to.map((a, i) => `<div class="mi" data-a="${i}">${icon(a.matches(".th") ? "play" : "link")}<span dir="auto">${esc((a.matches(".th") ? $(".t", a.closest(".card")).textContent : a.textContent).trim())}</span></div>`).join(""),
    (i) => to[i].click(), { align: "left" });
}

// close the top layer first; with nothing left to close go back. On the first screen return "exit" (the TV app quits)
function back() {
  if (whoOpen()) return whoBack();
  if (searchOpen()) { closeSearch(); return "ok"; }
  if ($("#modal")?.classList.contains("show")) { const m = $("#modal"); if (m.dismiss) m.dismiss(); else { m.className = ""; m.innerHTML = ""; } return "ok"; }
  if ($("#popup")?.classList.contains("show")) { closePopup(true); return "ok"; }
  if (detailsOpen()) { closeDetails(); return "ok"; }
  if (player.root.querySelector(".ytp-menu.show") && player.mode !== "shorts") { player.closeMenu(); player.showCtl(); return "ok"; }
  if (state.route === "watch" && endBack()) return "ok";
  if ($(".sheet")) { $(".sheet button").click(); return "ok"; }
  if (state.route === "shorts" && $(".short-slide :focus:not(.ytp)")) { player.root.focus({ preventScroll: true }); return "ok"; }
  if (inTvBar()) { if (!scrubEnd(false)) hideBar(); return "ok"; }
  if (player.root.querySelector(".ytp-menu.show")) { player.closeMenu(); (player.root.querySelector(".b-set") || player.root).focus(); stayCtl(); return "ok"; }
  if (inBar()) { player.root.focus(); player.autoHide(); return "ok"; }
  if (document.body.classList.contains("guide-open")) { document.body.classList.remove("guide-open"); return "ok"; }
  if (document.fullscreenElement) { document.exitFullscreen(); return "ok"; }
  if (history.state?.k && history.state.k !== "first") { history.back(); return "ok"; }
  return "exit";
}
function openCardMenu(el) {
  const card = el?.closest?.(".card[data-vid]");
  if (!card) return false;
  const v = known.get(card.dataset.vid);
  if (!v) return false;
  const ctx = card.closest("[data-ctx]")?.dataset || {};
  videoMenu(card.querySelector(".th") || card, v, { home: ctx.ctx === "home", hist: ctx.ctx === "hist", pl: ctx.pl || null, cont: !!card.closest(".h2-ci") });
  return true;
}
// the TubeHaus TV app (Android) calls this when the remote's Back is pressed
window.__tvBack = back;

// Samsung (Tizen) and LG (webOS) TV apps: the media keys reach a page only once asked for, and Back on
// the first screen closes the app
try { window.tizen?.tvinputdevice?.registerKeyBatch(["MediaPlayPause", "MediaPlay", "MediaPause", "MediaFastForward", "MediaRewind"]); } catch { }
function tvExit() {
  try { window.tizen.application.getCurrentApplication().exit(); return; } catch { }
  if (window.webOSSystem || window.PalmSystem) { try { window.close(); } catch { } return; }
  // a plain browser driven by a remote (#421): close the tab where the browser lets a page do it (Firefox with
  // dom.allow_scripts_to_close_windows on, a kiosk or a tab a script opened); else leave for the page before TubeHaus
  try { window.close(); } catch { }
  setTimeout(() => { if (!document.hidden && history.length > 1) history.go(-(history.length - 1)); }, 200);
}

// ---- player control bar (settings, captions, fullscreen …): enter with down, pick with left/right, press with OK
const bar = () => player.root.querySelector(".ytp-bar");
const inBar = () => !!bar()?.contains(document.activeElement);
const barButtons = () => [...bar().querySelectorAll("button")].filter(visible);
// the bar stays while the remote is on it, and goes a few seconds after the last key: it used to stay over the video for
// good, since a button kept the focus (#723)
let restT = 0;
function stayCtl() {
  player.showCtl(true);
  clearTimeout(restT);
  restT = setTimeout(() => {
    if (!inBar() || player.video.paused) return;   // left already, or paused: playing on arms the bar's own timer
    if (player.menuOpen || player.scrubbing) return stayCtl();
    player.root.focus({ preventScroll: true });
    player.hideCtl();
  }, 6000);
}
function focusBar() {
  stayCtl();
  const bs = barButtons();
  const b = bs.find((x) => x.matches(".b-set")) || bs[0];
  if (b) b.focus({ preventScroll: true });
}
function leaveBarDown() {
  // leaving fullscreen: go to the video info below
  if (document.body.classList.contains("tvfull")) setFull(false);
  player.autoHide();
  setTimeout(() => {
    const below = candidates().filter((el) => el.getBoundingClientRect().top > player.root.getBoundingClientRect().bottom - 8)[0];
    if (below) focusEl(below); else player.root.focus();
  }, 50);
}
// "fullscreen" on a TV = the player fills the page (real fullscreen can cut off remote input inside the TV app)
function setFull(on) {
  document.body.classList.toggle("tvfull", on);
  player.root.classList.toggle("fs", on);
  const b = player.root.querySelector(".b-fs");
  if (b) b.innerHTML = icon(on ? "fsx" : "fs");
}
function tvifyMenu() {
  const m = player.root.querySelector(".ytp-menu");
  if (!m || !m.classList.contains("show")) return;
  $$("[data-a]", m).forEach((x) => { x.tabIndex = 0; x.dataset.tvfocus = ""; });
  const f = m.querySelector(".sel[data-a]") || m.querySelector("[data-a]");
  if (f && !m.contains(document.activeElement)) f.focus();
}
function playerKey(e) {
  const k = e.key;
  if (k === "Enter" || k === " ") { if (player.autoMuted) player.unmute(); else player.toggle(); return true; }
  if (k === "ArrowRight") { player.seek(10, true); player.seekFx(1, 10); return true; }
  if (k === "ArrowLeft") { player.seek(-10, true); player.seekFx(-1, 10); return true; }
  if (k === "ArrowUp") { player.showCtl(true); player.openMenu("main"); return true; }   // straight to the settings (quality, captions, speed)
  if (k === "ArrowDown") { focusBar(); return true; }         // into the control bar
  return false;
}

// ---- Shorts: up and down is the next Short, right goes to its buttons, left to the rail
function shortsKey(dir, ok, repeat) {
  const sheet = $(".sheet");                             // the comments
  if (sheet) {
    if (ok) { if (!repeat) sheet.querySelector("button").click(); }
    else if (dir === "up" || dir === "down") sheet.querySelector(".sheet-body").scrollBy({ top: (dir === "up" ? -1 : 1) * innerHeight * .4, behavior: repeat ? "auto" : "smooth" });
    return true;
  }
  const cur = document.activeElement, rail = $("#mguide"), rtl = document.documentElement.dir === "rtl", video = () => player.root.focus({ preventScroll: true });
  if (rail.contains(cur)) { if (dir !== (rtl ? "left" : "right")) return false; video(); return true; }
  const slide = player.root.closest(".short-slide"), bs = slide ? [...$$(".ss-act button", slide), ...$$(".ss-ch .subbtn, .ss-audio", slide)].filter(visible) : [], i = bs.indexOf(cur);
  if (i < 0) {
    if (ok) { if (!repeat) { if (player.autoMuted) player.unmute(); else player.toggle(); } }
    else if (dir === "right") (bs[0] || player.root).focus({ preventScroll: true });
    else if (dir === "left") toRail();
    else if (!repeat) $(dir === "up" ? ".sv-nav .up" : ".sv-nav .down")?.click();
  } else if (ok) { if (!repeat) cur.click(); }
  else if (dir === "left") video();
  else if (dir !== "right") bs[Math.max(0, Math.min(bs.length - 1, i + (dir === "down" ? 1 : -1)))].focus({ preventScroll: true });
  return true;
}

export function initTV() {
  const on = isTV();
  document.documentElement.classList.toggle("tv", on);
  try { if (on) localStorage.setItem("yt.isTV", "1"); else localStorage.removeItem("yt.isTV"); } catch { }
  // index.html hides the page until the TV's rail is there: shown when this start-up step is through, whatever happens in it
  const shown = () => setTimeout(() => document.documentElement.classList.remove("tv-wait"), 0);
  let css = $("#tvcss");
  if (on && !css) {                                      // the first time on this TV: index.html did not know yet
    css = document.createElement("link");
    css.id = "tvcss"; css.rel = "stylesheet"; css.href = "/y/tv.css";
    document.head.append(css);
  }
  if (!on) css?.remove();
  if (on && !css.sheet) css.onload = css.onerror = shown; else shown();
  if (!on) return;
  // LG's Magic Remote: webOS hands its wheel to the page but doesn't scroll by itself (#578); every other TV does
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
  // short messages make room for the player's bar (tv.css)
  new MutationObserver(() => document.body.classList.toggle("tvctl", player.root.classList.contains("ctl"))).observe(player.root, { attributes: true, attributeFilter: ["class"] });
  // make the items of the player's settings menu reachable by remote whenever it opens or changes
  new MutationObserver(tvifyMenu).observe(player.root.querySelector(".ytp-menu"), { childList: true, attributes: true, attributeFilter: ["class"] });
  // TVs default to the dark theme (once; after that the setting wins)
  if (!settings.tvThemed) { settings.tvThemed = true; settings.theme = "dark"; }
  // theater mode, large
  if (!settings.theater) settings.theater = true;
  // back to the lists stops the video (no small corner player on a TV)
  if (settings.miniplayer) settings.miniplayer = false;

  // the pointer of an LG remote: held on a video, it opens the menu as a held OK does; letting go then opens nothing
  let press = null, drop = false;
  addEventListener("pointerdown", (e) => {
    drop = false;
    clearTimeout(press?.t);
    press = null;
    const card = e.button === 0 && e.target.closest?.(".card[data-vid]");
    if (!card || card.closest(".ytp-end")) return;
    press = { x: e.clientX, y: e.clientY, t: setTimeout(() => { press = null; if (card.isConnected) drop = openCardMenu(card); }, 450) };
  }, true);
  const letGo = () => { clearTimeout(press?.t); press = null; };
  addEventListener("pointerup", letGo, true);
  addEventListener("pointercancel", letGo, true);
  // a hand is never still, but moving on is not holding (nor dragging the picture away)
  addEventListener("pointermove", (e) => { if (press && Math.hypot(e.clientX - press.x, e.clientY - press.y) > innerWidth / 40) letGo(); }, true);
  addEventListener("dragstart", (e) => { if (e.target.closest?.(".card")) e.preventDefault(); }, true);
  addEventListener("click", (e) => { if (drop) { drop = false; e.preventDefault(); e.stopImmediatePropagation(); } }, true);
  let holdTimer = 0, holdEl = null, holdOpened = false;
  const clearHold = () => { clearTimeout(holdTimer); holdTimer = 0; holdEl = null; holdOpened = false; };
  addEventListener("blur", (e) => { if (e.target === window || !holdOpened) clearHold(); }, true);

  addEventListener("keyup", (e) => {
    const k = e.key;
    if (k !== "Enter" && k !== "Accept" && k !== "Select") return;
    if (!holdEl && !holdOpened) return;
    const t = holdEl, opened = holdOpened;
    clearHold();
    e.preventDefault(); e.stopImmediatePropagation();
    if (!opened && t && document.activeElement === t && !$("#modal")?.classList.contains("show") && !$("#popup")?.classList.contains("show")) t.click();
  }, true);

  addEventListener("keydown", (e) => {
    const k = e.key;
    const isConfirm = k === "Enter" || k === "Accept" || k === "Select";
    if (!isConfirm) clearHold();
    const field = e.target.closest?.("input,textarea,select");
    const typing = !!field && field.matches(TEXTY);
    // Back button (remotes deliver Back differently per browser; Samsung Tizen sends key code 10009, LG webOS 461)
    if (k === "GoBack" || k === "BrowserBack" || k === "XF86Back" || k === "Escape" || (k === "Backspace" && !typing) || e.keyCode === 10009 || e.keyCode === 461) {
      e.preventDefault(); e.stopImmediatePropagation();
      // nothing left to go back to: close the Samsung / LG TV app (the Android TV app asks __tvBack itself)
      if (back() === "exit") tvExit();
      return;
    }
    if (whoOpen()) return;         // "Who's watching?" has its own keys (people.js)
    // media keys
    // Samsung and LG remotes give their media keys as key codes
    const byCode = { 415: "MediaPlay", 19: "MediaPause", 10252: "MediaPlayPause", 417: "MediaFastForward", 412: "MediaRewind" }[e.keyCode];
    const mk = byCode || k;
    const media = { MediaPlayPause: () => player.toggle(), MediaPlay: () => player.play(), MediaPause: () => player.video.pause(),
      MediaFastForward: () => player.seek(10, true), MediaRewind: () => player.seek(-10, true),
      MediaTrackNext: () => player.on.next?.(), MediaTrackPrevious: () => player.on.prev?.() }[mk];
    if (media && player.info) { e.preventDefault(); e.stopImmediatePropagation(); media(); return; }

    const arrows = { ArrowUp: "up", ArrowDown: "down", ArrowLeft: "left", ArrowRight: "right" };
    // a drop-down opens with OK; at the start of a text, left goes on to what is beside the box
    const out = field && ((field.matches("select") && (k === "ArrowLeft" || k === "ArrowRight")) || (typing && k === "ArrowLeft" && !searchOpen() && !field.selectionStart && !field.selectionEnd));
    if (field && !out && (typing || field.matches("select, input[type=range]"))) {
      // text box, drop-down, slider: left/right stay with the field (caret, value); up/down walk on from this very field
      if (searchOpen()) return;          // the box walks through its suggestions itself (main.js)
      if (k === "ArrowDown" || k === "ArrowUp") { e.preventDefault(); e.stopImmediatePropagation(); if (!detailsOpen() || !watchKey(e)) move(arrows[k], field); }
      return;
    }
    // channel up/down (LG remote) and page up/down scroll a long page such as the settings
    if (k === "PageDown" || k === "PageUp" || e.keyCode === 427 || e.keyCode === 428) {
      if (state.route !== "watch" && !document.body.classList.contains("tvfull")) {
        e.preventDefault(); e.stopImmediatePropagation();
        scrollBy({ top: (k === "PageUp" || e.keyCode === 427 ? -1 : 1) * innerHeight * 0.8, behavior: "smooth" });
        return;
      }
    }
    // the remote's menu (≡) button: card overflow menu when a card is focused, else player settings menu
    if (k === "ContextMenu" || k === "Menu" || e.keyCode === 457) {
      if (!$("#modal")?.classList.contains("show") && !$("#popup")?.classList.contains("show") && !document.body.classList.contains("tvfull") && openCardMenu(document.activeElement)) {
        e.preventDefault(); e.stopImmediatePropagation();
        return;
      }
      if (player.info) { e.preventDefault(); e.stopImmediatePropagation(); player.showCtl(true); player.openMenu("main"); return; }
    }
    // the watch page has its own keys: the player's bar and the details beside the video (tvwatch.js)
    if (state.route === "watch" && document.body.classList.contains("tvfull") && !$("#modal")?.classList.contains("show")
        && !$("#popup")?.classList.contains("show") && !player.root.querySelector(".ytp-menu.show") && watchKey(e)) {
      e.preventDefault(); e.stopImmediatePropagation();
      return;
    }
    if (state.route === "shorts" && !field && (arrows[k] || isConfirm) && !$("#modal")?.classList.contains("show") && !$("#popup")?.classList.contains("show")
        && shortsKey(arrows[k], isConfirm, e.repeat)) { e.preventDefault(); e.stopImmediatePropagation(); return; }
    // on the (full-page) video, if focus slipped out of the player, bring it back
    if (state.route === "watch" && document.body.classList.contains("tvfull") && !detailsOpen() && player.info && !player.root.contains(document.activeElement)
        && !$("#modal")?.classList.contains("show") && !$("#popup")?.classList.contains("show")) {
      player.root.focus({ preventScroll: true });
    }
    // inside the control bar: left/right = pick a button, up = back to the video, down = the list below, OK = press
    if (inBar() && !player.root.querySelector(".ytp-menu.show")) {
      if (k === "ArrowLeft" || k === "ArrowRight") {
        e.preventDefault(); e.stopImmediatePropagation();
        const bs = barButtons(), i = bs.indexOf(document.activeElement);
        const n = bs[Math.max(0, Math.min(bs.length - 1, i + (k === "ArrowRight" ? 1 : -1)))];
        if (n) n.focus({ preventScroll: true });
        stayCtl();
        return;
      }
      if (k === "ArrowUp") { e.preventDefault(); e.stopImmediatePropagation(); player.root.focus({ preventScroll: true }); player.autoHide(); return; }
      if (k === "ArrowDown") { e.preventDefault(); e.stopImmediatePropagation(); stayCtl(); return; }
      if (k === "Enter" || k === " ") { setTimeout(stayCtl, 0); return; }   // the button's own action (click) as usual
    }
    // with the player focused, control the player
    if (document.activeElement === player.root && player.info && !player.root.querySelector(".ytp-menu.show")) {
      if (playerKey(e)) { e.preventDefault(); e.stopImmediatePropagation(); }
      else if (arrows[k]) { e.preventDefault(); e.stopImmediatePropagation(); move(arrows[k]); }
      return;
    }
    if (arrows[k]) {
      e.preventDefault(); e.stopImmediatePropagation();
      if (!move(arrows[k], null, e.repeat) && k === "ArrowUp") { scrollTo({ top: 0, behavior: "smooth" }); }
      return;
    }
    if (isConfirm && holdOpened) {
      if (e.repeat) {
        e.preventDefault(); e.stopImmediatePropagation();
        return;
      }
      clearHold();
    }
    const t = document.activeElement;
    if (isConfirm && !$("#modal")?.classList.contains("show") && !$("#popup")?.classList.contains("show") && !document.body.classList.contains("tvfull") && t?.matches?.(".card[data-vid] .th")) {
      e.preventDefault(); e.stopImmediatePropagation();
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
    if (isConfirm && t?.matches?.(".post")) { e.preventDefault(); if (!e.repeat) openPost(t); return; }
    if (isConfirm && !e.repeat && t?.matches?.("[data-tvfocus], input[type=checkbox], input[type=radio]")) { e.preventDefault(); t.click(); }
  }, true);

  // first focus after a page change: watch page = the player, elsewhere = the first video
  player.fullscreen = () => setFull(true);   // a TV always uses the full-page player (never leaves it)
  // the moment a video is chosen (OK) show just the player, full page - a black player before the watch page renders
  document.addEventListener("click", (e) => {
    const a = e.target.closest?.('a[href^="/watch"]');
    if (!a) return;
    setFull(true);
    player.root.classList.remove("ctl");
  }, true);
  // once playback starts, hide the buttons and title soon so only the video shows (any key brings them back)
  player.video.addEventListener("playing", () => {
    if (!document.body.classList.contains("tvfull") || inBar() || inTvBar() || detailsOpen()) return;
    clearTimeout(player.__tvHide);
    player.__tvHide = setTimeout(() => { if (!inBar() && !inTvBar() && !detailsOpen() && !player.menuOpen) player.root.classList.remove("ctl"); }, 1500);
  });
  // the item each page was left from, so that Back stands on it again (#578); kept while the app is open
  // (a half-watched video is the same one with another &t= by then)
  const left = new Map(), same = (a) => a.getAttribute("href")?.replace(/&t=\d+$/, "");
  addEventListener("focusin", (e) => {
    const a = e.target.closest?.("#page a[href]"), k = history.state?.k;
    if (a && k) left.set(k, same(a));
  });
  addEventListener("routed", () => {
    // read now: the first item, chosen below while the page still loads, takes its place
    const key = history.state?.k, was = left.get(key);
    state.leftAt = was;                                  // tvhome.js waits for it
    if (state.route !== "watch") setFull(false);
    if (state.route === "watch") { setFull(true); player.root.focus({ preventScroll: true }); }
    setTimeout(() => {
      if (state.route === "watch") { player.root.focus({ preventScroll: true }); return; }
      if (state.route === "shorts") { player.root.focus({ preventScroll: true }); return; }
      const list = candidates();
      const first = list.find((el) => el.closest(".card")) || (state.route === "settings" ? list.find((el) => el.closest("#page")) : null);
      const none = () => !document.activeElement || document.activeElement === document.body;
      if (first && none()) focusEl(first);
      if (!was) return;
      // a list may come in after the page: looked for a few seconds, unless the remote moves on meanwhile
      const at = document.activeElement;
      const back = (n) => {
        if (history.state?.k !== key || (document.activeElement !== at && !none())) return;
        const el = candidates().find((x) => x.closest("#page") && same(x) === was);
        if (el) focusEl(el); else if (n) setTimeout(back, 300, n - 1);
      };
      back(10);
    }, 350);
  });
  // the menu of a video, which nothing on the screen shows: said once, when the first list is there
  if (!local.get("tvHold", false)) addEventListener("focusin", function hint(e) {
    if (!e.target.matches?.("#page .card[data-vid] .th") || whoOpen()) return;
    removeEventListener("focusin", hint);
    setTimeout(() => { local.set("tvHold", true); toast($t("동영상에서 확인을 길게 누르면 메뉴가 열려요"), null, null, 7000); }, 6000);
  });
  // the keys, said once on this TV
  if (local.get("tvKeys", false)) return;
  local.set("tvKeys", true);
  toast($t("TV 모드: 방향키로 이동 · 확인으로 선택 · 뒤로로 돌아가기"), null, null, 5000);
}
