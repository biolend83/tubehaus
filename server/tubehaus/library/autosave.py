"""New videos of the subscribed channels, kept on the server by themselves."""
import os
import re
import time

from ..core import base
from ..core.base import STATE, env, env_int
from ..core.logs_caches import log
from ..captions.ytdlp import jload, jsave
from .library import _lib_owners, _yt_load, yt_feed
from .offline_save import ytdl_jobs, ytdl_lock, ytdl_start
from .saved import _saved_index, saved_del, saved_size

# ---------- new videos of the subscribed channels kept on the server by themselves (#496) ----------
# Off unless HT_AUTO_SAVE=1. One video at a time, a few minutes apart, so YouTube sees a slow trickle rather
# than a burst; the kept files play from this server on every device (the same as "Keep on the server", #126),
# and are removed again after HT_AUTO_SAVE_DAYS (only the ones saved this way; a video kept by hand stays).

AUTO_SAVE = env("HT_AUTO_SAVE", "0") == "1"
AUTO_SAVE_HEIGHT = env_int("HT_AUTO_SAVE_HEIGHT", 720)        # the highest picture saved
AUTO_SAVE_DAYS = env_int("HT_AUTO_SAVE_DAYS", 7)              # how long an auto-saved video stays (0 = until removed by hand)
AUTO_SAVE_MAX_MIN = env_int("HT_AUTO_SAVE_MAX_MIN", 90)       # longer videos are left to YouTube
AUTO_SAVE_WITHIN_H = 48                                       # only uploads newer than this
AUTO_SAVE_LIVE_WAIT = 3600                                    # a stream that isn't a finished video yet: looked at again after this
AUTO_SAVE_LIVE_DAYS = 7                                       # and for this long
autosave_waiting = {}                                         # its id -> (when to look again, when first seen); in memory only


def _autosave_file():
    return os.path.join(STATE, "autosave.json")


def _autosave_pick(vid):
    """(video itag, audio itag) for an MP4 every device plays: H.264 up to AUTO_SAVE_HEIGHT and AAC; None if not there,
    "later" for a stream that hasn't started, is on, or only just ended"""
    from ..core.workers import _video_json
    d = _video_json(vid)
    if d.get("liveNow") or d.get("isUpcoming") or d.get("isPostLiveDvr"):
        return "later"                        # (just ended: YouTube is still making the video of it)
    if AUTO_SAVE_MAX_MIN and int(d.get("lengthSeconds") or 0) > AUTO_SAVE_MAX_MIN * 60:
        return None                           # (the feed doesn't always know the length)
    fs = d.get("adaptiveFormats") or []
    def h(f):
        m = re.match(r"(\d+)p", str(f.get("resolution") or f.get("qualityLabel") or ""))
        return int(m.group(1)) if m else 0
    vids = [f for f in fs if str(f.get("type", "")).startswith("video/mp4") and "avc1" in str(f.get("type", "")) and 0 < h(f) <= AUTO_SAVE_HEIGHT]
    # the original sound: no audio track named, or the default one (not a dub or audio description)
    auds = [f for f in fs if str(f.get("type", "")).startswith("audio/mp4") and (f.get("audioTrack") or {"isDefault": True}).get("isDefault")]
    if not vids or not auds:
        return None
    v = max(vids, key=lambda f: (h(f), int(f.get("bitrate") or 0)))
    a = max(auds, key=lambda f: int(f.get("bitrate") or 0))
    return str(v["itag"]), str(a["itag"]), h(v), d


def _autosave_due():
    """new uploads of every library's subscriptions, newest first, not tried before"""
    tried = jload(_autosave_file(), {})
    now = time.time()
    since = now - AUTO_SAVE_WITHIN_H * 3600
    for k in [k for k, (_, first) in autosave_waiting.items() if now - first > AUTO_SAVE_LIVE_DAYS * 86400]:
        del autosave_waiting[k]
    kept = _saved_index()
    cids = set()
    for u in _lib_owners():
        try:
            cids |= set(_yt_load(u)["subs"])
        except Exception:
            pass
    out = []
    for cid in cids:
        for e in yt_feed["items"].get(cid) or []:
            again = autosave_waiting.get(e["id"])          # (a stream's date is when it was set up: it may be older by its end)
            if e.get("short") or e["id"] in tried or e["id"] in kept or (now < again[0] if again else int(e.get("published") or 0) < since):
                continue
            if AUTO_SAVE_MAX_MIN and int(e.get("len") or 0) > AUTO_SAVE_MAX_MIN * 60:
                continue
            out.append(e)
    return sorted(out, key=lambda e: -int(e.get("published") or 0)), tried


def _autosave_expire():
    if AUTO_SAVE_DAYS <= 0:
        return
    old = time.time() - AUTO_SAVE_DAYS * 86400
    for vid, v in list(_saved_index().items()):
        if v.get("by") == "auto" and int(v.get("at") or 0) < old:
            saved_del({"id": vid})
            log("autosave", f"{vid} removed after {AUTO_SAVE_DAYS} days", every=0)


def autosave_once():
    _autosave_expire()
    if saved_size() >= base.SAVED_MAX_GB * 1e9:
        return False
    with ytdl_lock:
        if any(x["status"] in ("download", "merge") for x in ytdl_jobs.values()):
            return False                      # someone's own save goes first
    due, tried = _autosave_due()
    if not due:
        return False
    e = due[0]
    tried[e["id"]] = int(time.time())
    # forget the ones tried more than a week ago (they are out of the 48-hour window by then)
    jsave(_autosave_file(), {k: t for k, t in tried.items() if t > time.time() - 7 * 86400})
    try:
        got = _autosave_pick(e["id"])
    except Exception as ex:
        log("autosave", f"{e['id']} skipped ({repr(ex)[:100]})", every=0)
        return True
    if got == "later":                        # not tried for good: it's saved once it is a video (#700)
        now = time.time()
        autosave_waiting[e["id"]] = (now + AUTO_SAVE_LIVE_WAIT, autosave_waiting.get(e["id"], (0, now))[1])
        tried.pop(e["id"], None)
        jsave(_autosave_file(), tried)
        return True
    autosave_waiting.pop(e["id"], None)
    if not got:
        return True
    v, a, height, d = got
    code, r = ytdl_start({"id": e["id"], "v": v, "a": a, "ext": "mp4", "name": e.get("title") or e["id"], "keep": True,
                          "meta": {"title": d.get("title") or e.get("title"), "author": d.get("author") or e.get("author"),
                                   "authorId": e.get("authorId"), "len": d.get("lengthSeconds") or e.get("len"), "height": height}})
    if code == 200:
        j = ytdl_jobs.get(r.get("job"))
        if j and j.get("keep"):
            j["keep"]["by"] = "auto"
        log("autosave", f"{e['id']} {height}p started", every=0)
    else:
        log("autosave", f"{e['id']} not started ({r.get('error')})", every=0)
    return True


def autosave_loop():
    if not AUTO_SAVE or base.PUBLIC_MODE:
        return
    time.sleep(120)                           # after the first feed refresh
    while True:
        try:
            worked = autosave_once()
        except Exception as ex:
            worked = False
            log("autosave", f"FAIL {repr(ex)[:160]}")
        # a few minutes between videos, a quarter of an hour when there's nothing to do
        time.sleep(240 if worked else 900)
