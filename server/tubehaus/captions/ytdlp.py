"""Captions through yt-dlp when YouTube refuses the engine's."""
import base64
import http.client
import json
import os
import re
import subprocess
import threading
import time
import urllib.error
import urllib.request

from ..core.base import LIVE_BASE, LIVE_CACHE, LIVE_ORIGIN, YT, YTDLP, YT_WAY, ytdlp_way
from ..core.logs_caches import log
from .translate import SUBS

# ---------- captions through yt-dlp when YouTube refuses the engine's ----------
# YouTube answers caption requests from one address with 429 for hours at a time (the engine's and
# yt-dlp's over the proxy alike). Then yt-dlp fetches the same track over this server's own line (then
# over the proxy), and the file is kept for a week. Two at a time; one track per (video, language, kind).
cap_sem = threading.Semaphore(2)
CAP_KEEP = 7 * 86400
cap_fail = {}         # (video, language, kind) -> when it last failed: not tried again for 10 minutes


def _cap_cache(vid, lang, auto):
    if not re.fullmatch(r"[\w-]{11}", vid) or not re.fullmatch(r"[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})?", lang):
        raise ValueError("bad video id or language")
    os.makedirs(SUBS, exist_ok=True)
    base = os.path.abspath(SUBS) + os.sep
    cache = os.path.normpath(os.path.join(base, "cap.%s.%s.%s.vtt" % (vid, lang, "a" if auto else "m")))
    if not cache.startswith(base):
        raise ValueError("bad cache path")
    return cache


def cap_direct(vid, lang, auto=False):
    """One caption track as WebVTT, fetched by yt-dlp."""
    from ..core.warp import warp_rotate
    import glob
    import tempfile
    cache = _cap_cache(vid, lang, auto)
    fresh = lambda: os.path.exists(cache) and time.time() - os.path.getmtime(cache) < CAP_KEEP
    if fresh():
        return open(cache, "rb").read()
    key = (vid, lang, auto)
    if time.time() - cap_fail.get(key, 0) < 600:
        raise ValueError("Couldn't get the captions")
    t0, err = time.time(), "?"
    with cap_sem:
        if fresh():      # fetched by another request while this one waited
            return open(cache, "rb").read()
        tries = [False] + ([True] if YT_WAY else [])
        rotated = False
        while tries:
            through = tries.pop(0)               # straight first, then the way everything else to YouTube goes
            with tempfile.TemporaryDirectory() as tmp:
                cmd = [YTDLP] + (ytdlp_way() if through else []) + [
                    "--skip-download", "--no-playlist", "--no-warnings", "--sub-format", "vtt", "--sub-langs", lang,
                    "--write-auto-subs" if auto else "--write-subs", "-o", os.path.join(tmp, "c"),
                    "https://www.youtube.com/watch?v=" + vid]
                try:
                    out = subprocess.run(cmd, capture_output=True, text=True, timeout=90,
                                         env={**os.environ, "PATH": os.environ.get("PATH", "") + ":/usr/local/bin"})
                except (subprocess.TimeoutExpired, OSError) as ex:
                    err = repr(ex)[:120]
                    continue
                got = glob.glob(os.path.join(tmp, "c*.vtt"))
                if got and os.path.getsize(got[0]) > 10:
                    data = open(got[0], "rb").read()
                    part = cache + ".part"
                    open(part, "wb").write(data)
                    os.replace(part, cache)
                    log("cap", "%s %s%s via %s" % (vid, lang, " auto" if auto else "", "proxy" if proxy else "direct"), t0, every=0)
                    return data
                err = ((out.stderr or "").strip().splitlines() or ["no captions in that language"])[-1][:120]
                # refused over the proxy: once, a new WARP address (rate-limited by warp_rotate) and again
                if proxy and "429" in err and not rotated:
                    rotated = True
                    if warp_rotate("captions 429", t0):
                        tries.append(proxy)
    cap_fail[key] = time.time()
    if len(cap_fail) > 2000:
        cap_fail.clear()
    log("cap", "%s %s FAIL %s" % (vid, lang, err), t0, every=0)
    raise ValueError("Couldn't get the captions")


def jload(p, d):
    try:
        with open(p, encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return d


def jsave(p, v):
    os.makedirs(os.path.dirname(p) or ".", exist_ok=True)     # an account's own folder, the first time
    # titles are any language: always UTF-8, whatever the system locale says
    s = json.dumps(v, ensure_ascii=False)     # in one go (C encoder); json.dump writes piece by piece in Python
    t = p + ".tmp"
    with open(t, "w", encoding="utf-8") as f:
        f.write(s)
    os.replace(t, p)


def get(url, t=15):
    """a page of YouTube's, over a kept connection: a new one for each channel's feed asked the DNS server for
    www.youtube.com once per subscription, every 15 minutes"""
    from ..core.images import _img_direct
    status, _, body = _img_direct(url, t, "Mozilla/5.0", again=False)
    if status >= 400:
        raise urllib.error.HTTPError(url, status, http.client.responses.get(status, ""), {}, None)
    return body


def resolve_master(vid):
    # mweb + a BotGuard PO token (bgutil container) gives HLS URLs that keep
    # working; android_vr needs no token but its segments 403 after ~20 s.
    t0 = time.time()
    # (install the bgutil-ytdlp-pot-provider plugin next to yt-dlp for the PO token)
    out = subprocess.run([YTDLP] + ytdlp_way() + ["--extractor-args",
                          "youtube:player_client=mweb", "-j", "https://www.youtube.com/watch?v=" + vid],
                         capture_output=True, text=True, timeout=150,
                         env={**os.environ, "PATH": os.environ.get("PATH", "") + ":/usr/local/bin"})
    try:
        info = json.loads(out.stdout)
    except Exception:
        err = (out.stderr.strip().splitlines() or ["?"])[-1][:200]
        log("live", f"resolve {vid} FAIL yt-dlp {err[:120]}", t0, every=0)
        raise RuntimeError("Couldn't get the live stream: " + err)
    variants = {}
    for f in info.get("formats", []):
        if "m3u8" not in (f.get("protocol") or "") or f.get("vcodec") in (None, "none") or not f.get("height"):
            continue
        inf = (f'#EXT-X-STREAM-INF:BANDWIDTH={int((f.get("tbr") or 1000) * 1000)},'
               f'RESOLUTION={f.get("width")}x{f["height"]},FRAME-RATE={f.get("fps") or 30},'
               f'CODECS="{f.get("vcodec")},{f.get("acodec") or "mp4a.40.2"}"')
        variants[str(f["format_id"])] = (inf, f["url"])
    if not variants:
        log("live", f"resolve {vid} FAIL no-hls-variants", t0, every=0)
        raise RuntimeError("Not a live stream, or the stream has ended")
    log("live", f"resolve {vid} ok variants={len(variants)}", t0, every=0)
    return {"at": time.time(), "variants": variants, "used": time.time()}


LIVE_WINDOW = 40          # segments of live history listed with their full addresses
LIVE_BACK = int(os.environ.get("LIVE_BACK", "3600"))   # seconds more in front of them, to go back as on YouTube (#415)


def live_back_lines(vid, itag, first, dur, back=True):
    """The playlist lines for the LIVE_BACK seconds before segment [first]: YouTube keeps a live stream's
    older segments (numbered from its start, /sq/N/), so they are listed by number only (short addresses
    keep a playlist read every second small) and /api/p/live/q/ fills in the rest."""
    n = min(first, int(LIVE_BACK / max(0.5, float(dur)))) if vid and itag and back else 0
    out = []
    for sq in range(first - n, first):
        out += ["#EXTINF:%s," % dur, "%s/api/p/live/q/%s/%s/%d.ts" % (LIVE_ORIGIN, vid, itag, sq)]
    return first - n, out


def live_window(text, vid=None, itag=None, back=True):
    """YouTube's mweb live playlist lists only the newest 3 one-second segments, so the
    player can never sit more than ~3 s behind the edge and one slow segment stalls it.
    Older segments stay downloadable by changing /sq/N/ in the URL, so rebuild the
    playlist with LIVE_WINDOW segments ending at the newest one."""
    segs = [l for l in text.splitlines() if l.startswith("https://")]
    m = re.search(r"/sq/(\d+)/", segs[-1]) if segs else None
    if not m:
        return "\n".join(LIVE_BASE + base64.urlsafe_b64encode(l.encode()).decode().rstrip("=") + ".ts"
                         if l.startswith("https://") else l for l in text.splitlines()) + "\n"
    durs = re.findall(r"#EXTINF:([\d.]+)", text)
    dur = durs[-1] if durs else "1.0"
    last, tmpl = int(m.group(1)), segs[-1]
    first = max(0, last - LIVE_WINDOW + 1)
    start, older = live_back_lines(vid, itag, first, dur, back)
    out = ["#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-TARGETDURATION:%d" % max(1, round(float(dur))),
           "#EXT-X-MEDIA-SEQUENCE:%d" % start] + older
    for sq in range(first, last + 1):
        u = tmpl.replace("/sq/%d/" % last, "/sq/%d/" % sq, 1)
        out += ["#EXTINF:%s," % dur, LIVE_BASE + base64.urlsafe_b64encode(u.encode()).decode().rstrip("=") + ".ts"]
    return "\n".join(out) + "\n"


def live_segment_retry(u, code):
    """Re-fetch segment sq of (vid, itag) through the current playlist URL template."""
    m = re.search(r"/id/([\w-]{11})[^/]*/itag/(\d+)/.*?/sq/(\d+)/", u)
    if not m:
        return None
    vid, itag, sq = m.group(1), m.group(2), int(m.group(3))
    for attempt in range(3):
        try:
            e = live_entry(vid, force=(code == 403 and attempt == 0))
            text = YT.open(e["variants"][itag][1], timeout=15).read().decode()
            segs = [l for l in text.splitlines() if l.startswith("https://")]
            last = int(re.search(r"/sq/(\d+)/", segs[-1]).group(1))
            if sq > last:                      # not produced yet: wait for it
                time.sleep(min(3, sq - last))
                continue
            u2 = segs[-1].replace("/sq/%d/" % last, "/sq/%d/" % sq, 1)
            r = YT.open(urllib.request.Request(u2), timeout=30)
            log("live", f"segment {code} recovered {vid}/{itag}/sq{sq} try{attempt + 1}", every=0)
            return r
        except Exception as ex:
            code = getattr(ex, "code", code)
            time.sleep(1)
    log("live", f"segment {code} NOT recovered {vid}/{itag}/sq{sq}", every=0)
    return None


def live_entry(vid, force=False):
    # URLs are re-resolved every 10 min while watched, and at once on a 403.
    e = LIVE_CACHE.get(vid)
    if force or not e or time.time() - e["at"] > 1800:
        e2 = resolve_master(vid)
        e2["used"] = time.time()
        LIVE_CACHE[vid] = e = e2
        if not any(t.name == "live-" + vid for t in threading.enumerate()):
            threading.Thread(target=live_refresher, args=(vid,), name="live-" + vid, daemon=True).start()
    e["used"] = time.time()
    return e


def live_refresher(vid):
    while True:
        time.sleep(600)
        e = LIVE_CACHE.get(vid)
        if not e or time.time() - e["used"] > 120:
            LIVE_CACHE.pop(vid, None)
            return
        try:
            n = resolve_master(vid)
            n["used"] = e["used"]
            LIVE_CACHE[vid] = n
        except Exception as ex:
            log("live", f"re-resolve {vid} FAIL {repr(ex)[:120]}", every=0)
