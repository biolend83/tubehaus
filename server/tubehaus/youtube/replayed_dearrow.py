"""Most replayed, and DeArrow's titles and thumbnails."""
import datetime
import json
import re
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

from ..core.logs_caches import Cache, log
from ..captions.translate import _inv
from ..captions.ytdlp import get
from ..library.library import yt_feed
from ..recommend.topics import _dig
from .client import yt_call
from .search_channels import ch_unkept

# ---------- "Most replayed": the heat line YouTube draws over its progress bar ----------
# YouTube's watch page carries, for videos with enough views, a hundred points of how much each part of
# the video is replayed, and where the peak is. Read from its /next answer (through YT_PROXY), kept
# 6 hours; the web player draws it above the progress bar.
HEAT_TTL, HEAT_MISS_TTL = 6 * 3600, 600
# video id -> answer. An old answer is kept a week past its time: it's what's shown when YouTube fails.
# The key and the entry count too: a miss is 32 bytes, its entry about 420 (6 MB hold as many heat lines as 4 did)
heat_cache = Cache("heat", 6, lambda out: HEAT_TTL if out["heat"] else HEAT_MISS_TTL, keep=7 * 86400, count_keys=True)


def yt_next(video_id, timeout=12):
    return yt_call("next", {"videoId": video_id}, timeout=timeout)


def heat_from_next(d):
    """{heat: [0..1 per equal slice], span: seconds the slices cover, peak: seconds of "Most replayed" or None}"""
    for m in _dig(d, "frameworkUpdates", "entityBatchUpdate", "mutations") or []:
        ml = _dig(m, "payload", "macroMarkersListEntity", "markersList")
        if not isinstance(ml, dict) or ml.get("markerType") != "MARKER_TYPE_HEATMAP":
            continue
        pts, end = [], 0
        for mk in (ml.get("markers") or [])[:400]:
            if not isinstance(mk, dict):
                continue
            try:
                pts.append(max(0.0, min(1.0, round(float(mk.get("intensityScoreNormalized") or 0), 3))))
                end = max(end, int(mk.get("startMillis") or 0) + int(mk.get("durationMillis") or 0))
            except (TypeError, ValueError):
                pts.append(0.0)
        dec = _dig(ml, "markersDecoration", "timedMarkerDecorations", 0, "decorationTimeMillis")
        peak = round(int(dec) / 1000, 1) if isinstance(dec, (int, str)) and str(dec).isdigit() else None
        if len(pts) >= 10 and end > 0:
            return {"heat": pts, "span": round(end / 1000, 1), "peak": peak}
    return {"heat": [], "span": 0, "peak": None}


def heat_keep(old, new):
    """an answer without a heat line (a bot wall's) doesn't replace one with it, even an old one: that one is shown
    instead, until the next try. For both writers: heat_page and eng_video's watch page"""
    return bool(old.get("heat")) and not new.get("heat")


def heat_page(qs):
    vid = qs.get("v") or ""
    if not re.fullmatch(r"[\w-]{11}", vid):
        return {"error": "bad video id"}
    try:
        return heat_cache.get_or_fetch(vid, lambda: heat_from_next(yt_next(vid)), keep=heat_keep)
    except Exception as ex:
        log("heat", f"{vid} FAIL {repr(ex)[:100]}")
        old = heat_cache.get(vid, allow_expired=True)
        return {"heat": [], "span": 0, "peak": None} if old is None else old


# ---------- DeArrow thumbnails ----------
# DeArrow (dearrow.ajay.app, by the SponsorBlock people) replaces clickbait titles and thumbnails with
# ones its users chose. The browser asks for titles itself, sending only 4 characters of the video ID's
# hash, like SponsorBlock; the thumbnails are frames that DeArrow's server cuts, and those come through
# here so DeArrow sees this server instead of each viewer.
DEARROW_THUMB = "https://dearrow-thumb.ajay.app/api/v1/getThumbnail"


def dearrow_thumb(qs):
    """(status, content type, bytes)"""
    vid, t = qs.get("v") or "", qs.get("t") or ""
    if not re.fullmatch(r"[\w-]{11}", vid) or not re.fullmatch(r"\d{1,6}(\.\d{1,6})?", t):
        return 400, "text/plain", b"bad request"
    url = DEARROW_THUMB + "?" + urllib.parse.urlencode({"videoID": vid, "time": t})
    try:
        with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "TubeHaus"}), timeout=15) as r:
            ctype = r.headers.get("Content-Type") or ""
            body = r.read(2_000_000)
            if r.status != 200 or not ctype.startswith("image/") or not body:
                return 404, "text/plain", b"no thumbnail"
            return 200, ctype, body
    except Exception as ex:
        log("dearrow", f"{vid} FAIL {repr(ex)[:100]}")
        return 404, "text/plain", b"no thumbnail"


RSS_DOWN = {"until": 0, "fails": 0}   # YouTube takes its RSS feeds down now and then (404 for every channel)
RSS_DOWN_AFTER = 8        # failures in a row before that's assumed; one 404 is often just a deleted channel


def yt_feed_channel_page(cid):
    """A channel's latest uploads from its Videos tab (the engine), for when YouTube's RSS is down."""
    try:
        d = json.loads(_inv(f"/api/v1/channels/{cid}/videos", 20))
    except Exception as ex:
        log("ytfeed", f"{cid} channel page FAIL {repr(ex)[:100]}")
        return None
    old = {e["id"]: e for e in yt_feed["items"].get(cid) or []}
    now = time.time()
    out = []
    for v in (d.get("videos") or [])[:15]:
        if not v.get("videoId"):
            continue
        pub, views = int(v.get("published") or 0), v.get("viewCount")
        # Invidious can't read the date and views of some videos in YouTube's newer layout and
        # says "0 seconds ago, 0 views" for them, which put months-old videos on top as new (#33).
        # Keep what was known; a video never seen before gets no date (unless the channel was
        # already known, so it really is new) rather than "just now"
        if now - pub < 600 and not views:
            o = old.get(v["videoId"])
            pub, views = (o["published"], o.get("views")) if o else (int(now) if old else 0, None)
        out.append({"id": v["videoId"], "title": v.get("title") or "", "author": v.get("author") or "", "authorId": cid,
                    "published": pub, "views": views, "short": False, "len": int(v.get("lengthSeconds") or 0)})
    return out


CH_GONE = {}   # channel id -> until when it's skipped: its feed and its page both said it isn't there


@ch_unkept
def yt_feed_one(cid):
    if CH_GONE.get(cid, 0) > time.time():
        return
    gone = False
    ns = {"a": "http://www.w3.org/2005/Atom", "yt": "http://www.youtube.com/xml/schemas/2015",
          "m": "http://search.yahoo.com/mrss/"}
    root = None
    if time.time() > RSS_DOWN["until"]:
        try:
            root = ET.fromstring(get(f"https://www.youtube.com/feeds/videos.xml?channel_id={cid}", 15))
        except Exception as ex:
            log("ytfeed", f"{cid} FAIL {repr(ex)[:100]}")
            # many 404s or 5xx in a row are YouTube's feed service, not the channels: skip RSS for an
            # hour. One alone is usually a deleted channel, and with a big subscription list that used
            # to send every channel to Invidious all the time (#33)
            gone = isinstance(ex, urllib.error.HTTPError) and ex.code == 404
            if isinstance(ex, urllib.error.HTTPError) and (ex.code == 404 or ex.code >= 500):
                RSS_DOWN["fails"] += 1
                if RSS_DOWN["fails"] >= RSS_DOWN_AFTER:
                    RSS_DOWN.update(until=time.time() + 3600, fails=0)
        else:
            RSS_DOWN["fails"] = 0
    if root is None:
        got = yt_feed_channel_page(cid)
        if got is not None:
            _store_feed_items(cid, got)
        elif gone:
            # a deleted or closed channel: asked again in a day, not every 15 minutes
            CH_GONE[cid] = time.time() + 86400
        return
    out = []
    for e in root.findall("a:entry", ns)[:15]:
        vid = e.findtext("yt:videoId", "", ns)
        if not vid:
            continue
        link = e.find("a:link", ns)
        href = link.get("href", "") if link is not None else ""
        try:
            pub = int(datetime.datetime.fromisoformat(e.findtext("a:published", "", ns).replace("Z", "+00:00")).timestamp())
        except Exception:
            pub = 0
        st = e.find("m:group/m:community/m:statistics", ns)
        out.append({"id": vid, "title": e.findtext("a:title", "", ns), "author": e.findtext("a:author/a:name", "", ns),
                    "authorId": cid, "published": pub, "views": int(st.get("views", 0)) if st is not None else None,
                    "short": "/shorts/" in href})
    _store_feed_items(cid, out)


feed_items_lk = threading.Lock()


def _store_feed_items(cid, out):
    _feed_lengths(cid, out)
    with feed_items_lk:
        # The Live tab may have found an archive's length while we asked about new uploads.
        known = {e["id"]: e["len"] for e in yt_feed["items"].get(cid) or [] if e.get("len")}
        for e in out:
            if not e.get("len") and e["id"] in known:
                e["len"] = known[e["id"]]
        yt_feed["items"][cid] = out


def _feed_lengths(cid, out):
    """RSS has no length: keep the ones known, and for new videos read them from the channel's
    Videos tab (one request, only when the channel has a video not seen before)"""
    old = {e["id"]: e for e in yt_feed["items"].get(cid) or []}
    for e in out:
        o = old.get(e["id"], {})
        for k in ("len", "lenAsked"):
            if k in o:
                e[k] = o[k]
    need = [e for e in out if "len" not in e and not e["short"]]
    if need:
        try:
            d = json.loads(_inv(f"/api/v1/channels/{cid}/videos", 20))
            got = {v.get("videoId"): int(v.get("lengthSeconds") or 0) for v in d.get("videos") or []}
        except Exception as ex:
            log("ytfeed", f"{cid} lengths FAIL {repr(ex)[:100]}")
            return
        for e in need:
            e["len"] = got.get(e["id"], 0)
    # not on the first page of the tab: the video itself, once (a live stays 0), a few per refresh
    recent = time.time() - 14 * 86400
    for e in [e for e in out if not e.get("len") and not e["short"] and not e.get("lenAsked") and e["published"] > recent]:
        if _FEED_ASK["left"] <= 0:
            break
        _FEED_ASK["left"] -= 1
        e["lenAsked"] = True
        try:
            e["len"] = int(json.loads(_inv(f"/api/v1/videos/{e['id']}", 20)).get("lengthSeconds") or 0)
        except Exception:
            pass


_FEED_ASK = {"left": 0}       # videos asked one by one for their length, per refresh
