import { $, $$, esc, icon, api, lib, settings, local, toast, thumb, normVideo, ago, modeReady, siteName, pickName, LINKS, LOGO, SERVER_VERSION, releaseUrl, GUEST, toGate, incognito } from "./util.js";
import { dialog } from "./core.js";
import { libAll, musicLists } from "./locallib.js";
import { player, routes, state, loadLib, navigate, render, renderGuideSubs, popup, closePopup, mi, keysDialog, initCardHover, markRestore, saveScroll, known, remember, videoMenu, pageCleanup } from "./core.js";
import { matchesLanguage } from "./recommendation-language.js";
import * as P from "./pages.js";
import * as MU from "./music.js";
import { watch, shorts, initMini, dockMini, stopPlayer, playMini } from "./watch.js";
import { initTV } from "./tv.js";
import { unread, knowWatched } from "./bell.js";
import { initDeArrow } from "./dearrow.js";
import { initAvatars } from "./avatars.js";
import { startReceiver, deviceName } from "./cast.js";
import { $t, LANG, LANGS, LOCALE, REGION, FIRST_VISIT, translateDom, langLabel } from "./i18n.js";
translateDom(document.body);
const regionBadge = document.getElementById("region");
if (regionBadge) regionBadge.textContent = REGION;
document.title = $t("튜브하우스");
modeReady.then(() => {
  var _a, _b;
  if (document.title === $t("튜브하우스")) document.title = siteName();
  for (const a of document.querySelectorAll(".logo[aria-label]")) a.setAttribute("aria-label", siteName());
  for (const s of document.querySelectorAll(".logo > span")) s.textContent = siteName();
  if (LOGO) for (const ic of document.querySelectorAll(".logo > .logo-ic")) {
    const img = document.createElement("img");
    img.className = "logo-ic logo-own";
    img.alt = "";
    img.src = LOGO;
    ic.replaceWith(img);
  }
  if (LOGO) for (const l of document.querySelectorAll('link[rel="icon"]')) {
    l.removeAttribute("type");
    l.href = LOGO;
  }
  if (SERVER_VERSION && !document.querySelector("#guide .g-ver")) {
    const v = document.createElement("a");
    v.className = "g-ver";
    v.href = releaseUrl(SERVER_VERSION);
    v.target = "_blank";
    v.rel = "noopener";
    v.textContent = "TubeHaus v" + SERVER_VERSION;
    (_a = document.getElementById("guide")) == null ? void 0 : _a.append(v);
  }
  if (!LINKS.length) return;
  const sec = document.createElement("div");
  sec.className = "g-sec g-links";
  sec.innerHTML = LINKS.map((l) => `<a href="${esc(l.url)}" class="gi"${/\.apk$/i.test(l.url) ? " download" : ""}>${icon(/\.apk$/i.test(l.url) ? "download" : "open", "duo")}<span>${esc(pickName(l.name))}</span></a>`).join("");
  const set = (_b = document.querySelector('#guide [data-r="settings"]')) == null ? void 0 : _b.closest(".g-sec");
  if (set) set.before(sec);
});
routes.push(
  [/^\/$/, P.home, { name: "home" }],
  [/^\/watch$/, watch, { name: "watch" }],
  [/^\/shorts\/([\w-]{11})$/, (page, m, alive) => settings.calm || settings.hideShorts ? navigate(`/watch?v=${m[1]}`, { replace: true }) : shorts(page, m[1], alive), { name: "shorts" }],
  [/^\/shorts\/?$/, async (page, m, alive) => {
    if (settings.calm || settings.hideShorts) return navigate("/", { replace: true });
    let items = [], source = "recommended";
    try {
      const r = await lib(`shorts/next?n=${settings.recLanguages.length ? 30 : 10}&region=${REGION}`, { quiet: true });
      items = r.items.filter((x) => matchesLanguage(x, settings, { pendingDetails: true }));
    } catch (e) {
    }
    if (!items.length) try {
      const f = await lib("feed", { ttl: 12e4 });
      items = f.items.filter((x) => x.short);
      if (items.length) source = "subscriptions";
    } catch (e) {
    }
    if (!items.length) items = await P.popularShorts({ pendingDetails: true });
    if (!alive()) return;
    const ids = remember(items).map((x) => x.id);
    P.shortsQueue(ids, source);
    if (ids.length) return shorts(page, ids[0], alive, source === "recommended");
    page.innerHTML = `<div class="empty"><p>${esc($t("Shorts 를 찾지 못했어요"))}</p></div>`;
  }, { name: "shorts" }],
  [/^\/results$/, P.search, { name: "search" }],
  [/^\/(channel\/UC[\w-]{22}|@[^/]+|c\/[^/]+|user\/[^/]+)(\/(videos|shorts|streams|playlists|community|search|featured))?\/?$/, P.channel, { name: "channel" }],
  [/^\/playlist$/, P.playlist, { name: "playlist" }],
  [/^\/feed\/subscriptions$/, P.subscriptions, { name: "subs" }],
  [/^\/feed\/history$/, P.history, { name: "history" }],
  [/^\/feed\/(you|library)$/, P.you, { name: "you" }],
  [/^\/feed\/playlists$/, P.playlists, { name: "playlists" }],
  [/^\/feed\/saved$/, P.saved, { name: "saved" }],
  [/^\/feed\/channels$/, P.channelsMgr, { name: "channels" }],
  [/^\/feed\/trending$/, P.trending, { name: "trending" }],
  [/^\/feed\/music\/?$/, MU.musicHome, { name: "music" }],
  [/^\/feed\/music\/search$/, MU.musicSearch, { name: "music" }],
  [/^\/feed\/music\/liked$/, MU.musicLiked, { name: "music" }],
  [/^\/feed\/music\/album\/([\w-]{8,80})$/, MU.musicAlbum, { name: "music" }],
  [/^\/feed\/music\/artist\/(UC[\w-]{22})$/, MU.musicArtist, { name: "music" }],
  [/^\/hashtag\/([^/]+)$/, P.hashtag, { name: "search" }],
  [/^\/settings$/, P.settingsPage, { name: "settings" }]
);
function applyTheme() {
  const th = settings.theme === "system" ? matchMedia("(prefers-color-scheme: light)").matches ? settings.themeLight || "light" : settings.themeDark || "dark" : settings.theme;
  const glass = th === "spatial" || th === "spatial-light";
  const t = glass ? th === "spatial" ? "dark" : "light" : th;
  document.documentElement.classList.toggle("spatial", glass);
  document.documentElement.classList.toggle("spatial-light", th === "spatial-light");
  document.documentElement.dataset.theme = t;
  const two = !glass && String(settings.look) !== "1";
  document.documentElement.dataset.look = two ? "2" : "1";
  $('meta[name="theme-color"]').content = t === "dark" ? two ? "#0b0d16" : "#0f0f0f" : two ? "#f7f8fc" : "#ffffff";
}
applyTheme();
matchMedia("(prefers-color-scheme: light)").addEventListener("change", applyTheme);
addEventListener("settings", (e) => {
  if (e.detail === "theme" || e.detail === "themeLight" || e.detail === "themeDark" || e.detail === "look") applyTheme();
});
document.addEventListener("click", (e) => {
  var _a;
  const menu = e.target.closest("[data-menu]");
  if (menu) {
    e.preventDefault();
    e.stopPropagation();
    const ctx = ((_a = menu.closest("[data-ctx]")) == null ? void 0 : _a.dataset) || {};
    const v = known.get(menu.dataset.menu);
    if (v) videoMenu(menu, v, { home: ctx.ctx === "home", hist: ctx.ctx === "hist", pl: ctx.pl || null });
    return;
  }
  const sb = e.target.closest("[data-subbtn]");
  if (sb) {
    e.preventDefault();
    import("./core.js").then(({ setSub, isSub }) => {
      const cid = sb.dataset.subbtn;
      if (isSub(cid)) {
        popup(sb, mi("group", "add", $t("그룹에 추가")) + mi("unsub", "close", $t("구독 취소")), (a2) => {
          if (a2 === "group") P.groupPicker(cid);
          if (a2 === "unsub") setSub(cid, sb.dataset.name, sb.dataset.thumb, false);
        }, { align: "left" });
      } else setSub(cid, sb.dataset.name, sb.dataset.thumb, true);
    });
    return;
  }
  const a = e.target.closest("a[href]");
  if (!a || a.target === "_blank" || e.ctrlKey || e.metaKey || e.shiftKey || e.button !== 0 || a.hasAttribute("download")) return;
  const u = new URL(a.href, location.href);
  if (u.origin !== location.origin) return;
  if (!routes.some(([re]) => re.test(u.pathname))) return;
  e.preventDefault();
  if (u.pathname + u.search === location.pathname + location.search && state.route !== "watch") {
    scrollTo({ top: 0, behavior: "smooth" });
    if (a.classList.contains("logo") && state.route === "home") P.refreshHome();
    return;
  }
  if (u.pathname === "/watch" && settings.miniStay && playMini(u.pathname + u.search)) return;
  navigate(u.pathname + u.search + u.hash);
});
addEventListener("popstate", () => {
  markRestore();
  render();
});
history.scrollRestoration = "manual";
addEventListener("beforeunload", saveScroll);
routes.forEach((r) => {
  var _a;
  if (((_a = r[2]) == null ? void 0 : _a.name) !== "watch") return;
  const fn = r[1];
  r[1] = async (page, m, alive) => {
    pageCleanup.push(() => dockMini());
    return fn(page, m, alive);
  };
});
const q = $("#q"), sugg = $("#sugg"), form = $("#sform");
let sTimer, sIdx = -1, sItems = [], sTyped = "";
function showSugg(items, hist = false) {
  sItems = items;
  sIdx = -1;
  if (!items.length) {
    sugg.hidden = true;
    return;
  }
  sugg.innerHTML = items.map((s, i) => `<div class="sg" data-i="${i}">${icon(hist ? "history" : "search")}<span dir="auto">${esc(s)}</span>${hist ? `<button class="sg-x" data-x="${esc(s)}">${$t("삭제")}</button>` : ""}</div>`).join("");
  sugg.hidden = false;
}
q.addEventListener("input", () => {
  clearTimeout(sTimer);
  sTyped = q.value;
  const v = q.value.trim();
  $(".sclear").hidden = !q.value;
  if (!v) return showSugg(local.get("sh", []).slice(0, 12), true);
  sTimer = setTimeout(async () => {
    try {
      const r = await api(`/api/v1/search/suggestions?q=${encodeURIComponent(v)}&region=${REGION}`, { ttl: 3e5 });
      if (q.value.trim() === v && document.activeElement === q) showSugg(r.suggestions || []);
    } catch (e) {
    }
  }, 120);
});
q.addEventListener("focus", () => {
  document.body.classList.add("searching");
  if (!q.value.trim()) showSugg(local.get("sh", []).slice(0, 12), true);
  else q.dispatchEvent(new Event("input"));
});
q.addEventListener("blur", () => setTimeout(() => {
  sugg.hidden = true;
  document.body.classList.remove("searching");
}, 150));
q.addEventListener("keydown", (e) => {
  var _a, _b;
  if (sugg.hidden || !sItems.length) return;
  if (e.key === "ArrowDown" || e.key === "ArrowUp") {
    e.preventDefault();
    if (sIdx < 0) sTyped = q.value;
    (_a = $(".sg-x.on", sugg)) == null ? void 0 : _a.classList.remove("on");
    sIdx = (sIdx + (e.key === "ArrowDown" ? 1 : -1) + sItems.length + 1) % (sItems.length + 1) - 0;
    if (sIdx >= sItems.length) sIdx = -1;
    $$(".sg", sugg).forEach((x, i) => x.classList.toggle("on", i === sIdx));
    q.value = sIdx >= 0 ? sItems[sIdx] : sTyped;
  }
  if (document.documentElement.classList.contains("tv") && sIdx >= 0) {
    const x = (_b = $$(".sg", sugg)[sIdx]) == null ? void 0 : _b.querySelector(".sg-x");
    const rtl = document.documentElement.dir === "rtl", fwd = rtl ? "ArrowLeft" : "ArrowRight", rev = rtl ? "ArrowRight" : "ArrowLeft";
    if (x && e.key === fwd) {
      e.preventDefault();
      x.classList.add("on");
    } else if ((x == null ? void 0 : x.classList.contains("on")) && e.key === "Enter") {
      e.preventDefault();
      q.value = "";
      x.dispatchEvent(new MouseEvent("mousedown", { bubbles: true, cancelable: true }));
    } else if (x == null ? void 0 : x.classList.contains("on")) {
      x.classList.remove("on");
      if (e.key === rev) e.preventDefault();
    }
  }
  if (e.key === "Escape") {
    sugg.hidden = true;
    q.blur();
  }
});
sugg.addEventListener("mousedown", (e) => {
  e.preventDefault();
  const x = e.target.closest("[data-x]");
  if (x) {
    local.set("sh", local.get("sh", []).filter((s) => s !== x.dataset.x));
    showSugg(local.get("sh", []).slice(0, 12), true);
    return;
  }
  const it = e.target.closest(".sg");
  if (!it) return;
  q.value = sItems[+it.dataset.i];
  doSearch();
});
form.addEventListener("submit", (e) => {
  e.preventDefault();
  doSearch();
});
$(".sclear").onclick = () => {
  q.value = "";
  q.focus();
  $(".sclear").hidden = true;
};
function doSearch() {
  const v = q.value.trim();
  if (!v) return;
  clearTimeout(sTimer);
  sugg.hidden = true;
  q.blur();
  document.body.classList.remove("msearch");
  const m = v.match(/(?:youtu\.be\/|v=|shorts\/|live\/)([\w-]{11})/);
  if (m) return navigate(`/watch?v=${m[1]}`);
  const pl = v.match(/[?&]list=([\w-]+)/);
  if (pl) return navigate(`/playlist?list=${pl[1]}`);
  navigate(`/results?search_query=${encodeURIComponent(v)}`);
}
const SR = window.SpeechRecognition || window.webkitSpeechRecognition;
if (!SR) $("#voice").hidden = true;
$("#voice").onclick = () => {
  const r = new SR();
  r.lang = LOCALE.split("-u-")[0];
  r.interimResults = true;
  const { box, close } = (() => {
    const m = $("#modal");
    m.innerHTML = `<div class="dlg voice"><div class="v-text">${$t("듣고 있어요...")}</div><div class="v-mic">${icon("mic")}</div></div>`;
    m.className = "show";
    m.onclick = () => {
      r.abort();
      m.className = "";
    };
    return { box: m.firstElementChild, close: () => m.className = "" };
  })();
  r.onresult = (e) => {
    const t = [...e.results].map((x) => x[0].transcript).join("");
    box.querySelector(".v-text").textContent = t;
    if (e.results[e.results.length - 1].isFinal) {
      close();
      q.value = t;
      doSearch();
    }
  };
  r.onerror = () => {
    box.querySelector(".v-text").textContent = $t("다시 말씀해 주세요");
    setTimeout(close, 1200);
  };
  r.onend = () => setTimeout(close, 800);
  r.start();
};
$("#msearch").onclick = () => {
  document.body.classList.add("msearch");
  q.focus();
};
$("#mback").onclick = () => {
  document.body.classList.remove("msearch");
  q.blur();
};
const applyHidden = () => {
  document.documentElement.classList.toggle("no-music", !!settings.hideMusic);
  document.documentElement.classList.toggle("no-shorts", !!settings.hideShorts);
  document.documentElement.classList.toggle("no-logo", !!settings.hideLogo);
};
applyHidden();
addEventListener("settings", (e) => {
  if (e.detail === "hideMusic" || e.detail === "hideShorts" || e.detail === "hideLogo") applyHidden();
});
modeReady.then((pub) => {
  if (!pub) import("./titletr.js").then((m) => m.startTitleTr()).catch(() => {
  });
});
if (navigator.standalone || ["standalone", "minimal-ui", "window-controls-overlay"].some((m) => matchMedia(`(display-mode: ${m})`).matches)) document.documentElement.classList.add("installed");
$("#gback").onclick = () => history.back();
$("#gfwd").onclick = () => history.forward();
if (window.navigation && "canGoForward" in navigation) {
  const lit = () => {
    $("#gback").disabled = !navigation.canGoBack;
    $("#gfwd").disabled = !navigation.canGoForward;
  };
  navigation.addEventListener("currententrychange", lit);
  lit();
}
$("#guideBtn").onclick = () => document.body.classList.toggle("guide-open");
$("#scrim").onclick = () => document.body.classList.remove("guide-open");
addEventListener("click", (e) => {
  if (e.target.closest("#guide a[data-nav]")) document.body.classList.remove("guide-open");
});
const noNews = { invites: [], added: [] };
async function bell() {
  var _a;
  const tv = document.documentElement.classList.contains("tv");
  const [items, news] = await Promise.all([
    lib("feed", { ttl: 12e4, quiet: true }).then((f) => f.items.filter((x) => !x.short)).catch(() => []),
    // (only a server with accounts tells of invitations; the list on a TV has the videos alone, so they aren't counted there)
    ((_a = state.lib) == null ? void 0 : _a.playlistInvites) && !tv ? lib("pl/news", { quiet: true }).catch(() => noNews) : noNews
  ]);
  await knowWatched(items);
  const seen = local.get("bellSeen", 0);
  const fresh = items.filter(unread).length + news.added.filter((x) => x.at > seen).length + news.invites.length;
  const b = $("#bell .badge");
  b.textContent = fresh > 9 ? "9+" : fresh;
  b.hidden = !fresh;
  dispatchEvent(new Event("bellcount"));
  return { items: items.slice(0, 25), news };
}
$("#bell").onclick = async (e) => {
  const anchor = e.currentTarget;
  const { items, news } = await bell();
  const seen = local.get("bellSeen", 0);
  local.set("bellSeen", Math.floor(Date.now() / 1e3));
  const badge = $("#bell .badge");
  badge.textContent = news.invites.length;
  badge.hidden = !news.invites.length;
  const invites = news.invites.map((x) => `<div class="nt nt-inv" data-id="${esc(x.id)}"><span class="nt-tx"><span>${$t('{0} 님이 "{1}" 재생목록에 초대했어요', `<bdi>${esc(x.owner)}</bdi>`, `<bdi>${esc(x.title)}</bdi>`)}</span>
      <span class="nt-ans"><button class="pill blue" data-on="1">${$t("수락")}</button><button class="pill ghost" data-on="">${$t("거절")}</button></span></span></div>`);
  const uploads = items.map((x) => {
    var _a;
    return { at: x.published, html: `<a class="nt ${x.published > seen ? "new" : ""}" href="/watch?v=${esc(x.id)}" data-nav>
      <span class="nt-av"><img src="${esc(((_a = state.lib.subs[x.authorId]) == null ? void 0 : _a.thumb) || "")}" alt=""></span>
      <span class="nt-tx"><span>${$t("{0}에서 업로드한 동영상: {1}", `<bdi>${esc(x.author)}</bdi>`, `<bdi>${esc(x.title)}</bdi>`)}</span><em>${ago(x.published)}</em></span>
      <img class="nt-th" src="${thumb(x.id, "mqdefault")}" alt=""></a>` };
  });
  const added = news.added.map((x) => ({ at: x.at, html: `<a class="nt ${x.at > seen ? "new" : ""}" href="/playlist?list=${encodeURIComponent(x.list)}" data-nav>
      <span class="nt-tx"><span>${$t('{0} 님이 "{1}" 재생목록에 추가했어요: {2}', `<bdi>${esc(x.by)}</bdi>`, `<bdi>${esc(x.title)}</bdi>`, `<bdi>${esc(x.video)}</bdi>`)}</span><em>${ago(x.at)}</em></span>
      <img class="nt-th" src="${thumb(x.id, "mqdefault")}" alt=""></a>` }));
  const rows = [...invites, ...[...uploads, ...added].sort((a, b) => b.at - a.at).map((x) => x.html)];
  popup(
    anchor,
    `<div class="notif"><div class="nt-h"><b>${$t("알림")}</b><a href="/settings" data-nav>${icon("gear")}</a></div>` + (rows.length ? rows.join("") : `<div class="sub" style="padding:24px">${$t("새 소식이 없어요")}</div>`) + "</div>",
    () => {
    }
  );
  document.querySelectorAll("#popup .nt-inv button").forEach((b) => b.onclick = async () => {
    const id = b.closest(".nt-inv").dataset.id, on = !!b.dataset.on;
    try {
      await lib("pl/join", { method: "POST", body: { id, on } });
      await loadLib();
    } catch (err) {
      return toast(err.message);
    }
    closePopup();
    bell();
    if (on) navigate(`/playlist?list=${encodeURIComponent(id)}`);
    else if (state.route === "playlists") render();
  });
};
setInterval(bell, 10 * 6e4);
addEventListener("bellread", bell);
addEventListener("watchedchange", () => {
  if (document.documentElement.classList.contains("tv")) bell();
});
incognito.set(incognito.on);
$("#incog").onclick = () => {
  incognito.set(false);
  toast($t("시크릿 모드를 껐어요"));
};
$("#acct").onclick = (e) => {
  const sign = GUEST ? mi("login", "account", $t("로그인")) + mi("signup", "account", $t("계정 만들기")) + "<hr>" : "";
  const th = { system: $t("기기 테마 사용"), dark: $t("어두운 테마"), light: $t("밝은 테마"), spatial: $t("유리 테마"), "spatial-light": $t("밝은 유리 테마") };
  popup(
    e.currentTarget,
    `<div class="acct-h">${icon("account")}<div><b>${esc(siteName())}</b><span>${$t(GUEST ? "이 브라우저의 라이브러리" : "내 라이브러리")}</span></div></div><hr>` + sign + mi("you", "libr", $t("내 페이지")) + mi("history", "history", $t("시청 기록")) + mi("subs", "subs", $t("구독 관리")) + mi("incognito", "incognito", $t(incognito.on ? "시크릿 모드 끄기" : "시크릿 모드 켜기")) + "<hr>" + mi("theme", "dark", $t("디자인: ") + th[settings.theme]) + mi("lang", "globe", langLabel() + ": " + LANGS.find(([c]) => c === LANG)[1]) + mi("settings", "gear", $t("설정")) + mi("keys", "keyboard", $t("단축키")),
    (a) => {
      if (a === "login") toGate();
      if (a === "signup") guestSignUp();
      if (a === "you") navigate("/feed/you");
      if (a === "history") navigate("/feed/history");
      if (a === "incognito") {
        incognito.set(!incognito.on);
        toast(incognito.on ? $t("시크릿 모드: 이 탭을 닫거나 끌 때까지 보고 찾은 것이 기록되지 않아요") : $t("시크릿 모드를 껐어요"));
      }
      if (a === "subs") navigate("/feed/channels");
      if (a === "settings") navigate("/settings");
      if (a === "keys") keysDialog();
      if (a === "lang") langPicker(false);
      if (a === "theme") {
        const order = ["system", "dark", "light", "spatial", "spatial-light"];
        settings.theme = order[(order.indexOf(settings.theme) + 1) % order.length];
        toast($t("디자인: ") + th[settings.theme]);
      }
    }
  );
};
function langPicker(first) {
  const { box, close } = dialog(`<div class="dh"><b>${icon("globe")} ${langLabel()}</b>${first ? "" : `<button data-close>${icon("close")}</button>`}</div>
    <div class="langs">${LANGS.map(([c, n]) => `<button class="lang ${c === LANG ? "on" : ""}" data-l="${c}">${n}</button>`).join("")}</div>`, { cls: "narrow" });
  box.querySelectorAll("[data-l]").forEach((b) => b.onclick = () => {
    settings.lang = b.dataset.l;
    if (b.dataset.l === LANG) close();
    else location.reload();
  });
  setTimeout(() => {
    var _a;
    return (_a = box.querySelector(".lang.on")) == null ? void 0 : _a.focus();
  }, 50);
}
if (FIRST_VISIT) setTimeout(() => langPicker(true), 300);
import("./kofi.js").then((m) => m.kofiMaybe()).catch(() => {
});
addEventListener("keydown", (e) => {
  if (e.target.closest("input,textarea,select,[contenteditable]")) return;
  if (document.documentElement.classList.contains("mfull-open")) return;
  if (e.key === "/") {
    e.preventDefault();
    q.focus();
    return;
  }
  if (e.key === "?") {
    keysDialog();
    return;
  }
  if (!player.info || $("#modal").className === "show") return;
  if (state.route === "watch" || player.mode === "mini" || state.route === "shorts") {
    if (state.route === "shorts" && (e.key === "ArrowUp" || e.key === "ArrowDown")) return;
    if (player.key(e)) e.preventDefault();
  }
});
function step(name, fn) {
  var _a;
  window.__step = name;
  try {
    fn();
  } catch (e) {
    console.error(name, e);
    (_a = window.__beacon) == null ? void 0 : _a.call(window, { ev: "initfail", step: name, msg: e && (e.stack || e.message || e) });
  }
}
step("mini", initMini);
step("hover", initCardHover);
step("tv", initTV);
step("dearrow", initDeArrow);
step("avatars", initAvatars);
step("imgfx", () => {
  const done = (e) => {
    if (e.target instanceof HTMLImageElement) e.target.classList.add("ld");
  };
  document.addEventListener("load", done, true);
  document.addEventListener("error", done, true);
  document.querySelectorAll("img").forEach((i) => {
    if (i.complete) i.classList.add("ld");
  });
  document.documentElement.classList.add("imgfx");
});
step("cast", () => modeReady.then((pub) => {
  if (!pub) startReceiver();
}));
addEventListener("settings", (e) => {
  if (e.detail === "castReceive") startReceiver();
});
loadLib().then(() => bell());
if (!history.state) history.replaceState({ k: "first" }, "");
import("./local.js").catch(() => {
});
window.__step = "render";
render().then(() => window.__step = "rendered").catch((e) => {
  var _a;
  return (_a = window.__beacon) == null ? void 0 : _a.call(window, { ev: "renderfail", msg: e && (e.stack || e.message) });
});
if ("serviceWorker" in navigator) navigator.serviceWorker.getRegistrations().then((rs) => rs.forEach((r) => {
  if (r.scope === location.origin + "/") r.unregister();
})).catch(() => {
});
function guestSignUp(back = location.href) {
  const l = libAll(), rows = [
    ["시청 기록", l.hist.length],
    ["재생목록", Object.keys(l.playlists).length],
    ["좋아요 표시한 동영상", l.likes.length],
    ["나중에 볼 동영상", l.wl.length],
    ["좋아요 표시한 곡", musicLists().likes.length]
  ].filter((x) => x[1]).map(([k, n]) => `<li><span>${esc($t(k))}</span><b>${n.toLocaleString(LOCALE)}</b></li>`);
  const subs = Object.keys(l.subs).length;
  if (subs) rows.unshift(`<li><span>${esc($t("구독 채널 {0}개", subs.toLocaleString(LOCALE)))}</span></li>`);
  const { box } = dialog(`
    <div class="dh"><b>${esc($t("게스트에서 계정 만들기"))}</b><button data-close aria-label="${esc($t("닫기"))}">${icon("close")}</button></div>
    <p class="sx-note">${esc($t("계정이 있으면 구독과 기록이 서버에 저장돼서 어느 기기에서나 이어져요. 이메일 같은 개인정보는 받지 않아요."))}</p>
    ${rows.length ? `<p class="sx-note"><b>${esc($t("이 브라우저의 구독과 기록도 계정으로 옮겨져요."))}</b></p><ul class="gs-list">${rows.join("")}</ul>` : ""}
    <div class="pwbtns"><button class="pill ghost" data-close>${esc($t("취소"))}</button><button class="pill gs-go">${esc($t("계속"))}</button></div>`, { cls: "gs" });
  box.setAttribute("aria-modal", "true");
  box.setAttribute("aria-label", $t("게스트에서 계정 만들기"));
  const go = box.querySelector(".gs-go");
  go.onclick = () => toGate(back, true);
  go.focus();
}
document.addEventListener("click", (e) => {
  var _a, _b;
  if (!GUEST || e.ctrlKey || e.metaKey || e.shiftKey || !((_b = (_a = e.target).closest) == null ? void 0 : _b.call(_a, 'a[href^="/signup?r="]'))) return;
  e.preventDefault();
  e.stopPropagation();
  guestSignUp();
}, true);
