// TV mode: use it with nothing but an Android TV remote (arrows, OK, back)
// Arrows = move to the nearest item (spatial navigation), OK = click, Back = previous screen.
// The menu at the side and the search are in tvhome.js.
// On the watch page the player fills the screen and has keys of its own (tvwatch.js); its first bar is still the one in Shorts.
import { $t } from "./i18n.js";
import { $, $$, settings, toast, icon } from "./util.js";
import { player, state, prefetch, closePopup, known, videoMenu } from "./core.js";
import { initTvHome, toMenu, fromMenu, searchOpen, closeSearch } from "./tvhome.js";
import { initTvWatch, watchKey, inTvBar, hideBar, scrubEnd, detailsOpen, closeDetails, stopNext } from "./tvwatch.js";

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
function candidates() {
  const root = scope();
  return $$(FOCUSABLE, root).filter((el) => {
    if (!visible(el)) return false;
    if (root === document && el.closest("#guide, #modal, #popup, #mast")) return false;   // the header is not shown
    // one stop per card, on the thumbnail (stopping on title and channel links too means far too many presses)
    const card = el.closest(".card");
    if (card && !card.classList.contains("chan") && !el.matches(".th")) return false;
    // buttons inside the player are handled by the player (only an open menu is walked here)
    if (el.closest(".ytp") && root === document) return false;
    return true;
  });
}
const STRIPS = ".chips, .hrow, .m-hrow, .sub-strip, .shorts-row, .ctabs";    // rows that may go on beyond the screen
const mid = (r) => ({ x: r.left + r.width / 2, y: r.top + r.height / 2 });
function move(dir, from) {
  const list = candidates();
  if (!list.length) return false;
  // "from": the element the key was pressed in (text box, drop-down), so the search starts there
  let cur = from || document.activeElement;
  if (!cur || cur === document.body || !list.includes(cur)) {
    const inView = (el) => { const r = rectOf(el); return r.top >= 0 && r.bottom <= innerHeight; };
    // nothing focused yet: start in the page itself (settings, lists), not in the menu
    const first = list.find((el) => el.closest("#page") && inView(el)) || list.find(inView) || list[0];
    focusEl(first);
    return true;
  }
  // the menu at the side is a place of its own: up and down stay in it, and only the way back leads into the page.
  // Right to left (Arabic) it is on the right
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
    // out of the menu: to something that is on the screen; from a list of rows left and right stay in the row
    if (inside && sideways && (b.top < 0 || b.bottom > innerHeight)) continue;
    if (inRow && (b.bottom <= a.top || b.top >= a.bottom)) continue;
    let along, across;
    if (dir === "right") { if (b.left < a.right - 8) continue; along = b.left - a.right; across = Math.abs(bc.y - ac.y); }
    else if (dir === "left") { if (b.right > a.left + 8) continue; along = a.left - b.right; across = Math.abs(bc.y - ac.y); }
    else if (dir === "down") { if (b.top < a.bottom - 8) continue; along = b.top - a.bottom; across = Math.abs(bc.x - ac.x); }
    else { if (b.bottom > a.top + 8) continue; along = a.top - b.bottom; across = Math.abs(bc.x - ac.x); }
    // strongly prefer items in the same row / column
    const score = Math.max(0, along) + across * (dir === "left" || dir === "right" ? 3 : 1.2);
    if (score < bestScore) { bestScore = score; best = el; }
  }
  if (!best && dir === out && !inside && scope() === document && state.route !== "watch") { toMenu(); return true; }
  if (!best) return false;
  focusEl(best);
  return true;
}
function focusEl(el) {
  el.focus({ preventScroll: true });
  if (el.closest("#mguide")) return;
  const r = rectOf(el), row = el.closest(STRIPS)?.getBoundingClientRect();
  // scroll it to about the middle, and a row that goes on beyond the screen along with it
  if (r.top < 80 || r.bottom > innerHeight - 40 || (row && (r.left < row.left + 8 || r.right > row.right - 8))) boxOf(el).scrollIntoView({ block: "center", inline: "nearest", behavior: "smooth" });
  const id = el.closest("[data-vid]")?.dataset.vid;
  if (id) prefetch(id);
}

// close the top layer first; with nothing left to close go back. On the first screen return "exit" (the TV app quits)
function back() {
  if (searchOpen()) { closeSearch(); return "ok"; }
  if ($("#modal")?.classList.contains("show")) { const m = $("#modal"); if (m.dismiss) m.dismiss(); else { m.className = ""; m.innerHTML = ""; } return "ok"; }
  if ($("#popup")?.classList.contains("show")) { closePopup(true); return "ok"; }
  if (detailsOpen() && !player.menuOpen) { if (!stopNext()) closeDetails(); return "ok"; }
  if (player.menuOpen && player.mode !== "shorts") { player.closeMenu(); player.showCtl(detailsOpen()); return "ok"; }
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
  videoMenu(card.querySelector(".th") || card, v, { home: ctx.ctx === "home", hist: ctx.ctx === "hist", pl: ctx.pl || null });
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

export function initTV() {
  const on = isTV();
  document.documentElement.classList.toggle("tv", on);
  // index.html reads it: from the next start on the header is not even there for a moment
  try { if (on) localStorage.setItem("yt.isTV", "1"); else localStorage.removeItem("yt.isTV"); } catch { }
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
  // make the items of the player's settings menu reachable by remote whenever it opens or changes
  new MutationObserver(tvifyMenu).observe(player.root.querySelector(".ytp-menu"), { childList: true, attributes: true, attributeFilter: ["class"] });
  // TVs default to the dark theme (once; after that the setting wins)
  if (!settings.tvThemed) { settings.tvThemed = true; settings.theme = "dark"; }
  // theater mode, large
  if (!settings.theater) settings.theater = true;
  // back to the lists stops the video (no small corner player on a TV)
  if (settings.miniplayer) settings.miniplayer = false;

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
    // media keys
    // Samsung and LG remotes give their media keys as key codes
    const byCode = { 415: "MediaPlay", 19: "MediaPause", 10252: "MediaPlayPause", 417: "MediaFastForward", 412: "MediaRewind" }[e.keyCode];
    const mk = byCode || k;
    const media = { MediaPlayPause: () => player.toggle(), MediaPlay: () => player.play(), MediaPause: () => player.video.pause(),
      MediaFastForward: () => player.seek(10, true), MediaRewind: () => player.seek(-10, true),
      MediaTrackNext: () => player.on.next?.(), MediaTrackPrevious: () => player.on.prev?.() }[mk];
    if (media && player.info) { e.preventDefault(); e.stopImmediatePropagation(); media(); return; }

    const arrows = { ArrowUp: "up", ArrowDown: "down", ArrowLeft: "left", ArrowRight: "right" };
    if (field && (typing || field.matches("select, input[type=range]"))) {
      // text box, drop-down, slider: left/right stay with the field (caret, value); up/down walk on from this very field
      if (searchOpen()) return;                            // up and down go through the suggestions (main.js)
      if (k === "ArrowDown" || k === "ArrowUp") { e.preventDefault(); e.stopImmediatePropagation(); move(arrows[k], field); }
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
        && !$("#popup")?.classList.contains("show") && !player.menuOpen && watchKey(e)) {
      e.preventDefault(); e.stopImmediatePropagation();
      return;
    }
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
      if (!move(arrows[k]) && k === "ArrowUp") { scrollTo({ top: 0, behavior: "smooth" }); }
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
  const left = new Map();
  addEventListener("focusin", (e) => {
    const a = e.target.closest?.("#page a[href]"), k = history.state?.k;
    if (a && k) left.set(k, a.getAttribute("href"));
  });
  addEventListener("routed", () => {
    // read now: the first item, chosen below while the page still loads, takes its place
    const key = history.state?.k, was = left.get(key);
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
        const el = candidates().find((x) => x.closest("#page") && x.getAttribute("href") === was);
        if (el) focusEl(el); else if (n) setTimeout(back, 300, n - 1);
      };
      back(10);
    }, 350);
  });
  toast($t("TV 모드: 방향키로 이동 · 확인으로 선택 · 뒤로로 돌아가기"), null, null, 5000);
}
