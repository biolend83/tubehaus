"""The Music tab: search, albums, artists, radios."""
import re

from ..core.logs_caches import log
from ..recommend.topics import _all, _byline, _dig, _secs, _txt, topic_items
from ..youtube.client import MUSIC_IMG_HOSTS, M_ALBUMS, M_ARTISTS, YT_ONLY_VIDEOS, _first, yt_call


def _best_img(o):
    """the largest picture anywhere below o"""
    best, bw = "", -1
    for arr in _all(o, "thumbnails"):
        for t in arr if isinstance(arr, list) else []:
            if isinstance(t, dict) and isinstance(t.get("url"), str) and (t.get("width") or 0) >= bw:
                best, bw = t["url"], t.get("width") or 0
    return ("https:" + best) if best.startswith("//") else best


def _square(u):
    """the pictures come small ("=w120-h120-..."); ask for a size that stays sharp on a large cover"""
    return re.sub(r"=w\d+-h\d+", "=w544-h544", u or "")


def _m_kind(b):
    t = _dig(b, "browseEndpointContextSupportedConfigs", "browseEndpointContextMusicConfig", "pageType") or ""
    return {"MUSIC_PAGE_TYPE_ARTIST": "artist", "MUSIC_PAGE_TYPE_USER_CHANNEL": "artist", "MUSIC_PAGE_TYPE_ALBUM": "album",
            "MUSIC_PAGE_TYPE_AUDIOBOOK": "album", "MUSIC_PAGE_TYPE_PLAYLIST": "playlist"}.get(t, "other")


def _m_song(vid, title, artist="", artist_id="", length=0, art="", album="", album_id=""):
    return {"id": vid, "title": title, "artist": artist, "artistId": artist_id, "len": length, "art": art,
            "album": album, "albumId": album_id}


def _m_row(r):
    """a song in a list (an album's tracks, an artist's top songs)"""
    vid = _dig(r, "playlistItemData", "videoId") or _dig(_first(r, "watchEndpoint") or {}, "videoId")
    if not isinstance(vid, str) or not re.fullmatch(r"[\w-]{11}", vid):
        return None
    cols = [_dig(c, "musicResponsiveListItemFlexColumnRenderer", "text") for c in (r.get("flexColumns") or [])]
    title = _txt(cols[0]) if cols else ""
    if not title:
        return None
    by = (_dig(cols[1], "runs") if len(cols) > 1 else None) or []
    runs = [x for x in by if isinstance(x, dict) and str(_dig(x, "navigationEndpoint", "browseEndpoint", "browseId") or "").startswith("UC")]
    # "IU • Palette • 3:38" on an artist's top songs; just the artists on an album's (or nothing)
    artist = ", ".join(x.get("text", "") for x in runs)
    if not artist and by and isinstance(by[0], dict):
        t = by[0].get("text", "")
        artist = t if t.strip() and ":" not in t else ""
    fixed = [_txt(_dig(c, "musicResponsiveListItemFixedColumnRenderer", "text")) for c in (r.get("fixedColumns") or [])]
    length = next((_secs(x) for x in fixed if _secs(x)), 0)
    art = _square(_best_img(r.get("thumbnail") or {}))
    return _m_song(vid, title, artist, _dig(runs[0], "navigationEndpoint", "browseEndpoint", "browseId") if runs else "",
                   length, art if "googleusercontent" in art else "")


def _m_cards(d):
    """search results: each row an artist, an album, a playlist... (what its page type says)"""
    out = []
    for r in _all(d, "musicResponsiveListItemRenderer"):
        b = _dig(r, "navigationEndpoint", "browseEndpoint")
        bid = _dig(b, "browseId")
        if not isinstance(bid, str):
            continue
        cols = [_txt(_dig(c, "musicResponsiveListItemFlexColumnRenderer", "text")) for c in (r.get("flexColumns") or [])]
        out.append({"id": bid, "title": cols[0] if cols else "", "sub": cols[1] if len(cols) > 1 else "",
                    "art": _square(_best_img(r.get("thumbnail") or {})), "kind": _m_kind(b)})
    return out


def _m_two_row(t):
    b = _dig(t, "navigationEndpoint", "browseEndpoint")
    bid = _dig(b, "browseId")
    if not isinstance(bid, str):
        return None
    return {"id": bid, "title": _txt(t.get("title")), "sub": _txt(t.get("subtitle")),
            "art": _square(_best_img(t.get("thumbnailRenderer") or {})), "kind": _m_kind(b)}


def _music_list(cards):
    """whether a card list is the "Music" one: by its button's icon, or without a button by its square song cards"""
    icon = _dig(cards, "footerButton", "buttonViewModel", "iconName")
    if icon is not None:
        return icon == "MUSIC"
    cs = _dig(cards, "cards")
    return isinstance(cs, list) and bool(cs) and all(
        _dig(c, "videoAttributeViewModel", "imageStyle") == "VIDEO_ATTRIBUTE_IMAGE_STYLE_SQUARE" for c in cs)


def video_music(nx):
    """[{song, artist, album, cover, videoId}]: the songs YouTube names in a video's description ("Music"), from the
    watch page's answer (next). videoId, the song itself, only where the card opens one. The list is told from others
    of its kind (chapters, people) by its button's icon: the headings are in the asked language. YouTube sends it
    without its button too, by request (December 2026); then it is told by its cards, all square song cards"""
    out = []
    for cards in _all(_dig(nx, "engagementPanels"), "horizontalCardListRenderer"):
        if not _music_list(cards):
            continue
        for c in _dig(cards, "cards") or []:
            v = _dig(c, "videoAttributeViewModel")
            song = _txt(_dig(v, "title"))
            if not song:
                continue
            cover = _dig(v, "image", "sources", 0, "url")
            host = re.match(r"https://([\w.-]+)/", cover) if isinstance(cover, str) else None
            if not host or host.group(1) not in MUSIC_IMG_HOSTS:
                cover = ""
            m = {"song": song, "artist": _txt(_dig(v, "subtitle")), "album": _txt(_dig(v, "secondarySubtitle")), "cover": cover}
            vid = _dig(v, "onTap", "innertubeCommand", "watchEndpoint", "videoId")
            if isinstance(vid, str) and re.fullmatch(r"[\w-]{11}", vid):
                m["videoId"] = vid
            out.append(m)
    return out


def music_songs_for(q, hl, region):
    """YouTube's videos for q that look like songs: not live, not Shorts, a song's length"""
    d = yt_call("search", {"query": q, "params": YT_ONLY_VIDEOS}, hl=hl, region=region)
    out = []
    for v in topic_items(_dig(d, "contents") or d):
        if v.get("type") != "video" or v.get("liveNow") or v.get("isUpcoming") or v.get("short"):
            continue
        n = v.get("lengthSeconds") or 0
        if n and not 60 <= n <= 900:
            continue
        out.append(_m_song(v["videoId"], v.get("title") or "", v.get("author") or "", v.get("authorId") or "", n))
    return out


def music_search(q, hl, region):
    from concurrent.futures import ThreadPoolExecutor

    def safe(f):
        try:
            return f()
        except Exception as ex:
            log("music", f"search part FAIL {repr(ex)[:100]}")
            return []
    with ThreadPoolExecutor(3) as ex:
        a = ex.submit(safe, lambda: _m_cards(yt_call("search", {"query": q, "params": M_ARTISTS}, music=True, hl=hl, region=region)))
        b = ex.submit(safe, lambda: _m_cards(yt_call("search", {"query": q, "params": M_ALBUMS}, music=True, hl=hl, region=region)))
        s = ex.submit(safe, lambda: music_songs_for(q, hl, region))
        artists, albums, songs = a.result(), b.result(), s.result()
    artists = [x for x in artists if x["kind"] == "artist"][:6]
    albums = [x for x in albums if x["kind"] == "album"][:12]
    try:
        songs = music_songs_first_from_albums(q, artists, albums, songs, hl, region)
    except Exception as ex:
        log("music", f"album songs FAIL {repr(ex)[:100]}")
    return {"artists": artists, "albums": albums, "songs": songs}


def music_songs_first_from_albums(q, artists, albums, videos, hl, region):
    """Songs as they are on their albums (the plain recording, like YouTube Music's Songs, which is a Premium
    shelf in some countries), then the videos that are not just another upload of one of those songs.
    YouTube's video search alone is mostly music videos, lyric uploads, TV stages and live clips."""
    from .lyrics import SONG_KEEP, _norm_t, _song_parts, music_song_of
    from concurrent.futures import ThreadPoolExecutor
    nq = _norm_t(q)
    # what the search means: its own words, and the songs and artists of the top videos ("[MV] IU(아이유) _ Blueming")
    want, by = {nq}, set()
    tops = [v for v in videos[:6] if not SONG_KEEP.search(v["title"])]
    for v in tops:
        titles, arts = _song_parts(v["title"], v["artist"])
        want.update(_norm_t(t) for t in titles)
        names = arts + re.findall(r"[(（]([^()（）]+)[)）]", v["title"] + " " + v["artist"])
        by.update(_norm_t(x) for x in names + [w for x in names for w in x.split()])
    want = {w for w in want if len(w) >= 2}
    by = {x for x in by if len(x) >= 2}

    def ours(a):
        """the album is by the artist searched for, not a cover, karaoke or tribute single named after the song"""
        from .lyrics import _norm_t
        parts = [p.strip() for p in (a.get("sub") or "").split("•")]
        for p in parts[1:-1] or parts:
            x = _norm_t(p)
            if x and (x in nq or any(x == y or (min(len(x), len(y)) >= 4 and (x in y or y in x)) for y in by)):
                return True
        return False

    def album(a):
        from .lyrics import _album_cached
        try:
            return _album_cached(a["id"], hl, region)
        except Exception:
            return {}
    mine = [a for a in albums if ours(a)][:3]
    with ThreadPoolExecutor(3) as ex:
        opened = list(ex.map(album, mine))
    found, seen = [], set()

    def take(s):
        from .lyrics import _norm_t
        n = _norm_t(s.get("title"))
        if len(n) >= 2 and n not in seen:
            found.append(s)
            seen.add(n)
    for al in opened:
        for s in al.get("songs") or []:
            if _norm_t(s["title"]) in want:
                take(s)
    for al in opened:
        for s in al.get("songs") or []:
            n = _norm_t(s["title"])
            if len(n) >= 3 and n in nq:          # "아이유 좋은날" -> "좋은 날"
                take(s)
    # nothing on those albums: the recording the top videos are of, looked up the way the player does
    if not found:
        for v in tops[:2]:
            try:
                r = music_song_of(v["title"], v["artist"], v.get("len") or 0, hl, region).get("song")
            except Exception:
                r = None
            if r:
                take(r)
    # just an artist's name: the first songs of their albums
    if not found and any(_norm_t(a["title"]) == nq for a in artists):
        for al in opened:
            for s in (al.get("songs") or [])[:4]:
                take(s)
    if not found:
        return videos
    # the same song again (music video, lyric upload, TV stage): left out; other versions (live, covers) last
    flat = lambda t: re.sub(r"\W", "", (t or "").lower())     # brackets kept: "Through the Night(밤편지)"
    same = lambda v: any(len(n) >= 3 and n in flat(v["title"]) for n in seen)
    rest = [v for v in videos if not same(v) and not SONG_KEEP.search(v["title"])]
    versions = [v for v in videos if SONG_KEEP.search(v["title"])]
    return found + rest + versions


def music_album(bid, hl, region):
    d = yt_call("browse", {"browseId": bid}, music=True, hl=hl, region=region)
    h = _first(d, "musicResponsiveHeaderRenderer") or _first(d, "musicDetailHeaderRenderer") or {}
    strap = _dig(h, "straplineTextOne", "runs") or []
    artist = "".join(x.get("text", "") for x in strap if isinstance(x, dict))
    artist_id = next((i for i in (_dig(x, "navigationEndpoint", "browseEndpoint", "browseId") for x in strap) if isinstance(i, str)), "")
    art = _square(_best_img(h.get("thumbnail") or {}))
    title = _txt(h.get("title"))
    songs = []
    for r in _all(d, "musicResponsiveListItemRenderer"):
        s = _m_row(r)
        if s:
            s.update(artist=s["artist"] or artist, artistId=s["artistId"] or artist_id, album=title, albumId=bid, art=art)
            songs.append(s)
    return {"title": title, "sub": _txt(h.get("subtitle")), "info": _txt(h.get("secondSubtitle")), "artist": artist,
            "artistId": artist_id, "art": art, "songs": songs}


def music_artist(bid, hl, region):
    d = yt_call("browse", {"browseId": bid}, music=True, hl=hl, region=region)
    hd = d.get("header") or {}
    h = _first(hd, "musicImmersiveHeaderRenderer") or _first(hd, "musicVisualHeaderRenderer") or {}
    name = _txt(h.get("title"))
    shelves = []
    for s in _all(d, "musicCarouselShelfRenderer"):
        t = _txt(_dig(s, "header", "musicCarouselShelfBasicHeaderRenderer", "title"))
        items = [x for x in (_m_two_row(c.get("musicTwoRowItemRenderer")) for c in (s.get("contents") or [])
                             if isinstance(c, dict) and isinstance(c.get("musicTwoRowItemRenderer"), dict)) if x]
        if t and items:
            shelves.append({"title": t, "items": items})
    songs = []
    for sh in _all(d, "musicShelfRenderer"):
        for r in _all(sh, "musicResponsiveListItemRenderer"):
            s = _m_row(r)
            if s:
                s["artist"] = s["artist"] or name
                songs.append(s)
    if not songs and name:
        # no "Top songs" without Premium in some countries (Korea): YouTube's songs for the name instead
        try:
            songs = music_songs_for(name, hl, region)[:12]
        except Exception:
            songs = []
    about = _txt(_dig(_first(d, "musicDescriptionShelfRenderer") or {}, "description")) or _txt(h.get("description"))
    return {"name": name, "audience": _txt(h.get("monthlyListenerCount")) or _txt(_dig(h, "subscriptionButton", "subscribeButtonRenderer", "subscriberCountText")),
            "art": _best_img(h.get("thumbnail") or {}), "about": about,
            "shuffleId": _first(h.get("playButton") or {}, "playlistId"), "radioId": _first(h.get("startRadioButton") or {}, "playlistId"),
            "songs": songs, "shelves": shelves}


def music_mix(list_id, vid, hl, region):
    """a YouTube mix or playlist (a song's radio, an artist's radio or shuffle) as songs"""
    body = {"playlistId": list_id}
    if vid:
        body["videoId"] = vid
    d = yt_call("next", body, hl=hl, region=region)
    out = []
    for p in _all(_dig(d, "contents", "twoColumnWatchNextResults", "playlist", "playlist", "contents") or [], "playlistPanelVideoRenderer"):
        v = p.get("videoId")
        if not isinstance(v, str) or not re.fullmatch(r"[\w-]{11}", v) or not p.get("lengthText"):
            continue                          # no length: a live stream
        name, cid = _byline(p.get("shortBylineText") or p.get("longBylineText"))
        out.append(_m_song(v, _txt(p.get("title")), name, cid, _secs(_txt(p.get("lengthText")))))
    return out
