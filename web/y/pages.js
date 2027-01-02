// List pages: home, search, channel, playlist, subscriptions, history, you, trending, settings
import { $, $$, el, esc, icon, api, lib, settings, local, toast, incognito, fmtTime, fmtViews, ago, thumb, normVideo, pickThumb, fmtCount, localUrl, safeHtml, linkify, dropCache, PUBLIC, INSTANCE_PUBLIC, GUEST, signOut, localLibrary, IPHONE, IPAD, siteName, KEEP, kept, modeReady, SERVER_SETTINGS, SERVER_VERSION, STREAM_SERVERS, releaseUrl } from "./util.js";
import { state, card, metaLine, chAvatar, channelCard, playlistCard, norm, remember, known, fillProgress, clearWatchedCache, infinite, avatar, subBtn, isSub, navigate, popup, mi, videoMenu, dialog, loadLib, setList, pageCleanup, renderGuideSubs, blockChannel, hideVideos, hideImported, hiddenSettled, askText, confirmDialog, refresh } from "./core.js";
import { SB_CATS } from "./player.js";
import { SPEEDS } from "./speed.js";
import { $t, LANG, LANGS, LOCALE, REGION, fmtShort, langLabel } from "./i18n.js";
import { bgFallback } from "./avatars.js";
import { LOCAL_SORTS, viewLimit, refineSearch, searchSourceSort } from "./search-filters.js";
import { musicFilter, homeMusicFilter, withTimeout, serverHomeUsable, recRestart } from "./homerec.js";
import { matchesLanguage, recommendationPager } from "./recommendation-language.js";
import { watchState } from "./watch.js";

const grid = (cls = "") => `<div class="vgrid ${cls}"></div>`;
const spinner = `<div class="loading"><div class="spinner"></div></div>`;
const skel = (n = 12) => `<div class="sk"><i class="skt"></i><i class="skl"></i><i class="skl s"></i></div>`.repeat(n);
const skelRows = (n = 6) => `<div class="sk row"><i class="skt"></i><div><i class="skl"></i><i class="skl s"></i><i class="skl s"></i></div></div>`.repeat(n);
const empty = (ic, msg, extra = "") => `<div class="empty">${icon(ic)}<p>${msg}</p>${extra}</div>`;

function append(box, list, kind, extra) {
  box.insertAdjacentHTML("beforeend", list.map((v) => card(v, kind, extra)).join(""));
  fillProgress(box);
}

// feed item (the server's digest of the RSS feeds) -> card object
const feedNorm = (items) => remember(items.map((x) => normVideo({ ...x, authorThumb: state.lib.subs[x.authorId]?.thumb })));

// ---------------------------------------------------------------- home
const CHIPS = [
  ["all", $t("전체")], ["live", $t("실시간")], ["music", $t("음악")], ["news", $t("뉴스")], ["game", $t("게임")],
  ["sports", $t("스포츠")], ["learn", $t("학습")], ["fashion", $t("패션·뷰티")], ["movie", $t("영화")], ["cook", $t("요리")],
  ["recent", $t("최근에 업로드된 동영상")], ["watched", $t("감상한 동영상")],
];
// chips that open YouTube's own topic page (the server reads it): its shelves, in YouTube's order
const CHIP_TOPIC = { live: "live", music: "music", news: "news", game: "gaming", sports: "sports", learn: "learning", fashion: "fashion" };
const CHIP_SEARCH = {
  live: { q: $t("라이브"), features: "live", sort: "relevance" },
  music: { q: $t("음악"), date: "week", sort: "relevance" },
  news: { q: $t("뉴스"), date: "today", sort: "relevance" },
  sports: { q: $t("스포츠 하이라이트"), date: "week", sort: "relevance" },
  movie: { q: $t("영화 리뷰"), date: "month", sort: "relevance" },
  cook: { q: $t("요리 레시피"), date: "month", sort: "relevance" },
  learn: { q: $t("강의"), date: "month", sort: "relevance" },
  fashion: { q: $t("패션·뷰티"), date: "week", sort: "relevance" },
};

function topicFallback(chip) {
  if (chip === "game") return async () => {
    const items = await api(`/api/v1/trending?region=${REGION}&type=gaming`, { ttl: 600000 });
    return norm(items).filter((v) => matchesLanguage(v, settings));
  };
  return recommendationPager(async (page) => {
    const query = new URLSearchParams({ ...CHIP_SEARCH[chip], type: "video", region: REGION, page });
    return norm(await api(`/api/v1/search?${query}`, { ttl: 300000 }));
  }, settings, 12);
}

// TV mode: the videos Home showed when it was left. It mixes them anew each time and leaves out the one just watched, so
// Back would find neither that video nor its place
let homeLeft = null;
const homeSet = () => JSON.stringify(["recLanguages", "hideUnknownLanguage", "homeRelated", "homeTrending", "homeMusic"].map((k) => settings[k]));      // what its mix is made with

export async function home(page, m, alive, restoring) {
  // calm mode: the home screen is just your subscriptions, newest first
  const chip = settings.calm ? "recent" : new URLSearchParams(location.search).get("chip") || "all";
  page.innerHTML = `<div class="chips">${CHIPS.map(([k, l]) => `<a class="chip ${k === chip ? "on" : ""}" href="/?chip=${k}" data-nav>${l}</a>`).join("")}</div>
    <div class="shorts-shelf" hidden></div><div data-ctx="home">${grid("home")}</div>`;
  const box = $(".vgrid", page);
  box.innerHTML = skel();
  await state.libReady;
  const later = [];   // parts filled in after the grid (the greeting's half-watched row, Shorts)
  let pool = [];
  let more = null;
  // on a TV what was left half-watched comes first. Asked for along with the list and there before it, so that nothing
  // moves down under the remote; a slow answer doesn't hold up the list, the row is then there at the next visit
  const tv = document.documentElement.classList.contains("tv");
  let drawn = false;
  const half = tv && chip === "all" && !settings.calm && settings.homeContinue !== false
    ? import("./hero.js").then((h) => h.continueRow($(".shorts-shelf", page), () => alive() && !drawn)).catch(() => { }) : null;
  // a topic: YouTube's shelves for it; when the region has none (News in some countries) or the
  // server can't reach YouTube, the search or trending list below as before
  if (CHIP_TOPIC[chip] && await topicShelves(box, CHIP_TOPIC[chip], alive, chip)) return;
  const key = window.history.state?.k, was = restoring && key && homeLeft?.k === key && homeLeft.set === homeSet() ? homeLeft : null;
  if (was) pool = was.pool;
  else if (chip === "all") {
    pool = (await homeMix()).filter((v) => matchesLanguage(v, settings));
  } else if (chip === "recent") {
    const f = await lib("feed", { ttl: 60000 });
    pool = feedNorm(f.items.filter((x) => !x.short));
  } else if (chip === "watched") {
    const h = await lib("hist?n=200", { ttl: 30000 });
    pool = remember(h.items.map(normVideo));
  } else {
    const next = topicFallback(chip);
    pool = await next();
    if (chip !== "game") more = async () => { const r = await next(); append(box, r, "grid", ""); return r.length > 0; };
  }
  if (half) await Promise.race([half, new Promise((r) => setTimeout(r, 1500))]);
  drawn = true;
  if (!alive()) return;
  box.innerHTML = "";
  if (!pool.length) {
    if (chip === "all" && settings.recLanguages.length && !settings.hideShorts && settings.homeShorts !== false) {
      await shortsShelf($(".shorts-shelf", page), alive);
      if (!alive() || !$(".shorts-shelf", page).hidden) return;
    }
    box.outerHTML = chip === "recent" || (chip === "all" && !settings.recLanguages.length)
      ? empty("subs", $t("구독한 채널이 없어서 보여줄 영상이 아직 없어요. 검색해서 마음에 드는 채널을 구독해 보세요."), `<a class="pill" href="/feed/channels" data-nav>${$t("구독 가져오기")}</a>`)
      : empty("info", $t("영상이 없어요"));
    return;
  }
  // TubeHaus 1.5: today's picks large across the top, then the rest as before
  if (chip === "all" && !settings.calm && document.documentElement.dataset.look === "2" && !tv) {
    const { hero } = await import("./hero.js");
    if (!alive()) return;
    later.push(hero($(".shorts-shelf", page)));
  }
  // render a bit more on every scroll instead of everything at once
  let i = 0;
  const step = () => { const part = pool.slice(i, i + 24); i += 24; if (homeLeft?.pool === pool) homeLeft.n = i; append(box, part, "grid", ""); return i < pool.length; };
  const upTo = was?.n || 0;
  if (chip === "all" && document.documentElement.classList.contains("tv")) homeLeft = { k: key, set: homeSet(), pool, n: 0 };
  step();
  while (i < upTo && i < pool.length) step();
  infinite(box, async () => (i < pool.length ? step() : more ? more() : false));
  if (chip === "all" && !settings.calm && !settings.hideShorts && settings.homeShorts !== false) later.push(shortsShelf($(".shorts-shelf", page), alive));
  return { settled: Promise.allSettled(later) };   // for refresh(): the parts that fill in after this
}

// the logo on Home: Home again with fresh videos, as on YouTube (the old ones stay until the new ones are in)
export function refreshHome() {
  for (const k of ["/yt/feed", "/yt/hist", "/yt/topic", "/yt/home", "/trending", "/api/v1/search?"]) dropCache(k);
  return refresh();
}

export async function topicShelves(box, key, alive, chip = "") {
  let d;
  try { d = await lib(`topic?key=${key}&region=${REGION}&hl=${LANG}`, { ttl: 900000, quiet: true }); } catch { return false; }
  if (!alive()) return true;
  // Only Home passes a chip. The separate Music page also uses these shelves.
  let hidden = 0;
  const shelves = (d.shelves || []).map((s) => {
    const items = s.items || [];
    const raw = norm(items.filter((x) => x.type === "video"));
    const vids = chip ? raw.filter((v) => matchesLanguage(v, settings)) : raw;
    hidden += raw.length - vids.length;
    const byId = new Map(vids.map((v) => [v.id, v]));
    // keep YouTube's order of videos and playlists
    return { title: s.title, list: items.map((x) => (x.type === "playlist" ? { pl: x } : byId.get(x.videoId))).filter(Boolean) };
  }).filter((s) => s.list.length);
  if (!shelves.length) return false;
  const SHOW = document.documentElement.classList.contains("tv") ? 6 : 8;   // two rows of a wide window (a TV has three videos in one); the rest behind "N more"
  // Topic shelves have no continuation. Top up with the same fallback as an empty topic.
  if (hidden) {
    const ids = new Set(shelves.flatMap((s) => s.list.map((x) => x.id)).filter(Boolean));
    if (ids.size < SHOW && hidden >= ids.size) {
      const extra = await topicFallback(chip)().catch(() => []);
      if (!alive()) return true;
      const list = extra.filter((v) => !ids.has(v.id));
      if (list.length) shelves.push({ title: "", list });
    }
  }
  const cardOf = (x) => (x.pl ? playlistCard(x.pl) : card(x, x.short ? "short" : "grid"));
  const wrap = el(`<div class="topic"></div>`);
  wrap.innerHTML = shelves.map((s, i) => {
    const shorts = s.list.every((x) => x.short);
    const body = shorts
      ? `<div class="shorts-row">${s.list.map(cardOf).join("")}</div>`
      : `<div class="vgrid">${s.list.map((x, k) => (k < SHOW ? cardOf(x) : cardOf(x).replace(/^<div class="card/, '<div hidden class="card'))).join("")}</div>`
        + (s.list.length > SHOW ? `<button class="pill ghost topic-more">${$t("{0}개 더보기", s.list.length - SHOW)}</button>` : "");
    return `<section class="topic-shelf">${s.title ? `<div class="shelf-h"><b>${esc(s.title)}</b></div>` : ""}${body}</section>`;
  }).join("");
  wrap.addEventListener("click", (e) => {
    const b = e.target.closest(".topic-more");
    if (!b) return;
    const sec = b.closest(".topic-shelf");
    const open = !sec.classList.toggle("open");
    const cards = $$(".vgrid > .card", sec);
    cards.forEach((c, k) => { if (k >= SHOW) c.hidden = open; });
    b.textContent = open ? $t("{0}개 더보기", cards.length - SHOW) : $t("간략히 보기");
  });
  box.replaceWith(wrap);
  fillProgress(wrap);
  return true;
}

function shuffle(a) {
  for (let i = a.length - 1; i > 0; i--) { const j = Math.floor(Math.random() * (i + 1)); [a[i], a[j]] = [a[j], a[i]]; }
  return a;
}

async function homeMix() {
  const S = settings, wantRel = S.homeRelated !== false, wantTrend = S.homeTrending !== false;
  // the account's own order from this server, when switched on for it (#267); anything else: the mix below
  if (!PUBLIC && state.lib.rec?.learn && state.lib.rec?.home) {
    const r = await withTimeout(lib(`home?n=${S.recLanguages.length ? 200 : 120}&region=${REGION}&hl=${LANG}&rel=${wantRel ? 1 : 0}&trend=${wantTrend ? 1 : 0}`,
      { quiet: true, ttl: 120000 }), 2500);
    if (serverHomeUsable(r)) {
      let items = remember(r.items.map((x) => normVideo({ ...x, authorThumb: state.lib.subs[x.authorId]?.thumb })));
      if (S.homeMusic === false) {
        const f = await withTimeout(lib("feed", { ttl: 120000 }), 2500);   // most often in the cache already
        items = homeMusicFilter(items, f?.items && feedNorm(f.items.filter((x) => !x.short)));
      }
      return items;
    }
  }
  const trendP = wantTrend ? api(`/api/v1/trending?region=${REGION}`, { ttl: 600000 }).catch(() => []) : Promise.resolve([]);
  const [feed, hist] = await Promise.allSettled([
    lib("feed", { ttl: 120000 }),
    lib("hist?n=6", { ttl: 30000 }),
  ]);
  const watched = new Set();
  const histItems = hist.status === "fulfilled" ? hist.value.items : [];
  histItems.forEach((h) => watched.add(h.id));
  const feedItems = feed.status === "fulfilled" ? feedNorm(feed.value.items.filter((x) => !x.short)) : [];
  const hasUnwatched = feedItems.some((v) => !watched.has(v.id));
  // related videos of recently watched ones = recommendations to your taste; when unwatched subscription
  // items are ready, cap the wait so cold YouTube lookups never block first paint (they still warm the cache)
  const cap = (p, fb) => (hasUnwatched ? Promise.race([p, new Promise((r) => setTimeout(() => r(fb), 250))]) : p);
  const [relRes, trendVal] = await Promise.all([
    Promise.allSettled(histItems.slice(0, wantRel ? 2 : 0).map((h) => cap(api(`/api/v1/videos/${h.id}`, { ttl: 1800000 }), null))),
    cap(trendP, []),
  ]);
  const rel = relRes.filter((r) => r.status === "fulfilled" && r.value).map((r) => norm(r.value.recommendedVideos || []));
  const pools = [
    feedItems.filter((v) => Date.now() / 1000 - v.published < 7 * 86400),
    ...rel,
    // popular videos in a new order each time: without subscriptions or history (a guest) they are most of
    // Home, which otherwise looked the same on every visit (Discord: "the home page never updates for guests")
    shuffle(norm(trendVal || [])),
    feedItems.filter((v) => Date.now() / 1000 - v.published >= 7 * 86400),
  ].map((p) => p.filter((v) => !watched.has(v.id)));
  // a channel whose recent uploads are mostly songs is a music channel: its other videos go too
  if (S.homeMusic === false) pools.forEach((p, k) => { pools[k] = musicFilter(p, feedItems); });
  const out = [], seen = new Set();
  let added = true;
  while (added) {
    added = false;
    for (const p of pools) {
      // mix: two from the subscription feed, then one of the rest
      for (let k = 0; k < (p === pools[0] ? 2 : 1); k++) {
        const v = p.shift();
        if (!v) break;
        added = true;
        if (!seen.has(v.id)) { seen.add(v.id); out.push(v); }
      }
    }
  }
  return out;
}

export function shortsQueue(ids, source, channel = "") {
  sessionStorage.setItem("yt.shortsCh", channel);
  sessionStorage.setItem("yt.shortsCtx", JSON.stringify(ids));
  sessionStorage.setItem("yt.shortsSource", source);
}

export async function popularShorts(options) {
  const next = recommendationPager(async (page) => norm(await api(`/api/v1/search?q=%23shorts&type=video&duration=short&region=${REGION}&sort=views&date=week&page=${page}`, { ttl: 600000 })), settings, 6, options);
  return (await next()).map((v) => ({ ...v, short: true }));
}

async function shortsShelf(box, alive) {
  try {
    const f = await lib("feed", { ttl: 120000 });
    if (!alive()) return;
    let list = [];
    try {
      const r = await lib(`shorts/next?n=${settings.recLanguages.length ? 30 : 12}&region=${REGION}`, { quiet: true });
      list = norm(r.items).filter((v) => matchesLanguage(v, settings)).slice(0, 12).map((v) => ({ ...v, short: true }));
    } catch { }
    if (!alive()) return;
    if (list.length < 6) {
      const subs = feedNorm(f.items.filter((x) => x.short && matchesLanguage(x, settings)));
      list = [...new Map(list.concat(subs).map((v) => [v.id, v])).values()].slice(0, 12);
    }
    if (list.length < 6) {
      const s = await popularShorts().catch(() => []);
      if (!alive()) return;
      list = [...new Map(list.concat(s).map((v) => [v.id, v])).values()].slice(0, 12);
      remember(list);
    }
    if (!list.length) return;
    box.hidden = false;
    box.innerHTML = `<div class="shelf-h">${icon("shorts", "red")}<b>Shorts</b></div><div class="shorts-row">${list.map((v) => card(v, "short")).join("")}</div>`;
    fillProgress(box);
    shortsQueue(list.map((v) => v.id), "recommended");
  } catch { }
}

// ---------------------------------------------------------------- search
const FILTERS = {
  date: [$t("업로드 날짜"), [["", $t("전체")], ["hour", $t("지난 1시간")], ["today", $t("오늘")], ["week", $t("이번 주")], ["month", $t("이번 달")], ["year", $t("올해")]]],
  type: [$t("구분"), [["all", $t("전체")], ["video", $t("동영상")], ["channel", $t("채널")], ["playlist", $t("재생목록")], ["movie", $t("영화")]]],
  duration: [$t("길이"), [["", $t("전체")], ["short", $t("4분 미만")], ["medium", $t("4~20분")], ["long", $t("20분 초과")]]],
  features: [$t("기능별"), [["live", $t("실시간")], ["4k", "4K"], ["hd", "HD"], ["subtitles", $t("자막")], ["creative_commons", $t("크리에이티브 커먼즈")], ["360", "360°"], ["vr180", "VR180"], ["3d", "3D"], ["hdr", "HDR"], ["location", $t("위치")], ["purchased", $t("구매함")]]],
  sort: [$t("정렬기준"), [["relevance", $t("관련성")], ["date", $t("업로드 날짜")], ["views", $t("조회수")], ["views_asc", $t("조회수 낮은순")], ["date_asc", $t("오래된 업로드순")], ["rating", $t("평점")]]],
};
export async function search(page, m, alive) {
  const sp = new URLSearchParams(location.search);
  const q = sp.get("search_query") || sp.get("q") || "";
  $("#q").value = q;
  if (q) document.title = q + " - " + siteName();
  if (!q) { page.innerHTML = empty("search", $t("검색어를 입력하세요")); return; }
  const f = { date: sp.get("date") || "", type: sp.get("type") || "all", duration: sp.get("duration") || "", features: (sp.get("features") || "").split(",").filter(Boolean), sort: sp.get("sort") || "relevance", min_views: viewLimit(sp.get("min_views")), max_views: viewLimit(sp.get("max_views")) };
  if (!FILTERS.sort[1].some(([v]) => v === f.sort)) f.sort = "relevance";
  const ranged = f.min_views !== "" || f.max_views !== "";
  // fewest views / oldest first and the view range are worked out here over the loaded results: videos only
  const localMode = ranged || LOCAL_SORTS.has(f.sort);
  if (localMode) f.type = "video";
  const tv = document.documentElement.classList.contains("tv");
  const query = (nf) => {
    const u = new URLSearchParams({ search_query: q });
    for (const [k, v] of Object.entries(nf)) { const s = Array.isArray(v) ? v.join(",") : v; if (s !== "" && !(k === "type" && s === "all") && !(k === "sort" && s === "relevance")) u.set(k, s); }
    if (!tv) u.set("filters", "1");                           // the filter panel stays open after a pick
    return "/results?" + u;
  };
  const open = sp.get("filters") === "1" && !tv;
  const active = (f.date ? 1 : 0) + (f.type !== "all" ? 1 : 0) + (f.duration ? 1 : 0) + f.features.length + (f.sort !== "relevance" ? 1 : 0) + (ranged ? 1 : 0);
  // a filter picked (or taken back): what follows from it for the others
  const picked = (o, k, v) => {
    const on = k === "features" ? o.features.includes(v) : o[k] === v;
    const nf = { ...o, features: [...o.features] };
    if (k === "features") nf.features = on ? nf.features.filter((x) => x !== v) : [...nf.features, v];
    else nf[k] = on && v && k !== "type" && k !== "sort" ? "" : v;
    if (k === "type" && !["all", "video"].includes(v)) {          // channels and playlists have no view counts
      nf.min_views = nf.max_views = "";
      if (LOCAL_SORTS.has(nf.sort)) nf.sort = "relevance";
    }
    if (k === "min_views" && nf.max_views !== "" && +nf.min_views > +nf.max_views) nf.max_views = "";      // (a TV shows no maximum to correct)
    if (LOCAL_SORTS.has(nf.sort) || nf.min_views !== "" || nf.max_views !== "") nf.type = "video";
    return nf;
  };
  // on a TV the header with its box is not there: the words stand over the results, and OK on them changes them
  const words = tv ? `<button class="sp-q" aria-label="${esc($t("검색"))}: ${esc(q)}">${icon("search")}<span dir="auto">${esc(q)}</span>${icon("keyboard")}</button>` : "";
  page.innerHTML = `<div class="search-page"><div class="sp-top">${words}<button class="pill ghost filt" aria-expanded="${open}">${$t("{0} 필터{1}", icon("tune"), active ? ` (${active})` : "")}</button></div>
    <div class="filters"${open ? "" : " hidden"}></div><p class="search-note" role="status" hidden></p><div class="results"></div><button class="pill search-more" hidden>${esc($t("결과 더 불러오기"))}</button></div>`;
  const filt = $(".filters", page);
  filt.innerHTML = Object.entries(FILTERS).map(([k, [title, opts]]) => `<div class="fcol"><h4>${title}</h4>${opts.map(([v, l]) => {
    const on = k === "features" ? f.features.includes(v) : f[k] === v;
    return `<a href="${esc(query(picked(f, k, v)))}" data-nav class="${on ? "on" : ""}">${l}${on && v && k !== "type" && k !== "sort" ? " " + icon("close") : ""}</a>`;
  }).join("")}</div>`).join("") + `<form class="view-range fcol"><h4>${$t("조회수 범위")}</h4>
    <label>${$t("최소 조회수")}<input name="min_views" type="number" min="0" step="1" inputmode="numeric" value="${f.min_views}" placeholder="0"></label>
    <label>${$t("최대 조회수")}<input name="max_views" type="number" min="0" step="1" inputmode="numeric" value="${f.max_views}" placeholder="${esc($t("제한 없음"))}"></label>
    <div class="vr-act"><button class="pill" type="submit">${$t("적용")}</button>${ranged ? `<a class="pill ghost" href="${esc(query({ ...f, min_views: "", max_views: "" }))}" data-nav>${$t("범위 지우기")}</a>` : ""}</div></form>`;
  const rf = $(".view-range", filt), minI = $("[name=min_views]", rf), maxI = $("[name=max_views]", rf);
  const check = () => maxI.setCustomValidity(minI.value !== "" && maxI.value !== "" && +minI.value > +maxI.value ? $t("최대 조회수는 최소 조회수 이상이어야 해요") : "");
  minI.oninput = maxI.oninput = check;
  rf.onsubmit = (e) => {
    e.preventDefault();
    check();
    if (!rf.reportValidity()) return;
    const nf = { ...f, min_views: viewLimit(minI.value), max_views: viewLimit(maxI.value) };
    if (nf.min_views !== "" || nf.max_views !== "") nf.type = "video";
    navigate(query(nf));
  };
  $(".filt", page).onclick = (e) => { filt.hidden = !filt.hidden; e.currentTarget.setAttribute("aria-expanded", String(!filt.hidden)); };
  if (tv) import("./tvhome.js").then((m) => {
    if (!alive()) return;
    $(".sp-q", page).onclick = (e) => m.openSearch(e.currentTarget);
    const views = [$t("최소 조회수"), [["", $t("전체")], ...[1e4, 1e5, 1e6].map((n) => [String(n), fmtCount(n) + "+"])]];
    $(".filt", page).onclick = () => m.filterDialog(FILTERS, f, views, picked, (nf) => navigate(query(nf)));
  });
  const box = $(".results", page), note = $(".search-note", page), more = $(".search-more", page);
  box.innerHTML = skelRows();
  let pg = 1;
  const url = (n) => {
    const u = new URLSearchParams({ q, page: n, region: REGION, type: f.type, sort: searchSourceSort(f.sort) });
    if (f.date) u.set("date", f.date);
    if (f.duration) u.set("duration", f.duration);
    if (f.features.length) u.set("features", f.features.join(","));
    return "/api/v1/search?" + u;
  };
  // YouTube's own suggestion shelves sent with a search ("People also watched"...): apart from the results, under
  // the title YouTube gave them and said to be from YouTube, or hidden (#409); unmarked results stay where they were
  const hideSugg = () => !!local.get("srHideSugg", false);
  const suggBlock = (list) => {
    if (!list.length) return "";
    if (hideSugg()) return `<p class="sub sr-sugg-off">${$t("YouTube 추천 {0}개 숨김", list.length)} <button class="pill ghost sr-sugg-tog">${$t("보기")}</button></p>`;
    const groups = new Map();
    for (const x of list) { if (!groups.has(x.section)) groups.set(x.section, []); groups.get(x.section).push(x); }
    return [...groups].map(([title, xs]) => `<section class="you-sec sr-sugg"><div class="you-h"><div><h3 dir="auto">${esc(title)}</h3><div class="sub">${$t("YouTube가 보탠 추천이에요. 검색어의 결과가 아니에요")}</div></div><button class="pill ghost sr-sugg-tog">${$t("숨기기")}</button></div>
      <div class="hrow">${xs.map((x) => card(remember([normVideo(x)])[0], "grid")).join("")}</div></section>`).join("");
  };
  box.addEventListener("click", (e) => {
    if (!e.target.closest(".sr-sugg-tog")) return;
    local.set("srHideSugg", !hideSugg());
    navigate(location.pathname + location.search, { replace: true });
  });
  const draw = (list, sugg = true) => {
    const extra = sugg ? list.filter((x) => x.type === "video" && x.section) : [];
    if (sugg) list = list.filter((x) => !(x.type === "video" && x.section));
    const html = list.map((x) => {
      if (x.type === "channel") return channelCard(x);
      if (x.type === "playlist") return `<div class="row-pl">${playlistCard(x)}</div>`;
      if (x.type === "hashtag") return "";
      const v = remember([normVideo(x)])[0];
      return card(v, "row");
    }).join("") + suggBlock(extra);
    box.insertAdjacentHTML("beforeend", html);
    fillProgress(box);
  };
  const first = await api(url(1), { ttl: 120000 });
  if (!alive()) return;
  box.innerHTML = "";
  if (localMode) {
    // the order changes as more results come in, so the list is drawn again each time and grows by a button
    const loaded = [], seen = new Set();
    const render = (items) => {
      for (const x of items) if (x.videoId && !seen.has(x.videoId)) { seen.add(x.videoId); loaded.push(x); }
      const done = !items.length;                     // an empty page ends the search; no matches doesn't
      const hits = refineSearch(loaded, f);
      box.innerHTML = "";
      if (hits.length) draw(hits, false);
      else box.innerHTML = empty("search", $t("불러온 결과에 맞는 동영상이 없어요"));
      note.hidden = false;
      note.textContent = $t("불러온 동영상 {0}개 중 {1}개가 맞아요. 이 정렬과 조회수 범위는 불러온 결과 안에서만 적용돼요.", loaded.length, hits.length) + (done ? " " + $t("더 불러올 결과가 없어요") : "");
      more.hidden = done;
    };
    render(first);
    more.onclick = async () => {
      more.disabled = true;
      try {
        const next = await api(url(pg + 1), { ttl: 120000 });
        if (!alive()) return;
        pg++;
        render(next);
      } catch (e) { if (alive()) toast(e.message); }
      finally { more.disabled = false; }
    };
  } else {
    if (!first.length) { box.innerHTML = empty("search", $t("검색결과가 없습니다"), `<p class='sub'>${$t("다른 검색어를 시도하거나 필터를 지워 보세요")}</p>`); return; }
    draw(first);
    infinite(box, async () => { const r = await api(url(++pg), { ttl: 120000 }); if (!alive()) return false; draw(r); return r.length > 0; });
  }
  // search history (this device); none in incognito
  if (incognito.on) return;
  const h = local.get("sh", []).filter((x) => x !== q);
  h.unshift(q);
  local.set("sh", h.slice(0, 30));
}

// ---------------------------------------------------------------- channel
const ucidCache = new Map();
async function resolveChannel(path) {
  // /channel/UC.., /@handle, /c/name, /user/name → UC id
  const m = path.match(/^\/channel\/(UC[\w-]{22})/);
  if (m) return m[1];
  const key = (path.match(/^\/(@[^/]+|c\/[^/]+|user\/[^/]+)/) || [path])[0];
  if (ucidCache.has(key)) return ucidCache.get(key);
  const r = await api(`/api/v1/resolveurl?url=${encodeURIComponent("https://www.youtube.com" + decodeURIComponent(key))}`, { ttl: 86400000 });
  if (!r.ucid) throw new Error($t("채널을 찾을 수 없어요"));
  ucidCache.set(key, r.ucid);
  return r.ucid;
}
const CTABS = [["", $t("홈")], ["videos", $t("동영상")], ["shorts", "Shorts"], ["streams", $t("라이브")], ["playlists", $t("재생목록")], ["community", $t("게시물")]];
export async function channel(page, m, alive) {
  page.innerHTML = spinner;
  const path = location.pathname;
  const ucid = await resolveChannel(path);
  const tabM = path.match(/\/(videos|shorts|streams|playlists|community|search)$/);
  const tab = tabM ? tabM[1] : "";
  const c = await api(`/api/v1/channels/${ucid}`, { ttl: 600000 });
  if (!alive()) return;
  document.title = (c.author || "") + " - " + siteName();
  const av = pickThumb(c.authorThumbnails, 176);
  const banner = c.authorBanners?.length ? localUrl([...c.authorBanners].sort((a, b) => b.width - a.width)[0].url) : "";
  const base = `/channel/${ucid}`;
  const tabsAvail = new Set((c.tabs || ["videos", "shorts", "streams", "playlists"]).map((t) => t.toLowerCase()).filter((t) => !((settings.calm || settings.hideShorts) && t === "shorts")));
  const sp = new URLSearchParams(location.search);
  page.innerHTML = `
    <div class="channel">
      ${banner ? `<div class="banner" style="background-image:url('${esc(banner)}')"></div>` : ""}
      <div class="ch-head">${avatar(av, "xxl")}
        <div class="ch-info"><h1 dir="auto">${esc(c.author)}${c.authorVerified ? icon("verified", "vf") : ""}</h1>
          <div class="s">${c.channelHandle ? `<b><bdi>${esc(c.channelHandle)}</bdi></b> • ` : ""}${esc($t("구독자 {0}명", fmtSubCount(c.subCount)))}${c.totalViews ? " • " + esc(fmtViews(c.totalViews)) : ""}</div>
          <div class="ch-desc" dir="auto">${esc((c.description || "").split("\n")[0].slice(0, 120))}${c.description ? ` <button class="more-about">${$t("더보기")}</button>` : ""}</div>
          <div class="ch-btns">${subBtn(ucid, c.author, av, true)}<a class="pill ghost" href="https://www.youtube.com/channel/${esc(ucid)}" target="_blank" rel="noopener">${icon("open")}</a></div>
        </div>
      </div>
      <div class="ctabs">${CTABS.filter(([k]) => !k || tabsAvail.has(k) || (k === "videos")).map(([k, l]) => `<a href="${base}${k ? "/" + k : ""}" data-nav class="${k === tab ? "on" : ""}">${l}</a>`).join("")}
        <form class="ch-search"><button type="button">${icon("search")}</button><input placeholder="${$t("검색")}" value="${esc(tab === "search" ? sp.get("query") || "" : "")}"></form></div>
      <div class="ch-body"></div>
    </div>`;
  $(".more-about", page)?.addEventListener("click", () => dialog(`<div class="dh"><b>${esc(c.author)}</b><button data-close>${icon("close")}</button></div>
    <div class="about">${linkify(c.description || "")}<hr><p>${c.joined ? $t("가입일: ") + new Date(c.joined * 1000).toLocaleDateString(LOCALE) : ""}</p><p>${c.totalViews ? fmtViews(c.totalViews) : ""}</p><p>youtube.com/channel/${esc(ucid)}</p></div>`));
  if (banner) bgFallback($(".banner", page), banner);
  const sf = $(".ch-search", page);
  sf.onsubmit = (e) => { e.preventDefault(); const v = sf.querySelector("input").value.trim(); if (v) navigate(`${base}/search?query=${encodeURIComponent(v)}`); };
  sf.querySelector("button").onclick = () => sf.classList.add("open") || sf.querySelector("input").focus();
  const body = $(".ch-body", page);

  if (tab === "") {
    const lv = norm(c.latestVideos || []);
    body.innerHTML = (lv.length ? `<h3 class="sec">${$t("최신 동영상")}</h3><div class="vgrid">${lv.slice(0, 12).map((v) => card(v, "grid")).join("")}</div>` : "") +
      (c.relatedChannels?.length ? `<h3 class="sec">${$t("추천 채널")}</h3><div class="chan-row">${c.relatedChannels.map((r) => `<a href="/channel/${esc(r.authorId)}" data-nav class="chan-mini">${avatar(pickThumb(r.authorThumbnails, 176), "xl")}<span>${esc(r.author)}</span></a>`).join("")}</div>` : "");
    fillProgress(body);
    if (!lv.length) body.innerHTML = empty("info", $t("아직 동영상이 없는 채널이에요"));
    return;
  }
  if (tab === "playlists") {
    body.innerHTML = `<div class="vgrid"></div>`;
    const g = $(".vgrid", body);
    let cont = "";
    const load = async () => {
      const r = await api(`/api/v1/channels/${ucid}/playlists${cont ? "?continuation=" + encodeURIComponent(cont) : ""}`, { ttl: 600000 });
      g.insertAdjacentHTML("beforeend", (r.playlists || []).map(playlistCard).join(""));
      cont = r.continuation;
      return !!cont;
    };
    if (await load()) infinite(g, load);
    if (!g.children.length) body.innerHTML = empty("playlists", $t("재생목록이 없어요"));
    return;
  }
  if (tab === "community") {
    body.innerHTML = spinner;
    try {
      const r = await api(`/api/v1/channels/${ucid}/community`, { ttl: 600000 });
      body.innerHTML = `<div class="posts">${(r.comments || []).map((p) => `<div class="post"${document.documentElement.classList.contains("tv") ? ` data-tvfocus tabindex="0"` : ""}>${avatar(av, "sm")}<div><b dir="auto">${esc(p.author)}</b> <span class="s">${esc(p.publishedText || "")}</span>
        <div class="pc">${safeHtml(p.contentHtml || esc(p.content))}</div>
        ${p.attachment?.imageThumbnails ? `<img class="pimg" loading="lazy" src="${esc(pickThumb(p.attachment.imageThumbnails, 600))}">` : ""}
        ${p.attachment?.type === "video" && p.attachment.videoId ? card(remember([normVideo(p.attachment)])[0], "row") : ""}
        <div class="s">${icon("like")} ${esc(p.likeCount ?? "")}</div></div></div>`).join("") || empty("chat", $t("게시물이 없어요"))}</div>`;
      fillProgress(body);
    } catch { body.innerHTML = empty("chat", $t("게시물을 불러오지 못했어요")); }
    return;
  }
  if (tab === "search") {
    const qq = sp.get("query") || "";
    body.innerHTML = `<div class="results"></div>`;
    const g = $(".results", body);
    let pg = 1;
    const load = async () => { const r = norm(await api(`/api/v1/channels/${ucid}/search?q=${encodeURIComponent(qq)}&page=${pg++}`, { ttl: 300000 })); append(g, r, "row"); return r.length > 0; };
    if (await load()) infinite(g, load);
    if (!g.children.length) body.innerHTML = empty("search", $t("검색결과가 없어요"));
    return;
  }
  // videos | shorts | streams
  const sort = sp.get("sort") || "newest";
  const listId = `CH:${ucid}:${tab}:${sort}`;
  body.innerHTML = (tab !== "shorts" ? `<div class="chips small">${[["newest", $t("최신순")], ["popular", $t("인기순")], ["oldest", $t("날짜순")]].map(([k, l]) =>
    `<a class="chip ${k === sort ? "on" : ""}" href="${base}/${tab}?sort=${k}" data-nav>${l}</a>`).join("")}<button class="chip playall">${icon("play", "sm")}${$t("모두 재생")}</button></div>` : "") + `<div class="vgrid ${tab === "shorts" ? "shorts-grid" : ""}"></div>`;
  // Play all: the tab's videos one after another in the order picked (#395)
  $(".playall", body)?.addEventListener("click", async (e) => {
    e.currentTarget.disabled = true;
    try {
      const p = await loadPlaylist(listId);
      if (p.videos[0]) navigate(`/watch?v=${p.videos[0].id}&list=${encodeURIComponent(listId)}&index=1`);
      else toast($t("동영상이 없어요"));
    } catch { toast($t("영상을 불러오지 못했어요. 잠시 뒤 다시 시도해 주세요.")); }
    if (alive()) e.currentTarget.disabled = false;
  });
  const g = $(".vgrid", body);
  let cont = "";
  const load = async () => {
    const r = await api(`/api/v1/channels/${ucid}/${tab}?sort_by=${sort}${cont ? "&continuation=" + encodeURIComponent(cont) : ""}`, { ttl: 300000 });
    if (!alive()) return false;
    let list = norm(r.videos || []);
    if (tab === "shorts") list = list.map((v) => ({ ...v, short: true }));
    remember(list);
    append(g, list, tab === "shorts" ? "short" : "grid");
    if (tab === "shorts") {
      shortsQueue($$("[data-vid]", g).map((x) => x.dataset.vid), "channel", ucid);
    }
    cont = r.continuation;
    return !!cont && list.length > 0;
  };
  if (await load()) infinite(g, load);
  if (!g.children.length) body.innerHTML = empty("info", $t("동영상이 없어요"));
}
const fmtSubCount = (n) => (n == null ? "?" : fmtShort(+n));

// ---------------------------------------------------------------- playlist
export async function loadPlaylist(id, seed) {
  // WL / LL / my playlists (HP…) / YouTube playlists (PL…, RD… mixes)
  if (id === "WL" || id === "LL") {
    await state.libReady;
    const items = id === "WL" ? state.lib.wl : state.lib.likes;
    return { id, mine: true, title: id === "WL" ? $t("나중에 볼 동영상") : $t("좋아요 표시한 동영상"), author: $t("나"), videos: remember(items.map(normVideo)) };
  }
  if (id === "QUEUE") {
    const { queue } = await import("./core.js");
    return { id, mine: true, title: $t("현재 재생목록"), author: $t("나"), videos: remember(queue.get().map(normVideo)) };
  }
  if (/^(HP|SH)/.test(id)) {   // SH...: another account's, shared with this one (#668)
    const p = await lib("pl?id=" + encodeURIComponent(id), { ttl: 5000 });
    return { id, mine: true, title: p.title, author: p.owner && p.owner !== p.me ? p.owner : $t("나"), updated: p.updated, videos: remember(p.items.map(normVideo)),
      share: p.owner ? { owner: p.owner, me: p.me, members: p.members || [], invited: p.invited || [] } : null,
      by: Object.fromEntries(p.items.filter((x) => x.by).map((x) => [x.id, x.by])) };
  }
  if (/^CH:/.test(id)) return channelList(id);
  if (/^RD/.test(id)) {
    // the video a mix (RDEM…, RDGMEM…) was last started from, so its later videos load the same mix, after a reload too
    try { if (seed) sessionStorage.setItem("yt.mix." + id, seed); else seed = sessionStorage.getItem("yt.mix." + id); } catch { }
    const p = await api(`/api/v1/mixes/${id}${seed ? `?seed=${seed}` : ""}`, { ttl: 600000 });
    return { id, title: p.title || $t("믹스"), author: "YouTube", videos: norm(p.videos || []) };
  }
  return ytList(id);
}
// a YouTube playlist: its first page at once, then the rest of its first 500 (as before, when all of them came before
// anything was shown), and later ones as they're wanted: more() loads the next page (the playlist page as it's
// scrolled, the watch page near the end). Kept for 10 minutes, so the pages loaded stay from video to video and back.
const YTL = new Map();
async function ytList(id) {
  const had = YTL.get(id);
  // kept 10 minutes from its last use, 30 at most: then asked for again, as it may have changed
  if (had && Date.now() - had.at < 600000 && Date.now() - had.born < 1800000) { had.at = Date.now(); return had; }
  const p = await api(`/api/v1/playlists/${id}`, { ttl: 600000 });
  const pl = { id, title: p.title, author: p.author, authorId: p.authorId, desc: p.description, count: p.videoCount, views: p.viewCount, updated: p.updated, videos: norm(p.videos || []), page: 1, busy: null, at: Date.now(), born: Date.now() };
  // whether there's a next page: the server says (hasMore); YouTube's count is known in some languages only
  const next = (r, n) => r.hasMore ?? (pl.count || 0) > n;
  pl.next = next(p, pl.videos.length);
  pl.more = () => pl.busy || (pl.busy = (async () => {
    if (!pl.next) return false;
    const r = await api(`/api/v1/playlists/${id}?page=${pl.page + 1}`, { ttl: 600000 });
    // one video twice in a list is kept twice, as YouTube numbers them; but not twice in a row across two pages, where
    // the server kept one page longer than the other and the list moved in between
    const add = norm(r.videos || []);
    if (add.length && add[0].id === pl.videos.at(-1)?.id) add.shift();
    pl.videos.push(...add);
    pl.page++;
    pl.next = pl.page < 50 && (r.videos || []).length > 0 && next(r, pl.videos.length);
    // the watch page may wait for it: its video ended on the last one loaded ("plmore" in watch.js)
    if (add.length) dispatchEvent(new CustomEvent("plmore", { detail: pl }));
    return add.length > 0 || pl.next;
  })().finally(() => { pl.busy = null; }));
  pl.ready = plFill(pl, 500);
  for (const [k, v] of YTL) if (Date.now() - v.at >= 600000) YTL.delete(k);
  YTL.set(id, pl);
  return pl;
}
// a list with more(): load on until it holds n videos (or has no more)
export async function plFill(p, n) {
  while (p?.more && p.videos.length < n && await p.more().catch(() => false));
}
// how many a list has: YouTube's count, or the ones loaded when there are more of them (some are hidden, or the count
// wasn't understood)
export const plTotal = (p) => Math.max(p.count || 0, p.videos.length);
// a channel's tab played as a list, in the order picked there (#395): CH:<channel id>:<tab>:<sort>. Kept for the
// visit, and longer as it is played: more() loads the next page, which the watch page asks for near the end.
const CHL = new Map();
async function channelList(id) {
  if (CHL.has(id)) return CHL.get(id);
  const [, ucid, tab, sort] = id.split(":");
  const p = { id, title: "", author: "", authorId: ucid, videos: [], cont: "", busy: null };
  p.more = () => p.busy || (p.busy = (async () => {
    if (p.cont === null) return false;
    const r = await api(`/api/v1/channels/${encodeURIComponent(ucid)}/${encodeURIComponent(tab || "videos")}?sort_by=${encodeURIComponent(sort || "newest")}${p.cont ? "&continuation=" + encodeURIComponent(p.cont) : ""}`, { ttl: 300000 });
    const seen = new Set(p.videos.map((v) => v.id));
    const add = norm(r.videos || []).filter((v) => !v.live && !v.upcoming && !seen.has(v.id));
    remember(add);
    p.videos.push(...add);
    p.cont = r.continuation && (r.videos || []).length ? r.continuation : null;
    return add.length > 0;
  })().finally(() => { p.busy = null; }));
  await p.more();
  if (p.cont !== null && p.videos.length < 60) await p.more().catch(() => { });
  p.author = p.videos.find((v) => v.author)?.author || "";
  const what = { videos: $t("동영상"), streams: $t("라이브"), shorts: "Shorts" }[tab] || tab;
  const order = { newest: $t("최신순"), popular: $t("인기순"), oldest: $t("날짜순") }[sort] || "";
  p.title = [p.author, what, order].filter(Boolean).join(" · ");
  CHL.set(id, p);
  return p;
}
export async function playlist(page, m, alive, restoring) {
  const id = new URLSearchParams(location.search).get("list");
  if (!id) return navigate("/feed/playlists", { replace: true });
  page.innerHTML = spinner;
  const p = await loadPlaylist(id);
  // back to a long list scrolled down: its first 500 before it's shown, so the place comes back
  const k = history.state?.k;
  if (restoring && p.ready && k && JSON.parse(sessionStorage.getItem("yt.scroll") || "{}")[k] > 0) await p.ready;
  if (!alive()) return;
  document.title = (p.title || "") + " - " + siteName();
  const first = p.videos[0];
  const ctxParam = (v, i) => `&list=${encodeURIComponent(id)}&index=${i + 1}`;
  const heroLine = () => $t("동영상 {0}개{1}{2}", plTotal(p), p.views ? " • " + fmtViews(p.views) : "", p.updated ? " • " + $t("{0} 업데이트", ago(p.updated)) : "");
  const row = (v, i) => `<div class="plrow" data-vid="${esc(v.id)}"><span class="idx">${i + 1}</span>${card(v, "row", ctxParam(v, i)).replace('class="card row"', 'class="card row slim"')}${p.share?.members.length && p.by[v.id] ? `<small class="pl-who" dir="auto" title="${esc($t("{0} 님이 추가함", p.by[v.id]))}">${esc(p.by[v.id])}</small>` : ""}</div>`;
  page.innerHTML = `<div class="plpage" ${p.mine ? `data-pl="${esc(id === "WL" ? "wl" : id === "LL" ? "likes" : id)}" data-ctx="pl"` : ""}>
    <aside class="pl-hero" style="--cover:url('${first ? thumb(first.id) : ""}')"><div class="pl-hero-in">
      ${first ? `<a href="/watch?v=${first.id}${ctxParam(first, 0)}" data-nav class="pl-cover"><img src="${thumb(first.id)}" alt=""><span>${$t("{0} 모두 재생", icon("play"))}</span></a>` : ""}
      <h1 dir="auto">${esc(p.title)}</h1>
      <div class="pl-by">${p.authorId ? `<a href="/channel/${esc(p.authorId)}" data-nav dir="auto">${esc(p.author)}</a>` : esc(p.author || "")}</div>
      <div class="s">${heroLine()}</div>
      ${p.share?.members.length ? `<div class="s" dir="auto">${esc($t("함께 쓰는 사람: {0}", [p.share.owner, ...p.share.members].join(", ")))}</div>` : ""}
      ${p.desc ? `<div class="pl-desc">${esc(p.desc)}</div>` : ""}
      <div class="pl-btns">
        ${first ? `<a class="pill white" href="/watch?v=${first.id}${ctxParam(first, 0)}" data-nav>${$t("{0} 모두 재생", icon("play"))}</a><button class="pill ghost shuf">${$t("{0} 셔플", icon("shuffle"))}</button>` : ""}
        ${p.mine && /^HP/.test(id) ? `<button class="pill ghost ren">${icon("notes")}</button><button class="pill ghost del">${icon("trash")}</button>` : ""}
        ${p.share ? (p.share.owner === p.share.me ? `<button class="pill ghost people">${icon("account")}${$t("함께 쓰기")}</button>` : `<button class="pill ghost leave">${$t("나가기")}</button>`) : ""}
      </div></div></aside>
    <div class="pl-list"><div class="pl-rows">${p.videos.map(row).join("") || empty("playlists", $t("재생목록에 동영상이 없어요"))}</div></div></div>`;
  fillProgress(page);
  // a long YouTube playlist: the rest of its first 500 when they're there, later pages as it's scrolled
  const rows = $(".pl-rows", page);
  const show = () => {
    const n = rows.querySelectorAll(".plrow").length;
    if (p.videos.length <= n) return;
    rows.insertAdjacentHTML("beforeend", p.videos.slice(n).map((v, k) => row(v, n + k)).join(""));
    $(".pl-hero .s", page).textContent = heroLine();
    fillProgress(page);
  };
  // a video taken out of it, or put back in the save dialog: the rows move, with their numbers and places in the list
  const listed = (e) => {
    const { list, v: x, on } = e.detail;
    if (!alive() || list !== $(".plpage", page)?.dataset.pl) return;
    const i = p.videos.findIndex((v) => v.id === x.id), at = document.activeElement;
    if (on ? i >= 0 : i < 0) return;
    const had = at === document.body || rows.contains(at), y = scrollY;
    // put back where the server puts it: first in Watch later and the liked ones, last in a playlist
    p.videos = !on ? p.videos.filter((v) => v.id !== x.id) : list === "wl" || list === "likes" ? [x, ...p.videos] : [...p.videos, x];
    if (on && p.share) p.by[x.id] = p.share.me;
    if (p.count) p.count += on ? 1 : -1;
    if (!p.videos.length || !$(".pl-cover", page)) return navigate(location.pathname + location.search, { replace: true });   // empty (the page says so), or no longer
    rows.innerHTML = p.videos.map(row).join("");
    $(".pl-hero .s", page).textContent = heroLine();
    const f = p.videos[0], img = thumb(f.id);
    $$(".pl-cover, .pl-btns a.white", page).forEach((a) => (a.href = `/watch?v=${f.id}${ctxParam(f, 0)}`));
    $(".pl-cover img", page).src = img;
    $(".pl-hero", page).style.setProperty("--cover", `url('${img}')`);
    fillProgress(page);
    scrollTo(0, y);
    if (!on && had && document.documentElement.classList.contains("tv")) {
      const all = $$(".plrow", rows), th = (r) => r.querySelector(".th");   // a hidden video's row has no picture
      (all.slice(i).map(th).find(Boolean) || all.slice(0, i).reverse().map(th).find(Boolean))?.focus({ preventScroll: true });
    }
  };
  addEventListener("listed", listed);
  pageCleanup.push(() => removeEventListener("listed", listed));
  if (p.ready && p.videos.length) {
    p.ready.then(() => {
      if (!alive()) return;
      show();
      if (!p.next) rows.parentElement.querySelector(".sentinel")?.remove();   // all there: no spinner below them
    });
    infinite(rows, async () => {   // the next page when it's there (the one coming, or one more); its spinner shows meanwhile
      if (p.videos.length <= rows.querySelectorAll(".plrow").length) await p.more();
      if (!alive()) return false;
      show();
      return !!p.next;
    });
  }
  $(".shuf", page)?.addEventListener("click", async (e) => {
    const b = e.currentTarget;
    b.disabled = true;
    await p.ready;   // a long YouTube playlist: shuffled from its first 500 at least, as before
    b.disabled = false;
    if (!alive()) return;
    const i = Math.floor(Math.random() * p.videos.length);
    sessionStorage.setItem("yt.shuffle", id);
    navigate(`/watch?v=${p.videos[i].id}${ctxParam(p.videos[i], i)}`);
  });
  $(".people", page)?.addEventListener("click", () => peopleDialog(id, p, () => alive() && navigate(location.pathname + location.search, { replace: true })));
  $(".leave", page)?.addEventListener("click", async () => {
    if (!(await confirmDialog($t("\"{0}\" 재생목록에서 나갈까요?", p.title), $t("나가기")))) return;
    try { await lib("pl/join", { method: "POST", body: { id, on: false } }); } catch (e) { return toast(e.message); }
    delete state.lib.playlists[id];
    navigate("/feed/playlists", { replace: true });
  });
  // someone else's changes to a shared playlist show by themselves, while the page is looked at
  if (p.share?.members.length) {
    const t = setInterval(async () => {
      if (!alive()) return clearInterval(t);
      if (document.hidden || $("#modal.show")) return;
      const now = await lib("pl?id=" + encodeURIComponent(id), { quiet: true }).catch(() => null);
      if (!now || !alive() || now.updated === p.updated) return;
      clearInterval(t);
      dropCache("/yt/pl?");
      refresh();
    }, 15000);
    pageCleanup.push(() => clearInterval(t));
  }
  $(".del", page)?.addEventListener("click", async () => {
    if (!(await confirmDialog($t("\"{0}\" 재생목록을 삭제할까요?", p.title), $t("삭제")))) return;
    await lib("pl/del", { method: "POST", body: { id } });
    delete state.lib.playlists[id];
    toast($t("재생목록을 삭제했어요"));
    navigate("/feed/playlists", { replace: true });
  });
  $(".ren", page)?.addEventListener("click", async () => {
    const t = await askText($t("새 이름"), p.title);
    if (!t || !t.trim()) return;
    const r = await lib("pl/rename", { method: "POST", body: { id, title: t.trim() } });
    state.lib.playlists[id] = r.playlist;
    $(".pl-hero h1", page).textContent = t.trim();
  });
}

// who a playlist is shared with (#668): its owner adds accounts of this server and takes them out
function peopleDialog(id, p, done) {
  let changed = false;
  const { box } = dialog(`<div class="dh"><b>${$t("함께 쓰기")}</b><button data-close>${icon("close")}</button></div>
    <p class="sub">${$t("이 서버의 다른 계정을 초대하면 함께 동영상을 넣고 뺄 수 있어요")}</p><div class="pl-people"></div>
    <div class="newform"><input maxlength="24" autocapitalize="none" spellcheck="false" placeholder="${$t("사용자 이름")}"><button class="pill blue inv">${$t("초대하기")}</button></div>`,
    { cls: "narrow", onClose: () => changed && done() });
  const list = box.querySelector(".pl-people"), inp = box.querySelector("input");
  const draw = (s) => {
    list.innerHTML = [...s.members.map((u) => [u, ""]), ...s.invited.map((u) => [u, $t("초대를 보냈어요")])]
      .map(([u, note]) => `<div class="pl-person"><span dir="auto">${esc(u)}</span><small>${note}</small><button class="pill ghost" data-u="${esc(u)}">${$t("빼기")}</button></div>`).join("");
  };
  const send = async (what, user) => {
    try { draw(await lib(what, { method: "POST", body: { id, user } })); changed = true; dropCache("/yt/pl?"); return true; }
    catch (e) { toast(e.message); }
  };
  draw(p.share);
  list.onclick = (e) => { const b = e.target.closest("[data-u]"); if (b) send("pl/uninvite", b.dataset.u); };
  const add = async () => { const u = inp.value.trim(); if (u && (await send("pl/invite", u))) inp.value = ""; };
  box.querySelector(".inv").onclick = add;
  inp.onkeydown = (e) => { if (e.key === "Enter") add(); };
}

// ---------------------------------------------------------------- subscriptions
export async function subscriptions(page, m, alive) {
  await state.libReady;
  // groups (#171): a tab each, "All" first; the one picked is remembered
  const groups = state.lib.groups || [];
  const want = new URLSearchParams(location.search).get("g") ?? local.get("subsGroup", "");
  // "Ungrouped" (#468): the channels in no group, as a group of its own; a group's name is trimmed, so it can't be "\0"
  const NONE = "\0";
  const grouped = new Set(groups.flatMap((g) => g.channels));
  const group = groups.find((g) => g.name === want) || (want === NONE && groups.length ? { name: NONE, channels: Object.keys(state.lib.subs).filter((c) => !grouped.has(c)) } : null);
  local.set("subsGroup", group ? group.name : "");
  const inGroup = (cid) => !group || group.channels.includes(cid);
  const subs = Object.entries(state.lib.subs).filter(([id]) => inGroup(id));
  const tabs = groups.length ? `<div class="chips small sub-groups"><a class="chip ${group ? "" : "on"}" href="/feed/subscriptions?g=" data-nav>${$t("전체")}</a>${groups.map((g) =>
    `<a class="chip ${group === g ? "on" : ""}" href="/feed/subscriptions?g=${encodeURIComponent(g.name)}" data-nav>${esc(g.name)}</a>`).join("")}<a class="chip ${group?.name === NONE ? "on" : ""}" href="/feed/subscriptions?g=%00" data-nav>${$t("그룹 없음")}</a></div>` : "";
  page.innerHTML = `<div class="feedhead"><h2>${$t("최신순")}</h2><a class="pill ghost" href="/feed/channels" data-nav>${$t("관리")}</a></div>${tabs}
    <div class="sub-strip">${subs.slice(0, 30).map(([id, s]) => `<a href="/channel/${esc(id)}" data-nav>${avatar(s.thumb, "md")}<span dir="auto">${esc(s.name)}</span></a>`).join("")}</div>
    <div class="shorts-shelf" hidden></div>${grid()}`;
  const box = $(".vgrid", page);
  if (!subs.length) {
    box.outerHTML = group ? empty("subs", $t("이 그룹에 채널이 없어요"), `<a class="pill" href="/feed/channels" data-nav>${$t("그룹 관리")}</a>`)
      : empty("subs", $t("구독한 채널이 없어요"), `<a class="pill" href="/feed/channels" data-nav>${$t("구독 가져오기")}</a>`);
    return;
  }
  box.innerHTML = skel();
  const f = await lib("feed", { ttl: 60000 });
  if (!alive()) return;
  box.innerHTML = "";
  const all = feedNorm(f.items).filter((v) => inGroup(v.authorId));
  const vids = all.filter((v) => !v.short);
  const shorts = all.filter((v) => v.short).slice(0, 12);
  if (shorts.length) {
    const sh = $(".shorts-shelf", page);
    sh.hidden = false;
    sh.innerHTML = `<div class="shelf-h">${icon("shorts", "red")}<b>Shorts</b></div><div class="shorts-row">${shorts.map((v) => card(v, "short")).join("")}</div>`;
    fillProgress(sh);
    shortsQueue(shorts.map((v) => v.id), "subscriptions");
  }
  let i = 0;
  const step = () => { append(box, vids.slice(i, i + 30), "grid"); i += 30; return i < vids.length; };
  step();
  infinite(box, async () => step());
  if (!vids.length) box.outerHTML = empty("subs", f.updating ? $t("구독 채널의 새 영상을 모으는 중이에요. 잠시 뒤 새로고침해 주세요.") : $t("새 영상이 없어요"));
}

export async function channelsMgr(page) {
  await state.libReady;
  const draw = () => {
    const subs = Object.entries(state.lib.subs).sort((a, b) => a[1].name.localeCompare(b[1].name, LANG));
    page.innerHTML = `<div class="narrow-page"><h2>${$t("구독 채널 {0}개", subs.length)}</h2>
      <div class="imp"><button class="pill ghost file">${$t("{0} 파일에서 가져오기", icon("upload"))}</button>
      <button class="pill ghost exp">${$t("{0} 내보내기", icon("download"))}</button>
      <input type="file" class="impfile" hidden multiple accept=".json,.csv,.opml,.xml,.db,.txt,.html">
      <form class="addch"><input placeholder="${$t("채널 주소나 @핸들 (예: @MBCNEWS11)")}"><button class="pill">${$t("추가")}</button></form></div>
      ${PUBLIC ? `<p class="sub pub-note">${GUEST ? $t("로그인하지 않았어요. 구독과 기록은 이 브라우저에만 저장돼요. 로그인하면 계정에 저장돼서 다른 기기에서도 이어져요.") + ` <a href="/login?r=${encodeURIComponent(location.pathname + location.search)}">${$t("로그인")}</a> · <a href="/signup?r=${encodeURIComponent(location.pathname + location.search)}">${$t("계정 만들기")}</a>` : $t("공개 서버예요. 구독과 기록은 이 브라우저에만 저장되고 서버에는 남지 않아요. 브라우저 데이터를 지우면 사라지니 가끔 내보내기로 백업해 두세요.")}</p>` : ""}
      <p class="sub imp-hint">${esc($t("구글 Takeout (구독 CSV, 시청 기록), Invidious, NewPipe, FreeTube, OPML, TubeHaus 백업 파일과 영상 링크를 한 줄에 하나씩 적은 .txt 파일을 가져올 수 있어요"))}</p>
      ${subs.length ? `<div class="grp-head"><b>${$t("그룹")}</b><span class="sub">${$t("채널을 그룹으로 나누면 구독 화면에 그룹마다 탭이 생겨요")}</span></div>
      <div class="chips small grp-list">${(state.lib.groups || []).map((g) => `<span class="chip">${esc(g.name)} · ${g.channels.filter((c) => state.lib.subs[c]).length}<button class="grp-del" data-g="${esc(g.name)}" title="${$t("삭제")}">${icon("close")}</button></span>`).join("")}<button class="chip grp-new">+ ${$t("새 그룹")}</button></div>` : ""}
      <div class="chlist">${subs.map(([id, s]) => `<div class="chrow"><a href="/channel/${esc(id)}" data-nav>${avatar(s.thumb, "md")}<span dir="auto">${esc(s.name)}</span></a><span class="chrow-b"><button class="pill ghost grp-pick" data-c="${esc(id)}">${$t("그룹")}${groupCount(id)}</button>${subBtn(id, s.name, s.thumb)}</span></div>`).join("") || `<p class='sub'>${$t("아직 없어요")}</p>`}</div></div>`;
    page.querySelectorAll(".grp-pick").forEach((b) => (b.onclick = () => groupPicker(b.dataset.c, draw)));
    page.querySelectorAll(".grp-del").forEach((b) => (b.onclick = async () => {
      if (!(await confirmDialog($t("“{0}” 그룹을 지울까요? 채널 구독은 그대로예요.", b.dataset.g), $t("지우기")))) return;
      await saveGroups((state.lib.groups || []).filter((g) => g.name !== b.dataset.g));
      draw();
    }));
    const nb = $(".grp-new", page);
    if (nb) nb.onclick = async () => {
      const n = (await askText($t("새 그룹 이름"))).trim().slice(0, 100);
      if (!n) return;
      if (!(state.lib.groups || []).some((g) => g.name === n)) await saveGroups([...(state.lib.groups || []), { name: n, channels: [] }]);
      draw();
    };
    $(".file", page).onclick = () => $(".impfile", page).click();
    // the picker is emptied: picking the same file again (after a failed import, say) is a change too
    $(".impfile", page).onchange = async (e) => { const f = [...e.target.files]; e.target.value = ""; if (await importFiles(f)) draw(); };
    $(".exp", page).onclick = exportDialog;
    $(".addch", page).onsubmit = async (e) => {
      e.preventDefault();
      const v = $(".addch input", page).value.trim();
      if (!v) return;
      try {
        let path = v.replace(/^https?:\/\/(www\.|m\.)?youtube\.com/, "");
        if (!path.startsWith("/")) path = v.startsWith("@") ? "/" + v : v.startsWith("UC") ? "/channel/" + v : "/@" + v;
        const ucid = await resolveChannel(path);
        const c = await api(`/api/v1/channels/${ucid}`, { ttl: 600000 });
        const { setSub } = await import("./core.js");
        await setSub(ucid, c.author, pickThumb(c.authorThumbnails, 176), true);
        draw();
      } catch (ex) { toast(ex.message); }
    };
  };
  draw();
}
const groupCount = (cid) => { const n = (state.lib.groups || []).filter((g) => g.channels.includes(cid)).length; return n ? ` · ${n}` : ""; };
// the whole set of groups saved at once (the server and the browser's own library take the same shape)
async function saveGroups(groups) {
  try {
    const r = await lib("groups", { method: "POST", body: { groups } });
    state.lib.groups = r.groups || groups;
  } catch (e) { toast(e.message); }
}
// tick the groups a channel is in; a new one can be made right here
export function groupPicker(cid, done) {
  const name = state.lib.subs[cid]?.name || $t("그룹");
  const { box } = dialog(`<div class="dh"><b>${esc(name)}</b><button data-close>${icon("close")}</button></div>
    <div class="grp-dlg"></div>
    <form class="grp-add"><input placeholder="${$t("새 그룹")}" maxlength="100"><button class="pill">${$t("추가")}</button></form>`, { onClose: done });
  const paint = () => {
    $(".grp-dlg", box).innerHTML = (state.lib.groups || []).map((g, i) =>
      `<label class="grp-row"><input type="checkbox" data-i="${i}" ${g.channels.includes(cid) ? "checked" : ""}><span>${esc(g.name)}</span></label>`).join("")
      || `<p class="sub">${$t("아직 그룹이 없어요")}</p>`;
    box.querySelectorAll(".grp-row input").forEach((c) => (c.onchange = async () => {
      const gs = (state.lib.groups || []).map((g, i) => (i === +c.dataset.i
        ? { ...g, channels: c.checked ? [...new Set([...g.channels, cid])] : g.channels.filter((x) => x !== cid) } : g));
      await saveGroups(gs);
    }));
  };
  $(".grp-add", box).onsubmit = async (e) => {
    e.preventDefault();
    const n = $(".grp-add input", box).value.trim().slice(0, 100);
    if (!n) return;
    const gs = state.lib.groups || [];
    const old = gs.find((g) => g.name === n);
    await saveGroups(old ? gs.map((g) => (g === old ? { ...g, channels: [...new Set([...g.channels, cid])] } : g)) : [...gs, { name: n, channels: [cid] }]);
    $(".grp-add input", box).value = "";
    paint();
  };
  paint();
}
// Your data is never stuck here: export everything, import from other apps
export function exportDialog() {
  // public instance: the library lives in this browser, so send it along and let the server only convert it
  const f = (fmt, label, desc) => PUBLIC
    ? `<button class="exp-row" data-fmt="${fmt}"><b>${label}</b><span>${desc}</span></button>`
    : `<a class="exp-row" href="/api/p/yt/export?format=${fmt}" download><b>${label}</b><span>${desc}</span></a>`;
  const { box } = dialog(`<div class="dh"><b>${$t("데이터 내보내기")}</b><button data-close>${icon("close")}</button></div>
    <div class="exp-list">
      ${f("tubehaus", $t("TubeHaus 백업"), $t("구독, 시청 기록, 이어보기, 재생목록, 좋아요까지 전부. 그대로 다시 가져올 수 있어요"))}
      ${f("invidious", $t("Invidious 형식"), $t("구독, 시청 기록, 재생목록. Invidious 와 그 앱들에서 가져올 수 있어요"))}
      ${f("csv", "CSV", $t("구독 목록 (구글 Takeout 과 같은 형식)"))}
      ${f("opml", "OPML", $t("구독 목록 (RSS 리더용)"))}
    </div>`);
  box.querySelectorAll("button.exp-row").forEach((b) => (b.onclick = async () => {
    const r = await fetch("/api/p/yt/export", { method: "POST", credentials: "same-origin", headers: { "Content-Type": "application/json" },
      // with its "Not interested" videos, kept apart from the library in this browser (#622)
      body: JSON.stringify({ format: b.dataset.fmt, lib: { ...localLibrary(), hidden: [...state.hidden] } }) });
    const name = (r.headers.get("Content-Disposition") || "").match(/filename="([^"]+)"/)?.[1] || "tubehaus-export";
    const a = el(`<a href="${URL.createObjectURL(await r.blob())}" download="${esc(name)}" hidden></a>`);
    document.body.append(a); a.click(); a.remove();
  }));
}
// Takeout's watch-history.html can be hundreds of MB, more than a request may carry: only the cells that
// name a video are sent (the newest 20000, all the server keeps), the rest of the page is markup
function slimTakeout(text) {
  if (text.length >= 8e6 && /^\s*\[/.test(text)) {
    // watch-history.json: the newest 20000 entries (Takeout lists newest first)
    try { const a = JSON.parse(text); if (Array.isArray(a) && a[0] && "titleUrl" in a[0]) return JSON.stringify(a.slice(0, 20000)); } catch { }
    return text;
  }
  // watch-history.html starts with its HTML; a list of links never does, whatever its comment lines hold
  if (text.length < 8e6 || !/^[\s\u0085]*</.test(text) || !text.includes('<div class="content-cell') || !text.includes("youtube.com/watch?v=")) return text;
  const out = [];
  let pos = 0;
  while (out.length < 20000) {
    const i = text.indexOf('<div class="content-cell', pos);
    if (i < 0) break;
    const k = text.indexOf("</div>", i);
    if (k < 0) break;
    pos = k + 6;
    const cell = text.slice(i, pos);
    if (cell.includes("youtube.com/watch?v=")) out.push(cell);
  }
  return out.length ? "<html><body>" + out.join(" ") + "</body></html>" : text;
}
export async function importFile(file) { return importFiles(file ? [file] : []); }
// several at once: Takeout gives one CSV per playlist
export async function importFiles(files) {
  files = [...(files || [])];
  if (!files.length) return false;
  toast($t("가져오는 중..."));
  const sum = { subs: 0, playlists: 0, hist: 0, likes: 0, wl: 0, hidden: 0 };
  let ok = 0, err = null, lost = "";
  for (const file of files) {
    try {
      const text = slimTakeout(await file.text());
      await hiddenSettled();      // "Not interested" and Undo made before reach the server first (#622)
      const res = await lib("import", { method: "POST", body: { name: file.name, text } });
      // "Not interested" (#622): the server says how many it took; a backup merged in this browser brings the list
      if (Array.isArray(res.hidden)) res.hidden = hideImported(res.hidden);
      if (res.hidden < 0) throw new Error(lost = $t("저장 실패: ") + $t("다시 시도"));
      for (const k in sum) sum[k] += res[k] || 0;
      ok++;
    } catch (e) { err = e; }
  }
  if (!ok) { toast(err ? err.message : ""); return false; }
  await loadLib();
  dropCache("/yt/");
  const n = [sum.subs, sum.playlists, sum.hist, sum.likes, sum.wl];
  toast((sum.hidden ? $t("가져왔어요: 구독 {0}개, 재생목록 {1}개, 시청 기록 {2}개, 좋아요 표시한 동영상 {3}개, 나중에 볼 동영상 {4}개, '관심 없음' {5}개", ...n, sum.hidden)
    : $t("가져왔어요: 구독 {0}개, 재생목록 {1}개, 시청 기록 {2}개, 좋아요 표시한 동영상 {3}개, 나중에 볼 동영상 {4}개", ...n))
    + (lost && " · " + lost));      // another file's hidden videos couldn't be stored in this browser: it says so too
  return true;
}
// ---------------------------------------------------------------- history
export async function history(page, m, alive) {
  page.innerHTML = `<div class="histpage"><div class="hist-main" data-ctx="hist"><h2>${$t("시청 기록")}</h2><div class="results"></div></div>
    <aside class="hist-side"><form class="hs">${icon("search")}<input placeholder="${$t("시청 기록 검색")}"></form>
      <button class="side-btn clear">${$t("{0} 모든 시청 기록 지우기", icon("trash"))}</button>
      <button class="side-btn shreset">${$t("{0} 추천 초기화", icon("shorts"))}</button></aside></div>`;
  const box = $(".results", page);
  let off = 0, q = "";
  const groupName = (at) => {
    const d = new Date(at * 1000), now = new Date();
    const days = Math.floor((new Date(now.toDateString()) - new Date(d.toDateString())) / 86400000);
    return days === 0 ? $t("오늘") : days === 1 ? $t("어제") : days < 7 ? d.toLocaleDateString(LOCALE, { weekday: "long" }) : d.toLocaleDateString(LOCALE, { year: now.getFullYear() === d.getFullYear() ? undefined : "numeric", month: "long", day: "numeric" });
  };
  let lastGroup = "";
  const load = async () => {
    const r = await lib(`hist?n=40&o=${off}&q=${encodeURIComponent(q)}`);
    off += r.items.length;
    const html = r.items.map((h) => {
      const g = groupName(h.at);
      const v = remember([normVideo(h)])[0];
      const head = g !== lastGroup ? `<h3 class="sec">${esc(g)}</h3>` : "";
      lastGroup = g;
      return head + card(v, "row");
    }).join("");
    box.insertAdjacentHTML("beforeend", html);
    fillProgress(box);
    return r.items.length === 40;
  };
  const restart = async () => { off = 0; lastGroup = ""; box.innerHTML = ""; while (pageCleanup.length) pageCleanup.pop()(); $$(".sentinel", page).forEach((s) => s.remove()); if (await load()) infinite(box, load); if (!box.children.length) box.innerHTML = empty("history", q ? $t("검색결과가 없어요") : $t("시청 기록이 없어요")); };
  await restart();
  $(".hs", page).onsubmit = (e) => { e.preventDefault(); q = $(".hs input", page).value.trim(); restart(); };
  $(".clear", page).onclick = async () => {
    if (!(await confirmDialog($t("모든 기기의 시청 기록을 지울까요? (이어보기 위치도 지워져요)"), $t("지우기")))) return;
    await lib("hist/del", { method: "POST", body: { all: true } });
    clearWatchedCache();
    toast($t("시청 기록을 지웠어요"));
    restart();
  };
  $(".shreset", page).onclick = async () => {
    if (!(await confirmDialog($t("추천을 처음부터 다시 배울까요? 이 라이브러리를 쓰는 모든 기기에 적용돼요"), $t("{0} 추천 초기화", "").trim()))) return;
    await lib("rec/reset", { method: "POST", body: {} });
    recRestart(watchState, Date.now());   // what plays now counts from here on
    dropCache("/yt/home");
    toast($t("추천을 초기화했어요"));
  };
}

// ---------------------------------------------------------------- you (library)
export async function you(page, m, alive) {
  await state.libReady;
  const [h, kp] = await Promise.all([lib("hist?n=20", { ttl: 15000 }).catch(() => ({ items: [] })), kept()]);
  if (!alive()) return;
  const keptList = Object.values(kp).map(keptVideo);
  const L = state.lib;
  const pls = Object.entries(L.playlists).sort((a, b) => (b[1].updated || 0) - (a[1].updated || 0));
  // a row of the grey box: the icon in a circle, the name, a line under it, an arrow
  const row = (ic, title, sub, href) => `<a class="grow" href="${href}" data-nav><span class="gic">${icon(ic)}</span><span class="gtx"><b>${title}</b>${sub ? `<small>${esc(sub)}</small>` : ""}</span>${icon("right")}</a>`;
  const shelf = (title, href, list, kind = "grid") => `<section class="you-sec"><div class="you-h"><h3>${title}</h3>${href ? `<a class="pill ghost" href="${href}" data-nav>${$t("모두 보기")}</a>` : ""}</div>
    <div class="hrow">${list.length ? list.map((v) => card(v, kind)).join("") : `<p class='sub'>${$t("아직 없어요")}</p>`}</div></section>`;
  page.innerHTML = `<div class="youpage">
    <div class="you-top">${avatar("", "xxl")}<div><h1>${$t("나")}</h1><div class="s">${$t("이 집 서버에 저장되어 모든 기기에서 같아요 · 구독 {0} · 재생목록 {1}", Object.keys(L.subs).length, pls.length)}</div></div></div>
    ${shelf($t("기록"), "/feed/history", remember(h.items.map(normVideo)).slice(0, 12))}
    <div class="rgroup">
      ${row("history", $t("기록"), "", "/feed/history")}
      ${row("later", $t("나중에 볼 동영상"), $t("동영상 {0}개{1}{2}", L.wl.length, "", ""), "/playlist?list=WL")}
      ${row("like", $t("좋아요 표시한 동영상"), $t("동영상 {0}개{1}{2}", L.likes.length, "", ""), "/playlist?list=LL")}
      ${row("playlists", $t("재생목록"), $t("재생목록 {0}개", pls.length), "/feed/playlists")}
      ${KEEP && !PUBLIC ? row("download", $t("서버에 보관한 동영상"), $t("동영상 {0}개{1}{2}", keptList.length, "", ""), "/feed/saved") : ""}
      ${row("subs", $t("구독 관리"), $t("구독 채널 {0}개", Object.keys(L.subs).length), "/feed/channels")}
      ${row("gear", $t("설정"), "", "/settings")}
    </div>
    <section class="you-sec"><div class="you-h"><h3>${$t("재생목록")}</h3><a class="pill ghost" href="/feed/playlists" data-nav>${$t("모두 보기")}</a></div>
      <div class="hrow">${[["WL", $t("나중에 볼 동영상"), L.wl], ["LL", $t("좋아요 표시한 동영상"), L.likes]].map(([id, t, items]) => playlistCard({ id, title: t, count: items.length, first: items[0]?.id, author: $t("비공개") })).join("")}
      ${pls.map(([id, p]) => playlistCard({ id, title: p.title, count: p.count, first: p.first, author: plWho(p) })).join("")}</div></section>
    ${shelf($t("나중에 볼 동영상"), "/playlist?list=WL", remember(L.wl.map(normVideo)).slice(0, 12))}
    ${shelf($t("좋아요 표시한 동영상"), "/playlist?list=LL", remember(L.likes.map(normVideo)).slice(0, 12))}
    ${keptList.length ? shelf($t("서버에 보관한 동영상"), "/feed/saved", remember(keptList).slice(0, 12)) : ""}
  </div>`;
  fillProgress(page);
}
// a video kept on the server (#126), as a card shows it
const keptVideo = (x) => normVideo({ videoId: x.id, title: x.title, author: x.author, authorId: x.authorId, lengthSeconds: x.len });
// the videos kept on the server (#126): they play from the server's file on every device; deleting frees the space
export async function saved(page, m, alive) {
  const r = await api("/api/p/yt/saved", { quiet: true }).catch(() => ({ items: [], used: 0, max: 0 }));
  if (!alive()) return;
  const gb = (n) => (n / 1e9).toFixed(n >= 1e10 ? 0 : 1) + " GB";
  page.innerHTML = `<div class="feedhead"><h2>${$t("서버에 보관한 동영상")}</h2><span class="sub">${$t("{0} / {1} 사용", gb(r.used || 0), gb(r.max || 0))}</span></div>
    ${r.items.length ? `<div class="vgrid">${r.items.map((x) => `<div class="keptv">${card(remember([keptVideo(x)])[0], "grid")}
      <div class="keptm"><small>${x.height ? x.height + "p · " : ""}${gb(+x.size || 0)}</small><button class="pill ghost kdel" data-id="${esc(x.id)}">${icon("trash")}${$t("삭제")}</button></div></div>`).join("")}</div>`
      : empty("download", $t("아직 없어요"), `<p class="sub">${$t("동영상의 오프라인 저장에서 '서버에 보관'을 고르면 여기에 남아요")}</p>`)}`;
  page.querySelectorAll(".kdel").forEach((b) => (b.onclick = async () => {
    if (!(await confirmDialog($t("서버에서 이 동영상 파일을 지울까요?"), $t("삭제")))) return;
    b.disabled = true;
    try {
      await api("/api/p/yt/saved/del", { method: "POST", body: { id: b.dataset.id } });
      kept(true);
      b.closest(".keptv").remove();
      if (!page.querySelector(".keptv")) navigate("/feed/saved", { replace: true });
      toast($t("지웠어요"));
    } catch (e) { b.disabled = false; toast(e.message); }
  }));
  fillProgress(page);
}
// under a playlist of this library: private, or whose it is when it's shared (#668)
const plWho = (p) => (p.shared?.people ? $t("{0} 님의 공유 재생목록", p.shared.owner) : $t("비공개"));
export async function playlists(page) {
  await state.libReady;
  const L = state.lib;
  const pls = Object.entries(L.playlists).sort((a, b) => (b[1].updated || 0) - (a[1].updated || 0));
  const inv = L.playlistInvites || [];
  page.innerHTML = `<div class="feedhead"><h2>${$t("재생목록")}</h2><button class="pill ghost newpl">${$t("{0} 새 재생목록", icon("add"))}</button></div>${
    inv.map((x) => `<div class="pl-person pl-inv" data-id="${esc(x.id)}"><span dir="auto">${esc($t("{0} 님이 \"{1}\" 재생목록에 초대했어요", x.owner, x.title))}</span><button class="pill blue" data-on="1">${$t("수락")}</button><button class="pill ghost" data-on="">${$t("거절")}</button></div>`).join("")}<div class="vgrid">${
    [["WL", $t("나중에 볼 동영상"), L.wl], ["LL", $t("좋아요 표시한 동영상"), L.likes]].map(([id, t, items]) => playlistCard({ id, title: t, count: items.length, first: items[0]?.id, author: $t("비공개") })).join("") +
    pls.map(([id, p]) => playlistCard({ id, title: p.title, count: p.count, first: p.first, author: plWho(p) })).join("")}</div>`;
  page.querySelectorAll(".pl-inv button").forEach((b) => (b.onclick = async () => {
    const id = b.closest(".pl-inv").dataset.id;
    try { await lib("pl/join", { method: "POST", body: { id, on: !!b.dataset.on } }); await loadLib(); } catch (e) { return toast(e.message); }
    navigate(b.dataset.on ? `/playlist?list=${encodeURIComponent(id)}` : "/feed/playlists", { replace: !b.dataset.on });
  }));
  $(".newpl", page).onclick = async () => {
    const t = await askText($t("새 재생목록 이름"));
    if (!t || !t.trim()) return;
    const r = await lib("pl/new", { method: "POST", body: { title: t.trim() } });
    state.lib.playlists[r.id] = r.playlist;
    navigate(`/playlist?list=${r.id}`);
  };
}

// ---------------------------------------------------------------- trending (explore)
export async function trending(page, m, alive) {
  const type = new URLSearchParams(location.search).get("type") || "";
  const tabs = [["", $t("지금 뜨는 실시간")], ["gaming", $t("게임")], ["music", $t("음악")], ["news", $t("뉴스")]];
  page.innerHTML = `<div class="trend-head">${icon("trending", "big red")}<h1>${$t("인기 급상승")}</h1></div>
    <div class="ctabs">${tabs.map(([k, l]) => `<a href="/feed/trending${k ? "?type=" + k : ""}" data-nav class="${k === type ? "on" : ""}">${l}</a>`).join("")}</div><div class="results">${spinner}</div>`;
  let list;
  if (type === "music" || type === "news") {
    list = norm(await api(`/api/v1/search?q=${type === "music" ? $t("음악") : $t("뉴스")}&type=video&region=${REGION}&date=week&sort=relevance`, { ttl: 600000 }));
  } else list = norm(await api(`/api/v1/trending?region=${REGION}${type ? "&type=" + type : ""}`, { ttl: 600000 }));
  if (!alive()) return;
  const box = $(".results", page);
  box.innerHTML = list.map((v, i) => `<div class="rank"><b>${i + 1}</b>${card(v, "row")}</div>`).join("") || empty("info", $t("목록을 불러오지 못했어요"));
  fillProgress(box);
}

export function hashtag(page, m) {
  navigate(`/results?search_query=${encodeURIComponent("#" + decodeURIComponent(m[1]))}`, { replace: true });
}

// ---------------------------------------------------------------- settings
// the account's recommendation switches (#267): kept on this server for the account, so not in settings
// (those are per device). Only when the server says it has them (state.lib.rec), never on public instances
function recSettings(page) {
  state.libReady.then(() => {
    if (PUBLIC || !state.lib.rec) return;
    const box = $("#sx-home .sx-rows", page);
    if (!box) return;
    const sw = (k, label, s) => `<label class="sx-row"><span class="sx-tx"><b>${label}</b><small>${s}</small></span><input type="checkbox" class="sw" data-rec="${k}"></label>`;
    box.insertAdjacentHTML("beforeend", `
      ${sw("learn", $t("보는 영상에서 배우기"), $t("취향은 이 서버에만 저장돼요. 끄면 Shorts도 더 이상 배우지 않아요"))}
      ${sw("home", $t("맞춤 추천"), $t("일반 영상에서도 배우고 홈 화면을 취향에 맞게 정렬해요. 이 라이브러리를 쓰는 모든 기기에 적용돼요"))}
      <div class="sx-row"><span class="sx-tx"><b data-recn hidden></b></span><button class="pill ghost" data-recreset>${$t("추천 초기화")}</button></div>
      ${settings.calm ? `<p class="sx-note">${$t("차분 모드에서는 홈 화면에 구독 채널의 새 영상만 보여요")}</p>` : ""}`);
    const learn = $('[data-rec="learn"]', box), home = $('[data-rec="home"]', box), n = $("[data-recn]", box);
    const paint = () => {
      learn.checked = !!state.lib.rec.learn;
      home.checked = !!state.lib.rec.home;
      home.disabled = !learn.checked;
    };
    const count = () => lib("rec", { quiet: true }).then((r) => {
      n.textContent = $t("학습한 내용: 채널 {0}개 · 주제 {1}개", r.learned?.channels || 0, r.learned?.keywords || 0);
      n.hidden = false;
    }, () => { n.hidden = true; });
    paint();
    count();
    for (const c of [learn, home]) c.addEventListener("change", async () => {
      const k = c.dataset.rec;
      try {
        const r = await lib("rec", { method: "POST", body: { [k]: c.checked } });
        state.lib.rec = { learn: !!r.learn, home: !!r.home };
        dropCache("/yt/home");
      } catch (e) { toast(e.message); }
      paint();
    });
    $("[data-recreset]", box).onclick = async () => {
      if (!(await confirmDialog($t("추천을 처음부터 다시 배울까요? 이 라이브러리를 쓰는 모든 기기에 적용돼요"), $t("추천 초기화")))) return;
      try { await lib("rec/reset", { method: "POST", body: {} }); } catch (e) { return toast(e.message); }
      recRestart(watchState, Date.now());   // what plays now counts from here on
      dropCache("/yt/home");
      toast($t("추천을 초기화했어요"));
      count();
    };
  });
}

export function settingsPage(page) {
  const S = settings;
  const sub = (t) => (t ? `<small>${t}</small>` : "");
  const sel = (k, opts) => `<span class="sx-sel"><select data-k="${k}">${opts.map(([v, l]) => `<option value="${v}" ${String(S[k]) === String(v) ? "selected" : ""}>${l}</option>`).join("")}</select>${icon("down", "sm")}</span>`;
  // a short list of choices, side by side
  // the buffer slider's stops (seconds; 0 = automatic) and their labels
  const BUF_STOPS = [0, 10, 20, 30, 60, 90, 120, 180, 300];
  const bufLabel = (s) => !s ? $t("자동") : s < 60 ? $t("{0}초", s) : $t("{0}분", s / 60);
  // the default speed: the player's speeds, and one set otherwise (with the slider, then remembered) too
  const speeds = [...new Set([...SPEEDS, +S.speed || 1])].sort((a, b) => a - b).map((s) => [s, s === 1 ? $t("표준") : s + "x"]);
  const seg = (k, opts) => `<div class="sx-seg" role="radiogroup">${opts.map(([v, l, ic]) => `<label><input type="radio" name="sx-${k}" data-k="${k}" value="${v}" ${String(S[k]) === String(v) ? "checked" : ""}><span>${ic ? icon(ic, "sm") : ""}${l}</span></label>`).join("")}</div>`;
  const tog = (k, label, s = "") => `<label class="sx-row"><span class="sx-tx"><b>${label}</b>${sub(s)}</span><input type="checkbox" class="sw" data-k="${k}" ${S[k] ? "checked" : ""}></label>`;
  const row = (label, ctl, s = "", cls = "") => `<div class="sx-row ${cls}"><span class="sx-tx"><b>${label}</b>${sub(s)}</span>${ctl}</div>`;
  const card = (id, ic, title, body) => `<section class="sx-card" id="sx-${id}" data-sx="${id}"><h3><span class="sx-ic">${icon(ic)}</span>${title}</h3><div class="sx-rows">${body}</div></section>`;
  const tile = (cls, ic, label, href = "") => href
    ? `<a class="sx-tile ${cls}" href="${href}" data-nav><span class="sx-ic">${icon(ic)}</span><b>${label}</b></a>`
    : `<button class="sx-tile ${cls}"><span class="sx-ic">${icon(ic)}</span><b>${label}</b></button>`;
  const plain = (t) => t.replace(/<svg[\s\S]*?<\/svg>/g, "").trim();
  const sections = [
    ["look", "dark", $t("모양"), `
      ${row(langLabel(), sel("lang", [["auto", $t("자동 (브라우저 언어)")], ...LANGS]))}
      ${row($t("테마"), seg("theme", [["system", $t("기기 테마 사용"), "tune"], ["light", $t("밝은 테마"), "sun"], ["dark", $t("어두운 테마"), "dark"], ["spatial", $t("유리 테마"), "sparkle"], ["spatial-light", $t("밝은 유리 테마"), "sparkle"]]), "", "wide")}
      ${row($t("밝을 때"), seg("themeLight", [["light", $t("밝은 테마"), "sun"], ["spatial-light", $t("밝은 유리 테마"), "sparkle"]]), "", "wide sx-systh" + (S.theme === "system" ? "" : " off"))}
      ${row($t("어두울 때"), seg("themeDark", [["dark", $t("어두운 테마"), "dark"], ["spatial", $t("유리 테마"), "sparkle"]]), "", "wide sx-systh" + (S.theme === "system" ? "" : " off"))}
      ${row($t("디자인"), seg("look", [["2", "TubeHaus 1.5", "sparkle"], ["1", $t("기본"), "tune"]]), $t("유리 테마에서는 기본 디자인이에요"), "wide")}
      ${tog("smart", $t("이 영상 한눈에"), $t("영상 아래에 자주 나오는 말과 중요한 순간 · 이 브라우저에서 자막으로 만들어요"))}
      ${document.documentElement.classList.contains("tv") ? "" : tog("ambient", $t("앰비언트 모드"), $t("영상 색이 플레이어 뒤로 은은하게 번져요 (어두운 테마)"))}
      ${PUBLIC ? "" : tog("trTitles", $t("제목 번역"), $t("다른 글자로 쓰인 영상 제목을 내 언어로 보여줘요. 제목이 이 서버를 거쳐 번역기(구글)로 가요"))}
      ${tog("hideMusic", $t("음악 탭 숨기기"))}
      ${tog("hideShorts", $t("쇼츠 숨기기"), $t("쇼츠 탭과 쇼츠 영상을 어디에도 보여주지 않아요"))}
      ${tog("hideLogo", $t("로고 숨기기"))}
      ${row($t("TV 모드"), seg("tv", [["auto", $t("자동")], ["on", $t("켜기")], ["off", $t("끄기")]]), $t("리모컨 방향키로 이동 · 큰 글씨 · 바꾸면 새로고침"), "wide")}`],
    ["home", "home", $t("홈 화면"), `
      ${row(esc($t("추천 영상 언어")), '<button class="pill ghost rec-languages" aria-haspopup="dialog"></button>', esc($t("홈, 관련 영상, 쇼츠에 적용돼요. 제목과 설명으로 언어를 추정해요.")), "rec-prefs")}
      ${tog("homeShorts", $t("쇼츠 줄"), $t("홈 위쪽의 쇼츠 줄 · 쇼츠 탭은 그대로예요"))}
      ${tog("homeContinue", $t("이어서 보기"), esc(document.documentElement.classList.contains("tv") ? $t("홈 맨 위의 보다 만 영상") : $t("인사말 아래 보다 만 영상 (TubeHaus 1.5 디자인)")))}
      ${tog("homeRelated", $t("본 영상과 비슷한 영상"))}
      ${tog("homeTrending", $t("인기 영상"))}
      ${tog("homeMusic", $t("음악"), $t("끄면 노래·뮤직비디오와 음악 채널 영상이 홈에 안 나와요"))}`],
    ["play", "play", $t("재생"), `
      ${tog("hideComments", $t("댓글 숨기기"), $t("영상 아래에 댓글을 보이지 않아요"))}
      ${tog("calm", $t("차분 모드"), $t("홈은 구독 채널의 새 영상만, 쇼츠·인기·추천 영상은 숨기고, 자동재생은 끄고, 댓글은 눌러야 보여요"))}
      ${tog("autoplay", $t("자동재생"), $t("영상이 끝나면 다음 영상을 재생해요"))}
      ${row($t("기본 재생 속도"), sel("speed", speeds), $t("새 영상은 이 속도로 시작해요. 보는 중에 바꾼 속도는 그 영상에만 써요"))}
      ${tog("rememberSpeed", $t("재생 속도 기억"), $t("보는 중에 고른 재생 속도가 기본 재생 속도가 돼요"))}
      ${row($t("프레임 속도"), sel("fpsPref", [["", $t("60프레임 먼저, 그 안에서 최고 해상도 (기본)")], ["res", $t("해상도 먼저, 같은 해상도면 60프레임")]]), $t("1440p 30프레임과 1080p 60프레임처럼 둘 다 될 때 고르는 기준이에요"))}
      ${row($t("선호 화질"), sel("quality", [["auto", $t("최고 화질 (기본)")], ["4320", "8K (4320p)"], ["2160", "4K (2160p)"], ["1440", "1440p"], ["1080", "1080p"], ["720", "720p"], ["480", "480p"], ["360", "360p"], ["240", "240p"], ["144", "144p"]]), $t("화질을 알아서 낮추지 않고 이 화질로 고정해요 (영상에 없으면 그 아래 최고)"))}
      ${tog("fitScreen", $t("화면에 맞는 화질까지만"), $t("이 화면이 보여 줄 수 있는 것보다 높은 화질은 받지 않아요 (다음 영상부터)"))}
      <div class="sx-row sx-stream" hidden></div>
      ${tog("dataSaver", $t("데이터 절약"), $t("480p 이하, 미리 받는 양을 줄여요"))}
      ${row($t("미리 받아 둘 시간"), `<span class="sx-range"><input type="range" min="0" max="${BUF_STOPS.length - 1}" step="1" data-buf value="${Math.max(0, BUF_STOPS.indexOf(+S.buffer || 0))}" aria-label="${$t("미리 받아 둘 시간")}"><output>${bufLabel(+S.buffer || 0)}</output></span>`, $t("끌어서 정해요. 길게 받아 두면 인터넷이 잠깐 끊겨도 멈추지 않아요. 화질이 높으면 브라우저 메모리가 허락하는 만큼만 받아요 (다음 영상부터)"))}
      ${IPHONE || IPAD ? tog("nativeIphone", $t("기기 기본 플레이어"), $t("iPhone·iPad 자체 플레이어로 재생해요. 다른 앱 위 PIP 와 AirPlay 가 되고, 화질은 선호 화질 하나로 정해져요 (다음 영상부터 적용)")) : ""}
      ${tog("resume", $t("이어서 보기"), $t("보던 곳부터 재생 (모든 기기 공유)"))}
      ${tog("miniplayer", $t("미니 플레이어"), $t("다른 페이지로 가도 작은 화면으로 계속 재생"))}
      ${tog("miniStay", $t("미니 플레이어에서 계속 보기"), $t("미니 플레이어가 떠 있을 때 누른 동영상도 그 안에서 재생해요"))}
      ${tog("heatmap", $t("가장 많이 다시 본 장면"), $t("재생바 위에 사람들이 많이 다시 본 구간을 물결 모양으로 보여줘요"))}`],
    ["sound", "eq", $t("소리"), `
      ${tog("soundNorm", $t("음량 맞추기"), $t("유튜브가 알려 주는 영상마다의 음량으로, 큰 영상·곡은 줄여서 비슷한 크기로 들려요"))}
      ${row($t("이퀄라이저 · 효과"), `<button class="pill ghost sx-sound">${$t("열기")}</button>`, $t("프리셋과 10밴드 이퀄라이저, 스테레오 폭, 좌우 균형, 야간 모드"))}`],
    ...(PUBLIC ? [] : [["cast", "tv", $t("TV로 보내기"), `
      ${tog("castReceive", $t("이 기기에서 받기"), $t("다른 기기가 'TV로 보내기'로 이 화면에 영상을 보낼 수 있어요 (TV 모드면 늘 켜짐)"))}
      ${row($t("이 기기 이름"), `<input class="sx-in" data-k="deviceName" maxlength="40" placeholder="${$t("예: 거실 TV")}" value="${esc(S.deviceName || "")}">`, $t("보낼 때 목록에 이렇게 보여요"))}`]]),
    ["cc", "cc", $t("자막"), `
      ${tog("captions", $t("자막 항상 표시"))}
      ${row($t("자막 언어"), sel("capLang", LANGS))}
      ${tog("autoTranslate", $t("자동 번역 자막"), $t("내 언어 자막이 없으면 서버가 번역한 자막을 써요"))}
      ${row($t("자막 크기"), seg("capSize", [[50, "50%"], [75, "75%"], [100, "100%"], [150, "150%"], [200, "200%"]]), "", "wide")}`],
    ["sb", "skip", $t("SponsorBlock · 싫어요 수"), `
      ${tog("sponsor", "SponsorBlock", $t("영상 속 협찬·광고 구간을 건너뛰어요 (sponsor.ajay.app, 영상 ID 앞 4글자만 보내요)"))}
      <div class="sx-cats${S.sponsor ? "" : " off"}">${Object.entries(SB_CATS).map(([k, [l, c]]) => {
        // each kind: skipped by itself, a skip button, or not shown at all (as in the apps, #460)
        const now = (S.sponsorIgnore || []).includes(k) ? "off" : S.sponsorCats.includes(k) ? "auto" : "ask";
        return `<label class="sx-cat"><i style="--c:${c};background:var(--c)"></i><span>${esc(l)}</span><select class="sx-in" data-sbcat="${k}">${[["auto", $t("자동으로 건너뛰기")], ["ask", $t("건너뛰기 버튼")], ["off", $t("표시 안 함")]].map(([v, t]) => `<option value="${v}"${v === now ? " selected" : ""}>${t}</option>`).join("")}</select></label>`;
      }).join("")}
      <label class="sx-cat"><input type="checkbox" data-hl ${(S.sponsorIgnore || []).includes("poi_highlight") ? "" : "checked"}><i style="--c:#ff1684">${icon("check", "sm")}</i><span>${$t("하이라이트로 건너뛰기 버튼")}</span></label></div>
      ${tog("dislikes", $t("싫어요 수 보기"), $t("Return YouTube Dislike 의 추정치"))}
      ${tog("dearrow", "DeArrow", $t("낚시성 제목과 썸네일을 사람들이 고친 것으로 바꿔요 (dearrow.ajay.app, 영상 ID 앞 4글자만 보내요)"))}
      ${tog("dearrowThumbs", $t("DeArrow 썸네일"), $t("사람들이 고른 장면을 썸네일로 써요 (이 서버를 거쳐 받아요)"))}`],
    ["data", "libr", $t("내 데이터"), `
      ${PUBLIC ? `<p class="sx-note">${$t(GUEST ? "로그인하지 않았어요. 구독과 기록은 이 브라우저에만 저장돼요. 로그인하면 계정에 저장돼서 다른 기기에서도 이어져요." : "공개 서버예요. 구독과 기록은 이 브라우저에만 저장되고 서버에는 남지 않아요. 브라우저 데이터를 지우면 사라지니 가끔 내보내기로 백업해 두세요.")}${GUEST ? ` <a href="/login?r=%2Fsettings">${$t("로그인")}</a> · <a href="/signup?r=%2Fsettings">${$t("계정 만들기")}</a>` : ""}</p>` : ""}
      <div class="sx-tiles">
        ${tile("", "subs", $t("구독 관리 · 가져오기"), "/feed/channels")}
        ${tile("simp", "upload", plain($t("{0} 파일에서 가져오기", "")))}
        ${tile("sexp", "download", plain($t("{0} 내보내기", "")))}
        ${tile("unhide", "replay", $t("'관심 없음' {0}개 되돌리기", state.hidden.size))}
        ${tile("unblock", "replay", $t("숨긴 채널 {0}개 되돌리기", Object.keys(state.blockedCh).length))}
        ${tile("keys", "keyboard", $t("단축키"))}
        <a class="sx-tile sx-server" href="/y/server.html" hidden><span class="sx-ic">${icon("gear")}</span><b>${$t("서버 설정")}</b></a>
        <button class="sx-tile sx-defaults" hidden><span class="sx-ic">${icon("tune")}</span><b>${$t("이 설정을 새 기기의 기본값으로")}</b></button>
      </div><input type="file" class="simpfile" hidden multiple accept=".json,.csv,.opml,.xml,.db,.txt,.html">`],
    ["about", "info", $t("면책 조항"), `
      <p class="sx-about">${esc($t("TubeHaus는 개인이 만든 무료 오픈소스 소프트웨어이고, 유튜브나 구글과 관계가 없어요. 영상을 저장하거나 배포하지 않고, 어떤 보증도 하지 않아요. 내려받은 영상은 본인이 보는 용도로만 쓰세요. 공유하거나 다시 올리는 건 그렇게 한 사람의 책임이에요. 사는 곳의 법과 연결하는 서비스의 약관에 맞게 써 주세요."))}
      <a href="https://github.com/biolend83/tubehaus#disclaimer" target="_blank" rel="noopener">${$t("전체 면책 조항 보기")}</a></p>`],
  ];
  page.innerHTML = `<div class="settings sx">
    <aside class="sx-nav"><h2>${$t("설정")}</h2><nav>${sections.map(([id, ic, t]) => `<button data-go="${id}">${icon(ic)}<span>${t}</span></button>`).join("")}</nav></aside>
    <div class="sx-main">${sections.map(([id, ic, t, body]) => card(id, ic, t, body)).join("")}</div>
  </div>`;
  // the server's settings page, for its owner (known once the server has answered)
  modeReady.then(() => {
    const t = $(".sx-server", page); if (t) t.hidden = !SERVER_SETTINGS;
    // which server the videos come from, on an instance with several to pick from
    const srv = $(".sx-stream", page);
    if (srv && STREAM_SERVERS.length > 1) srv.outerHTML = row($t("영상 서버"), sel("streamServer", [["", $t("자동 (가까운 곳)")], ...STREAM_SERVERS.map((r) => [r, { as: $t("아시아"), eu: $t("유럽"), na: $t("아메리카") }[r] || r])]), $t("영상이 자주 끊기면 바꿔 보세요. 고른 곳이 꽉 차면 다른 곳에서 받아요 (다음 영상부터)"));
    else srv?.remove();
    // the owner: these settings are what a browser opening this server for the first time starts with (#245)
    const dft = $(".sx-defaults", page);
    if (dft && SERVER_SETTINGS && !PUBLIC) {
      dft.hidden = false;
      dft.onclick = async () => {
        const own = ["tv", "nativeIphone", "fx", "streamServer"];
        const vals = Object.fromEntries(Object.entries({ ...settings }).filter(([k, v]) => !own.includes(k) && (v === null || typeof v !== "object")));
        try {
          await api("/api/p/server/settings", { method: "POST", body: { values: { HT_CLIENT_DEFAULTS: vals } } });
          toast($t("처음 여는 기기는 이 설정으로 시작해요"));
        } catch (e) { toast(e.status === 403 ? $t("서버 설정 페이지에서 비밀번호를 넣은 뒤 다시 해 보세요") : e.message); }
      };
    }
    // the server's version at the bottom, linking to that release's notes
    if (!SERVER_VERSION) return;
    $(".sx-main", page)?.insertAdjacentHTML("beforeend", `<a class="sx-ver" href="${releaseUrl(SERVER_VERSION)}" target="_blank" rel="noopener">${esc($t("튜브하우스"))} v${esc(SERVER_VERSION)}</a>`);
  });
  recSettings(page);
  const langButton = $(".rec-languages", page);
  const showLanguages = () => {
    const names = LANGS.filter(([code]) => S.recLanguages.includes(code)).map(([, name]) => name);
    langButton.textContent = names.length ? names.join(", ") : $t("모든 언어");
  };
  showLanguages();
  langButton.onclick = () => {
    const { box } = dialog(`<div class="dh"><b>${esc($t("추천 영상 언어"))}</b><button data-close>${icon("close")}</button></div>
      <label class="chk"><input type="checkbox" class="all"> ${esc($t("모든 언어"))}</label>
      <div class="savelist">${LANGS.map(([code, name]) => `<label class="chk"><input type="checkbox" value="${esc(code)}" ${S.recLanguages.includes(code) ? "checked" : ""}> ${esc(name)}</label>`).join("")}</div>
      <label class="chk"><input type="checkbox" class="unknown" ${S.hideUnknownLanguage ? "checked" : ""}> ${esc($t("언어를 알 수 없는 영상 숨기기"))}</label>
      <div class="newpl"><button class="pill" data-close>${esc($t("완료"))}</button></div>`);
    const all = $(".all", box), unknown = $(".unknown", box), choices = $$(".savelist input", box);
    all.checked = unknown.disabled = !S.recLanguages.length;
    box.onchange = (e) => {
      if (e.target === unknown) { S.hideUnknownLanguage = unknown.checked; return; }
      if (e.target === all) choices.forEach((c) => { c.checked = false; });
      S.recLanguages = choices.filter((c) => c.checked).map((c) => c.value);
      all.checked = unknown.disabled = !S.recLanguages.length;
      showLanguages();
    };
  };
  let cur = "", raf = 0, held = 0;
  const nav = $(".sx-nav nav", page);
  const mark = (id) => {
    for (const b of nav.children) b.classList.toggle("on", b.dataset.go === id);
    const on = nav.querySelector(".on");
    if (!on || nav.scrollWidth <= nav.clientWidth) return;
    // right to left the strip scrolls from 0 down to negative values: move by how far the tab's right edge is off
    if (document.documentElement.dir === "rtl") nav.scrollBy({ left: on.getBoundingClientRect().right - nav.getBoundingClientRect().right + 16, behavior: "smooth" });
    else nav.scrollTo({ left: on.offsetLeft - 16, behavior: "smooth" });
  };
  nav.onclick = (e) => {
    const b = e.target.closest("[data-go]");
    if (!b) return;
    const c = $(`#sx-${b.dataset.go}`, page);
    c.scrollIntoView({ behavior: matchMedia("(prefers-reduced-motion: reduce)").matches ? "auto" : "smooth", block: "start" });
    mark(b.dataset.go);
    cur = b.dataset.go;
    held = Date.now();
    c.classList.remove("flash"); void c.offsetWidth; c.classList.add("flash");
  };
  // the section being read lights up in the list: the last one whose top has passed a third of the screen
  const cards = [...page.querySelectorAll(".sx-card")];
  const spy = () => {
    raf = 0;
    if (Date.now() - held < 900) return;
    if (!cards[0].isConnected) return removeEventListener("scroll", onScroll);
    let id = cards[0].dataset.sx;
    for (const c of cards) if (c.getBoundingClientRect().top < innerHeight * 0.34) id = c.dataset.sx;
    if (innerHeight + scrollY >= document.documentElement.scrollHeight - 4) id = cards[cards.length - 1].dataset.sx;
    if (id !== cur) { cur = id; mark(id); }
  };
  const onScroll = () => { raf ||= requestAnimationFrame(spy); };
  addEventListener("scroll", onScroll, { passive: true });
  spy();
  page.addEventListener("input", (e) => {
    if (e.target.dataset.buf != null) e.target.nextElementSibling.textContent = bufLabel(BUF_STOPS[+e.target.value] || 0);
  });
  page.addEventListener("change", (e) => {
    const t = e.target;
    if (t.dataset.buf != null) {
      S.buffer = BUF_STOPS[+t.value] || 0;
      toast($t("저장됨"));
      return;
    }
    if (t.dataset.sbcat) {
      const k = t.dataset.sbcat, cats = new Set(S.sponsorCats), ign = new Set(S.sponsorIgnore || []);
      cats.delete(k); ign.delete(k);
      if (t.value === "auto") cats.add(k); else if (t.value === "off") ign.add(k);
      S.sponsorCats = [...cats]; S.sponsorIgnore = [...ign];
      toast($t("저장됨"));
      return;
    }
    if (t.dataset.hl != null) {
      const ign = new Set(S.sponsorIgnore || []);
      t.checked ? ign.delete("poi_highlight") : ign.add("poi_highlight");
      S.sponsorIgnore = [...ign];
      return;
    }
    const k = t.dataset.k;
    if (!k) return;
    S[k] = t.type === "checkbox" ? t.checked : (/^\d+$/.test(t.value) && k !== "quality") || k === "speed" ? +t.value : t.value;
    if (k === "sponsor") $(".sx-cats", page).classList.toggle("off", !t.checked);
    if (k === "theme") page.querySelectorAll(".sx-systh").forEach((r) => r.classList.toggle("off", S.theme !== "system"));
    if (k === "lang" || k === "calm") return location.reload();     // the whole interface changes
    toast($t("저장됨"));
  });
  $(".unhide", page).onclick = async () => {
    const ok = await hideVideos([...state.hidden], false);      // on every device (#622), said once the server has it
    $(".unhide b", page).textContent = $t("'관심 없음' {0}개 되돌리기", state.hidden.size);   // a failed one put them back
    toast(ok ? $t("되돌렸어요") : $t("저장 실패: ") + $t("다시 시도"));
  };
  // the count before the library arrived is this browser's alone (a new device has none yet)
  state.libReady.then(() => { $(".unhide b", page).textContent = $t("'관심 없음' {0}개 되돌리기", state.hidden.size); });
  $(".unblock", page).onclick = () => {
    const names = Object.values(state.blockedCh);
    if (!names.length) return;
    const { box } = dialog(`
      <div class="dh"><b>${$t("숨긴 채널")}</b><button data-close>${icon("close")}</button></div>
      <div class="savelist">${Object.entries(state.blockedCh).map(([id, n]) => `<label class="chk"><input type="checkbox" data-ch="${esc(id)}" checked> ${esc(n || id)}</label>`).join("")}</div>
      <p class="sx-note">${$t("체크를 끄면 그 채널 영상이 다시 보여요")}</p>`, { cls: "narrow" });
    box.querySelectorAll("input[data-ch]").forEach((c) => (c.onchange = () => {
      blockChannel(c.dataset.ch, c.closest("label").textContent.trim(), c.checked);
      $(".unblock b", page).textContent = $t("숨긴 채널 {0}개 되돌리기", Object.keys(state.blockedCh).length);
    }));
  };
  // signed-in account on an instance that requires one
  api("/api/p/auth/me", { quiet: true }).then((d) => {
    if (!d?.accounts || !d.user) return;
    const r = el(`<div class="sx-row sx-acct"><span class="sx-tx"><b>${esc($t("{0} 으로 로그인했어요", d.user))}</b></span>${d.sso && !d.sso_linked ? `<a class="pill ghost" href="/api/p/auth/oidc?link=1&r=%2Fsettings">${esc($t("{0} 연결", d.sso))}</a>` : ""}${d.code_sign_in ? `<a class="pill ghost" href="/activate">${esc($t("TV나 다른 기기 로그인"))}</a>` : ""}<button class="pill ghost chpw">${$t("비밀번호 바꾸기")}</button><button class="pill ghost signins">${$t("최근 로그인")}</button><button class="pill ghost logout">${$t("로그아웃")}</button>${INSTANCE_PUBLIC ? `<button class="pill ghost delacct">${$t("계정 삭제")}</button>` : ""}</div>`);
    $("#sx-data .sx-rows", page).prepend(r);
    $(".logout", r).onclick = async () => {
      await signOut().catch((err) => toast(err.message));
      location.href = "/login";
    };
    // the account's own sign-ins (when, how, what the device said it was) and "Sign out everywhere"
    $(".signins", r).onclick = async () => {
      let list = [];
      try { list = (await api("/api/p/auth/signins", { quiet: true })).signins || []; } catch (err) { return toast(err.message); }
      const HOW = { password: $t("비밀번호"), "sign-up": $t("가입"), sso: d.sso || $t("외부 로그인"), code: $t("코드 (다른 기기에서 허용)"),
        app: $t("앱 (브라우저에서 허용)"), everywhere: $t("모든 기기에서 로그아웃") };
      const what = (x) => [HOW[x.how] || "", x.app || (Array.isArray(x.dev) ? x.dev.slice(1).filter(Boolean).join(" · ") : "")].filter(Boolean).join(" — ");
      const { box } = dialog(`
        <div class="dh"><b>${esc($t("최근 로그인"))}</b><button data-close>${icon("close")}</button></div>
        ${list.length ? `<ul class="signin-list">${list.map((x) => `<li><span>${esc(what(x))}</span> <span class="sx-note" title="${esc(new Date(x.t * 1000).toLocaleString(LOCALE))}">${esc(ago(x.t))}</span></li>`).join("")}</ul>`
          : `<p class="sx-note">${esc($t("아직 기록이 없어요"))}</p>`}
        <p class="sx-note">${esc($t("모르는 로그인이 있으면 모든 기기에서 로그아웃하고 비밀번호를 바꾸세요. 비밀번호를 아는 사람은 다시 로그인할 수 있어요"))}</p>
        <div class="pwbtns"><button class="pill all-out">${esc($t("모든 기기에서 로그아웃"))}</button></div>`, { cls: "narrow" });
      $(".all-out", box).onclick = async () => {
        if (!(await confirmDialog($t("이 기기를 포함한 모든 기기, TV, 앱에서 로그아웃할까요?"), $t("모두 로그아웃")))) return;
        try {
          await signOut({ all: true });
          location.href = "/login";
        } catch (err) { toast(err.message); }
      };
    };
    // a public instance's account deletes itself, with its library on the server (needs the password)
    if (INSTANCE_PUBLIC) $(".delacct", r).onclick = () => {
      const { box } = dialog(`
        <div class="dh"><b>${esc($t("계정 삭제"))}</b><button data-close>${icon("close")}</button></div>
        <p class="sx-note">${esc($t("계정과 이 서버에 저장된 구독, 기록, 재생목록이 모두 지워져요. 되돌릴 수 없어요."))}</p>
        <form class="pwform"><input type="text" name="username" autocomplete="username" value="${esc(d.user)}" hidden>
        <label>${$t("지금 비밀번호")}<input type="password" name="pw" autocomplete="current-password" required></label>
        <div class="pwbtns"><button class="pill" type="submit">${$t("계정 삭제")}</button></div></form>`, { cls: "narrow" });
      const f = $("form", box);
      f.onsubmit = async (e) => {
        e.preventDefault();
        const b = $("button[type=submit]", f);
        b.disabled = true;
        try {
          await api("/api/p/auth/delete", { method: "POST", quiet: true, body: { password: f.pw.value } });
          toast($t("계정을 지웠어요"));
          setTimeout(() => { location.href = "/signup"; }, 1200);
        } catch (err) { toast(err.message); b.disabled = false; }
      };
    };
    // a new password signs every other device out (the server bumps the session generation)
    $(".chpw", r).onclick = () => {
      if ($(".pwform", page)) return $(".pwform input[name=old]", page).focus();
      const f = el(`<form class="pwform" autocomplete="on">
        <input type="text" name="username" autocomplete="username" value="${esc(d.user)}" hidden>
        <label>${$t("지금 비밀번호")}<input type="password" name="old" autocomplete="current-password" required></label>
        <label>${$t("새 비밀번호")}<input type="password" name="new" autocomplete="new-password" minlength="8" maxlength="200" required></label>
        <div class="pwbtns"><button class="pill ghost" type="button">${$t("취소")}</button><button class="pill" type="submit">${$t("저장")}</button></div></form>`);
      r.after(f);
      $("input[name=old]", f).focus();
      $(".pwbtns .ghost", f).onclick = () => f.remove();
      f.onsubmit = async (e) => {
        e.preventDefault();
        const b = $("button[type=submit]", f);
        b.disabled = true;
        try {
          await api("/api/p/auth/password", { method: "POST", quiet: true, body: { old: f.old.value, new: f.new.value } });
          f.remove();
          toast($t("비밀번호를 바꿨어요. 다른 기기에서는 로그아웃됐어요"));
        } catch (err) { toast(err.message); b.disabled = false; }
      };
    };
  }).catch(() => { });
  $(".sx-sound", page).onclick = async () => (await import("./soundui.js")).soundDialog();
  $(".simp", page).onclick = () => $(".simpfile", page).click();
  $(".simpfile", page).onchange = (e) => { const f = [...e.target.files]; e.target.value = ""; importFiles(f); };   // the same file again is a change too
  $(".sexp", page).onclick = exportDialog;
  $(".keys", page).onclick = async () => (await import("./core.js")).keysDialog();
}
