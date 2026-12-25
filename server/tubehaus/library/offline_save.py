"""High-quality offline save: video and audio downloaded apart and merged with ffmpeg."""
import os
import re
import secrets
import subprocess
import threading
import time
import urllib.error

from ..core import base
from ..core.base import YTDL_DIR
from ..streams.video_cache import vid_cache, vid_lk
from ..streams.hls import _atrack
from ..core.logs_caches import log
from ..captions.translate import _vtt_cues
from .library import _req
from ..youtube.video import gv_cut_off
from ..youtube.tv_client import eng_caption
from ..streams.googlevideo import eng_format_size, eng_format_url, gv_open

# ---------- high-quality offline save: YouTube serves 720p+ as separate video and
# audio, so fetch both (through YT_PROXY) and merge them with ffmpeg ----------
ytdl_jobs = {}
ytdl_lock = threading.Lock()


def _ytdl_part(vid, itag, path, prog, url=None):
    """one stream into path: by default the itag YouTube serves first (the original audio); url = one exact stream
    (another audio track)"""
    own_url = bool(url)
    if not url:
        url = eng_format_url(vid, itag)
    size = eng_format_size(vid, itag, url)
    if not size:
        raise IOError(f"itag {itag}: size unknown")
    prog[itag] = [0, size]
    with open(path, "wb") as f:
        f.truncate(size)
    step = 8_000_000

    cur = {"url": url, "renewed": 0}
    renew_lk = threading.Lock()

    def renew(old, start):
        """the address stopped working (403: expired, made for the address WARP had before, or a plain stream YouTube
        cuts off past its start without a token): a new one, once for all; a cut-off one turns the video to SABR"""
        with renew_lk:
            if cur["url"] != old:
                return
            if own_url or cur["renewed"] >= 3:
                raise IOError("YouTube refused the stream (403)")
            cur["renewed"] += 1
            # a 403 past the start, or again at the start on a fresh address: cut off (a short file is one piece from 0)
            cut = (start or cur["renewed"] > 1) and old.startswith("https://")
            if not (cut and gv_cut_off(old, "bytes=%d-" % max(start, 1))):
                with vid_lk:
                    for k in [k for k in vid_cache if k.split("?")[0] == "/api/v1/videos/" + vid]:
                        vid_cache.pop(k, None)
            new = eng_format_url(vid, itag)
            if eng_format_size(vid, itag, new) != size:
                raise IOError("the stream changed while it was saved")
            cur["url"] = new

    def get(start):
        end = min(start + step, size) - 1
        for attempt in range(5):
            u = cur["url"]
            try:
                data = gv_open(f"{u}&range={start}-{end}", timeout=90).read()
                if len(data) != end - start + 1:
                    raise IOError("short read")
                with open(path, "r+b") as f:
                    f.seek(start)
                    f.write(data)
                with ytdl_lock:
                    prog[itag][0] += len(data)
                return
            except urllib.error.HTTPError as e:
                if e.code in (403, 410) and attempt < 4:
                    renew(u, start)
                    continue
                raise
            except Exception:
                if attempt == 4:
                    raise
                time.sleep(1 + attempt * 2)
    from concurrent.futures import ThreadPoolExecutor
    with ThreadPoolExecutor(4) as ex:
        list(ex.map(get, range(0, size, step)))


# ISO 639-2 codes for the language tags in a saved file (MP4 wants three letters)
_ISO3 = {"ar": "ara", "bn": "ben", "de": "deu", "en": "eng", "es": "spa", "fr": "fra", "hi": "hin", "id": "ind", "it": "ita",
         "ja": "jpn", "ko": "kor", "nl": "nld", "pl": "pol", "pt": "por", "ru": "rus", "th": "tha", "tr": "tur", "uk": "ukr",
         "vi": "vie", "zh": "zho"}


def _iso3(lang):
    return _ISO3.get((lang or "").split("-")[0].lower(), "")


def _ytdl_track_url(vid, itag, track):
    """YouTube's address of one audio stream: this itag in this audio track (dub, description, ...); its "stable
    volume" (DRC) copy only when the track has no regular one"""
    from ..core.workers import _video_json
    drc = None
    for f in _video_json(vid).get("adaptiveFormats") or []:
        t = _atrack(f) if str(f.get("itag")) == str(itag) and f.get("url") else None
        if t and t["id"] == track:
            if not t["drc"]:
                return f["url"]
            drc = drc or f["url"]
    if drc:
        return drc
    raise IOError("That audio track isn't there any more")


def _clean_vtt(raw):
    """a caption file as plain WebVTT for a saved video: no styling or word timings, and automatic captions'
    rolling lines (each cue repeats the one before) and 10 ms in-between cues kept once"""
    import html

    def sec(t):
        return sum(float(x) * 60 ** i for i, x in enumerate(reversed(t.strip().replace(",", ".").split(":"))))
    out, last = ["WEBVTT", ""], ""
    for timing, lines in _vtt_cues(raw):
        a, b = timing.split("-->", 1)
        a, b = a.strip(), (b.split() or [""])[0]
        try:
            if sec(b) - sec(a) < 0.05:
                continue
        except ValueError:
            continue
        txt = [t for t in (re.sub(r"[\u200b-\u200f\ufeff]", "", html.unescape(re.sub(r"<[^>]*>", "", ln))).strip() for ln in lines) if t]
        while txt and txt[0] == last:
            txt.pop(0)
        if not txt:
            continue
        last = txt[-1]
        out += ["%s --> %s" % (a, b)] + txt + [""]
    return "\n".join(out)


def _ytdl_sub(vid, label, path):
    """the caption track with this label (as /api/v1/videos lists it) into path"""
    raw = eng_caption(vid, label).decode("utf-8", "replace")
    vtt = _clean_vtt(raw)
    if "-->" not in vtt:
        raise IOError("no captions")
    with open(path, "w", encoding="utf-8") as f:
        f.write(vtt)


def _ytdl_run(jid, vid, vitag, aitag, ext, name, track="", sub="", sub_lang="", track_lang=""):
    """vitag "" = the sound only; track = an audio track other than the original; sub = a caption track's label to put in"""
    from .saved import saved_add
    j = ytdl_jobs[jid]
    d = f"{YTDL_DIR}/{jid}"
    os.makedirs(d, exist_ok=True)
    t0 = time.time()
    try:
        from concurrent.futures import ThreadPoolExecutor
        vp, ap, sp = f"{d}/v.part", f"{d}/a.part", f"{d}/s.vtt"
        aurl = _ytdl_track_url(vid, aitag, track) if track else None
        with ThreadPoolExecutor(3) as ex:
            jobs = [ex.submit(_ytdl_part, vid, aitag, ap, j["prog"], aurl)]
            if vitag:
                jobs.append(ex.submit(_ytdl_part, vid, vitag, vp, j["prog"]))
            sj = ex.submit(_ytdl_sub, vid, sub, sp) if sub and vitag else None
            for f in jobs:
                f.result()
            if sj:
                try:
                    sj.result()
                except Exception as e:                  # the video still gets saved, without them
                    sub = ""
                    j["warn"] = "The captions couldn't be added, the video was saved without them"
                    log("ytdl", f"{vid} captions {repr(e)[:100]}", every=0)
        j["status"] = "merge"
        out = f"{d}/out.{ext}"
        if vitag:
            cmd = ["ffmpeg", "-v", "error", "-y", "-i", vp, "-i", ap] + (["-i", sp] if sub else []) + \
                  ["-map", "0:v:0", "-map", "1:a:0"] + (["-map", "2:s:0"] if sub else []) + ["-c:v", "copy", "-c:a", "copy"]
            if sub:
                cmd += ["-c:s", "mov_text" if ext == "mp4" else "webvtt", "-metadata:s:s:0", "title=" + sub]
                if _iso3(sub_lang):
                    cmd += ["-metadata:s:s:0", "language=" + _iso3(sub_lang)]
        else:
            cmd = ["ffmpeg", "-v", "error", "-y", "-i", ap, "-map", "0:a:0", "-c", "copy"]
        if _iso3(track_lang):
            cmd += ["-metadata:s:a:0", "language=" + _iso3(track_lang)]
        if ext in ("mp4", "m4a"):
            cmd += ["-movflags", "+faststart"]
        r = subprocess.run(cmd + [out], capture_output=True, text=True, timeout=3600)
        if r.returncode != 0:
            raise IOError("Merging failed: " + r.stderr.strip()[-200:])
        for x in (vp, ap, sp):
            if os.path.exists(x):
                os.remove(x)
        j.update(status="done", path=out, size=os.path.getsize(out), done_at=time.time())
        log("ytdl", f"{vid} {vitag}+{aitag} done {j['size']}B", t0, every=0)
        if j.get("keep"):
            try:
                saved_add(vid, out, ext, j["keep"])
            except Exception as e:
                j["warn"] = "It couldn't be kept on the server: " + str(e)[:100]
                log("saved", f"{vid} keep FAIL {repr(e)[:120]}", every=0)
    except Exception as ex:
        j.update(status="error", err=str(ex)[:200], done_at=time.time())
        log("ytdl", f"{vid} {vitag}+{aitag} FAIL {repr(ex)[:160]}", t0, every=0)
        subprocess.run(["rm", "-rf", d])


def ytdl_start(b):
    """{id, v (video itag, "" = the sound only), a (audio itag), ext, name, at (audio track id, "" = the original),
    sub (a caption track's label to put in the video), sl (its language), al (the audio track's language),
    keep (also keep it on the server, #126) with meta {title, author, authorId, len, height}}"""
    from .saved import saved_add, saved_size, ytdl_gc
    vid, vitag, aitag = str(b.get("id", "")), str(b.get("v") or ""), str(b.get("a", ""))
    ext = str(b.get("ext") or "")
    ext = ext if ext in (("webm", "m4a") if not vitag else ("webm",)) else "mp4" if vitag else "m4a"
    track, sub = str(b.get("at") or ""), str(b.get("sub") or "")[:100]
    sl, al = str(b.get("sl") or ""), str(b.get("al") or "")
    if not re.fullmatch(r"[\w-]{11}", vid) or not (vitag.isdigit() or not vitag) or not aitag.isdigit() \
            or not re.fullmatch(r"[\w.-]{0,40}", track) or re.search(r"[\x00-\x1f]", sub) \
            or not re.fullmatch(r"[A-Za-z]{0,3}(-[A-Za-z0-9]{1,8})*", sl) or not re.fullmatch(r"[A-Za-z]{0,3}(-[A-Za-z0-9]{1,8})*", al):
        return 400, {"error": "Bad request"}
    name = re.sub(r'[\\/:*?"<>|\r\n]+', " ", str(b.get("name") or vid)).strip()[:120] or vid
    keep = None
    if b.get("keep") and vitag:
        if saved_size() >= base.SAVED_MAX_GB * 1e9:
            return 507, {"error": "The videos kept on the server already fill the space set for them (HT_SAVED_MAX_GB)"}
        m = b.get("meta") if isinstance(b.get("meta"), dict) else {}
        num = lambda x: int(str(x or 0)) if str(x or 0).isdigit() else 0
        keep = {"title": str(m.get("title") or name)[:300], "author": str(m.get("author") or "")[:200],
                "authorId": str(m.get("authorId") or "") if re.fullmatch(r"UC[\w-]{22}", str(m.get("authorId") or "")) else "",
                "len": num(m.get("len")), "height": num(m.get("height")), "by": getattr(_req, "user", None) or ""}
    ytdl_gc()
    with ytdl_lock:
        busy = [x for x in ytdl_jobs.values() if x["status"] in ("download", "merge")]
        same = next((k for k, x in ytdl_jobs.items() if x["key"] == (vid, vitag, aitag, track, sub) and x["status"] != "error"), None)
        if same:
            sj = ytdl_jobs[same]
            if keep and not sj.get("keep"):
                sj["keep"] = keep               # still downloading: kept when it's done
                if sj["status"] == "done":      # already done (its file stays two hours): kept now
                    try:
                        saved_add(vid, sj["path"], sj["path"].rsplit(".", 1)[-1], keep)
                    except Exception as e:
                        return 500, {"error": "It couldn't be kept on the server: " + str(e)[:100]}
            return 200, {"job": same}
        if len(busy) >= 2:
            return 429, {"error": "Two other saves are in progress. Try again when they finish"}
        os.makedirs(YTDL_DIR, exist_ok=True)
        # shutil, not os.statvfs: the same on Windows and macOS, where a server is run by hand
        import shutil
        if shutil.disk_usage(YTDL_DIR).free < 2e9:     # a 4K hour is about 2 GB; a fuller disk ends the save with its own error
            return 507, {"error": "Not enough disk space on the server"}
        jid = secrets.token_hex(8)
        ytdl_jobs[jid] = {"key": (vid, vitag, aitag, track, sub), "status": "download", "prog": {}, "name": f"{name}.{ext}", "t": time.time(),
                          "keep": keep}
    threading.Thread(target=_ytdl_run, args=(jid, vid, vitag, aitag, ext, name, track, sub, sl, al), name="ytdl-" + jid, daemon=True).start()
    return 200, {"job": jid}


def ytdl_status(jid):
    j = ytdl_jobs.get(jid)
    if not j:
        return {"status": "error", "err": "No such job (the server may have restarted)"}
    got = sum(x[0] for x in j["prog"].values())
    tot = sum(x[1] for x in j["prog"].values()) or 1
    pct = 100 if j["status"] == "done" else round(got / tot * 95, 1) if j["status"] == "download" else 97
    return {"status": j["status"], "pct": pct, "name": j["name"], "size": j.get("size") or tot, "err": j.get("err"), "warn": j.get("warn")}
