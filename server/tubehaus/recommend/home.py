"""Home recommendations, learned on this server only."""
import re
import threading
import time
from concurrent.futures import ThreadPoolExecutor, wait

from ..core.logs_caches import log
from ..library.library import _shorts_file, _yt_load, lib_save, own_lib, yt_feed, yt_lock, ytlib_query
from ..library.import_export import UCID
from .words import _rec_words
from .shorts import (
    SH_CAP, SH_MAX_LEN, _rec_state, _rec_trim, _sh_load, _sh_pool, _sh_tokens, home_tired, sh_cand, sh_lock
)

# ---------- Home recommendations, learned on this server only ----------
# Opt-in per account ("Personal recommendations", off by default): Home is ordered by the same channel and
# keyword scores the Shorts learn (shorts_rec), kept on this server and nowhere else. Subscriptions' new uploads
# are never pushed out: two of them (at most three of a channel, its others later, one in three), then one of
# the rest (related to what you watched last, channels and words you like, what's popular). Off, or when this is
# slow, the web app mixes Home itself as before. What Home showed and you passed over tires a little (in memory only).

HOME_WAIT = 1.5              # seconds the pools from the network get, together; a slower one is there next time
HOME_BONUS = {"sub": 0.6, "rel": 0.5, "chan": 0.4, "kw": 0.25, "trend": 0.1, "old": 0.1}   # old: a subscription's older upload
HOME_FRESH = 7 * 86400       # a subscription's upload this new is in the subscriptions' lane (as homeMix in pages.js)
HOME_KEEP = ("publishedText", "viewCountText", "authorThumbnails", "authorVerified", "premiereTimestamp",
             "description", "is4k", "hasCaptions", "isNew")
HOME_POOL = ThreadPoolExecutor(4, thread_name_prefix="home")   # not ENG_POOL: eng_trending waits on that one
home_busy = {}               # pool key -> its running job, so a second request waits on it instead of queueing it again
home_lock = threading.Lock()
HOME_TIRED = 0.9             # a liked channel's or word's score in Home's order, per video it had in a day's first 24
HOME_TIRED_KEEP = 64         # accounts whose fatigue (home_tired, shorts_rec) is kept; a restart forgets it all
HOME_DATE_CAP = 4            # at most this many uncached video lookups per Home load (#737)
HOME_DATE_KEEP = 512         # remembered (video id, hl) -> (published, publishedText) entries
HOME_DATE_WAIT = 1.5         # seconds the date lookups get, together; a slower one is cached for next time
HOME_DATE_RETRY = 300        # seconds before retrying a failed date lookup so broken IDs don't starve others
home_dates = {}              # (vid, hl) -> (published, publishedText), LRU order, under home_lock
home_date_fail = {}          # (vid, hl) -> retry-after timestamp, bounded to HOME_DATE_KEEP, under home_lock


def _home_item(v, src, tag=None):
    """A video of any pool in the shape the web app reads (normVideo); None for what Home doesn't show."""
    from ..youtube.client import VID_RE
    if not isinstance(v, dict) or v.get("type", "video") != "video" or v.get("short"):
        return None
    vid = v.get("videoId") or v.get("id")
    if not isinstance(vid, str) or not VID_RE.fullmatch(vid):
        return None
    try:
        ln = int(v.get("lengthSeconds") or v.get("len") or 0)
    except (TypeError, ValueError, OverflowError):
        ln = 0
    live = bool(v.get("liveNow") or v.get("live"))
    if src != "sub" and (live or v.get("isUpcoming") or v.get("upcoming")):   # a subscription's stream stays, as today
        return None
    if src == "kw" and 0 < ln <= SH_MAX_LEN:
        return None
    views = v.get("viewCount", v.get("views"))
    try:
        pub = int(v.get("published") or 0)
    except (TypeError, ValueError, OverflowError):
        pub = 0
    out = {"id": vid, "title": str(v.get("title") or ""), "author": str(v.get("author") or ""),
           "authorId": str(v.get("authorId") or ""), "len": max(0, ln), "published": pub, "src": src,
           "views": int(views) if isinstance(views, (int, float)) and not isinstance(views, bool) and views >= 0 else None}
    for k in HOME_KEEP:                              # the rest normVideo reads, where the pool has it
        if v.get(k):
            out[k] = v[k][:300] if k == "description" and isinstance(v[k], str) else v[k]
    if live:
        out["live"] = True
    if v.get("isUpcoming") or v.get("upcoming"):
        out["upcoming"] = True
    if tag:
        out["tags"] = [tag]
    return out


def _home_rel(vid, hl, region):
    from ..youtube.trending_cache import eng_api
    code, v = eng_api("/api/v1/videos/" + vid, {}, hl, region)
    if code != 200:
        raise ValueError(code)          # (_sh_pool keeps what it had)
    return (v.get("recommendedVideos") or []) if isinstance(v, dict) else []


def _home_chan(cid):
    """A channel's latest uploads from its public RSS feed."""
    from ..youtube.replayed_dearrow import yt_feed_one
    yt_feed_one(cid)
    return yt_feed["items"].get(cid, [])


def _home_search(q, hl, region):
    from ..youtube.trending_cache import eng_api
    code, v = eng_api("/api/v1/search", {"q": q, "type": "video", "region": region}, hl, region)
    if code != 200:
        raise ValueError(code)
    return v if isinstance(v, list) else []


def _home_trend(hl, region):
    from ..youtube.trending_cache import eng_api
    code, v = eng_api("/api/v1/trending", {}, hl, region)      # (eng_trending, with hl checked)
    if code != 200:
        raise ValueError(code)
    return v if isinstance(v, list) else []


def _home_view(lib):
    """What Home needs of the library: what's never shown (disliked, "Not interested" #622, watched), what's half
    watched, what was watched last."""
    def num(x):
        return isinstance(x, (int, float)) and not isinstance(x, bool)
    pos = {k: v for k, v in (lib.get("pos") or {}).items()
           if isinstance(v, list) and len(v) >= 2 and num(v[0]) and num(v[1]) and v[1] > 0}
    hist = [h.get("id") for h in lib.get("hist") or [] if isinstance(h, dict)]       # newest first
    # a history entry without a place to go on from came with an import (Google Takeout): watched before (#464)
    before = {i for i in hist if isinstance(i, str) and i not in pos}
    return {"subs": set(lib.get("subs") or ()), "blocked": set(lib.get("blocked") or ()),
            "skip": (set(lib.get("dislikes") or ()) | set(lib.get("hidden") or ())
                     | {k for k, v in pos.items() if v[0] >= 0.9 * v[1]} | before | set(hist[:6])),
            "started": {k for k, v in pos.items() if 0.15 <= v[0] / v[1] <= 0.8}, "recent": hist[:2]}


def home_candidates(d, libv, feed, region, hl, rel=True, trend=True, rnd=None):
    """Candidate pools: subscriptions' uploads, what YouTube relates to the last videos watched, channels you like
    that you don't subscribe to, a few of your words, what's popular. Only the first doesn't need the network."""
    from ..youtube.client import VID_RE
    import random
    rnd = rnd or random.Random()
    pools = [[x for x in (_home_item(v, "sub") for v in feed) if x]]
    jobs = []                                        # (cache key, ttl, src, tag, fetch)
    if rel:
        for vid in [v for v in libv["recent"] if isinstance(v, str) and VID_RE.fullmatch(v)][:2]:
            jobs.append(("hrel:" + vid, 1800, "rel", None, lambda vid=vid: _home_rel(vid, hl, region)))
    words = [(k, s) for k, s in sorted(d["kw"].items(), key=lambda kv: -kv[1])
             if s > 0.5 and not k.startswith("genre:") and len(k) >= 3][:15]
    for _ in range(min(3, len(words))):              # three of them, the stronger ones more often
        r = rnd.random() * sum(s for _, s in words)
        i = 0
        while i < len(words) - 1 and r > words[i][1]:
            r -= words[i][1]
            i += 1
        q = words.pop(i)[0]
        jobs.append((f"hkw:{region}:{q}", 1800, "kw", q, lambda q=q: _home_search(q, hl, region)))
    if trend:
        jobs.append((f"htr:{region}:{hl}", 1800, "trend", None, lambda: _home_trend(hl, region)))
    chans = [c for c, s in sorted(d["ch"].items(), key=lambda kv: -kv[1])
             if s > 1 and c not in libv["subs"] and c not in libv["blocked"]][:4]
    for cid in chans:                                # last: a feed can take seconds, the engine's cache doesn't
        jobs.append(("hch:" + cid, 3600, "chan", None, lambda cid=cid: _home_chan(cid)))
    futs = []                                        # (job, what the pool had before)
    for key, ttl, src, tag, f in jobs:
        c = sh_cand.get(key)
        if c and time.time() - c[0] < ttl:           # fresh: no worker needed
            pools.append(c[1])
            continue
        with home_lock:
            fut = home_busy.get(key)
            if not fut:
                fut = home_busy[key] = HOME_POOL.submit(
                    _home_fill, key, ttl, lambda f=f, src=src, tag=tag: [_home_item(x, src, tag) for x in f()])
        futs.append((fut, c))
    done, _ = wait([f for f, _ in futs], timeout=HOME_WAIT) if futs else (set(), set())
    for fut, c in futs:
        if fut in done and not fut.exception():
            pools.append(fut.result())
        elif c:                                      # still fetching: what it had, a bit older
            pools.append(c[1])
    return pools


def _home_fill(key, ttl, fetch):
    try:
        return _sh_pool(key, ttl, fetch)
    finally:
        with home_lock:
            home_busy.pop(key, None)


def _home_date_one(vid, hl, region):
    """Look up a video's upload date when a keyword search result omitted it (#737); None on error."""
    from ..youtube.trending_cache import eng_api
    code, v = eng_api("/api/v1/videos/" + vid, {}, hl, region)
    ckey = (vid, hl)
    if code != 200 or not isinstance(v, dict):
        with home_lock:
            home_date_fail.pop(ckey, None)
            home_date_fail[ckey] = time.time() + HOME_DATE_RETRY
            while len(home_date_fail) > HOME_DATE_KEEP:
                home_date_fail.pop(next(iter(home_date_fail)))
        return None
    try:
        pub = max(0, int(v.get("published") or 0))
    except (TypeError, ValueError, OverflowError):
        pub = 0
    text = v.get("publishedText") if isinstance(v.get("publishedText"), str) else ""
    val = (pub, text)
    with home_lock:
        home_date_fail.pop(ckey, None)
        home_dates.pop(ckey, None)
        home_dates[ckey] = val
        while len(home_dates) > HOME_DATE_KEEP:
            home_dates.pop(next(iter(home_dates)))
    return val


def _home_date_job(key, vid, hl, region):
    try:
        return _home_date_one(vid, hl, region)
    finally:
        with home_lock:
            home_busy.pop(key, None)


def _home_fill_dates(items, hl, region):
    """Fill missing dates only on keyword-search videos that actually landed on Home (#737)."""
    from ..youtube.client import VID_RE
    by_vid, need = {}, []
    now = time.time()
    for v in items:
        if (v.get("src") != "kw" or v.get("published") or v.get("publishedText")
                or v.get("live") or v.get("upcoming")):
            continue
        vid = v.get("id")
        if not isinstance(vid, str) or not VID_RE.fullmatch(vid):
            continue
        ckey = (vid, hl)
        with home_lock:
            cached = home_dates.pop(ckey, None)
            if cached is not None:
                home_dates[ckey] = cached
            else:
                until = home_date_fail.get(ckey)
                if until is not None and now < until:
                    continue
                if until is not None:
                    home_date_fail.pop(ckey, None)
        if cached is not None:
            pub, text = cached
            if pub > 0:
                v["published"] = pub
            if text:
                v["publishedText"] = text
            continue
        if vid not in by_vid:
            if len(need) >= HOME_DATE_CAP:
                continue
            need.append(vid)
        by_vid.setdefault(vid, []).append(v)
    futs = []
    for vid in need:
        ckey = (vid, hl)
        bkey = f"hdt:{hl}:{vid}"
        cached = None
        skip = False
        with home_lock:
            cached = home_dates.pop(ckey, None)
            if cached is not None:
                home_dates[ckey] = cached
            else:
                until = home_date_fail.get(ckey)
                if until is not None and time.time() < until:
                    skip = True
                else:
                    if until is not None:
                        home_date_fail.pop(ckey, None)
                    fut = home_busy.get(bkey)
                    if not fut:
                        fut = home_busy[bkey] = HOME_POOL.submit(_home_date_job, bkey, vid, hl, region)
        if cached is not None:
            pub, text = cached
            for v in by_vid[vid]:
                if pub > 0:
                    v["published"] = pub
                if text:
                    v["publishedText"] = text
            continue
        if skip:
            continue
        futs.append((fut, vid))
    done, _ = wait([f for f, _ in futs], timeout=HOME_DATE_WAIT) if futs else (set(), set())
    for fut, vid in futs:
        if fut not in done or fut.exception():
            continue
        res = fut.result()
        if not res:
            continue
        pub, text = res
        for v in by_vid[vid]:
            if pub > 0:
                v["published"] = pub
            if text:
                v["publishedText"] = text


def home_rank(d, libv, pools, n, now=None, rnd=None):
    """Score, de-duplicate and interleave: two from subscriptions (what's live first, then this week's uploads, at most
    three per channel, then one in three; none ever dropped, even past n), then one of the rest (older uploads of
    subscriptions among them; at most two per channel, every 4th something new). libv["tired"]: how often a liked
    channel or word was in the first 24 of a day's first Home since it was last watched, once per video
    (_home_tire); each time lowers its score here by a tenth. Pure function so it can be tested."""
    import math
    import random
    rnd = rnd or random.Random()
    now = now or time.time()
    subs, skip, started = libv["subs"], libv["skip"], libv["started"]
    tired = libv.get("tired") or {"ch": {}, "kw": {}}

    def liked(table, k):                              # only what you like tires; the profile itself stays
        s = d[table].get(k, 0)
        return s * HOME_TIRED ** tired[table].get(k, 0) if s > 0 else s

    def fresh(v):                                     # as homeMix: a stream that's on, or this week's upload
        return v.get("authorId") in subs and (v.get("live") or now - (v.get("published") or 0) < HOME_FRESH)
    best, order = {}, {}
    for v in (v for pool in pools for v in pool):
        if not v or v["id"] in skip or v.get("authorId") in libv["blocked"]:
            continue
        c = d["ch"].get(v.get("authorId"), 0)
        if v.get("authorId") not in subs and c <= -3:      # channels you keep clicking away (tired or not)
            continue
        toks = _sh_tokens(v.get("title", ""), v.get("tags") or ())
        words = [w for w in _rec_words(v.get("title", "")) if w not in toks]
        k = len(toks) + len(words)
        kw = (sum(liked("kw", t) for t in toks) + 0.5 * sum(liked("kw", w) for w in words)) / math.sqrt(k) if k else 0
        src = "old" if v.get("src") == "sub" and not fresh(v) else v.get("src")
        s = (0.5 * liked("ch", v.get("authorId")) + 0.6 * kw + HOME_BONUS.get(src, 0)
             + 0.1 * math.log10(1 + max(0, v.get("views") or 0)) / 7
             + (0.25 if v.get("published") and now - v["published"] < 3 * 86400 else 0)
             - (0.2 if v["id"] in started else 0) + rnd.gauss(0, 0.15))
        if v["id"] in best:                               # in two pools: a bit more likely
            s0, v0 = best[v["id"]]
            # the feed's copy stays (its date and stream say which lane), else the one that scored higher
            keep = v0 if v0.get("src") == "sub" else v if v.get("src") == "sub" or s > s0 else v0
            s, v = max(s, s0) + 0.15, keep
        best[v["id"]] = (s, v)
        order.setdefault(v["id"], len(order))
    ranked = sorted(best.values(), key=lambda sv: -sv[0])
    # streams in the feed's order (with_live: the one that went live last first), then the week's uploads
    sub_lane = [v for s, v in sorted((sv for sv in ranked if fresh(sv[1])),
                                     key=lambda sv: (not sv[1].get("live"), order[sv[1]["id"]] if sv[1].get("live") else 0,
                                                     d["ch"].get(sv[1].get("authorId"), 0) <= -3, -sv[0]))]
    rest = [v for s, v in ranked if not fresh(v)]
    explore = [v for v in rest if v.get("src") in ("kw", "trend")]
    rnd.shuffle(explore)
    other, per_ch, taken = [], {}, set()

    def take(v, why):
        ch = v.get("authorId") or v["id"]
        if v["id"] in taken or per_ch.get(ch, 0) >= 2:
            return
        other.append(dict(v, why=why))
        taken.add(v["id"])
        per_ch[ch] = per_ch.get(ch, 0) + 1
    for v in rest:
        if len(other) >= n:
            break
        if len(other) % 4 == 3 and explore:          # every 4th slot: something new
            take(explore.pop(), "new")
            if len(other) >= n:
                break
        take(v, v.get("src"))
    head, later, cnt = [], [], {}
    for v in sub_lane:                               # a stream isn't counted; a channel's fourth upload waits
        ch = v.get("authorId") or v["id"]
        if not v.get("live"):
            cnt[ch] = cnt.get(ch, 0) + 1
        (head if v.get("live") or cnt[ch] <= 3 else later).append(v)
    sub_lane, nhead = head + later, len(head)
    out, i, j = [], 0, 0
    while len(out) < n and (i < len(sub_lane) or j < len(other)):
        k = 2 if i < nhead else 1                    # two of them, then (past the head) one in three
        for _ in range(k):
            if i < len(sub_lane) and len(out) < n:
                out.append(dict(sub_lane[i], why=sub_lane[i].get("src")))
                i += 1
        for _ in range(3 - k):
            if j < len(other) and len(out) < n:
                out.append(other[j])
                j += 1
    # n is for the rest: the week's uploads past it come after
    out += [dict(v, why=v.get("src")) for v in sub_lane[i:]]
    return out


def home_next(qs):
    if not own_lib():
        return 403, {"error": "Not available here"}
    try:
        n = max(1, min(200, int(qs.get("n") or 120)))
    except ValueError:
        n = 120
    region, hl = qs.get("region", "US"), qs.get("hl", "")
    region = region if re.fullmatch(r"[A-Z]{2}", region) else "US"
    hl = hl if re.fullmatch(r"[a-zA-Z]{2,3}(-[A-Za-z0-9]{2,4})?", hl) else ""
    key = _shorts_file()
    with sh_lock:
        d = _sh_load()
        m = None
        if d["learn"] and d["home"]:
            m = home_tired[key] = home_tired.pop(key, None) or {"day": None, "ch": {}, "kw": {}}
            while len(home_tired) > HOME_TIRED_KEEP:     # the account not seen longest forgets first
                home_tired.pop(next(iter(home_tired)))
            tired = {"ch": dict(m["ch"]), "kw": dict(m["kw"])}
    if not m:
        return 409, {"error": "off"}
    with yt_lock:
        lib = _yt_load()
    try:
        feed = ytlib_query("/yt/feed", {})["items"]          # here: the request's own account (_req is per thread)
        libv = dict(_home_view(lib), tired=tired)
        pools = home_candidates(d, libv, feed, region, hl, qs.get("rel") != "0", qs.get("trend") != "0")
        items = home_rank(d, libv, pools, n)
        _home_fill_dates(items, hl, region)
        with sh_lock:                                       # (reset or switched meanwhile: m is no one's now)
            _home_tire(m, d, items, time.time())
    except Exception as ex:
        log("home", f"FAIL {repr(ex)[:100]}")
        return 502, {"error": "Couldn't put Home together"}
    return 200, {"items": items, "personal": any(s > 0 for s in d["ch"].values()) or bool(d["kw"]),
                 "learned": _rec_state(d)["learned"]}


def _home_tire(m, d, items, now):
    """The first Home of a day (opening it more often adds nothing): each channel and word of its first 24 that
    you like gets one day more tired, once per video it is in. Only liked keys are kept. Under sh_lock."""
    day = time.localtime(now)[:3]
    if m["day"] == day:
        return
    m["day"] = day
    for v in items[:24]:
        words = set(_sh_tokens(v.get("title", ""), v.get("tags") or ())) | set(_rec_words(v.get("title", "")))
        for table, keys in (("ch", (v.get("authorId"),)), ("kw", words)):
            for k in keys:
                if d[table].get(k, 0) > 0:
                    m[table][k] = m[table].get(k, 0) + 1
    for table in ("ch", "kw"):                      # what's no longer liked goes
        m[table] = {k: n for k, n in m[table].items() if d[table].get(k, 0) > 0}


def _home_untire(x):
    """A regular video watched and liked (rec_signal, e > 0): its channel and words aren't tired any more."""
    m = home_tired.get(_shorts_file())
    if m:
        m["ch"].pop(x["cid"], None)
        for w in set(_sh_tokens(x["title"], x["keywords"], x["genre"])) | set(_rec_words(x["title"])):
            m["kw"].pop(w, None)


def _rec_merge_table(t, keep, key_ok, val_ok):
    """One table of a device's profile, checked: None when it is not a dict, too long or has a bad entry."""
    t = {} if t is None else t
    if not isinstance(t, dict) or len(t) > keep or not all(key_ok(k) and val_ok(v) for k, v in t.items()):
        return None
    return t


def rec_merge(b):
    """What an app learned on its own before it synced: {"ch": {UCid: score}, "kw": {word: score},
    "names": {UCid: name}}. The server's profile wins: only what it doesn't have yet comes in, at half the
    device's score. Sending the same again adds nothing."""
    if not own_lib():
        return 403, {"error": "Not available here"}
    if not isinstance(b, dict):
        return 400, {"error": "bad body"}

    def num(v):
        return isinstance(v, (int, float)) and not isinstance(v, bool) and v == v and abs(v) < 1e12
    ch = _rec_merge_table(b.get("ch"), 300, UCID.fullmatch, num)
    kw = _rec_merge_table(b.get("kw"), 500, lambda k: 1 <= len(k) <= 60, num)     # (as a backup's import)
    names = _rec_merge_table(b.get("names"), 300, UCID.fullmatch, lambda v: isinstance(v, str))
    for t, name in ((ch, "ch"), (kw, "kw"), (names, "names")):
        if t is None:
            return 400, {"error": "bad " + name}
    with sh_lock:
        d = _sh_load()
        if not (d["learn"] and d["home"]):
            return 409, {"error": "off"}
        new = {"ch": [k for k in ch if k not in d["ch"]], "kw": [k for k in kw if k not in d["kw"]]}
        for table, src in (("ch", ch), ("kw", kw)):
            for k in new[table]:
                d[table][k] = max(-SH_CAP, min(SH_CAP, src[k] * 0.5))
        named = [k for k in names if k not in d["names"] and k in d["ch"]]
        for k in named:
            d["names"][k] = names[k][:100]
        if new["ch"] or new["kw"] or named:
            # The weakest go first, the merged ones among them, but not a key of the server's the device sent
            # too: cut now, it would come back with the device's score when the same is sent again.
            for table, src, keep in (("ch", ch, 300), ("kw", kw, 500)):
                t = d[table]
                mine = {k for k in t if k in src and k not in new[table]}
                if len(t) > keep >= len(mine):
                    rest = sorted((k for k in t if k not in mine), key=lambda k: -abs(t[k]))
                    left = mine | set(rest[:keep - len(mine)])
                    d[table] = {k: v for k, v in t.items() if k in left}
            _rec_trim(d)
            lib_save(_shorts_file(), d)
    return 200, {"ok": True, "added": {"channels": len([k for k in new["ch"] if k in d["ch"]]),
                                       "keywords": len([k for k in new["kw"] if k in d["kw"]])}}
