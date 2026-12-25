"""Videos kept on the server."""
import os
import re
import subprocess
import threading
import time

from ..core import base
from ..core.base import STATE, YTDL_DIR
from ..core.logs_caches import log
from ..captions.ytdlp import jload, jsave
from ..youtube.trending_cache import eng_api
from ..core.images import eng_img
from .offline_save import ytdl_jobs

# ---------- videos kept on the server (#126): one file each in STATE/saved, listed in index.json ----------
saved_lock = threading.Lock()


def _saved_dir():
    return os.path.join(STATE, "saved")


saved_new = threading.Event()        # a video was kept: its details and pictures are wanted (saved_info_loop)


def _saved_index():
    d = jload(os.path.join(_saved_dir(), "index.json"), {})
    return d if isinstance(d, dict) else {}


def saved_size():
    return sum(int(v.get("size") or 0) for v in _saved_index().values())


def saved_add(vid, path, ext, meta):
    """a finished download (path) kept as <id>.<ext> (a hard link where it can, else a copy)"""
    import shutil
    if not re.fullmatch(r"[\w-]{11}", vid) or ext not in ("mp4", "webm", "m4a"):
        raise ValueError("bad id or type")
    d = os.path.realpath(_saved_dir())
    os.makedirs(d, exist_ok=True)
    dst = os.path.realpath(os.path.join(d, f"{vid}.{ext}"))
    if not dst.startswith(d + os.sep):
        raise ValueError("bad id or type")
    tmp = dst + ".part"
    try:
        os.link(path, tmp)
    except OSError:
        shutil.copyfile(path, tmp)
    with saved_lock:
        idx = _saved_index()
        old = os.path.basename(str(idx.get(vid, {}).get("file") or ""))
        os.replace(tmp, dst)
        if old and old != os.path.basename(dst) and os.path.exists(os.path.join(d, old)):
            os.remove(os.path.join(d, old))
        idx[vid] = dict(meta, id=vid, file=os.path.basename(dst), size=os.path.getsize(dst), at=int(time.time()))
        jsave(os.path.join(d, "index.json"), idx)
    log("saved", f"{vid} kept {idx[vid]['size']}B", every=0)
    saved_new.set()


# What the watch page shows of a kept video, and its pictures, are kept beside the file: when YouTube no longer has
# the video (or can't be reached) it still opens, from these (#555)
_SAVED_DROP = ("adaptiveFormats", "formatStreams", "captions", "hlsUrl", "dashUrl", "recommendedVideos", "recommendedLists",
               "relatedContinuation", "storyboards", "chatToken", "videoThumbnails", "authorThumbnails", "partial")


def _saved_side(vid, what):
    """the file beside a kept video: its details (json), its picture (jpg), its channel's picture (ch.jpg)"""
    return os.path.join(_saved_dir(), f"{vid}.{what}")


def saved_keep_info(vid):
    """a kept video's details and pictures, from YouTube, while it has them; True when the details are here"""
    code, d = eng_api("/api/v1/videos/" + vid, {})
    if code != 200 or not isinstance(d, dict) or not d.get("title"):
        return False
    pics = [("jpg", "/vi/%s/%s.jpg" % (vid, n)) for n in ("maxresdefault", "hqdefault")]
    av = max(d.get("authorThumbnails") or [{}], key=lambda t: int(t.get("width") or 0)).get("url") or ""
    m = re.fullmatch(r"(?:https:)?(?://[^/]+)?/(?:ggpht/)?(.+)", av)
    if m:
        pics.append(("ch.jpg", "/ggpht/" + m.group(1)))
    for what, path in pics:
        f = _saved_side(vid, what)
        if os.path.isfile(f):
            continue
        st, _, body = eng_img(path)
        if st == 200 and body:
            with open(f + ".part", "wb") as fh:
                fh.write(body)
            os.replace(f + ".part", f)
    with saved_lock:
        if vid not in _saved_index():          # deleted meanwhile
            _saved_side_del(vid)
            return True
        jsave(_saved_side(vid, "json"), {k: v for k, v in d.items() if k not in _SAVED_DROP})
    return True


def _saved_side_del(vid):
    for what in ("json", "jpg", "ch.jpg"):
        try:
            os.remove(_saved_side(vid, what))
        except OSError:
            pass


def saved_answer(vid):
    """/api/v1/videos/<id> of a kept video YouTube doesn't answer for, or None: its details as they were kept, without
    streams (the player plays the kept file)"""
    if base.PUBLIC_MODE or not saved_file(vid):
        return None
    v = _saved_index().get(vid) or {}
    d = jload(_saved_side(vid, "json"), {})
    d = d if isinstance(d, dict) else {}
    out = {"type": "video", "videoId": vid, "title": v.get("title") or vid, "author": v.get("author") or "",
           "authorId": v.get("authorId") or "", "lengthSeconds": int(v.get("len") or 0), "description": "", "descriptionHtml": "",
           "viewCount": 0, "likeCount": 0, "published": 0, "keywords": [], "liveNow": False, "isUpcoming": False}
    out.update(d)
    out.update(adaptiveFormats=[], formatStreams=[], captions=[], recommendedVideos=[], storyboards=[], videoThumbnails=[],
               authorThumbnails=[{"url": "/api/p/yt/saved/avatar?id=" + vid, "width": 176, "height": 176}]
               if os.path.isfile(_saved_side(vid, "ch.jpg")) else [], keptOnly=True)
    return out


def saved_pic(vid, what="jpg"):
    """a kept video's picture, or its channel's (ch.jpg): the bytes, or None"""
    if base.PUBLIC_MODE or not re.fullmatch(r"[\w-]{11}", vid or ""):
        return None
    try:
        with open(_saved_side(vid, what), "rb") as f:
            return f.read()
    except OSError:
        return None


def saved_info_loop():
    """the details of each video kept without them (the ones from before too), one every few seconds"""
    tried = {}                  # id -> when: one YouTube doesn't answer for is asked again after a day
    time.sleep(60)
    while True:
        saved_new.clear()
        for vid in list(_saved_index()):
            if not os.path.isfile(_saved_side(vid, "json")) and time.time() - tried.get(vid, 0) > 86400:
                tried[vid] = time.time()
                try:
                    if not saved_keep_info(vid):
                        log("saved", f"{vid}: YouTube has no details for it", every=0)
                except Exception as e:
                    log("saved", f"{vid} details FAIL {repr(e)[:120]}", every=0)
                time.sleep(10)
        saved_new.wait(3600)


def saved_list():
    items = sorted(_saved_index().values(), key=lambda v: -int(v.get("at") or 0))
    return {"items": [{k: v.get(k) for k in ("id", "title", "author", "authorId", "len", "height", "size", "at", "by", "file")} for v in items],
            "used": sum(int(v.get("size") or 0) for v in items), "max": base.SAVED_MAX_GB * 1_000_000_000}


def saved_del(b):
    vid = str(b.get("id") or "")
    if not re.fullmatch(r"[\w-]{11}", vid):
        return 400, {"error": "Bad request"}
    with saved_lock:
        idx = _saved_index()
        v = idx.pop(vid, None)
        if not v:
            return 404, {"error": "Not kept on the server"}
        f = os.path.join(_saved_dir(), os.path.basename(v.get("file") or ""))
        if os.path.isfile(f):
            os.remove(f)
        _saved_side_del(vid)
        jsave(os.path.join(_saved_dir(), "index.json"), idx)
    return 200, {"ok": True}


def saved_file(vid):
    """(path, content type) of a kept video, or None"""
    if not re.fullmatch(r"[\w-]{11}", vid or ""):
        return None
    v = _saved_index().get(vid)
    if not v:
        return None
    f = os.path.join(_saved_dir(), os.path.basename(v.get("file") or ""))
    if not os.path.isfile(f):
        return None
    return f, "video/webm" if f.endswith(".webm") else "video/mp4"


def ytdl_gc():
    # Delete files two hours after they finished. A restart empties the job list, so
    # judge by each folder's last change instead (folders in use keep changing).
    try:
        names = os.listdir(YTDL_DIR)
    except FileNotFoundError:
        return
    for k in names:
        d = f"{YTDL_DIR}/{k}"
        j = ytdl_jobs.get(k)
        if j and j["status"] in ("download", "merge"):
            continue
        try:
            newest = max([os.path.getmtime(d)] + [os.path.getmtime(f"{d}/{f}") for f in os.listdir(d)])
        except OSError:
            continue
        last = max(newest, (j or {}).get("done_at") or 0)
        if time.time() - last > 7200:
            subprocess.run(["rm", "-rf", d])
            ytdl_jobs.pop(k, None)


def ytdl_gc_loop():
    while True:
        try:
            ytdl_gc()
        except Exception as e:
            log("ytdl", f"gc FAIL {repr(e)[:120]}")
        time.sleep(1800)
