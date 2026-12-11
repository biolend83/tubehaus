# TubeHaus server, part "engine_trending_cache": loaded by tubehaus_server.py into its one namespace, in order
# ---- trending (YouTube took its Trending page down in 2025): the topic pages' shelves instead ----
def eng_trending(qs, hl, gl):
    kind = (qs.get("type") or "").lower()
    keys = {"music": ["music"], "gaming": ["gaming"], "news": ["news"], "movies": ["live"], "sports": ["sports"]}.get(kind) \
        or ["music", "gaming", "sports", "news", "learning"]
    ck = (tuple(keys), hl, gl)
    with eng_pages_lk:
        hit = eng_trend.get(ck)
    if hit and time.time() - hit[0] < 1800:
        return hit[1]

    def one(k):
        r = topic_page({"key": k, "region": gl, "hl": hl})
        got = [eng_vitem(i) for s in r.get("shelves") or [] for i in s.get("items") or [] if i.get("type") == "video"]
        if not got:              # no such topic page in this region (gaming in Korea): this week's search for it instead,
            # by relevance (by views it was the biggest channels anywhere, not the region's: #204)
            try:
                got = eng_search({"q": {"learning": "lecture", "live": "movie trailer"}.get(k, k), "type": "video",
                                  "date": "week", "sort": "relevance"}, hl, gl)
            except EngError:
                got = []
        return got
    lists = list(ENG_POOL.map(one, keys))
    out, seen = [], set()
    for row in zip(*[l + [None] * (max(map(len, lists)) - len(l)) for l in lists]) if lists else []:
        for v in row:
            if v and v["videoId"] not in seen and not v.get("short"):
                seen.add(v["videoId"])
                out.append(v)
    out = out[:60]
    if out:
        with eng_pages_lk:
            eng_trend[ck] = (time.time(), out)
            if len(eng_trend) > 100:
                eng_trend.clear()
    return out


def eng_resolve(url, hl="en", gl="US"):
    m = re.search(r"(?:v=|youtu\.be/|shorts/|live/|embed/)([\w-]{11})", url)
    if m:
        return {"videoId": m.group(1), "pageType": "WEB_PAGE_TYPE_WATCH"}
    m = re.search(r"channel/(UC[\w-]{22})", url)
    if m:
        return {"ucid": m.group(1), "browseId": m.group(1), "params": None, "pageType": "WEB_PAGE_TYPE_CHANNEL"}
    d = it_call("navigation/resolve_url", {"url": url}, hl=hl, gl=gl)
    ep = d.get("endpoint") or {}
    b = ep.get("browseEndpoint") or {}
    if b.get("browseId"):
        bid = b["browseId"]
        page = _dig(ep, "commandMetadata", "webCommandMetadata", "webPageType") or ""
        return {"ucid": bid if bid.startswith("UC") else None, "browseId": bid, "params": b.get("params"), "pageType": page}
    w = ep.get("watchEndpoint") or {}
    if w.get("videoId"):
        return {"videoId": w["videoId"], "pageType": "WEB_PAGE_TYPE_WATCH"}
    raise EngError("Couldn't find that page", 404)


def _fields(obj, fields):
    """Invidious' ?fields=a,b: only those keys (of the object, or of each one in a list)"""
    keep = [f.strip() for f in (fields or "").split(",") if f.strip()]
    if not keep:
        return obj
    pick = lambda o: {k: o[k] for k in keep if k in o} if isinstance(o, dict) else o
    return [pick(o) for o in obj] if isinstance(obj, list) else pick(obj)


# Answers kept for a while, so a page seen again (Back, another tab, the next person at home) is there at
# once instead of after YouTube's half a second. Past its time an answer is still sent straight away and
# fetched again behind it; past STALE it is fetched first. Videos have their own cache (vid_cache).
API_TTL = (("/api/v1/search/suggestions", 3600), ("/api/v1/search", 900), ("/api/v1/comments/", 600),
           ("/api/v1/channels/", 600), ("/api/v1/playlists/", 900), ("/api/v1/mixes/", 1800),
           ("/api/v1/trending", 1800), ("/api/v1/popular", 1800), ("/api/v1/resolveurl", 86400))
API_STALE = 6 * 3600
api_cache = {}            # (path, query, hl, gl) -> (time, status, answer)
api_busy = {}             # the same key being fetched now -> threading.Event (one request to YouTube, not several)
api_lk = threading.Lock()


def eng_api(path, qs, hl="", gl="", warm=False):
    """eng_api_now, with answers kept for API_TTL (see above). warm: a search a client asked for (handler.py), whose
    first videos are worth fetching early. Not Home's and the Shorts' own searches: those only fill a pool, and their
    videos would be kept without ?hl=, which the web app's click never asks for"""
    p = path.split("?")[0].rstrip("/")
    ttl = next((t for pre, t in API_TTL if p == pre or p.startswith(pre) and pre.endswith("/")), 0)
    if re.fullmatch(r"/api/v1/videos/[\w-]{11}/related", p):
        ttl = 900                     # more of a video's related list (the video itself has vid_cache)
    if not ttl:
        return eng_api_now(path, qs, hl, gl)
    key = (p, tuple(sorted((k, str(v)) for k, v in qs.items())), hl, gl)
    now = time.time()
    with api_lk:
        hit = api_cache.get(key)
        if hit and now - hit[0] < ttl:
            return hit[1], hit[2]
        if hit and now - hit[0] < API_STALE:
            if key not in api_busy:              # sent as it is, fetched again behind it
                api_busy[key] = threading.Event()
                # a thread doesn't inherit ch_unkept: the feed's channel pages would be kept by their refresh
                refresh = ch_unkept(_api_refresh) if getattr(_ch_quiet, "on", False) else _api_refresh
                threading.Thread(target=refresh, args=(key, path, qs, hl, gl, warm), name="api-refresh", daemon=True).start()
            return hit[1], hit[2]
        wait = api_busy.get(key)
        if not wait:
            api_busy[key] = threading.Event()
    if wait:                                     # someone else is asking YouTube for this very thing
        wait.wait(20)
        with api_lk:
            hit = api_cache.get(key)
        if hit:
            return hit[1], hit[2]
        return eng_api_now(path, qs, hl, gl)
    return _api_refresh(key, path, qs, hl, gl, warm)


def _api_refresh(key, path, qs, hl, gl, warm=False):
    try:
        code, obj = eng_api_now(path, qs, hl, gl)
        if code == 200:
            with api_lk:
                api_cache[key] = (time.time(), code, obj)
                if len(api_cache) > 3000:
                    for k in sorted(api_cache, key=lambda k: api_cache[k][0])[:600]:
                        api_cache.pop(k, None)
            if warm and key[0] == "/api/v1/search" and isinstance(obj, list) and not bot_walled():
                # the first results are the likely clicks: their videos are fetched now, as related videos already are
                ids = [x.get("videoId") for x in obj if isinstance(x, dict) and x.get("type") == "video"][:VID_PREFETCH]
                if ids:
                    threading.Thread(target=vid_bg, args=(None, {"recommendedVideos": [{"videoId": v} for v in ids]}, qs.get("hl", "")),
                                     name="vid-warm", daemon=True).start()
        return code, obj
    finally:
        with api_lk:
            ev = api_busy.pop(key, None)
        if ev:
            ev.set()


def eng_api_now(path, qs, hl="", gl=""):
    """an Invidious API path (/api/v1/...) answered by the engine: (HTTP status, JSON object).
    YouTube's language is ?hl=, else HT_HL, else English (as Invidious: the numbers in its texts read surely)"""
    hl = hl or qs.get("hl") or ENG_HL or "en"
    hl = hl if re.fullmatch(r"[a-zA-Z]{2,3}(-[A-Za-z0-9]{2,4})?", hl) else "en"
    gl = (qs.get("region") or gl or ENG_REGION).upper()
    gl = gl if re.fullmatch(r"[A-Z]{2}", gl) else "US"
    p = path.split("?")[0].rstrip("/")
    try:
        m = re.fullmatch(r"/api/v1/videos/([\w-]{11})", p)
        if m:
            fast = (qs.get("fast") or "") == "1"
            v = eng_video(m.group(1), hl, gl, fast)
            if fast:
                v = dict(v, partial=True)
            if (qs.get("local") or "").lower() in ("true", "1"):
                # as Invidious' ?local=true: the streams through this server (other Invidious clients ask for it)
                v = dict(v, **{k: [dict(x, url=_companion_url(x["url"])) if str(x.get("url", "")).startswith("http") else x
                                   for x in v.get(k) or []] for k in ("adaptiveFormats", "formatStreams")})
            return 200, _fields(v, qs.get("fields"))
        if p == "/api/v1/search":
            return 200, eng_search(qs, hl, gl)
        if p == "/api/v1/search/suggestions":
            return 200, eng_suggest(qs, hl, gl)
        if p in ("/api/v1/trending", "/api/v1/popular"):
            return 200, eng_trending(qs, hl, gl)
        m = re.fullmatch(r"/api/v1/channels/([\w@.-]+?)(?:/(videos|shorts|streams|playlists|community|posts|search|latest))?", p)
        if m:
            ucid, tab = m.group(1), m.group(2)
            if tab in ("videos", "shorts", "streams", "playlists", "latest"):
                return 200, _fields(eng_channel_tab(ucid, "videos" if tab == "latest" else tab, qs, hl, gl), qs.get("fields"))
            if tab in ("community", "posts"):
                return 200, eng_community(ucid, qs, hl, gl)
            if tab == "search":
                return 200, eng_channel_search(ucid, qs, hl, gl)
            return 200, _fields(eng_channel(ucid, hl, gl), qs.get("fields"))
        m = re.fullmatch(r"/api/v1/playlists/([\w-]+)", p)
        if m:
            return 200, _fields(eng_playlist(m.group(1), qs, hl, gl), qs.get("fields"))
        m = re.fullmatch(r"/api/v1/videos/([\w-]{11})/related", p)
        if m:
            return 200, eng_related_more(m.group(1), qs, hl, gl)
        m = re.fullmatch(r"/api/v1/mixes/([\w-]+)", p)
        if m:
            return 200, eng_mix(m.group(1), hl, gl, qs.get("seed") or "")
        m = re.fullmatch(r"/api/v1/comments/([\w-]{11})", p)
        if m:
            return 200, eng_comments(m.group(1), qs, hl, gl)
        if p == "/api/v1/resolveurl":
            return 200, eng_resolve(qs.get("url") or "", hl, gl)
        if p == "/api/v1/stats":
            return 200, {"version": "2.0", "software": {"name": "tubehaus", "version": "builtin", "branch": "main"},
                         "openRegistrations": False, "playback": {}, "usage": {"users": {"total": 0}}, "metadata": {"updatedAt": int(time.time())}}
        if p.startswith("/api/v1/auth/"):
            return 404, {"error": "This server has no Invidious accounts"}
        return 404, {"error": "Not found"}
    except EngError as e:
        return e.code, {"error": str(e)}
    except Exception as e:
        log("engine", "%s FAIL %s" % (p[:60], repr(e)[:160]), every=0)
        return 500, {"error": "Something went wrong asking YouTube"}
