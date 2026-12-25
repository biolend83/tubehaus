"""Lyrics from LRCLIB, and what to search it for."""
import json
import re
import time
import urllib.parse
import urllib.request

from ..core.base import YT
from ..core.logs_caches import log
from ..recommend.topics import BROWSER_UA
from ..youtube.client import LYRICS_UA, MUSIC_IMG_HOSTS, MUSIC_TTL, M_ALBUMS, music_cache, music_lock, yt_call
from .music import _m_cards, music_album, music_artist, music_mix, music_search

# lyrics: what to search LRCLIB for. YouTube's titles carry extras ("[MV] IU(아이유) _ Blueming(블루밍)",
# "Palette (feat. G-DRAGON)") and channel names ("이지금 [IU Official]", "IU - Topic"); the lyrics are
# under the plain title and artist. The same rules as the apps' (engine/Lyrics.kt).
def _ly_clean(s):
    return re.sub(r"\s+", " ", re.sub(r"[\"'“”‘’|]", " ", s)).strip()


def _song_parts(title, channel):
    """([titles], [artists]) a video's title and channel name stand for"""
    t = re.sub(r"[\[【].*?[\]】]", " ", title)
    artist_t = None
    m = re.match(r"^(.*?)(?:^|\s)['‘\"“](.+?)['’\"”](?=\s|$)(.*)$", t.strip())
    if m:
        if m.group(1).strip():
            artist_t = m.group(1).strip()
        t = m.group(2) + " " + m.group(3)
    if artist_t is None:
        m = re.match(r"^(.+?)\s+[-_–]\s+(.+)$", t.strip())
        if m:
            artist_t, t = m.group(1).strip(), m.group(2)
    t = re.sub(r"(?i)\b(official|music video|m/?v|lyrics?( video)?|audio|visualizer|performance video|live clip)\b", " ", t)
    main = _ly_clean(re.sub(r"\(.*?\)+|（.*?）", " ", t))
    inner = next((x for x in (_ly_clean(g) for g in re.findall(r"\(([^()]+)\)", t))
                  if x and not re.match(r"(?i)^(feat|ft|prod|with|from|ost)\b", x)), None)
    ch = re.sub(r"(?i)vevo|official|\bchannel\b", " ", re.sub(r" - Topic$", "", channel))
    ch_main = _ly_clean(re.sub(r"[\[(（].*?[\])）]", " ", ch))
    m = re.search(r"[\[(（]([^\])）]+)[\])）]", ch)
    ch_inner = _ly_clean(m.group(1)) if m else None
    artists = []
    for a in (_ly_clean(re.sub(r"\(.*?\)", " ", artist_t)) if artist_t else None, ch_inner, ch_main):
        if a and a not in artists:
            artists.append(a)
    titles = []
    for x in (main or None, inner):
        if x and x not in titles:
            titles.append(x)
    return titles, artists


def lyrics_queries(title, channel):
    titles, artists = _song_parts(title, channel)
    out = []
    for a in artists[:2]:
        for x in titles:
            out.append(f"{x} {a}")
    if titles:
        out.append(titles[0])
    return list(dict.fromkeys(out))


def lyrics_lrc(text):
    """[[ms, words]] from "[01:02.34] words" lines (a line may carry several times)"""
    out = []
    for line in text.splitlines():
        stamps = list(re.finditer(r"\[(\d+):(\d+(?:\.\d+)?)\]", line))
        if not stamps:
            continue
        words = line[stamps[-1].end():].strip()
        for s in stamps:
            out.append([int(s.group(1)) * 60000 + int(float(s.group(2)) * 1000), words])
    return sorted(out, key=lambda x: x[0])


def _ly_key(lines):
    """the same timed words, however they were spaced"""
    return tuple((ms // 100, re.sub(r"\W", "", w.lower())) for ms, w in lines[:10])


def music_lyrics(title, artist, length):
    """{synced, lines, len}: at most three LRCLIB searches a song, made only when the lyrics are opened.
    len is the length of the recording the times were made for, so the page can tell a music video
    (an intro, an ending) from the song itself"""
    for q in lyrics_queries(title, artist)[:3]:
        req = urllib.request.Request("https://lrclib.net/api/search?q=" + urllib.parse.quote(q), headers={"User-Agent": LYRICS_UA})
        with urllib.request.urlopen(req, timeout=12) as r:
            found = json.loads(r.read(3_000_000))
        found = [x for x in found if isinstance(x, dict) and not x.get("instrumental")] if isinstance(found, list) else []
        named = lambda x: len(_ly_clean(x.get("trackName") or "")) >= 3 and _ly_clean(x.get("trackName") or "").lower() in q.lower()
        # LRCLIB keeps copies: the song's timed words uploaded again under a music video's length (or
        # any other). The same words under many lengths belong to the length most of them give
        groups = {}
        for x in found:
            lines = lyrics_lrc((x.get("syncedLyrics") or "").strip())
            if not any(w for _, w in lines) or not isinstance(x.get("duration"), (int, float)):
                continue
            g = groups.setdefault(_ly_key(lines), {"lines": lines, "lens": [], "named": False})
            g["lens"].append(round(x["duration"]))
            g["named"] = g["named"] or named(x)
        for g in groups.values():
            ls = sorted(g["lens"])
            g["len"] = max(set(ls), key=lambda d: (ls.count(d), -abs(d - ls[len(ls) // 2])))
        pick = None
        if groups:
            # first the timing made for this very recording, then words whose copies only say so
            near = [g for g in groups.values() if length and abs(g["len"] - length) <= 2]
            copy = [g for g in groups.values() if length and any(abs(d - length) <= 5 for d in g["lens"])]
            # a music video a little longer than the song (up to 90 s): the song's timing, the page nudges it
            mv = [g for g in groups.values() if g["named"] and length and 0 < length - g["len"] <= 90]
            pool = near or copy or mv or ([g for g in groups.values()] if not length else [])
            if pool:
                pick = max(pool, key=lambda g: (len(g["lens"]), g["named"]))
        if pick:
            return {"synced": True, "lines": pick["lines"], "len": pick["len"]}
        plain = next((x for x in found if (x.get("plainLyrics") or "").strip()
                      and (named(x) or (length and isinstance(x.get("duration"), (int, float)) and abs(x["duration"] - length) <= 5))), None)
        if plain:
            lines = [[0, l.strip()] for l in plain["plainLyrics"].splitlines()]
            if any(l[1] for l in lines):
                return {"synced": False, "lines": lines}
    return {"synced": False, "lines": []}


# A music video's sound is the song with more around it (an intro, a scene, an ending), so lyrics timed
# for the song run early on it. YouTube Music plays such a video as the song's own recording: the same
# title on an album or single of the same artist. Found the same way here: one album search, at most
# three albums opened (kept like any album). Versions are left alone: a live stage, a cover, a remix
# is what the listener chose.
SONG_KEEP = re.compile(r"(?i)live|cover|remix|acoustic|\bver\b|ver\.|version|perform|stage|practice|dance|sped|slowed|\binst|karaoke|"
                       r"piano|concert|fancam|teaser|relay|mashup|nightcore|medley|full album|playlist|커버|라이브|무대|직캠|교차|리믹스|연습")


def _norm_t(s):
    return re.sub(r"\W", "", re.sub(r"\(.*?\)|\[.*?\]|（.*?）", " ", s or "").lower())


def _album_cached(bid, hl, region):
    key = ("album", bid, hl, region)
    with music_lock:
        hit = music_cache.get(key)
    if hit and time.time() - hit[0] < MUSIC_TTL:
        return hit[1]
    out = music_album(bid, hl, region)
    with music_lock:
        music_cache[key] = (time.time(), out)
    return out


def music_song_of(title, channel, length, hl, region):
    """{song}: the recording on YouTube Music a music video is of, or {} (not found, or a version)"""
    if SONG_KEEP.search(title):
        return {}
    titles, artists = _song_parts(title, channel)
    want = {_norm_t(t) for t in titles} - {""}
    # the names in brackets too: "IU(아이유)", "RESCENE (리센느)" (YouTube Music shows either, by language)
    extra = re.findall(r"[(（]([^()（）]+)[)）]", title + " " + channel)
    # and each word of a name: "IVE 아이브" is the album's "IVE (아이브)"
    words = [w for x in artists + extra for w in x.split() if len(_norm_t(w)) >= 2]
    arts = [a for a in dict.fromkeys(_norm_t(x) for x in artists + extra + words) if a and not re.match(r"(?i)^(feat|ft|prod|official|mv|part)", a)]
    if not want or not arts:
        return {}

    def same_artist(x):
        x = _norm_t(x)
        return bool(x) and any(x == a or (min(len(x), len(a)) >= 4 and (x in a or a in x)) for a in arts)
    d = yt_call("search", {"query": f"{titles[0]} {artists[0]}", "params": M_ALBUMS}, music=True, hl=hl, region=region)
    opened = 0
    for a in [x for x in _m_cards(d) if x["kind"] == "album"][:8]:
        parts = [p.strip() for p in (a.get("sub") or "").split("•")]
        # "EP • RESCENE • 2024": the artists are between the kind and the year
        if not any(same_artist(p) for p in parts[1:-1] or parts):
            continue
        al = _album_cached(a["id"], hl, region)
        opened += 1
        for s in al.get("songs") or []:
            # the song can't be longer than its video (a few seconds of rounding aside)
            if s.get("len") and _norm_t(s["title"]) in want and (not length or s["len"] <= length + 3):
                return {"song": s}
        if opened >= 3:
            break
    return {}


def music_api(p, qs):
    """(status, answer) for /api/p/yt/music/<what>"""
    what = p.rsplit("/", 1)[-1]
    hl = qs.get("hl") or "en"
    hl = hl if re.fullmatch(r"[a-z]{2}(-[A-Za-z]{2,4})?", hl) else "en"
    region = (qs.get("region") or "US").upper()
    region = region if re.fullmatch(r"[A-Z]{2}", region) else "US"
    if what == "search":
        q = (qs.get("q") or "").strip()[:200]
        if not q:
            return 400, {"error": "no query"}
        key, fn = ("search", q, hl, region), lambda: music_search(q, hl, region)
    elif what in ("album", "artist"):
        bid = qs.get("id") or ""
        if not re.fullmatch(r"(MPRE|OLAK|UC|VL)[\w-]{8,60}", bid):
            return 400, {"error": "bad id"}
        key, fn = (what, bid, hl, region), (lambda: music_album(bid, hl, region)) if what == "album" else (lambda: music_artist(bid, hl, region))
    elif what == "mix":
        lid, vid = qs.get("list") or "", qs.get("v") or ""
        if not re.fullmatch(r"[\w-]{10,80}", lid) or (vid and not re.fullmatch(r"[\w-]{11}", vid)):
            return 400, {"error": "bad list"}
        key, fn = ("mix", lid, vid, hl, region), lambda: {"songs": music_mix(lid, vid, hl, region)}
    elif what == "lyrics":
        vid, title, artist = qs.get("v") or "", (qs.get("title") or "")[:300], (qs.get("artist") or "")[:200]
        try:
            length = max(0, int(qs.get("len") or 0))
        except ValueError:
            length = 0
        if not re.fullmatch(r"[\w-]{11}", vid) or not title:
            return 400, {"error": "bad song"}
        # kept under what LRCLIB is asked, not the video alone: a music video found by search comes with the
        # video's title and channel, the same video on an album or artist page with the song's title and artist
        key, fn = ("lyrics", vid, tuple(lyrics_queries(title, artist)[:3]), length), lambda: music_lyrics(title, artist, length)
    elif what == "song":
        vid, title, artist = qs.get("v") or "", (qs.get("title") or "")[:300], (qs.get("artist") or "")[:200]
        try:
            length = max(0, int(qs.get("len") or 0))
        except ValueError:
            length = 0
        if not re.fullmatch(r"[\w-]{11}", vid) or not title:
            return 400, {"error": "bad song"}
        title, artist = " ".join(title.split()), " ".join(artist.split())
        key, fn = ("song", vid, title, artist, length, hl, region), lambda: music_song_of(title, artist, length, hl, region)
    else:
        return 404, {"error": "unknown"}
    with music_lock:
        hit = music_cache.get(key)
    if hit and time.time() - hit[0] < MUSIC_TTL:
        return 200, hit[1]
    try:
        out = fn()
    except Exception as ex:
        log("music", f"{what} FAIL {repr(ex)[:120]}")
        return (200, hit[1]) if hit else (502, {"error": "YouTube didn't answer"})
    with music_lock:
        music_cache[key] = (time.time(), out)
        if len(music_cache) > 2000:
            for k in sorted(music_cache, key=lambda k: music_cache[k][0])[:400]:
                music_cache.pop(k, None)
    return 200, out


def music_img(qs):
    """(status, content type, bytes): an album cover or artist picture, fetched for the browser"""
    u = qs.get("u") or ""
    pu = urllib.parse.urlparse(u)
    if pu.scheme != "https" or pu.hostname not in MUSIC_IMG_HOSTS:
        return 400, "text/plain", b"bad picture"
    try:
        with YT.open(urllib.request.Request(u, headers={"User-Agent": BROWSER_UA}), timeout=15) as r:
            ctype = r.headers.get("Content-Type") or ""
            body = r.read(3_000_000)
            if not ctype.startswith("image/") or not body:
                return 404, "text/plain", b"no picture"
            return 200, ctype, body
    except Exception as ex:
        log("music", f"img FAIL {repr(ex)[:100]}")
        return 404, "text/plain", b"no picture"
