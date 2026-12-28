"""Shorts, ranked from what was watched on this server."""
import base64
import json
import re
import threading
import time
import urllib.parse
from concurrent.futures import ThreadPoolExecutor, wait

from ..core.base import STATE
from ..core.logs_caches import log
from ..captions.translate import _inv
from ..library.library import _shorts_file, _yt_load, lib_load, lib_save, own_lib, yt_feed, yt_lock
from .words import _rec_words

# ---------- Shorts recommendations, learned on this server only ----------
# No Google account and no cloud: every Short you watch reports how long you watched it,
# whether you looped, liked, disliked or swiped away. That moves a score per channel and
# per keyword (the video's tags, hashtags and genre). The next Shorts are picked from a few
# candidate pools and ranked by those scores, with some room for new things.
# With "Personal recommendations" switched on for an account, the same profile also learns from regular
# videos (one signal per viewing, never from resume points) and orders Home (home_rec). Off by default.
SHORTS = f"{STATE}/shorts.json"
sh_lock = threading.Lock()
sh_cand = {}                 # pool key -> (time, [items])
home_tired = {}              # account's profile file -> what Home showed it and it passed over (home_rec); in memory
                             # only, under sh_lock like the profile, so there is one lock and no order to keep
SH_DECAY = 0.97              # per day: old tastes fade
SH_CAP = 10.0                # an affinity never goes beyond +-10
SH_SEEN_DAYS = 30            # a Short you've seen doesn't come back for this long
SH_MAX_LEN = 180             # what counts as a Short among search results (seconds)
SH_NAME_WAIT = 2.5           # seconds the titles of YouTube's next Shorts get, together; late ones are there next time
SH_NAME_POOL = ThreadPoolExecutor(8, "shname")
sh_served = {}               # account's profile file -> channel and topics of the Shorts it was given last (in memory only)
REC_SKEW = 600               # seconds a device's clock may be behind: an event sent as it happens
REC_SKEW_QUEUED = 120        # the same for events a page sends later from its queue


def _sh_load():
    d = lib_load(_shorts_file())
    d = d if isinstance(d, dict) else {}
    # learn: the account's "Learn from what I watch", home: its "Personal recommendations" (regular videos and
    # Home too), resetAt: signals from before the last reset don't count, homeAt: when "home" was last switched on
    # (a regular video watched before that doesn't count), ev: the last event ids, so none counts twice.
    # A value of the wrong type (a file edited by hand, a broken write) starts over instead of failing every request.
    def num(v):
        return isinstance(v, (int, float)) and not isinstance(v, bool) and v == v and abs(v) < 1e12
    for k in ("ch", "kw", "seen"):
        d[k] = {t: v for t, v in d[k].items() if num(v)} if isinstance(d.get(k), dict) else {}
    d["names"] = {c: v for c, v in d["names"].items() if isinstance(v, str)} if isinstance(d.get("names"), dict) else {}
    for k in ("seeds", "ev"):
        d[k] = [v for v in d[k] if isinstance(v, str)] if isinstance(d.get(k), list) else []
    for k, v in (("learn", True), ("home", False)):
        if not isinstance(d.get(k), bool):
            d[k] = v
    for k in ("resetAt", "homeAt"):
        d[k] = int(d[k]) if num(d.get(k)) else 0
    if not num(d.get("decayed")):
        d["decayed"] = time.time()
    return d


def _sh_tokens(title="", keywords=(), genre=""):
    """Words that describe a Short: its tags, the #hashtags in the title, its genre."""
    out = []
    for k in list(keywords or [])[:15] + re.findall(r"#([^\s#]{2,40})", title or ""):
        k = str(k).strip().lower().lstrip("#")
        if 2 <= len(k) <= 40 and k not in ("shorts", "short", "youtubeshorts", "viral", "fyp", "trending"):
            out.append(k)
    if genre:
        out.append("genre:" + str(genre).lower())
    return list(dict.fromkeys(out))[:20]


def _sh_engagement(watched, length, liked=False, disliked=False):
    """How much one viewing says you liked it: swiped away < 0 < watched < looped < liked."""
    length = max(1.0, float(length or 0))
    watched = max(0.0, float(watched or 0))
    ratio = watched / length
    if watched < 2 or ratio < 0.2:
        e = -1.0
    elif ratio < 0.8:
        e = 0.3
    else:
        e = 1.0 + 0.5 * min(3, int(ratio) - 1 if ratio >= 2 else 0)
    if liked:
        e += 2.0
    if disliked:
        e -= 3.0
    return e


def _sh_decay(d, now):
    days = (now - d.get("decayed", now)) / 86400
    if days >= 0.25:
        f = SH_DECAY ** days
        for table in ("ch", "kw"):
            d[table] = {k: round(v * f, 4) for k, v in d[table].items() if abs(v * f) >= 0.05}
        d["decayed"] = now


def _rec_engagement(kind, watched, length, liked=False, disliked=False):
    """A Short as _sh_engagement; a regular video with a gentler curve (few watch one to the end)."""
    if kind == "short":
        return _sh_engagement(watched, length, liked, disliked)
    watched, length = max(0.0, float(watched or 0)), max(0.0, float(length or 0))
    if not length:          # length unknown: only the time watched
        e = -0.8 if watched < 2 else 0.2 if watched < 120 else 0.6
    else:
        ratio = watched / max(1.0, length)
        e = -0.8 if watched < 2 or ratio < 0.15 else 0.2 if ratio < 0.5 else 0.6 if ratio < 0.85 else 1.0
    if liked:
        e += 2.0
    if disliked:
        e -= 3.0
    return e


def _rec_num(x, cast=float):
    try:
        v = cast(float(x or 0))
    except (TypeError, ValueError, OverflowError):
        return 0
    return max(0, min(86400, v)) if v == v else 0


def _rec_event(b, now):
    """One viewing as a page or an app sends it, checked and cut to size; a text says what is wrong with it."""
    if not isinstance(b, dict):
        return "bad event"
    if b.get("kind") not in ("long", "short"):
        return "bad kind"
    vid = str(b.get("id", ""))
    if not re.fullmatch(r"[\w-]{11}", vid):
        return "bad id"
    ev, title, kws = b.get("ev"), b.get("title"), b.get("keywords")    # title and tags: text only, the rest is left out
    try:
        at = int(b["at"]) if b.get("at") is not None else int(now)
    except (TypeError, ValueError, OverflowError):
        at = int(now)
    return {"kind": b["kind"], "id": vid, "at": int(now) if at > now + 300 else at,
            "ev": ev if isinstance(ev, str) and re.fullmatch(r"[\w:.-]{1,64}", ev) else None,
            "cid": str(b.get("authorId") or ""), "author": str(b.get("author") or "")[:100],
            "title": title[:300] if isinstance(title, str) else "", "genre": str(b.get("genre") or "")[:40],
            "keywords": [k for k in kws if isinstance(k, str)][:15] if isinstance(kws, list) else [],
            "watched": _rec_num(b.get("watched")), "len": _rec_num(b.get("len"), int),
            "liked": bool(b.get("liked")), "disliked": bool(b.get("disliked"))}


def _rec_apply(d, x, now):
    e = _rec_engagement(x["kind"], x["watched"], x["len"], x["liked"], x["disliked"])
    toks = _sh_tokens(x["title"], x["keywords"], x["genre"])
    if re.fullmatch(r"UC[\w-]{22}", x["cid"]):
        d["ch"][x["cid"]] = max(-SH_CAP, min(SH_CAP, d["ch"].get(x["cid"], 0) + e))
        d["names"][x["cid"]] = x["author"]
    for t in toks:
        d["kw"][t] = max(-SH_CAP, min(SH_CAP, d["kw"].get(t, 0) + e * 0.5))
    for w in _rec_words(x["title"]):                  # the title's own words, below the tags: many Shorts have no tags (#576)
        if w not in toks:
            d["kw"][w] = max(-SH_CAP, min(SH_CAP, d["kw"].get(w, 0) + e * 0.2))
    if x["kind"] == "long":
        return e
    d["seen"][x["id"]] = int(now)
    if e >= 1.0:                                  # watched to the end or liked: YouTube's next Shorts after it
        d["seeds"] = ([x["id"]] + [v for v in d["seeds"] if v != x["id"]])[:5]
    return e


def _rec_trim(d):
    if len(d["seen"]) > 3000:
        for k in sorted(d["seen"], key=d["seen"].get)[:len(d["seen"]) - 3000]:
            del d["seen"][k]
    for table, keep in (("ch", 300), ("kw", 500)):
        if len(d[table]) > keep:
            d[table] = dict(sorted(d[table].items(), key=lambda kv: -abs(kv[1]))[:keep])
    d["names"] = {k: v for k, v in d["names"].items() if k in d["ch"]}


def _rec_when(d, x, now, one):
    """When a viewing counts as watched, against the last reset (and for a regular video, switching Home on).
    A device's clock can be a few minutes off: an event sent as it happens counts from now when its time is in
    the future or just before that line; one sent later from a page's queue keeps its time, with less leeway."""
    at, since = x["at"], max(d["resetAt"], d["homeAt"] if x["kind"] == "long" else 0)
    if one:
        return int(now) if at > now or since and since - REC_SKEW <= at < since else at
    return since if since and since - REC_SKEW_QUEUED <= at < since else at


def rec_signal(b):
    """What a viewing says about your taste: one event or {"events": [...]} (up to 50, a page sends what it
    couldn't before). A Short learns as always; a regular video only with "Personal recommendations" on."""
    from .home import _home_untire
    if not own_lib():
        return 403, {"error": "Not available here"}
    if not isinstance(b, dict):
        return 400, {"error": "bad body"}
    one = "events" not in b
    evs = [b] if one else b["events"]
    if not isinstance(evs, list) or len(evs) > 50:
        return 400, {"error": "bad events"}
    now = time.time()
    xs = [_rec_event(x, now) for x in evs]
    if one and isinstance(xs[0], str):
        return 400, {"error": xs[0]}
    n = {"applied": 0, "dup": 0, "skipped": 0}
    with sh_lock:
        d = _sh_load()
        if not d["learn"]:
            return 200, {"ok": True, "off": True}
        _sh_decay(d, now)
        for x in xs:
            if not isinstance(x, str):
                x["at"] = _rec_when(d, x, now, one)
            if isinstance(x, str) or x["at"] < now - 30 * 86400 or x["at"] < d["resetAt"] \
                    or x["kind"] == "long" and (not d["home"] or x["at"] < d["homeAt"]
                                                or 0 < x["len"] <= SH_MAX_LEN):   # (a Short opened as a video)
                n["skipped"] += 1
            elif x["ev"] and x["ev"] in d["ev"]:
                n["dup"] += 1
            else:
                if _rec_apply(d, x, now) > 0 and x["kind"] == "long":
                    _home_untire(x)                   # opened and liked: Home's fatigue of it goes
                n["applied"] += 1
                if x["ev"]:
                    d["ev"] = (d["ev"] + [x["ev"]])[-200:]
        if n["applied"]:
            _rec_trim(d)
            lib_save(_shorts_file(), d)
    res = dict(n, ok=True)
    if one and xs[0]["kind"] == "short":
        x = xs[0]
        res["score"] = _rec_engagement("short", x["watched"], x["len"], x["liked"], x["disliked"])
    return 200, res


def shorts_signal(b):
    """The Shorts player's signal, as pages and apps from before rec_signal send it."""
    b = b if isinstance(b, dict) else {}
    keep = ("id", "authorId", "author", "title", "keywords", "genre", "watched", "len", "liked", "disliked")
    code, r = rec_signal(dict({k: b.get(k) for k in keep}, kind="short"))
    if code != 200 or r.get("off"):
        return code, r
    return 200, {"ok": True, "score": r["score"]}


def _rec_state(d):
    return {"learn": bool(d["learn"]), "home": bool(d["home"]),
            "learned": {"channels": len([1 for s in d["ch"].values() if s > 0]),
                        "keywords": len([1 for s in d["kw"].values() if s > 0])}}


def rec_get():
    if not own_lib():
        return 403, {"error": "Not available here"}
    with sh_lock:
        d = _sh_load()
    return 200, _rec_state(d)


def rec_set(b):
    """The account's two switches: {"learn": bool, "home": bool}, either or both."""
    if not own_lib():
        return 403, {"error": "Not available here"}
    if not isinstance(b, dict):
        return 400, {"error": "bad body"}
    new = {k: b[k] for k in ("learn", "home") if k in b}
    if any(not isinstance(v, bool) for v in new.values()):
        return 400, {"error": "bad value"}
    with sh_lock:
        d = _sh_load()
        if any(d[k] != v for k, v in new.items()):
            if new.get("home") and not d["home"]:
                d["homeAt"] = int(time.time())
            d.update(new)
            lib_save(_shorts_file(), d)
            home_tired.pop(_shorts_file(), None)     # switched: Home's fatigue starts over
    return 200, _rec_state(d)


def rec_reset():
    """Start learning from scratch; the switches stay, and signals from before now no longer count."""
    if not own_lib():
        return 403, {"error": "Not available here"}
    now = time.time()
    with sh_lock:
        d = _sh_load()
        d.update(ch={}, kw={}, names={}, seen={}, seeds=[], ev=[], decayed=now, resetAt=int(now))
        lib_save(_shorts_file(), d)
        home_tired.pop(_shorts_file(), None)
    return 200, {"ok": True}


def shorts_reset():
    return rec_reset()


def _sh_item(v, src, tags=()):
    vid = v.get("videoId") or v.get("id")
    if not vid or not re.fullmatch(r"[\w-]{11}", vid):
        return None
    ln = int(v.get("lengthSeconds") or v.get("len") or 0)
    if src not in ("sub", "chan", "reel") and not (0 < ln <= SH_MAX_LEN):
        return None
    return {"id": vid, "title": v.get("title", ""), "author": v.get("author", ""), "authorId": v.get("authorId", ""),
            "views": v.get("viewCount", v.get("views")), "published": v.get("published") or 0, "len": ln, "src": src,
            "tags": list(tags)}


def _sh_pool(key, ttl, fetch):
    c = sh_cand.get(key)
    if c and time.time() - c[0] < ttl:
        return c[1]
    try:
        items = [x for x in fetch() if x]
    except Exception as ex:
        log("shorts", f"pool {key[:40]} FAIL {repr(ex)[:80]}")
        items = c[1] if c else []
    sh_cand[key] = (time.time(), items)
    if len(sh_cand) > 200:      # (Home's pools fill it from several threads)
        for k, _ in sorted(list(sh_cand.items()), key=lambda kv: kv[1][0])[:50]:
            sh_cand.pop(k, None)
    return items


def _sh_search(q, region, src, tag=None):
    path = "/api/v1/search?" + urllib.parse.urlencode({"q": q, "type": "video", "duration": "short", "region": region})
    return [_sh_item(v, src, [tag] if tag else ()) for v in json.loads(_inv(path, 30)) if isinstance(v, dict)]


def _sh_channel(cid):
    """A channel's latest Shorts from its public RSS feed (no Invidious round trip)."""
    from ..youtube.replayed_dearrow import yt_feed_one
    yt_feed_one(cid)
    return [_sh_item(x, "chan") for x in yt_feed["items"].get(cid, []) if x.get("short")]


def _sh_after(seed):
    """The Shorts YouTube's own app plays after seed (its Shorts-only list, reel_watch_sequence), ids only.
    The list's key is what the Shorts page carries, protobuf {1: id, 5: {3: 12}}, made here from the id."""
    from ..youtube.client import ENG_PLAYERS, VID_RE, it_call
    key = urllib.parse.quote(base64.b64encode(b"\x0a\x0b" + seed.encode() + b"\x2a\x02\x18\x0c").decode(), safe="")
    client, cid, ua = ENG_PLAYERS[0]
    d = it_call("reel/reel_watch_sequence", {"sequenceParams": key}, client, cid, ua, timeout=15)
    out = []
    for e in d.get("entries") or []:
        vid = (((e or {}).get("command") or {}).get("reelWatchEndpoint") or {}).get("videoId")
        if isinstance(vid, str) and VID_RE.fullmatch(vid) and vid != seed and vid not in out:
            out.append(vid)
    return [_sh_item({"videoId": v}, "reel") for v in out]


def _sh_named(items, channels):
    """YouTube's next Shorts come as ids only, so nothing learned could judge them (#576): their titles and channel
    names, from the public lookup the link previews use (kept a day). channels: name -> id of the channels this
    account's profile or block list knows (the lookup has no ids)."""
    from ..web.link_preview import preview_info
    jobs = {v["id"]: SH_NAME_POOL.submit(preview_info, v["id"]) for v in items if v.get("src") == "reel" and not v.get("title")}
    if not jobs:
        return items
    done, _ = wait(jobs.values(), timeout=SH_NAME_WAIT)
    out = []
    for v in items:
        f = jobs.get(v["id"])
        info = f.result() if f in done and not f.exception() else None
        out.append(dict(v, title=info["title"], author=info["author"], by=channels.get(info["author"]) or "name:" + info["author"])
                   if info and v.get("src") == "reel" else v)
    return out


def shorts_candidates(d, region, seeds=(), subs=()):
    """Candidate pools: YouTube's next Shorts after ones you finished or liked, subscriptions, channels you
    like, words you like, what's popular."""
    from ..youtube.client import VID_RE
    pools = []
    for vid in list(dict.fromkeys([s for s in seeds if VID_RE.fullmatch(s)] + d.get("seeds", [])))[:2]:
        pools.append(_sh_pool("reel:" + vid, 1800, lambda vid=vid: _sh_after(vid)))
    pools.append([_sh_item(x, "sub") for cid in subs for x in yt_feed["items"].get(cid, []) if x.get("short")])
    liked_ch = [c for c, s in sorted(d["ch"].items(), key=lambda kv: -kv[1]) if s > 0.5 and c not in subs][:6]
    for cid in liked_ch:
        pools.append(_sh_pool("ch:" + cid, 3600, lambda cid=cid: _sh_channel(cid)))
    liked_kw = [k for k, s in sorted(d["kw"].items(), key=lambda kv: -kv[1]) if s > 0.5 and not k.startswith("genre:")][:5]
    for kw in liked_kw:
        pools.append(_sh_pool(f"kw:{region}:{kw}", 1800, lambda kw=kw: _sh_search(f"{kw} #shorts", region, "kw", kw)))
    pools.append(_sh_pool(f"pop:{region}", 1800, lambda: _sh_search("#shorts", region, "pop")))
    return pools


def _sh_channel_key(v):
    return v.get("authorId") or v.get("by") or v["id"]


def _sh_topics(v):
    return [t for t in _sh_tokens(v.get("title", ""), v.get("tags") or ()) if not t.startswith("genre:")]


def shorts_rank(d, items, n, skip=(), now=None, rnd=None, blocked=(), before=()):
    """Score, de-duplicate and diversify; skip: ids never to show, blocked: channels, before: [channel, topics] of the
    Shorts given just before this batch. Pure function so it can be tested."""
    import math
    import random
    rnd = rnd or random.Random()
    now = now or time.time()
    skip, blocked = set(skip), set(blocked)
    seen = {k for k, t in d["seen"].items() if now - t < SH_SEEN_DAYS * 86400}
    src_bonus = {"sub": 0.6, "reel": 0.8, "chan": 0.4, "kw": 0.2, "pop": 0.0}
    best = {}
    for v in items:
        if not v or v["id"] in skip or v["id"] in seen:
            continue
        toks = _sh_tokens(v.get("title", ""), v.get("tags") or ())
        kw = sum(d["kw"].get(t, 0) for t in toks) / math.sqrt(len(toks)) if toks else 0
        words = [w for w in _rec_words(v.get("title", "")) if w not in toks]
        title = sum(d["kw"].get(w, 0) for w in words) / math.sqrt(len(words)) if words else 0
        who = v.get("authorId") or v.get("by") or ""
        channel = d["ch"].get(who, 0)
        # #576: reject the ID across pools. A reel without metadata can arrive before or after
        # the search result that identifies its blocked channel or unwanted topic.
        # (title: nearly the words of one that was disliked, a copy of it)
        if who in blocked or channel <= -3 or kw <= -1.0 or title <= -1.0:
            skip.add(v["id"])
            best.pop(v["id"], None)
            continue
        s = (channel + 0.6 * kw + 0.3 * title + src_bonus.get(v.get("src"), 0)
             + 0.1 * math.log10(1 + (v.get("views") or 0)) / 7
             + (0.2 if v.get("published") and now - v["published"] < 3 * 86400 else 0)
             + rnd.gauss(0, 0.15))
        if v["id"] not in best or best[v["id"]][0] < s:
            best[v["id"]] = (s, v)
    ranked = sorted(best.values(), key=lambda sv: -sv[0])

    out, per_ch, per_kw, held = [], {}, {}, []
    reel_max = max(2, n // 2)        # YouTube's next Shorts (no tags, and not always a title to judge them by): half the batch
    old_ch, old_kw = {}, {}          # what the last batch ended with counts too: no more of one channel or topic in a row (#576)
    for ch, topics in before:
        old_ch[ch] = old_ch.get(ch, 0) + 1
        for t in topics:
            old_kw[t] = old_kw.get(t, 0) + 1
    explore = [v for s, v in ranked if v.get("src") == "pop"]
    rnd.shuffle(explore)

    def add(v, why):
        ch = _sh_channel_key(v)
        out.append(dict(v, why=why))
        per_ch[ch] = per_ch.get(ch, 0) + 1
        for t in _sh_topics(v):
            per_kw[t] = per_kw.get(t, 0) + 1

    def fits(v, loose=False):
        ch = _sh_channel_key(v)
        if v["id"] in {x["id"] for x in out} or per_ch.get(ch, 0) >= 2:
            return False
        if v.get("src") == "reel" and sum(x.get("src") == "reel" for x in out) >= reel_max:
            return False
        # variety: not more than 3 on one topic in a batch, as long as there is something else to show
        return loose or (per_ch.get(ch, 0) + old_ch.get(ch, 0) < 2
                         and all(per_kw.get(t, 0) + old_kw.get(t, 0) < 3 for t in _sh_topics(v)))

    for s, v in ranked:
        if len(out) >= n:
            break
        if len(out) % 4 == 3 and explore:          # every 4th slot: something new
            e = explore.pop()
            if fits(e):
                add(e, "new")
                if len(out) >= n:
                    break
        if fits(v):
            add(v, v.get("src"))
        elif fits(v, loose=True):
            held.append(v)
    for v in held:                                  # too few without them: the same topic or channel again rather than nothing
        if len(out) >= n:
            break
        if fits(v, loose=True):
            add(v, v.get("src"))
    return out


def shorts_next(qs):
    try:
        n = max(1, min(30, int(qs.get("n") or 10)))
    except ValueError:
        n = 10
    region = qs.get("region", "US")
    region = region if re.fullmatch(r"[A-Z]{2}", region) else "US"
    skip = [x for x in qs.get("skip", "").split(",") if re.fullmatch(r"[\w-]{11}", x)][:300]
    if own_lib():
        with sh_lock:
            d = _sh_load()
        with yt_lock:
            lib = _yt_load()
    else:   # guests and public visitors: nothing of the server's library, theirs is in the browser
        d, lib = {"ch": {}, "kw": {}, "seen": {}, "names": {}}, {}
    subs, skip = list(lib.get("subs", ())), skip + lib.get("dislikes", []) + lib.get("hidden", [])   # "Not interested": #622
    # seq=1: the Shorts player, which only needs ids (YouTube's next Shorts come without titles, so not
    # on Home's shelf); seed: the Short it was opened on
    seeds = [qs.get("seed", "")] if qs.get("seq") == "1" else []
    pools = shorts_candidates(d, region, seeds, subs) if qs.get("seq") == "1" else shorts_candidates(dict(d, seeds=[]), region, (), subs)
    items = [v for pool in pools for v in pool]
    before, me = (), _shorts_file() if own_lib() and qs.get("seq") == "1" else None
    if me:
        blocked = lib.get("blocked") or {}
        if d["ch"] or d["kw"] or blocked:         # (nothing learned yet: nothing to judge them by)
            known = {name: c for c, name in d["names"].items()}
            known.update({x: c for c, x in blocked.items() if isinstance(x, str) and x} if isinstance(blocked, dict) else {})
            left = set(skip)
            items = _sh_named([v for v in items if v and v["id"] not in left], known)
        with sh_lock:
            before = list(sh_served.get(me, ()))
    out = shorts_rank(d, items, n, skip, blocked=lib.get("blocked", ()), before=before[-max(5, 15 - n):])
    if me and out:
        with sh_lock:
            sh_served.pop(me, None)
            sh_served[me] = (before + [[_sh_channel_key(v), _sh_topics(v)] for v in out])[-15:]
            while len(sh_served) > 64:
                sh_served.pop(next(iter(sh_served)))
    for v in out:
        v.pop("by", None)
    return {"items": out,
            "learned": {"channels": len([1 for s in d["ch"].values() if s > 0]), "keywords": len(d["kw"])}}
