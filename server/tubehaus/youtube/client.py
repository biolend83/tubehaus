"""Talking to YouTube: the requests, the visitor identity, and what the engine's other modules share."""
import gzip
import http.client
import json
import queue
import random
import re
import threading
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor

from ..core.base import STATE, TLS, YT, YT_PROXY, env
from ..core.logs_caches import log
from ..captions.ytdlp import jload, jsave
from ..core.warp import ROTATE_GAP, rot_lock, warp_rotate, yt_sorry
from ..recommend.topics import BROWSER_UA, WEB_CLIENT

# ---------- Music: albums and artists from YouTube Music, songs from YouTube, lyrics from LRCLIB ----------
# The lookups the apps make (engine/Music.kt), for the web page's Music tab. No account and no Premium:
# where YouTube keeps Music's songs and charts for Premium (Korea among other countries, November 2026),
# its albums and artists still answer, and so do YouTube's own radio mixes of a song ("RDAMVM" + id),
# which are mostly the songs' audio tracks. So: albums and artists from music.youtube.com, songs from
# YouTube's search, the radio from YouTube's watch page. Everything goes through YT_PROXY.
MUSIC_CLIENT = {"clientName": "WEB_REMIX", "clientVersion": "1.20261104.00.00"}
M_ARTISTS = "EgWKAQIgAWoQEBAQBRAJEAoQBBAVEA4QEQ=="
M_ALBUMS = "EgWKAQIYAWoQEBAQBRAJEAoQBBAVEA4QEQ=="
YT_ONLY_VIDEOS = "EgIQAQ=="
MUSIC_TTL = 6 * 3600
music_cache = {}          # (kind, args) -> (time, answer)
music_lock = threading.Lock()
LYRICS_UA = "TubeHaus (https://github.com/biolend83/tubehaus)"
# pictures a music page may show; they come through here so the viewer's browser only talks to this server
MUSIC_IMG_HOSTS = ("lh3.googleusercontent.com", "yt3.googleusercontent.com", "yt3.ggpht.com", "i.ytimg.com")


# the content regions YouTube serves (its Location menu); any other gl, e.g. MM, gets empty pages or a 400
YT_REGIONS = set("""AE AM AR AT AU AZ BA BD BE BG BH BO BR BY CA CH CL CO CR CY CZ DE DK DO DZ EC EE EG ES FI FR GB GE GH GR GT
HK HN HR HU ID IE IL IN IQ IS IT JM JO JP KE KH KR KW KZ LA LB LI LK LT LU LV LY MA MD ME MK MT MX MY NG NI NL NO NP NZ
OM PA PE PG PH PK PL PR PT PY QA RO RS RU SA SE SG SI SK SN SV TH TN TR TW TZ UA UG US UY VE VN YE ZA ZW""".split())


def yt_region(gl):
    gl = (gl or "US").upper()
    return gl if gl in YT_REGIONS else "US"


def yt_call(endpoint, body, music=False, hl="en", region="US", timeout=15):
    client = dict(MUSIC_CLIENT if music else WEB_CLIENT, hl=hl, gl=yt_region(region))
    headers = {"Content-Type": "application/json", "User-Agent": BROWSER_UA}
    data = json.dumps({"context": {"client": client}, **body}).encode()
    path = f"/youtubei/v1/{endpoint}?prettyPrint=false"
    if not music:
        return yt_post(path, data, headers, timeout)
    # music.youtube.com has no kept-open connections (_it_post is www's), but its answer comes gzip'd all the same
    headers.update({"Origin": "https://music.youtube.com", "Referer": "https://music.youtube.com/", "Accept-Encoding": "gzip"})
    r = YT.open(urllib.request.Request("https://music.youtube.com" + path, data=data, headers=headers), timeout=timeout)
    raw = r.read()
    return json.loads(gzip.decompress(raw) if (r.headers.get("Content-Encoding") or "").lower() == "gzip" else raw)


_MISS = object()


def _first(o, key):
    """_all(o, key)[0] (None when there is none), without walking the rest of o"""
    def walk(e):
        if isinstance(e, list):
            for x in e:
                r = walk(x)
                if r is not _MISS:
                    return r
        elif isinstance(e, dict):
            for k, v in e.items():
                if k == key:
                    return v
                r = walk(v)
                if r is not _MISS:
                    return r
        return _MISS
    r = walk(o)
    return None if r is _MISS else r


# ---------- the built-in YouTube engine (in place of Invidious and invidious-companion) ----------
# TubeHaus used to stand on Invidious (lists, video pages) and its companion (streams). This
# section asks YouTube itself, the way the apps do (common/src/app/tubehaus/engine in the app
# branch), and answers with Invidious' JSON, so the web page, the apps' server mode and the
# rest of this file keep working unchanged:
#   * lists (search, channels, playlists, comments, related videos) from the WEB client;
#   * streams from VISIONOS (plain URLs to the end, no PO token), no fallback that stops a minute in;
#   * the exact upload time, category and like count from WEB's own player answer (which has
#     no streams any more, but still the page's details);
#   * every stream, caption and picture through this server (and WARP): a stream only plays
#     from the address it was given to, and the viewer's browser never talks to Google.
# Every request carries a visitor identity, as a browser's cookie would; YouTube's bot wall is
# tied to it, so when every player client is walled the identity is replaced once (at most twice
# in six hours), then the WARP address.

ENG_HL = env("HT_HL", "")                   # YouTube's language for texts ("3 days ago"); "" = the viewer's browser
ENG_REGION = env("HT_REGION", "US")         # the default region of searches and topic pages
ENG_POOL = ThreadPoolExecutor(16, thread_name_prefix="eng")
HLS_WARM_POOL = ThreadPoolExecutor(4, thread_name_prefix="hls-warm")
ENG_VISITOR = f"{STATE}/visitor.json"
VIS_UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15"
IOS_PRODUCER_UA = "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
VR_UA = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
# (context.client, X-YouTube-Client-Name, User-Agent), in the order they are tried. When YouTube
# stops answering one, its version here is the first thing to update (the app's clients.json has
# the same list and an automatic repair, android-app .github/workflows/engine-check.yml).
ENG_PLAYERS = [
    ({"clientName": "VISIONOS", "clientVersion": "1.02", "deviceMake": "Apple", "deviceModel": "RealityDevice17,1",
      "osName": "visionOS", "osVersion": "26.5.23O471"}, 101, VIS_UA),
    # YouTube Studio's iPhone app: plain URLs to the end, H.264/AAC up to 1080p (added in yt-dlp 2026-11)
    ({"clientName": "IOS_PRODUCER", "clientVersion": "0.147.945", "deviceMake": "Apple", "deviceModel": "iPhone16,2",
      "osName": "iPhone", "osVersion": "18.3.2.22D82"}, 92, IOS_PRODUCER_UA),
]
# Android VR plays no video any more (its streams stop a minute in); it only lends captions IOS_PRODUCER leaves out
ENG_VR = ({"clientName": "ANDROID_VR", "clientVersion": "1.65.10", "deviceMake": "Oculus", "deviceModel": "Quest 3",
           "androidSdkVersion": 32, "osName": "Android", "osVersion": "12L"}, 28, VR_UA)
ENG_WEB = dict(WEB_CLIENT, clientVersion="2.20261210.10.00")
_vis = {"v": None}
_vis_lk = threading.Lock()
_vis_rerolls = []
VID_RE = re.compile(r"[\w-]{11}")
UC_RE = re.compile(r"UC[\w-]{22}")


class EngError(Exception):
    """YouTube refused or failed: code is the HTTP status to answer with"""
    def __init__(self, msg, code=500, refused=False):
        super().__init__(msg)
        self.code = code
        self.refused = refused      # a bare 403 or 429: this address, not the video


def _eng_page_visitor():
    """the identity from YouTube's home page, as a browser gets it: it carries a signed part (some 450
    characters in all) the bare visitor_id call leaves out (under 50)"""
    c, _ = _it_conn(15)
    try:
        c.request("GET", "/?hl=en&gl=US&persist_gl=1&persist_hl=1", headers={
            "User-Agent": BROWSER_UA, "Accept-Encoding": "gzip", "Accept-Language": "en",
            "X-Browser-Channel": "stable", "X-Browser-Year": "2026"})
        r = c.getresponse()
        body = r.read()
        if (r.getheader("Content-Encoding") or "").lower() == "gzip":
            body = gzip.decompress(body)
    finally:
        c.close()
    m = re.search(r'"VISITOR_DATA":"([^"]{20,})"', body.decode("utf-8", "replace"))
    return m.group(1) if m else None


def _eng_fetch_visitor():
    try:
        v = _eng_page_visitor()
        if v:
            jsave(ENG_VISITOR, {"visitorData": v, "at": int(time.time())})
            return v
    except Exception as ex:
        log("engine", "page visitor FAIL %s" % repr(ex)[:100])
    try:
        d = it_call("visitor_id", {}, visitor=False)
        v = (d.get("responseContext") or {}).get("visitorData")
        if v:
            jsave(ENG_VISITOR, {"visitorData": v, "at": int(time.time())})
        return v
    except Exception as ex:
        log("engine", "visitor FAIL %s" % repr(ex)[:100])
        return None


def _vis_keep(v):
    """how long an identity is used: a week; a short one (the bare visitor_id call's, when the home page failed,
    e.g. while WARP's address was walled) an hour, then the home page again — on 2026-12-13 such a one sat in one of
    YouTube's trials that cut token-free streams off a megabyte in"""
    return 7 * 86400 if len(v or "") >= 200 else 3600


def eng_visitor():
    """the visitor identity in use: the saved one while it is young enough (see _vis_keep), else a new one"""
    v = _vis["v"]
    if v and time.time() < _vis.get("until", 0):
        return v
    with _vis_lk:
        if _vis["v"] and time.time() < _vis.get("until", 0):
            return _vis["v"]
        if _vis["v"]:
            # its time is up (a short one): the home page again; keep it if that fails, try again in 10 minutes
            nv = _eng_fetch_visitor()
            if nv:
                _vis.update(v=nv, until=time.time() + _vis_keep(nv))
                log("engine", "new visitor identity (%d chars)" % len(nv), every=0)
            else:
                _vis["until"] = time.time() + 600
            return _vis["v"]
        saved = jload(ENG_VISITOR, {})
        sv, at = saved.get("visitorData"), saved.get("at") or 0
        if sv and 0 <= time.time() - at < _vis_keep(sv):
            _vis.update(v=sv, until=at + _vis_keep(sv))
        else:
            nv = _eng_fetch_visitor()
            _vis.update(v=nv, until=time.time() + (_vis_keep(nv) if nv else 600))
        return _vis["v"]


def eng_reroll():
    """a new visitor identity for a walled one; at most twice in six hours, so a walled network can't loop"""
    with _vis_lk:
        now = time.time()
        _vis_rerolls[:] = [t for t in _vis_rerolls if now - t < 6 * 3600]
        if len(_vis_rerolls) >= 2:
            return False
        v = _eng_fetch_visitor()
        if not v:
            return False
        _vis_rerolls.append(now)
        _vis.update(v=v, until=now + _vis_keep(v))
        log("engine", "new visitor identity (%d chars)" % len(v), every=0)
        return True


_it_idle = queue.LifoQueue()      # open connections to www.youtube.com, reused: a new one costs a TLS handshake through WARP


def _it_conn(timeout, fresh=False):
    if not fresh:
        try:
            c = _it_idle.get_nowait()
            c.timeout = timeout
            if c.sock:
                c.sock.settimeout(timeout)
            return c, True
        except queue.Empty:
            pass
    if YT_PROXY:
        host, _, port = YT_PROXY.rpartition(":")
        c = http.client.HTTPSConnection(host, int(port), timeout=timeout, context=TLS)
        c.set_tunnel("www.youtube.com", 443)
    else:
        c = http.client.HTTPSConnection("www.youtube.com", 443, timeout=timeout, context=TLS)
    return c, False


def _it_post(path, data, headers, timeout):
    """POST to www.youtube.com on a kept-open connection, the answer gzip'd (about a tenth of the bytes);
    returns (status, body)"""
    for attempt in range(2):
        c, reused = _it_conn(timeout, fresh=attempt > 0)     # not the next idle one: it sat idle as long
        try:
            c.request("POST", path, body=data, headers=dict(headers, **{"Accept-Encoding": "gzip"}))
            r = c.getresponse()
            body, status, enc = r.read(), r.status, (r.getheader("Content-Encoding") or "").lower()
        except (http.client.HTTPException, OSError):
            c.close()
            if reused and attempt == 0:      # YouTube closed it while it sat idle: once more on a new one
                continue
            raise
        if r.will_close or _it_idle.qsize() >= 8:
            c.close()
        else:
            _it_idle.put(c)
        return status, gzip.decompress(body) if enc == "gzip" else body
    raise OSError("no connection")


def yt_post(path, data, headers, timeout):
    """a youtubei POST on _it_post's kept-open, gzip'd connections: its JSON, or HTTPError as urllib raised it
    (no redirects, unlike YT: a youtubei POST that redirects would not be JSON anyway)"""
    status, raw = _it_post(path, data, headers, timeout)
    if status >= 300:
        raise urllib.error.HTTPError("https://www.youtube.com" + path, status, http.client.responses.get(status, ""),
                                     None, __import__("io").BytesIO(raw))
    return json.loads(raw)


def it_call(endpoint, body, client=None, cid=1, ua=BROWSER_UA, hl="en", gl="US", timeout=15, visitor=True):
    """one InnerTube request (YouTube's own JSON API) through YT_PROXY; 429/503 wait 1-2 s, then 3-6 s"""
    client = client or ENG_WEB
    v = eng_visitor() if visitor else None
    ctx = dict(client, hl=hl or "en", gl=yt_region(gl), userAgent=ua)
    if v:
        ctx["visitorData"] = v
    headers = {"Content-Type": "application/json", "User-Agent": ua, "X-YouTube-Client-Name": str(cid),
               "X-YouTube-Client-Version": client["clientVersion"], "Origin": "https://www.youtube.com",
               "Referer": "https://www.youtube.com/", "Accept-Language": hl or "en"}
    if v:
        headers["X-Goog-Visitor-Id"] = v
    data = json.dumps({"context": {"client": ctx}, **{k: x for k, x in body.items() if x is not None}}).encode()
    path = "/youtubei/v1/%s?prettyPrint=false" % endpoint
    rotated = 0
    for attempt in range(5):         # 3 tries, plus one after each new WARP address (at most 2)
        sent = time.time()
        try:
            status, raw = _it_post(path, data, headers, timeout)
        except (http.client.HTTPException, OSError) as e:
            if rot_lock.locked():
                # WARP is changing its address (a few seconds without a proxy): wait for it, not an error
                with rot_lock:
                    pass
                continue
            # a dropped connection: asked again after a short, slightly random pause (as yt-dlp does)
            if attempt < 2:
                time.sleep(random.uniform(0.5, 1.0) * (attempt + 1))
                continue
            raise EngError("No connection to YouTube (%s)" % repr(e)[:80], 502)
        if status in (429, 503) and attempt < 2:
            time.sleep(random.uniform(1, 2) if attempt == 0 else random.uniform(3, 6))
            continue
        # a hiccup on YouTube's side that a second try usually gets past
        if status in (500, 502, 504) and attempt < 1:
            time.sleep(random.uniform(0.4, 0.8))
            continue
        if status in (400, 404):
            raise EngError("YouTube didn't find that", 404)
        # Google's "Sorry..." page instead of JSON: the WARP address is flagged. A new address and the same request
        # again; the new one can be flagged too, so up to twice (the second without the usual gap, still capped by
        # warp_rotate's 6 per 30 min). A rotation by another request after this one was sent counts as ours.
        if status == 403 and rotated < 2 and yt_sorry(raw) and \
                warp_rotate("%s sorry" % endpoint, sent, gap=ROTATE_GAP if rotated == 0 else 0):
            rotated += 1
            continue
        if status >= 300:
            raise EngError("YouTube answered %d" % status, 502, refused=status in (403, 429))
        try:
            return json.loads(raw)
        except ValueError:
            # an answer cut off on the way: asked once more
            if attempt < 2:
                continue
            raise EngError("YouTube sent something that isn't JSON", 502)
    raise EngError("YouTube is busy", 502)
