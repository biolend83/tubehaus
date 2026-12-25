"""Search and channel pages."""
import base64
import json
import re
import threading
import time
import urllib.parse
import urllib.request

from ..core.base import YT
from ..core.logs_caches import log
from ..recommend.topics import BROWSER_UA, _all, _byline, _dig, _txt
from .client import EngError, UC_RE, _first, it_call, yt_region
from .text import _athumbs, _imgs, eng_ago, eng_cont, eng_count, eng_items, html_escape

# ---- search ----
_FEATURES = {"hd": 4, "subtitles": 5, "creative_commons": 6, "3d": 7, "live": 8, "purchased": 9, "4k": 14, "360": 15,
             "location": 23, "hdr": 25, "vr180": 26}


def _search_params(qs):
    """YouTube's search filters (a small protobuf message: sort = 1, filters = 2 {date 1, type 2, duration 3, features})"""
    sort = {"rating": 1, "upload_date": 2, "date": 2, "views": 3, "view_count": 3}.get(qs.get("sort") or qs.get("sort_by") or "", 0)
    f = []

    def field(n, v):              # a varint field: tag (n << 3, as a varint), then the value (< 128 here)
        if v:
            tag = n << 3
            f.extend([tag] if tag < 0x80 else [tag & 0x7F | 0x80, tag >> 7])
            f.append(v)
    field(1, {"hour": 1, "today": 2, "week": 3, "month": 4, "year": 5}.get(qs.get("date") or "", 0))
    field(2, {"video": 1, "channel": 2, "playlist": 3, "movie": 4}.get(qs.get("type") or "", 0))
    field(3, {"short": 1, "long": 2, "medium": 3}.get(qs.get("duration") or "", 0))
    for name in (qs.get("features") or "").split(","):
        if name.strip() in _FEATURES:
            field(_FEATURES[name.strip()], 1)
    out = []
    if sort:
        out += [0x08, sort]
    if f:
        out += [0x12, len(f)] + f
    return base64.b64encode(bytes(out)).decode() if out else None


eng_pages = {}           # (kind, key) -> [token of page 2, token of page 3, ...]
eng_pages_lk = threading.Lock()


def _paged(kind, key, page, first, more, max_page=20):
    """page N of a list YouTube only gives one page at a time: walks the "load more" tokens, kept for the next ask"""
    page = max(1, min(max_page, page))
    if page == 1:
        items, tok = first()
        with eng_pages_lk:
            eng_pages[(kind, key)] = [tok]
            if len(eng_pages) > 2000:
                eng_pages.clear()
        return items
    with eng_pages_lk:
        toks = list(eng_pages.get((kind, key)) or [])
    if not toks:
        _, tok = first()
        toks = [tok]
    while len(toks) < page - 1 and toks[-1]:
        _, tok = more(toks[-1])
        toks.append(tok)
    tok = toks[page - 2] if len(toks) >= page - 1 else None
    if not tok:
        return []
    items, nxt = more(tok)
    toks = toks[:page - 1] + [nxt]
    with eng_pages_lk:
        eng_pages[(kind, key)] = toks
    return items


def eng_search(qs, hl, gl):
    q = (qs.get("q") or "").strip()
    if not q:
        return []
    params = _search_params(qs)

    def first():
        d = it_call("search", {"query": q, "params": params}, hl=hl, gl=gl)
        root = d.get("contents") or {}
        return eng_items(root, sections=True), eng_cont(root)

    def more(tok):
        d = it_call("search", {"continuation": tok}, hl=hl, gl=gl)
        root = d.get("onResponseReceivedCommands") or {}
        return eng_items(root, sections=True), eng_cont(root)
    try:
        page = int(qs.get("page") or 1)
    except ValueError:
        page = 1
    items = _paged("search", (q, params, hl, gl), page, first, more)
    want = qs.get("type") or "all"
    if want in ("video", "channel", "playlist"):
        items = [i for i in items if i.get("type") == want]
    return items


def eng_suggest(qs, hl, gl):
    q = qs.get("q") or ""
    if not q.strip():
        return {"query": q, "suggestions": []}
    # client=youtube, as YouTube's own search box asks (client=firefox has answered 400 since November 2026);
    # the answer is a script call: window.google.ac.h(["q", [["suggestion", 0, [...]], ...], {...}])
    url = "https://suggestqueries-clients6.youtube.com/complete/search?" + urllib.parse.urlencode(
        {"client": "youtube", "ds": "yt", "gs_ri": "youtube", "hl": qs.get("hl") or hl or "en", "gl": yt_region(qs.get("gl") or gl), "q": q})
    try:
        r = YT.open(urllib.request.Request(url, headers={"User-Agent": BROWSER_UA}), timeout=8)
        t = r.read().decode(r.headers.get_content_charset() or "utf-8", "replace")     # EUC-KR for hl=ko, for one
        d = json.loads(t[t.index("(") + 1:t.rindex(")")] if "(" in t[:40] else t)
        out = [x[0] if isinstance(x, list) and x else x for x in d[1]]
        return {"query": q, "suggestions": [x for x in out if isinstance(x, str)][:15]}
    except Exception as ex:
        log("engine", "suggest FAIL %s" % repr(ex)[:80])
        return {"query": q, "suggestions": []}


# ---- channels ----
CH_TABS = {"videos": "EgZ2aWRlb3PyBgQKAjoA", "shorts": "EgZzaG9ydHPyBgUKA5oBAA%3D%3D", "streams": "EgdzdHJlYW1z8gYECgJ6AA%3D%3D",
           "playlists": "EglwbGF5bGlzdHPyBgQKAkIA", "search": "EgZzZWFyY2jyBgQKAloA"}
eng_ch_cache = {}        # (ucid, hl, None, None) -> (time, a channel page's whole browse answer as JSON bytes: ~0.6-2 MB, ~2.5-7.5 MB as objects)
eng_ch_chips = {}        # (ucid, hl, tab) -> (time, title, the tab's sort chip tokens): all a sort reads of a tab again
eng_ch_lk = threading.Lock()
CH_KEEP = 40             # pages kept: 300 of them as objects was up to 2 GB when many channels were opened at once
CH_TTL = 600             # a channel's pages ask for the same browse answer (its page, then its posts); the answers
                         # made from it are kept in api_cache, so it is never wanted later than this
_ch_quiet = threading.local()


def ch_unkept(fn):
    """Runs fn without keeping the channel pages it reads in eng_ch_cache, or its tabs' sort chips in
    eng_ch_chips. For background work that reads each channel once: the subscription feed reads the Videos tab
    of every channel after a start (and of those with new uploads later), which for ~100 subscriptions kept
    ~180 MB of pages nobody asked for again."""
    def run(*a, **k):
        was = getattr(_ch_quiet, "on", False)
        _ch_quiet.on = True
        try:
            return fn(*a, **k)
        finally:
            _ch_quiet.on = was
    run.__name__, run.__doc__ = fn.__name__, fn.__doc__
    return run


def _ch_browse(ucid, hl, gl, params=None, query=None):
    from .trending_cache import eng_resolve
    if not UC_RE.fullmatch(ucid or ""):
        r = eng_resolve("https://www.youtube.com/" + (ucid if ucid.startswith("@") else "channel/" + ucid), hl, gl)
        ucid = r.get("ucid") or ucid
    key = (ucid, hl, params, query)
    with eng_ch_lk:
        hit = eng_ch_cache.get(key)
    if hit and time.time() - hit[0] < CH_TTL:
        return json.loads(hit[1])
    d = it_call("browse", {"browseId": ucid, "params": urllib.parse.unquote(params) if params else None, "query": query}, hl=hl, gl=gl)
    if (d.get("alerts") and not d.get("contents")) or not d.get("contents"):
        msg = _txt(_first(d.get("alerts") or {}, "text")) or "This channel does not exist"
        raise EngError(msg, 404)
    if getattr(_ch_quiet, "on", False) or params:     # a tab's answer is read once: what is made of it is in api_cache
        return d
    blob = json.dumps(d, ensure_ascii=False, separators=(",", ":")).encode()
    with eng_ch_lk:
        eng_ch_cache[key] = (time.time(), blob)
        while len(eng_ch_cache) > CH_KEEP:
            del eng_ch_cache[min(eng_ch_cache, key=lambda k: eng_ch_cache[k][0])]
    return d


def _sel_tab(d):
    tabs = _dig(d, "contents", "twoColumnBrowseResultsRenderer", "tabs") or []
    t = next((t for t in tabs if _dig(t, "tabRenderer", "selected") or _dig(t, "expandableTabRenderer", "selected")),
             tabs[0] if tabs else {})
    return _dig(t, "tabRenderer", "content") or _dig(t, "expandableTabRenderer", "content") or {}


def eng_channel(ucid, hl, gl):
    d = _ch_browse(ucid, hl, gl)
    meta = _dig(d, "metadata", "channelMetadataRenderer") or {}
    head = _first(d.get("header") or {}, "pageHeaderViewModel") or {}
    old = _dig(d, "header", "c4TabbedHeaderRenderer") or {}
    ucid = meta.get("externalId") or ucid
    rows = [_txt(p.get("text")) for r in _dig(head, "metadata", "contentMetadataViewModel", "metadataRows") or []
            for p in r.get("metadataParts") or [] if isinstance(p, dict)]
    handle = next((r for r in rows if r.startswith("@")), "")
    stats = [r for r in rows if not r.startswith("@") and re.search(r"\d", r)]
    tabs = []
    for t in _dig(d, "contents", "twoColumnBrowseResultsRenderer", "tabs") or []:
        u = _dig(t, "tabRenderer", "endpoint", "commandMetadata", "webCommandMetadata", "url") or ""
        name = u.rsplit("/", 1)[-1].lower() if u else ""
        if name:
            tabs.append({"posts": "community", "featured": "home"}.get(name, name))
    banner = _imgs(_dig(head, "banner") or old.get("banner") or {})
    avatar = _dig(head, "image") or old.get("avatar") or meta.get("avatar") or {}
    home = _sel_tab(d)
    latest = [v for v in eng_items(home, meta.get("title") or "", ucid) if v.get("type") == "video"]
    related = [i for i in eng_items(_all(home, "channelRenderer") and home or {}) if i.get("type") == "channel"]
    title = meta.get("title") or _txt(_dig(head, "title")) or _txt(old.get("title"))
    return {"author": title, "authorId": ucid, "authorUrl": "https://www.youtube.com/channel/" + ucid,
            "authorBanners": [{"url": b["url"], "width": b["width"], "height": b["height"]} for b in banner],
            "authorThumbnails": _athumbs(avatar), "subCount": eng_count(stats[0]) if stats else 0, "totalViews": 0, "joined": 0,
            "autoGenerated": False, "ageGated": False, "isFamilyFriendly": bool(meta.get("isFamilySafe", True)),
            "description": meta.get("description") or "", "descriptionHtml": html_escape(meta.get("description") or ""),
            "allowedRegions": meta.get("availableCountryCodes") or [], "tabs": tabs, "tags": meta.get("keywords", "").split() if isinstance(meta.get("keywords"), str) else [],
            "authorVerified": "CHECK_CIRCLE" in json.dumps(head.get("title") or {}) or "VERIFIED" in json.dumps(old.get("badges") or []),
            "pronouns": None, "channelHandle": handle, "videoCountText": stats[1] if len(stats) > 1 else "",
            "latestVideos": latest[:30], "relatedChannels": related[:12]}


def _chip_tokens(root):
    """the "Latest / Popular / Oldest" chips above a channel's videos: their tokens"""
    chips = _all(root, "chipViewModel") or _all(root, "chipCloudChipRenderer")
    toks = [(_all(c, "token") or [None])[0] for c in chips]
    return [t for t in toks if isinstance(t, str)]


def eng_channel_tab(ucid, tab, qs, hl, gl):
    """/channels/<id>/videos|shorts|streams|playlists ({"videos"|"playlists": [...], "continuation"})"""
    cont = qs.get("continuation")
    key = "playlists" if tab == "playlists" else "videos"
    name = ""
    if cont:
        d = it_call("browse", {"continuation": cont}, hl=hl, gl=gl)
        root = d.get("onResponseReceivedActions") or d.get("onResponseReceivedEndpoints") or {}
    else:
        sort = (qs.get("sort_by") or qs.get("sort") or "newest").lower()
        n = {"popular": 1, "oldest": 2}.get(sort) if tab != "playlists" else None
        with eng_ch_lk:
            hit = eng_ch_chips.get((ucid, hl, tab))
        if n and hit and time.time() - hit[0] < CH_TTL and len(hit[2]) > n:
            _, name, toks = hit                     # sorted again: only the chip is asked for
        else:
            d = _ch_browse(ucid, hl, gl, CH_TABS[tab])
            name = (_dig(d, "metadata", "channelMetadataRenderer", "title") or "")
            root = _sel_tab(d)
            toks = _chip_tokens(root)
            if toks and tab != "playlists" and not getattr(_ch_quiet, "on", False):
                with eng_ch_lk:
                    eng_ch_chips[(ucid, hl, tab)] = (time.time(), name, toks)
        if n and len(toks) > n:
            d = it_call("browse", {"continuation": toks[n]}, hl=hl, gl=gl)
            root = d.get("onResponseReceivedActions") or d.get("onResponseReceivedEndpoints") or {}
    if UC_RE.fullmatch(ucid or ""):
        cid = ucid
    else:
        cid = _dig(d, "metadata", "channelMetadataRenderer", "externalId") or ""
    items = eng_items(root, name, cid)
    if tab == "playlists":
        items = [dict(i, author=name or i.get("author"), authorId=cid or i.get("authorId")) for i in items if i.get("type") == "playlist"]
    else:
        items = [dict(i, short=True) if tab == "shorts" else i for i in items if i.get("type") == "video"]
        if tab == "streams":
            for i in items:
                i["isUpcoming"] = i.get("isUpcoming") or ("scheduled" in (i.get("publishedText") or "").lower())
    return {key: items, "continuation": eng_cont(root)}


def eng_channel_search(ucid, qs, hl, gl):
    q = (qs.get("q") or qs.get("query") or "").strip()
    if not q:
        return []
    cid = ucid if UC_RE.fullmatch(ucid) else ""

    def first():
        d = _ch_browse(ucid, hl, gl, CH_TABS["search"], q)
        root = _sel_tab(d)
        return eng_items(root, _dig(d, "metadata", "channelMetadataRenderer", "title") or "", cid), eng_cont(root)

    def more(tok):
        d = it_call("browse", {"continuation": tok}, hl=hl, gl=gl)
        root = d.get("onResponseReceivedActions") or d.get("onResponseReceivedEndpoints") or {}
        return eng_items(root, "", cid), eng_cont(root)
    try:
        page = int(qs.get("page") or 1)
    except ValueError:
        page = 1
    return _paged("chsearch", (ucid, q, hl), page, first, more)


def _post(p, cid):
    """a backstagePostRenderer as Invidious' community entry"""
    pid = p.get("postId")
    if not pid:
        return None
    runs = _dig(p, "contentText", "runs") or []
    text = _txt(p.get("contentText"))
    parts = []
    for r in runs if isinstance(runs, list) else []:
        t = html_escape(r.get("text") or "")
        u = _dig(r, "navigationEndpoint", "urlEndpoint", "url") or _dig(r, "navigationEndpoint", "commandMetadata", "webCommandMetadata", "url")
        if isinstance(u, str):
            q = re.search(r"[?&]q=([^&]+)", u)
            u = urllib.parse.unquote(q.group(1)) if q and "youtube.com/redirect" in u else u
            parts.append('<a href="%s">%s</a>' % (html_escape(u), t))
        else:
            parts.append(t)
    att = p.get("backstageAttachment") or {}
    attach = None
    img = att.get("backstageImageRenderer")
    if img:
        attach = {"type": "image", "imageThumbnails": _imgs(img.get("image") or {})}
    elif att.get("postMultiImageRenderer"):
        ims = [_imgs(_dig(i, "backstageImageRenderer", "image") or {}) for i in att["postMultiImageRenderer"].get("images") or []]
        attach = {"type": "multiImage", "images": ims, "imageThumbnails": ims[0] if ims else []}
    elif att.get("pollRenderer"):
        pr = att["pollRenderer"]
        attach = {"type": "poll", "totalVotes": eng_count(_txt(pr.get("totalVotes"))) or 0,
                  "choices": [{"text": _txt(c.get("text"))} for c in pr.get("choices") or []]}
    elif att:
        vids = [v for v in eng_items(att) if v.get("type") == "video"]
        if vids:
            attach = dict(vids[0], type="video")
    author, _ = _byline(p.get("authorText") or {})
    return {"author": author, "authorThumbnails": _athumbs(p.get("authorThumbnail")), "authorId": cid, "authorUrl": "/channel/" + cid,
            "isEdited": False, "content": text, "contentHtml": "".join(parts).replace("\n", "<br>"),
            "published": eng_ago(_txt(p.get("publishedTimeText"))), "publishedText": _txt(p.get("publishedTimeText")),
            "likeCount": eng_count(_txt(p.get("voteCount"))) or 0,
            "replyCount": eng_count(_txt(_first(_first(p.get("actionButtons") or {}, "replyButton") or {}, "text"))) or 0,
            "commentId": pid, "authorIsChannelOwner": True, **({"attachment": attach} if attach else {})}


def eng_community(ucid, qs, hl, gl):
    cont = qs.get("continuation")
    if cont:
        d = it_call("browse", {"continuation": cont}, hl=hl, gl=gl)
        root = d.get("onResponseReceivedActions") or d.get("onResponseReceivedEndpoints") or {}
        cid = ucid
    else:
        d = _ch_browse(ucid, hl, gl)
        cid = _dig(d, "metadata", "channelMetadataRenderer", "externalId") or ucid
        params = None
        for t in _dig(d, "contents", "twoColumnBrowseResultsRenderer", "tabs") or []:
            u = _dig(t, "tabRenderer", "endpoint", "commandMetadata", "webCommandMetadata", "url") or ""
            if u.endswith("/posts") or u.endswith("/community"):
                params = _dig(t, "tabRenderer", "endpoint", "browseEndpoint", "params")
        if not params:
            return {"authorId": cid, "comments": []}
        root = _sel_tab(_ch_browse(cid, hl, gl, params))
    seen, posts = set(), []
    for p in _all(root, "backstagePostRenderer"):
        e = _post(p, cid) if isinstance(p, dict) else None
        if e and e["commentId"] not in seen:
            seen.add(e["commentId"])
            posts.append(e)
    return {"authorId": cid, "comments": posts, "continuation": eng_cont(root)}
