"""The subscriptions feed, and what is live now."""
import json
import os
import re
import threading
import time

from ..core.base import STATE, _malloc_trim
from ..streams.video_cache import VID_STALE, vid_cache, vid_lk
from ..core.logs_caches import CACHES, CACHE_STATS_EVERY, log
from ..captions.translate import _inv
from ..captions.ytdlp import jload, jsave
from ..streams.live_pull import LIVE_PULL
from .library import _lib_owners, _yt_load, _ytlib_file, lib_save, yt_feed, yt_lock
from .import_export import UCID
from ..recommend.shorts import sh_cand
from ..recommend.topics import topic_cache
from ..youtube.client import music_cache
from ..youtube.tv_client import eng_futs, eng_futs_lk
from ..youtube.search_channels import CH_TTL, ch_unkept, eng_ch_cache, eng_ch_chips, eng_ch_lk, eng_pages_lk
from ..youtube.playlists_comments import eng_pl_heads, eng_trend
from ..youtube.trending_cache import eng_api_now
from ..streams.googlevideo import _gv_idle
from ..youtube.replayed_dearrow import CH_GONE, _FEED_ASK, feed_items_lk, yt_feed_one

# ---------- live now: RSS lists a channel's 15 newest uploads, so a stream that began hours or days ago
# (a 24/7 radio, a news channel's live desk) is not in it, and one that is shows as a plain upload (#237).
# The channel's Live tab says what is live right now. It is read every refresh for channels that streamed
# lately, and once a day for the others (one may start streaming); at most LIVE_ASK_MAX per refresh, the
# longest unread first, so a big subscription list costs a few dozen pages per 15 minutes, not hundreds.
feed_live = {}                # cid -> {"at": last read, "recent": streamed in the last LIVE_RECENT,
                              #         "live": the entries shown on top, "seen": {id: first seen live} of all live now}
feed_live_lk = threading.Lock()
live_busy = set()             # Live tabs being read now (public mode: two visitors may share channels)
live_tried = {}               # cid -> last attempt, read or failed: the order in which due tabs get their turn
live_gen = {}                 # cid -> bumped when the channel is dropped: a read still running then is thrown away
live_seq = {"n": 0}           # each Live-tab read is numbered when it starts...
live_done = {}                # ...cid -> the number of the read last kept: an older read finishing later is stale
LIVE_RECENT = 30 * 86400
LIVE_OTHER_EVERY = 86400
LIVE_ASK_MAX = 40
LIVE_PER_CHANNEL = 3          # on top: a channel's most watched streams (Lofi Girl has a dozen radios on at once)


def live_forget(cid):
    """the channel was unsubscribed or evicted: its live state goes, and so does any read still running"""
    with feed_live_lk:
        live_gen[cid] = live_gen.get(cid, 0) + 1
        feed_live.pop(cid, None)
        live_tried.pop(cid, None)
        live_done.pop(cid, None)


def live_gens(cids):
    """each channel's generation, taken when work for it is planned (see yt_feed_live)"""
    with feed_live_lk:
        return {c: live_gen.get(c, 0) for c in cids}


def live_due(cid, now=None):
    """whether the channel's Live tab should be read in this refresh"""
    s = feed_live.get(cid)
    if not s:
        return True
    return (now or time.time()) - s["at"] > (840 if s["recent"] or s["live"] else LIVE_OTHER_EVERY)


def live_parse(cid, videos, now=None):
    """(the streams live now as feed entries, most watched first; whether the channel streamed lately) from its Live tab"""
    now = now or time.time()
    live, recent = [], False
    for v in videos or []:
        if not isinstance(v, dict) or not v.get("videoId"):
            continue
        if v.get("liveNow"):
            live.append({"id": v["videoId"], "title": v.get("title") or "", "author": v.get("author") or "", "authorId": cid,
                         "published": int(now), "views": v.get("viewCount"), "short": False, "live": True, "len": 0})
            recent = True
        elif v.get("isUpcoming") or now - int(v.get("published") or 0) < LIVE_RECENT:
            recent = True
    live.sort(key=lambda e: -(e["views"] or 0))
    return live, recent


@ch_unkept
def yt_feed_live(cid, gen=None):
    """reads the channel's Live tab now. Asked fresh (not from the API cache, which may answer with the
    previous state while it refreshes). A channel without one is asked again tomorrow; any other failure
    keeps what was known, and the tab is asked again in the next refresh. gen: the channel's generation when
    the work was planned (before an RSS read or with a refresh's subscription list); unsubscribed since, the
    result is thrown away"""
    if gen is None:
        gen = live_gens([cid])[cid]
    with feed_live_lk:
        live_seq["n"] += 1
        seq = live_seq["n"]
    try:
        code, d = eng_api_now(f"/api/v1/channels/{cid}/streams", {})
    except Exception as ex:
        code, d = 0, {"error": repr(ex)}
    if code != 200:
        log("ytfeed", f"{cid} live tab FAIL {code} {str((d or {}).get('error'))[:100]}")
        if code == 404:
            with feed_live_lk:
                if live_gen.get(cid, 0) == gen and seq > live_done.get(cid, 0):
                    live_done[cid] = seq
                    feed_live[cid] = {"at": time.time(), "recent": False, "live": [], "seen": {}}
        return
    live, recent = live_parse(cid, d.get("videos"))
    with feed_live_lk:
        if live_gen.get(cid, 0) != gen or seq < live_done.get(cid, 0):   # unsubscribed, or a later read is in
            return
        live_done[cid] = seq
        # RSS may have asked for a stream's length while it was live. Reuse this tab
        # once it ends rather than asking for each video again (#764).
        lengths = {v["videoId"]: v["lengthSeconds"] for v in d.get("videos") or []
                   if isinstance(v, dict) and isinstance(v.get("videoId"), str)
                   and not v.get("liveNow") and not v.get("isUpcoming")
                   and type(v.get("lengthSeconds")) is int and v["lengthSeconds"] > 0}
        with feed_items_lk:
            for e in yt_feed["items"].get(cid) or []:
                if not e.get("len") and e["id"] in lengths:
                    e["len"] = lengths[e["id"]]
        # a stream already seen live keeps the time it was first seen, so the order doesn't shuffle each refresh
        old = (feed_live.get(cid) or {}).get("seen") or {}
        seen = {e["id"]: old.get(e["id"], e["published"]) for e in live}
        for e in live:
            e["published"] = seen[e["id"]]
        feed_live[cid] = {"at": time.time(), "recent": recent, "live": live[:LIVE_PER_CHANNEL], "seen": seen}


def yt_feed_lives(cids, ex, gens=None):
    """reads the Live tabs due among cids with the executor ex: the longest untried first, at most LIVE_ASK_MAX
    (the rest stay due for the next refresh; a tab that failed waits behind them, not in front). gens: as
    live_gens(cids) when the channel list was read"""
    gens = gens or live_gens(cids)
    now = time.time()
    with feed_live_lk:
        due = [c for c in dict.fromkeys(cids) if c not in live_busy and CH_GONE.get(c, 0) <= now and live_due(c, now)]
        due = sorted(due, key=lambda c: live_tried.get(c, 0))[:LIVE_ASK_MAX]
        live_busy.update(due)
        for c in due:
            live_tried[c] = now
    try:
        list(ex.map(lambda c: yt_feed_live(c, gens.get(c, 0)), due))
    finally:
        with feed_live_lk:
            live_busy.difference_update(due)


def with_live(items, cids):
    """the feed with what is live now on top: the channel whose stream went live last first, each channel's
    streams most watched first. An upload the RSS already listed is moved up instead of shown twice, or
    marked live where it is (past a channel's first few)"""
    with feed_live_lk:                                       # one look at each channel: a read may replace it meanwhile
        snap = [s for s in (feed_live.get(c) for c in dict.fromkeys(cids)) if s]
    states = sorted((s for s in snap if s["live"]), key=lambda s: -max(s["seen"].values()))   # all its streams
    live = [e for s in states for e in s["live"]]
    top = {e["id"] for e in live}
    on = {i for s in snap for i in s["seen"]}
    return live + [dict(e, live=True) if e["id"] in on else e for e in items if e["id"] not in top]


@ch_unkept
def yt_fill_thumbs():
    """Imported subscriptions often come without a channel picture, and some import formats
    without a name either; fill both in from the channel's page."""
    now = time.time()
    with yt_lock:            # not a gone channel (CH_GONE): its page is gone too, and each refresh would ask again
        missing = list(dict.fromkeys(c for u in _lib_owners() for c, v in _yt_load(u)["subs"].items()
                                     if (not v.get("thumb") or v.get("name") in ("", c)) and CH_GONE.get(c, 0) <= now))
    got = {}
    for cid in missing[:200]:
        try:
            d = json.loads(_inv(f"/api/v1/channels/{cid}?fields=author,authorThumbnails", 20))
            th = sorted(d.get("authorThumbnails") or [], key=lambda x: x.get("width", 0))
            th = next((x for x in th if x.get("width", 0) >= 88), th[-1] if th else None)
            got[cid] = (str(d.get("author") or "")[:200],
                        re.sub(r"^https?://(yt3\.googleusercontent\.com|yt3\.ggpht\.com)/", "/ggpht/",
                               re.sub(r"^https?://[^/]+(?=/ggpht/)", "", th["url"])) if th else "")
        except Exception as ex:
            log("ytfeed", f"thumb {cid} FAIL {repr(ex)[:80]}")
    if got:
        with yt_lock:
            for owner in _lib_owners():
                d, hit = _yt_load(owner), False
                for cid, (name, u) in got.items():
                    if cid in d["subs"]:
                        hit = True
                        if u and not d["subs"][cid].get("thumb"):
                            d["subs"][cid]["thumb"] = u
                        if name and d["subs"][cid].get("name") in ("", cid):
                            d["subs"][cid]["name"] = name
                if hit:
                    lib_save(_ytlib_file(owner), d, owner)


# ---------- subscription feed: refreshed every 15 minutes, kept on disk ----------
# The feed (with each video's length) is kept in STATE/feed.json, so after a restart the first refresh
# only asks the Videos tab of channels with new uploads, not of every subscribed channel. Only the
# library owners' subscriptions are written; public-mode visitors' channels stay in memory.
FEED_FILE = os.path.join(STATE, "feed.json")
FEED_MAX_AGE = 7 * 86400      # an older saved feed is ignored: most of it would be refetched anyway
feed_save_lk = threading.Lock()  # two refreshes can overlap (a subscription import starts one)


def feed_save(subs, path=FEED_FILE):
    # copied first: the feed workers (a new subscription, public mode) replace lists meanwhile
    items = {c: list(yt_feed["items"].get(c) or []) for c in subs}
    items = {c: es for c, es in items.items() if es}
    if not items:
        return
    try:
        with feed_save_lk:
            jsave(path, {"updated": yt_feed["updated"], "items": items})
    except Exception as ex:
        log("ytfeed", f"save FAIL {repr(ex)[:100]}", every=0)


def feed_load(path=FEED_FILE):
    """At startup: the feed saved by the last refresh, if it is recent. Bad entries are dropped one by
    one; returns how many channels were loaded."""
    d = jload(path, None)
    if not isinstance(d, dict) or not isinstance(d.get("items"), dict):
        return 0
    upd, now = d.get("updated"), time.time()
    if type(upd) not in (int, float) or not now - FEED_MAX_AGE < upd <= now:
        return 0
    items = {}
    for cid, es in d["items"].items():
        if not UCID.fullmatch(cid) or not isinstance(es, list):
            continue
        es = [e for e in es if isinstance(e, dict) and isinstance(e.get("id"), str) and type(e.get("published")) is int]
        if es:
            items[cid] = es
    if not items:
        return 0
    yt_feed["items"].update(items)
    yt_feed["updated"] = upd     # its own time: a feed older than 15 minutes is still refreshed at once
    log("ytfeed", f"loaded {len(items)} channels from {os.path.basename(path)}", every=0)
    return len(items)


def yt_feed_refresh():
    if yt_feed["running"]:
        return
    yt_feed["running"] = True
    t0 = time.time()
    try:
        with yt_lock:            # everyone's channels: one fetch each, however many people follow it
            subs = list(dict.fromkeys(c for u in _lib_owners() for c in _yt_load(u)["subs"]))
            gens = live_gens(subs)   # with the list: a channel unsubscribed during the refresh stays dropped
        from concurrent.futures import ThreadPoolExecutor
        _FEED_ASK["left"] = 300
        with ThreadPoolExecutor(6) as ex:
            list(ex.map(yt_feed_one, subs))
            yt_feed_lives(subs, ex, gens)
        yt_feed["updated"] = time.time()
        feed_save(subs)          # before the thumbnails: slow, and they may fail
        log("ytfeed", f"refreshed {len(subs)} channels", t0, every=0)
        yt_fill_thumbs()
    finally:
        yt_feed["running"] = False
    mem_gc()                     # what reading the feeds took goes back now, not in 5 minutes


def yt_feed_loop():
    while True:
        try:
            yt_feed_refresh()
        except Exception as e:
            log("ytfeed", f"loop FAIL {repr(e)[:160]}")
        time.sleep(900)


def mem_gc():
    """Drops the cache entries too old to be served again (their readers ask YouTube anew past these ages;
    the caches only dropped entries by count, so dead ones stayed until 300 or 3000 had piled up), then
    hands the memory glibc keeps free back to the system. Each Cache logs its numbers now and then."""
    from ..core.workers import WORKER_ID
    now = time.time()
    # (a stream worker's viewer has the addresses: its copy of the answer only serves a reload)
    for cache, lock, max_age in ((eng_ch_cache, eng_ch_lk, CH_TTL), (eng_ch_chips, eng_ch_lk, CH_TTL),
                                 (vid_cache, vid_lk, 900 if WORKER_ID else VID_STALE), (eng_pl_heads, eng_pages_lk, 900)):
        with lock:
            for k in [k for k, v in cache.items() if now - v[0] > max_age]:
                del cache[k]
    with eng_futs_lk:                        # YouTube's answers a ?fast=1 and the full one share, past their 30 s
        for k in [k for k, f in eng_futs.items() if now - f[3] > 30]:
            del eng_futs[k]
    for cache in list(CACHES.values()):
        cache.sweep(now)
        s = cache.stats()
        log("cache:" + cache.name, "%(entries)d entries, %(bytes)d of %(max_bytes)d bytes, %(hits)d hits, "
            "%(misses)d misses, %(evictions)d evicted" % s, every=CACHE_STATS_EVERY)
    if _malloc_trim:
        _malloc_trim(0)
    log("mem", mem_line(), every=CACHE_STATS_EVERY)


def mem_line():
    """what the process holds, and how much is in each store that isn't a Cache: to see which one grows"""
    try:
        with open("/proc/self/statm") as f:
            rss = "%d MB" % (int(f.read().split()[1]) * os.sysconf("SC_PAGE_SIZE") >> 20)
    except (OSError, ValueError, AttributeError):
        rss = "?"
    return "%s; %s" % (rss, ", ".join("%s %d" % (n, len(c)) for n, c in (
        ("channels", eng_ch_cache), ("videos", vid_cache), ("feeds", yt_feed["items"]), ("pools", sh_cand),
        ("topics", topic_cache), ("trending", eng_trend), ("music", music_cache), ("live pulls", LIVE_PULL),
        ("connections", _gv_idle))))


def mem_gc_loop():
    while True:
        time.sleep(300)
        try:
            mem_gc()
        except Exception as e:
            log("mem", f"gc FAIL {repr(e)[:120]}")
