"""A cache in front of /api/v1/videos, so clicks answer instantly."""
import datetime
import json
import re
import threading
import time
import urllib.parse
import xml.etree.ElementTree as ET

from ..core import base
from ..core.base import PUBLIC, SABR, env_int

# ---------- /api/v1/videos cache ----------
# Invidious re-fetches any videos row older than ten minutes, and that refetch is
# a YouTube round trip: measured 0.9-2.1 s on a click, 0.003 s warm.
# The signed googlevideo URLs in the answer stay valid for six hours, so a recent
# copy is just as playable. Serve it straight back, refresh behind the user once
# it ages, and warm the recommendations the user is most likely to click next.
VID_FRESH = 900        # younger than this: hand it over, do nothing else
VID_STALE = 7200       # older than this: fetch synchronously (URLs would be near expiry)
VID_KEEP = 400         # entries
VID_KEEP_MB = 96       # and their size together
# recommended videos warmed after a cold click (off on public instances); 0 = never look anything
# up that nobody asked for, the least traffic to YouTube, at the cost of slower next clicks
VID_PREFETCH = max(0, env_int("HT_VID_PREFETCH", 4))
vid_cache = {}         # path -> (ts, code, body)
vid_lk = threading.Lock()
vid_busy = set()       # paths currently being refreshed
vid_wait = {}          # path -> Event: a cold fetch in flight; others wait for it instead of asking YouTube again


def vid_store(key, code, body):
    """Cache only plain, finished videos - live and premieres must stay fresh."""
    from ..youtube.tv_client import eng_futs, eng_futs_lk
    try:
        d = json.loads(body)
    except Exception:
        return None
    if code != 200 or not isinstance(d, dict) or not d.get("videoId"):
        return None
    if d.get("liveNow") or d.get("premiereTimestamp"):
        return d
    with vid_lk:
        vid_cache[key] = (time.time(), code, body)
        if len(vid_cache) > VID_KEEP:
            for k, _ in sorted(vid_cache.items(), key=lambda kv: kv[1][0])[:len(vid_cache) - VID_KEEP]:
                vid_cache.pop(k, None)
        size = sum(len(v[2]) for v in vid_cache.values())
        while size > VID_KEEP_MB << 20 and len(vid_cache) > 1:
            size -= len(vid_cache.pop(min(vid_cache, key=lambda k: vid_cache[k][0]))[2])
    if dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(key).query)).get("fast") != "1":
        # a ?fast=1 for it looks here first (handler.py): YouTube's answers the two share (eng_futs) aren't needed any more
        with eng_futs_lk:
            for k in [k for k in eng_futs if k[0] == d["videoId"]]:
                del eng_futs[k]
    return d


# YouTube's player response only has the upload *date*, so Invidious reports a video
# from this morning as published at 00:00 UTC ("17 hours ago" on the watch page while
# the feeds say "2 hours ago"). The channel's RSS has the exact time: use it for
# recent videos whose timestamp sits exactly on midnight.
PUB_RSS = {}           # cid -> (fetched at, {videoId: published})
PUB_RSS_TTL = 600


def exact_published(d):
    from ..core.logs_caches import log
    from ..captions.ytdlp import get
    from ..library.library import yt_feed
    from ..youtube.replayed_dearrow import RSS_DOWN
    pub, cid, vid = d.get("published") or 0, d.get("authorId") or "", d.get("videoId")
    if not pub or pub % 86400 or time.time() - pub > 3 * 86400 or not re.fullmatch(r"UC[\w-]{22}", cid):
        return None
    for it in yt_feed["items"].get(cid) or []:       # the subscription feed may already know it
        if it.get("id") == vid and it.get("published"):
            return it["published"]
    if time.time() < RSS_DOWN["until"]:            # YouTube's RSS is down: keep the date as it is
        return None
    hit = PUB_RSS.get(cid)
    if not hit or time.time() - hit[0] > PUB_RSS_TTL:
        ns = {"a": "http://www.w3.org/2005/Atom", "yt": "http://www.youtube.com/xml/schemas/2015"}
        found = {}
        try:
            root = ET.fromstring(get(f"https://www.youtube.com/feeds/videos.xml?channel_id={cid}", 5))
            for e in root.findall("a:entry", ns):
                try:
                    found[e.findtext("yt:videoId", "", ns)] = int(datetime.datetime.fromisoformat(
                        e.findtext("a:published", "", ns).replace("Z", "+00:00")).timestamp())
                except ValueError:
                    pass
        except Exception as ex:
            log("videos", "published RSS FAIL %s %s" % (cid, repr(ex)[:80]))
        hit = PUB_RSS[cid] = (time.time(), found)
        if len(PUB_RSS) > 300:
            for k in sorted(PUB_RSS, key=lambda k: PUB_RSS[k][0])[:100]:
                PUB_RSS.pop(k, None)
    exact = hit[1].get(vid)
    # within two days of the date YouTube gave (that date can be US Pacific, not UTC)
    return exact if exact and 0 <= exact - pub < 2 * 86400 else None


def vid_fetch_once(key, cached_ok=False):
    """Many viewers clicking the same uncached video at once: one YouTube round trip, shared. cached_ok: an answer
    already in vid_cache, at any age, will do (warming), checked under the same lock that picks who fetches."""
    with vid_lk:
        hit = vid_cache.get(key) if cached_ok else None
        if hit:
            return hit[1], hit[2]
        ev = vid_wait.get(key)
        mine = ev is None
        if mine:
            ev = vid_wait[key] = threading.Event()
    if not mine:
        ev.wait(60)
        with vid_lk:
            hit = vid_cache.get(key)
        if hit:
            return hit[1], hit[2]
        return vid_fetch(key)        # it failed or wasn't cacheable (live): ask ourselves
    try:
        return vid_fetch(key)
    finally:
        with vid_lk:
            vid_wait.pop(key, None)
        ev.set()


def vid_fetch(key):
    """key is the request path; returns (code, body) with hlsUrl patched in."""
    from ..core.logs_caches import log
    from ..youtube.trending_cache import eng_api
    from ..library.saved import saved_answer
    t0 = time.time()
    u = urllib.parse.urlsplit(key)
    code, d = eng_api(u.path, dict(urllib.parse.parse_qsl(u.query)))
    if code >= 400:
        m = re.match(r"/api/v1/videos/([\w-]{11})$", u.path)
        own = saved_answer(m.group(1)) if m else None      # kept on this server (#555); asked anew each time, not cached
        if own:
            log("videos", "%d, from the kept copy %s" % (code, m.group(1)), t0, every=0)
            return 200, json.dumps(own, ensure_ascii=False).encode()
    body = json.dumps(d, ensure_ascii=False).encode()
    if code >= 400:
        log("videos", "%d %s" % (code, key.split("?")[0][:60]), t0)
        return code, body
    try:
        d = json.loads(body)
    except Exception:
        d = None
    if isinstance(d, dict) and d.get("videoId"):
        if d.get("liveNow") and not d.get("hlsUrl"):
            d["hlsUrl"] = "%s/api/p/live/%s.m3u8" % (PUBLIC, d["videoId"])
            body = json.dumps(d, ensure_ascii=False).encode()
            log("videos", "hlsUrl injected %s %d" % (d["videoId"], code), t0, every=0)
        exact = exact_published(d)
        if exact:
            d["published"] = exact
            body = json.dumps(d, ensure_ascii=False).encode()
        # the caption files come through /companion/api/v1/captions/ (the address the apps know)
        caps = [c for c in d.get("captions") or [] if (c.get("url") or "").startswith("/api/v1/captions/")]
        for c in caps:
            c["url"] = "/companion" + c["url"]
        if caps:
            body = json.dumps(d, ensure_ascii=False).encode()
    vid_store(key, code, body)
    return code, body


def vid_bg(key, prefetch_from=None, hl=""):
    """Refresh one path (optional), then warm the videos it recommends, in YouTube's language hl (the web app's
    /api/v1/videos/<id>?hl=.. paths, so its next click finds them)."""
    from ..core.logs_caches import log
    from ..youtube.video import bot_walled
    hl = hl if re.fullmatch(r"[a-zA-Z]{2,3}(-[A-Za-z0-9]{2,4})?", hl or "") else ""
    if key:
        try:
            vid_fetch(key)
        except Exception as ex:
            log("videos", "refresh FAIL %s %s" % (key.split("/")[-1][:20], repr(ex)[:80]))
        finally:
            with vid_lk:
                vid_busy.discard(key)
    if not prefetch_from or base.PUBLIC_MODE:
        return
    try:
        ids = [v.get("videoId") for v in (prefetch_from.get("recommendedVideos") or [])]
        warmed = 0
        for vid in ids:
            # with SABR only each one is a watch page fetched, which gets the address flagged: just the next
            if warmed >= (min(VID_PREFETCH, 1) if SABR == "only" else VID_PREFETCH) or bot_walled():
                break
            if not vid or not re.fullmatch(r"[\w-]{11}", vid):
                continue
            k = "/api/v1/videos/" + vid + ("?hl=" + hl if hl else "")
            with vid_lk:
                hot = k in vid_cache
            if hot:
                continue
            time.sleep(1.0)      # a human clicking, not a crawler
            # warmed meanwhile (by another click's warming or the click itself) or being warmed right now: shared
            vid_fetch_once(k, cached_ok=True)
            warmed += 1
        if warmed:
            log("videos", "prefetched %d recommended" % warmed, every=300)
    except Exception as ex:
        log("videos", "prefetch FAIL %s" % repr(ex)[:80])
