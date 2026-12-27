"""YouTube's TV client, for videos the other clients call not available, and the solver for its locked links."""
import base64
import datetime
import json
import math
import os
import re
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

from ..core.base import PUBLIC, SABR, SERVER_DIR, STATE, YT, YTDLP, YT_PROXY, env
from ..streams.hls import _atrack
from ..core.logs_caches import log
from ..captions.ytdlp import get
from ..recommend.topics import BROWSER_UA, _dig, _txt
from .client import ENG_HL, ENG_POOL, ENG_REGION, ENG_VR, EngError, _first, it_call
from .text import _athumbs, _vthumbs, eng_ago, eng_cont, eng_count, eng_items, eng_text_html, html_escape
from .video import _sabr, age_gated, eng_player, eng_sabr, gv_remember, sabr_get, sabr_preferred

# ---- the TV client: what the others call "not available" (made for kids, some labels' music videos) ----
# A Samsung TV's YouTube still serves those, but its links come locked: each one's signature and its
# "n" parameter are challenges set by YouTube's player script. yt-dlp's EJS solver (server/ejs, run by
# deno or node, both in the image for yt-dlp) answers them. The script changes every week or two; its
# id is checked every six hours and a new one is read once (a second or two) and kept in STATE/ejs.
EJS_DIR = os.path.join(SERVER_DIR, "ejs")
TV_UA = "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/2.4.0 TV Safari/538.1"
ENG_TV = ({"clientName": "TVHTML5", "clientVersion": "5.20260707", "deviceMake": "Samsung", "deviceModel": "SmartTV",
           "osName": "Tizen", "osVersion": "2.4.0"}, 7, TV_UA)
_ejs = {"player": None, "sts": 0, "at": 0, "pre": None}
_ejs_lk = threading.Lock()


def _js_runtime():
    import shutil
    for c in (env("HT_JS", ""), "deno", "/usr/local/bin/deno", "/root/.deno/bin/deno", "node"):
        if c and shutil.which(c):
            return shutil.which(c)
    return None


def _ejs_run(mode, payload, pre):
    rt = _js_runtime()
    if not rt:
        raise RuntimeError("neither deno nor node is installed")
    script = os.path.join(EJS_DIR, "solve.js")
    deno = "deno" in os.path.basename(rt)
    cmd = ([rt, "run", "-q", "--allow-read", "--allow-write", "--no-prompt", script] if deno else [rt, script]) + [EJS_DIR, mode, pre]
    r = subprocess.run(cmd, input=payload, capture_output=True, text=True, timeout=90)
    if r.returncode != 0:
        raise RuntimeError("solver: " + ((r.stderr or "").strip().splitlines() or ["?"])[-1][:160])
    return r.stdout.strip()


def _ejs_ready():
    """the player script's signature timestamp, its preprocessed form on disk; None when there is none"""
    with _ejs_lk:
        now = time.time()
        if _ejs["player"] and now - _ejs["at"] < 6 * 3600:
            return _ejs["sts"]
        t0 = time.time()
        try:
            pid = re.search(r"player\\?/([0-9a-f]{8})", get("https://www.youtube.com/iframe_api").decode()).group(1)
        except Exception:
            return _ejs["sts"] if _ejs["player"] else None
        _ejs["at"] = now
        if pid == _ejs["player"]:
            return _ejs["sts"]
        d = os.path.join(STATE, "ejs")
        os.makedirs(d, exist_ok=True)
        # the TV player: since 2026-11 the main web player can't be solved outside a browser (yt-dlp too:
        # "a.addOnDisposeCallback is not a function"); the main one only when the TV one can't be read
        pre, stsf = os.path.join(d, pid + ".tv.pre.js"), os.path.join(d, pid + ".sts")
        try:
            if not (os.path.exists(pre) and os.path.exists(stsf)):
                js = sts = None
                for variant in ("tv-player-ias.vflset/tv-player-ias.js", "player_ias.vflset/en_US/base.js"):
                    try:
                        js = get("https://www.youtube.com/s/player/%s/%s" % (pid, variant), 30).decode()
                        # more than 5 digits ("tcl" player) is cut to the first 5, as yt-dlp does (#18126)
                        sts = re.search(r"signatureTimestamp[=:](\d+)", js).group(1)[:5]
                        if _ejs_run("load", js, pre) == "ok":
                            break
                    except Exception:
                        pass
                    js = None
                if js is None:
                    raise RuntimeError("the solver couldn't read player " + pid)
                with open(stsf, "w") as f:
                    f.write(sts)
                for old in os.listdir(d):          # keep only this player's files
                    if not old.startswith(pid):
                        try:
                            os.remove(os.path.join(d, old))
                        except OSError:
                            pass
            with open(stsf) as f:
                _ejs.update(player=pid, sts=int(f.read().strip()), pre=pre)
            log("engine", "player script %s ready (sts %s)" % (pid, _ejs["sts"]), t0, every=0)
        except Exception as ex:
            log("engine", "player script %s FAIL %s" % (pid, repr(ex)[:160]), t0, every=0)
            return _ejs["sts"] if _ejs["player"] else None
        return _ejs["sts"]


# YouTube Kids for Android serves only what YouTube Kids allows, but those with plain links (no solver,
# no start ad to wait out), up to 2160p: tried before the TV client.
KIDS_UA = "com.google.android.apps.youtube.kids/7.36.1 (Linux; U; Android 11) gzip"
ENG_KIDS = ({"clientName": "ANDROID_KIDS", "clientVersion": "7.36.1", "androidSdkVersion": 30,
             "osName": "Android", "osVersion": "11"}, 18, KIDS_UA)


def eng_kids(vid):
    """YouTube Kids' player answer when it has playable links, or None"""
    client, cid, ua = ENG_KIDS
    d = it_call("player", {"videoId": vid, "contentCheckOk": True, "racyCheckOk": True}, client, cid, ua, timeout=20)
    sd = d.get("streamingData") or {}
    if (d.get("playabilityStatus") or {}).get("status") == "OK" and any(f.get("url") for f in sd.get("adaptiveFormats") or []):
        return d
    return None


def eng_tv(vid):
    """the TV client's player answer with its links unlocked, or None"""
    sts = _ejs_ready()
    if not sts:
        return None
    client, cid, ua = ENG_TV
    d = it_call("player", {"videoId": vid, "contentCheckOk": True, "racyCheckOk": True,
                           "playbackContext": {"contentPlaybackContext": {"signatureTimestamp": sts}}}, client, cid, ua, timeout=20)
    answered = time.time()
    if (d.get("playabilityStatus") or {}).get("status") != "OK":
        return None
    sd = d.get("streamingData") or {}
    locked = []
    for f in (sd.get("adaptiveFormats") or []) + (sd.get("formats") or []):
        if f.get("url"):
            locked.append((f, f["url"], None, None))
            continue
        q = urllib.parse.parse_qs(f.get("signatureCipher") or f.get("cipher") or "")
        if q.get("url"):
            locked.append((f, q["url"][0], (q.get("sp") or ["signature"])[0], (q.get("s") or [None])[0]))
    ns = sorted({(urllib.parse.parse_qs(urllib.parse.urlsplit(b).query).get("n") or [None])[0] for _, b, _, _ in locked} - {None})
    sigs = sorted({x for _, _, _, x in locked if x})
    reqs = ([{"type": "n", "challenges": ns}] if ns else []) + ([{"type": "sig", "challenges": sigs}] if sigs else [])
    ans = {}
    if reqs:
        out = json.loads(_ejs_run("solve", json.dumps(reqs), _ejs["pre"]))
        for r, q in zip(out.get("responses") or [], reqs):
            for k, v in (r.get("data") or {}).items():
                ans[q["type"] + ":" + k] = v
    for f, base, sp, sig in locked:
        u = urllib.parse.urlsplit(base)
        qs = urllib.parse.parse_qsl(u.query, keep_blank_values=True)
        if sig:
            if "sig:" + sig not in ans:
                f.pop("url", None)
                continue
            qs.append((sp, ans["sig:" + sig]))
        if any(k == "n" and "n:" + v not in ans for k, v in qs):
            f.pop("url", None)
            continue
        f["url"] = urllib.parse.urlunsplit(u._replace(query=urllib.parse.urlencode([(k, ans["n:" + v] if k == "n" else v) for k, v in qs])))
        f.pop("signatureCipher", None)
        f.pop("cipher", None)
    if not any(f.get("url") for f in sd.get("adaptiveFormats") or []):
        return None
    # YouTube holds the links back behind the start ad it placed, about 0.8 of its skip offset
    wait = 0
    for p in d.get("adPlacements") or []:
        r = (p or {}).get("adPlacementRenderer") or {}
        if _dig(r, "config", "adPlacementConfig", "kind") == "AD_PLACEMENT_KIND_START":
            off = _dig(r, "renderer", "instreamVideoAdRenderer", "skipOffsetMilliseconds")
            wait = max(wait, min(8.0, int(off) * 0.8 / 1000 if off else 8.0))
    # ... but often opens sooner than that: ask for one byte until it answers instead of sleeping it all
    if wait > 0:
        probe = next((f["url"] for f in sd.get("adaptiveFormats") or [] if f.get("url")), None)
        while time.time() - answered < wait:
            if probe:
                try:
                    with YT.open(urllib.request.Request(probe + "&range=0-0", headers={"User-Agent": ua}), timeout=5):
                        break
                except Exception:
                    pass
            time.sleep(0.5)
    return d


def eng_age_ytdlp(vid):
    """an age-restricted video: yt-dlp's embedded-player client still gets the file with picture and sound together
    (360p) without signing in (#262). A player answer of that shape, or None (no yt-dlp, or it got nothing)"""
    import shutil
    yt = shutil.which(YTDLP) or (YTDLP if os.path.exists(YTDLP) else "")
    if not yt:
        return None
    out = subprocess.run([yt] + (["--proxy", "http://" + YT_PROXY] if YT_PROXY else []) + [
        "--extractor-args", "youtube:player_client=web_embedded", "--no-warnings", "-j", "https://www.youtube.com/watch?v=" + vid],
        capture_output=True, text=True, timeout=120, env={**os.environ, "PATH": os.environ.get("PATH", "") + ":/usr/local/bin"})
    try:
        info = json.loads(out.stdout)
    except ValueError:
        return None
    fs = [f for f in info.get("formats") or [] if (f.get("protocol") or "").startswith("http") and str(f.get("format_id", "")).isdigit()
          and f.get("vcodec") not in (None, "none") and f.get("acodec") not in (None, "none") and f.get("url")]
    if not fs:
        return None
    sd = {"formats": [{"itag": int(f["format_id"]), "url": f["url"], "quality": "medium", "qualityLabel": "%sp" % (f.get("height") or 360),
                       "mimeType": 'video/%s; codecs="%s, %s"' % (f.get("ext") or "mp4", f.get("vcodec"), f.get("acodec")),
                       "width": f.get("width"), "height": f.get("height"), "fps": f.get("fps") or 30, "bitrate": int((f.get("tbr") or 0) * 1000),
                       "contentLength": str(f.get("filesize") or ""), "audioQuality": "AUDIO_QUALITY_LOW"} for f in fs]}
    vd = {"videoId": vid, "title": info.get("title") or "", "author": info.get("channel") or info.get("uploader") or "",
          "channelId": info.get("channel_id") or "", "lengthSeconds": str(int(info.get("duration") or 0)),
          "viewCount": str(info.get("view_count") or 0), "shortDescription": info.get("description") or "", "keywords": info.get("tags") or []}
    return {"playabilityStatus": {"status": "OK"}, "streamingData": sd, "videoDetails": vd}


def eng_loudness(*answers):
    """how many dB louder than YouTube's target (-14 LKFS) the video is (negative: quieter), from the first
    player answer that says; None when none does. Players turn a loud one down by this much (loudness matching)."""
    for d in answers:
        ac = _dig(d or {}, "playerConfig", "audioConfig") or {}
        target = ac.get("loudnessTargetLkfs")
        target = target if isinstance(target, (int, float)) else -14
        for k in ("perceptualLoudnessDb", "trackAbsoluteLoudnessLkfs"):
            if isinstance(ac.get(k), (int, float)):
                return round(ac[k] - target, 2)
        if isinstance(ac.get("loudnessDb"), (int, float)):
            return round(ac["loudnessDb"], 2)
        for f in (d or {}).get("streamingData", {}).get("adaptiveFormats") or []:
            if str(f.get("mimeType", "")).startswith("audio") and isinstance(f.get("loudnessDb"), (int, float)):
                return round(f["loudnessDb"], 2)
    return None


def _fmt(f):
    """one streamingData format as Invidious lists it"""
    mime = f.get("mimeType") or ""
    m = re.match(r"(\w+)/(\w+)", mime)
    kind, cont = (m.group(1), m.group(2)) if m else ("", "")
    codecs = (re.search(r'codecs="([^"]+)"', mime) or [None, ""])[1]
    enc = {"avc1": "h264", "av01": "av1", "vp9": "vp9", "vp09": "vp9", "mp4a": "aac", "opus": "opus", "ac-3": "ac3", "ec-3": "eac3"}
    out = {"url": f["url"], "itag": str(f.get("itag")), "type": mime, "bitrate": str(f.get("bitrate") or 0),
           "clen": str(f.get("contentLength") or ""), "lmt": str(f.get("lastModified") or ""),
           "projectionType": f.get("projectionType") or "RECTANGULAR",
           "container": {"mp4": "m4a" if kind == "audio" else "mp4"}.get(cont, cont),
           "encoding": next((v for k, v in enc.items() if codecs.startswith(k)), codecs.split(".")[0])}
    if f.get("initRange") and f.get("indexRange"):
        out["init"] = "%s-%s" % (f["initRange"]["start"], f["initRange"]["end"])
        out["index"] = "%s-%s" % (f["indexRange"]["start"], f["indexRange"]["end"])
    if kind == "video":
        out.update(fps=f.get("fps") or 0, size="%sx%s" % (f.get("width"), f.get("height")),
                   resolution=f.get("qualityLabel") or "", qualityLabel=f.get("qualityLabel") or "")
        if f.get("colorInfo"):
            out["colorInfo"] = f["colorInfo"]
    else:
        out.update(audioQuality=f.get("audioQuality") or "", audioSampleRate=int(f.get("audioSampleRate") or 0),
                   audioChannels=int(f.get("audioChannels") or 2))
        t = f.get("audioTrack")
        if isinstance(t, dict):
            out["audioTrack"] = {"id": t.get("id") or "", "displayName": t.get("displayName") or "",
                                 "isDefault": bool(t.get("audioIsDefault"))}
    if f.get("quality") and kind == "video" and "audioQuality" in f:     # a muxed one (formatStreams)
        out["quality"] = f["quality"]
    # a SABR URL (/companion/sabr) has no readable drc=1 tag; a "voice boost" copy (isVb) is no more the plain sound
    if f.get("isDrc") is True or f.get("isVb") is True:
        out["isDrc"] = True
    return out


def _non_drc_first(fs):
    """the formats with a URL, without YouTube's "stable volume" (isDrc) and "voice boost" (isVb) copies, except one whose
    itag and audio track have no regular copy (some uploads have only DRC audio): hls.py and dash_mpd prefer the regular ones"""
    fs = [f for f in fs if f.get("url")]

    def key(f):     # the track from audioTrack, else from the xtags (lang=, acont=) of the URL or the format
        return f.get("itag"), _atrack(f)["id"]

    def copy(f):
        return f.get("isDrc") or f.get("isVb")
    plain = {key(f) for f in fs if not copy(f)}
    return [f for f in fs if not copy(f) or key(f) not in plain]


def _storyboards(spec, vid):
    """the seek-bar previews, from the player's storyboard spec"""
    parts = (spec or "").split("|")
    out = []
    for i, p in enumerate(parts[1:]):
        f = p.split("#")
        if len(f) < 8:
            continue
        try:
            w, h, count, cols, rows, interval = (int(x) for x in f[:6])
        except ValueError:
            continue
        url = parts[0].replace("$L", str(i)).replace("$N", f[6])
        url += ("&" if "?" in url else "?") + "sigh=" + urllib.parse.quote(f[7], safe="")
        out.append({"url": "/api/v1/storyboards/%s?width=%d&height=%d" % (vid, w, h), "templateUrl": url, "width": w, "height": h,
                    "count": count, "interval": interval, "storyboardWidth": cols, "storyboardHeight": rows,
                    "storyboardCount": max(1, math.ceil(count / max(1, cols * rows)))})
    return out


eng_caps = {}            # video -> (time, [caption tracks with YouTube's address])
eng_caps_lk = threading.Lock()


eng_futs = {}             # (video, hl, gl) -> (streams, details, watch page futures, when): shared by ?fast=1 and the full answer
eng_futs_lk = threading.Lock()


def eng_title(vd, primary):
    """the title as YouTube shows it in the asked language (hl): the watch page's (next) is in it, as in YouTube's
    lists; the player's (videoDetails) is the one the video was uploaded with, so it is only the fallback (#384)"""
    return _txt(primary.get("title")) or vd.get("title") or ""


def eng_video(vid, hl="", gl="", fast=False):
    """/api/v1/videos/<id>: the streams (a player client), the details (WEB's player) and the watch page (next), at once.
    fast: without waiting for the watch page (YouTube takes about half a second more for it): no related videos and
    subscriber count yet. The web player starts on that and asks for the full answer next, which then only waits
    for what is still on its way: the three requests to YouTube are made once for both."""
    from ..music.music import video_music
    from .replayed_dearrow import heat_cache, heat_from_next, heat_keep
    hl, gl = hl or ENG_HL or "en", gl or ENG_REGION
    t0 = time.time()
    with eng_futs_lk:
        now = time.time()
        for k in [k for k, f in eng_futs.items() if now - f[3] > 30]:
            del eng_futs[k]
        f = eng_futs.get((vid, hl, gl))
        if f:
            fp, fm, fn = f[:3]
        else:
            fp = None if SABR == "only" or sabr_preferred(vid) else ENG_POOL.submit(eng_player, vid)
            fm = ENG_POOL.submit(it_call, "player", {"videoId": vid, "contentCheckOk": True, "racyCheckOk": True}, None, 1, BROWSER_UA, hl, gl)
            fn = ENG_POOL.submit(it_call, "next", {"videoId": vid}, None, 1, BROWSER_UA, hl, gl)
            eng_futs[(vid, hl, gl)] = (fp, fm, fn, now)
    try:
        web = fm.result()
    except Exception:
        web = {}
    d, client = {}, None
    if fp is None:
        # SABR only: what YouTube's own web player plays; live streams and age-restricted videos as before
        wps = web.get("playabilityStatus") or {}
        live = (web.get("videoDetails") or {}).get("isLive") or "liveStreamability" in wps
        if not live and not age_gated(wps.get("reason")):
            sb = eng_sabr(vid, hl, gl)
            if sb:
                d, client = sb, "WEB_SABR"
        if not client:
            with eng_futs_lk:
                f = eng_futs.get((vid, hl, gl))
                fp = f[0] if f and f[0] else ENG_POOL.submit(eng_player, vid)
                if f and not f[0]:
                    eng_futs[(vid, hl, gl)] = (fp,) + f[1:]
    if not client:
        d, client = fp.result()
    meta = (web.get("microformat") or {}).get("playerMicroformatRenderer") or {}
    ps = d.get("playabilityStatus") or {}
    reason = ps.get("reason") or ""
    # "not available" to the token-free clients (made for kids, some labels): YouTube Kids for the ones
    # made for kids, the TV client (links unlocked) for the rest
    if not client and (ps.get("status") == "UNPLAYABLE" or ps.get("status") == "LOGIN_REQUIRED" and not age_gated(reason)):
        try:
            kids = eng_kids(vid)
        except Exception as ex:
            kids = None
            log("engine", "video %s KIDS FAIL %s" % (vid, repr(ex)[:120]), t0, every=0)
        if kids:
            d, client = kids, "ANDROID_KIDS"
    # nothing gave plain addresses (or SABR is asked for first): what YouTube's own web player gets
    if (not client and not age_gated(reason) and SABR != "only" and not sabr_preferred(vid)) or (SABR == "first" and client):
        sb = eng_sabr(vid, hl, gl)
        if sb:
            d, client = sb, "WEB_SABR"
    # the TV client last: its links wait behind the start ad it places (up to 8 s), SABR opens in 2 or 3
    if not client and (ps.get("status") == "UNPLAYABLE" or ps.get("status") == "LOGIN_REQUIRED" and not age_gated(reason)):
        try:
            tv = eng_tv(vid)
        except Exception as ex:
            tv = None
            log("engine", "video %s TV FAIL %s" % (vid, repr(ex)[:120]), t0, every=0)
        if tv:
            d, client = tv, "TVHTML5"
            if not d.get("videoDetails") and web.get("videoDetails"):
                d["videoDetails"] = web["videoDetails"]
    # age-restricted: what the embedded player gets (yt-dlp's web_embedded client), one 360p file
    if not client and age_gated(reason):
        try:
            age = eng_age_ytdlp(vid)
        except Exception as ex:
            age = None
            log("engine", "video %s AGE FAIL %s" % (vid, repr(ex)[:120]), t0, every=0)
        if age:
            d, client = age, "WEB_EMBEDDED"
            if web.get("videoDetails"):
                d["videoDetails"] = {**d["videoDetails"], **{k: v for k, v in web["videoDetails"].items() if v}}
    try:
        nx = {} if fast and not fn.done() else fn.result()
    except Exception:
        nx = {}
    if nx:
        # the heat line is in this answer too: kept for heat_page, so it needn't ask YouTube for it again
        try:
            heat_cache.put(vid, heat_from_next(nx), keep=heat_keep)
        except Exception:
            pass
    ps = d.get("playabilityStatus") or {}
    if not client:
        reason = ps.get("reason") or _txt(_first(ps.get("errorScreen") or {}, "reason")) or "This video is unavailable"
        log("engine", "video %s %s: %s" % (vid, ps.get("status"), reason[:80]), t0, every=0)
        raise EngError(reason, 403 if ps.get("status") == "LOGIN_REQUIRED" else 404 if ps.get("status") in ("ERROR", "UNPLAYABLE") else 500)
    vd, sd = d.get("videoDetails") or {}, d.get("streamingData") or {}
    watch = _dig(nx, "contents", "twoColumnWatchNextResults") or {}
    primary = _first(watch, "videoPrimaryInfoRenderer") or {}
    secondary = _first(watch, "videoSecondaryInfoRenderer") or {}
    owner = _first(watch, "videoOwnerRenderer") or {}
    # the exact upload time (WEB's details), else the date the watch page writes
    published = 0
    for k in ("publishDate", "uploadDate"):
        try:
            published = int(datetime.datetime.fromisoformat(str(meta.get(k)).replace("Z", "+00:00")).timestamp())
            break
        except Exception:
            pass
    rel_text = _txt(primary.get("relativeDateText")) or _txt(primary.get("dateText"))
    published = published or eng_ago(rel_text)
    likes = eng_count(str(meta.get("likeCount") or "")) if meta.get("likeCount") else None
    if likes is None:
        lb = _first(watch, "likeButtonViewModel") or {}
        likes = eng_count(_txt(_first(lb, "accessibilityText")) or _txt(_first(lb, "title")) or "") or 0
    views = int(vd.get("viewCount") or 0)
    if vd.get("isLive"):
        # the player counts every view since the stream began; the watch page has who is watching now (0: not known yet)
        views = eng_count(str(_dig(primary, "viewCount", "videoViewCountRenderer", "originalViewCount") or "")) or 0
    subs_text = _txt(owner.get("subscriberCountText"))
    caps = []
    cap_tracks = _dig(d, "captions", "playerCaptionsTracklistRenderer", "captionTracks") or []
    if not cap_tracks and client == "IOS_PRODUCER":
        web_tracks = _dig(web, "captions", "playerCaptionsTracklistRenderer", "captionTracks") or []
        if web_tracks or not web:
            vr = ENG_VR
            if vr:
                try:
                    vr_d = it_call("player", {"videoId": vid, "contentCheckOk": True, "racyCheckOk": True},
                                   vr[0], vr[1], vr[2], timeout=20)
                    cap_tracks = _dig(vr_d, "captions", "playerCaptionsTracklistRenderer", "captionTracks") or []
                except Exception as ex:
                    log("engine", "captions %s ANDROID_VR FAIL %s" % (vid, repr(ex)[:100]), t0, every=0)
            if not cap_tracks:
                cap_tracks = web_tracks
    for t in cap_tracks:
        if not isinstance(t, dict) or not t.get("baseUrl"):
            continue
        lang = t.get("languageCode") or ""
        label = _txt(t.get("name")) or lang
        if t.get("kind") == "asr" and "auto-generated" not in label:
            # YouTube's own mark in the viewer's language ("영어 (자동 생성됨)") gives way to the one looked for by name
            label = re.sub(r"\s*[(（][^()（）]*[)）]\s*$", "", label) + " (auto-generated)"
        caps.append({"label": label, "language_code": lang, "kind": t.get("kind") or "", "baseUrl": t["baseUrl"]})
    with eng_caps_lk:
        eng_caps[vid] = (time.time(), caps)
        if len(eng_caps) > 1000:
            for k in sorted(eng_caps, key=lambda k: eng_caps[k][0])[:200]:
                eng_caps.pop(k, None)
    adaptive = [_fmt(f) for f in _non_drc_first(sd.get("adaptiveFormats") or [])]
    muxed = [_fmt(f) for f in sd.get("formats") or [] if f.get("url")]
    if client != "WEB_SABR":
        gv_remember(vid, client, adaptive + muxed)
    related, lists, more = eng_related(_dig(watch, "secondaryResults", "secondaryResults") or {})
    desc = vd.get("shortDescription") or _txt(meta.get("description")) or ""
    author_id = vd.get("channelId") or ""
    out = {
        "type": "video", "title": eng_title(vd, primary), "videoId": vid, "aiMade": False,
        "videoThumbnails": _vthumbs(vid), "storyboards": _storyboards(_dig(d, "storyboards", "playerStoryboardSpecRenderer", "spec"), vid),
        "description": desc, "descriptionHtml": eng_text_html(secondary.get("attributedDescription")) or html_escape(desc),
        "published": published, "publishedText": rel_text,
        "keywords": vd.get("keywords") or [], "viewCount": views, "likeCount": likes, "dislikeCount": 0,
        "paid": False, "premium": False, "isFamilyFriendly": bool(meta.get("isFamilySafe", True)),
        "allowedRegions": meta.get("availableCountries") or [], "genre": meta.get("category") or "", "genreUrl": None,
        "author": vd.get("author") or _txt(owner.get("title")), "authorId": author_id, "authorUrl": "/channel/" + author_id,
        "authorVerified": "VERIFIED" in json.dumps(owner.get("badges") or []), "authorThumbnails": _athumbs(owner.get("thumbnail")),
        "subCountText": re.sub(r"(?i)\s*(subscribers?|구독자|명)\s*", "", subs_text).strip(),
        "lengthSeconds": int(vd.get("lengthSeconds") or 0), "allowRatings": bool(vd.get("allowRatings", True)), "rating": 0,
        "isListed": not meta.get("isUnlisted"), "liveNow": bool(vd.get("isLive")), "isPostLiveDvr": bool(vd.get("isPostLiveDvr")), "latencyClass": vd.get("latencyClass"),
        "loudnessDb": eng_loudness(d, web),
        "isUpcoming": bool(vd.get("isUpcoming")),
        "dashUrl": "%s/api/manifest/dash/id/%s" % (PUBLIC, vid),
        "adaptiveFormats": adaptive, "formatStreams": muxed,
        "captions": [{"label": c["label"], "language_code": c["language_code"],
                      "url": "/api/v1/captions/%s?label=%s" % (vid, urllib.parse.quote_plus(c["label"]))} for c in caps],
        "recommendedVideos": related[:20], "recommendedLists": lists,
        "client": client,
    }
    if more:
        out["relatedContinuation"] = more
    songs = video_music(nx)
    if songs:
        out["music"] = songs
    # the live chat (a live stream, or the replay of one that ended): /api/v1/chat with this token
    lc = _dig(watch, "conversationBar", "liveChatRenderer") or {}
    tok = _first((lc.get("continuations") or [{}])[0], "continuation")
    if isinstance(tok, str) and tok:
        out["chatToken"], out["chatReplay"] = tok, bool(lc.get("isReplay"))
    start = _dig(meta, "liveBroadcastDetails", "startTimestamp")
    if vd.get("isUpcoming") and start:
        try:
            out["premiereTimestamp"] = int(datetime.datetime.fromisoformat(start.replace("Z", "+00:00")).timestamp())
        except ValueError:
            pass
    log("engine", "video %s via %s, %d streams" % (vid, client, len(adaptive)), t0, every=300)
    return out


def eng_related(root):
    """a page of a video's related list: its videos; the mixes, albums and playlists among them, each with
    "index", how many of the page's videos come before it; and the token of the next page (or None)"""
    videos, lists = [], []
    for it in eng_items(root, lists=True):
        if it.get("type") == "video":
            videos.append(it)
        elif it.get("kind"):
            lists.append(dict(it, index=len(videos)))
    more = eng_cont(root)
    return videos, lists, more if more and _related_token(more) is not None else None


RELATED_DEEP = 200        # how far a related list goes (YouTube's pages hold 20)


def _related_token(tok, vid=None):
    """how many come before the page YouTube's related-list token asks for, or None when it is not one (of vid's list)
    or goes past RELATED_DEEP: a protobuf, field 1 that number, field 2 the video's id"""
    if not isinstance(tok, str) or not re.fullmatch(r"[\w%=-]{16,20000}", tok):
        return None
    try:
        t = urllib.parse.unquote(tok)
        raw = base64.urlsafe_b64decode(t + "=" * (-len(t) % 4))
    except ValueError:
        return None
    # (field 2 held the id alone until December 2026; now the player's settings come after it)
    m = re.match(rb"\x08([\x80-\xff]?[\x00-\x7f])\x12[\x80-\xff]?[\x00-\x7f]\x12\x0b([\w-]{11})", raw)
    if not m or vid and m.group(2) != vid.encode():
        return None
    n = sum((b & 0x7F) << 7 * i for i, b in enumerate(m.group(1)))
    return n if n <= RELATED_DEEP else None


def eng_related_more(vid, qs, hl, gl):
    """/api/v1/videos/<id>/related?continuation=: the next page of a video's related list, from the token its
    answer gave (relatedContinuation) or the page before this one (continuation)"""
    tok = qs.get("continuation") or ""
    if _related_token(tok, vid) is None:
        raise EngError("That isn't a page of this video's related list", 400)
    try:
        d = it_call("next", {"continuation": tok}, hl=hl, gl=gl)
    except EngError as e:
        if e.code == 404:                 # YouTube's 400: a token it doesn't know
            raise EngError("That isn't a page of this video's related list", 400)
        raise
    videos, lists, more = eng_related(d.get("onResponseReceivedEndpoints") or {})
    out = {"videoId": vid, "recommendedVideos": videos[:40], "recommendedLists": lists}
    if more:
        out["continuation"] = more
    return out


def eng_caption(vid, label="", lang="", tlang=""):
    """one caption track as WebVTT (label as /api/v1/videos lists it, or a language), optionally machine-translated by YouTube"""
    with eng_caps_lk:
        hit = eng_caps.get(vid)
    if not hit or time.time() - hit[0] > 3 * 3600:
        eng_video(vid)
        with eng_caps_lk:
            hit = eng_caps.get(vid)
    tracks = hit[1] if hit else []
    t = next((c for c in tracks if label and c["label"] == label), None) or \
        next((c for c in tracks if lang and c["language_code"] == lang and c["kind"] != "asr"), None) or \
        next((c for c in tracks if lang and c["language_code"].split("-")[0] == lang.split("-")[0]), None)
    if not t:
        raise EngError("No such caption track", 404)
    sp = urllib.parse.urlsplit(t["baseUrl"])
    qs = [(k, v) for k, v in urllib.parse.parse_qsl(sp.query, keep_blank_values=True)
          if k != "fmt" and not (tlang and k == "tlang")]
    qs.append(("fmt", "vtt"))
    if tlang:
        qs.append(("tlang", tlang))
    u = urllib.parse.urlunsplit(sp._replace(query=urllib.parse.urlencode(qs)))
    if re.search(r"[?&]exp=[^&]*xp[ev]", u) and _sabr["ok"]:
        # a web caption address that wants a token (a video only SABR plays): the SABR helper fetches it with one
        try:
            with sabr_get("/caption?" + urllib.parse.urlencode({"u": u, "v": vid}), timeout=40) as r:
                return r.read()
        except Exception as ex:
            raise EngError("No captions (%s)" % repr(ex)[:80], 502)
    req = urllib.request.Request(u, headers={"User-Agent": BROWSER_UA})
    try:
        return YT.open(req, timeout=30).read()
    except urllib.error.HTTPError as e:
        if not tlang:
            raise EngError("YouTube answered %d for the captions" % e.code, 502)
    # YouTube turns down its own translations (tlang) now (429): the track as it is, translated here
    plain = urllib.parse.urlunsplit(sp._replace(query=urllib.parse.urlencode([(k, v) for k, v in qs if k != "tlang"])))
    try:
        raw = YT.open(urllib.request.Request(plain, headers={"User-Agent": BROWSER_UA}), timeout=30).read()
    except urllib.error.HTTPError as e:
        raise EngError("YouTube answered %d for the captions" % e.code, 502)
    return translate_vtt(raw.decode("utf-8", "replace"), tlang).encode("utf-8")


_tr_cache = {}


def _gtx(text, to):
    """Google Translate's public page endpoint (no key): the text in [to], line breaks kept"""
    body = urllib.parse.urlencode({"q": text}).encode()
    req = urllib.request.Request("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&dt=t&tl=" + urllib.parse.quote(to),
                                 body, {"User-Agent": "Mozilla/5.0", "Content-Type": "application/x-www-form-urlencoded;charset=utf-8"})
    with urllib.request.urlopen(req, timeout=20) as r:
        j = json.loads(r.read().decode("utf-8"))
    return "".join((p[0] or "") for p in j[0] if p)


def translate_vtt(vtt, to):
    """a WebVTT track with each cue's words in [to]; a cue that can't be translated stays as it was"""
    key = (to, hash(vtt), len(vtt))
    if key in _tr_cache:
        return _tr_cache[key]
    lines = vtt.replace("\r\n", "\n").split("\n")
    spans, i = [], 0
    while i < len(lines):
        if "-->" in lines[i]:
            j = i + 1
            while j < len(lines) and lines[j].strip():
                j += 1
            if j > i + 1:
                spans.append((i + 1, j))
            i = j
        else:
            i += 1
    import html
    clean = lambda t: html.unescape(re.sub(r"<[^>]*>", "", t))
    texts = [" ".join(clean(lines[k]) for k in range(a, b)).strip() for a, b in spans]
    out = list(texts)
    start = 0
    while start < len(texts):
        end, size = start, 0
        while end < len(texts) and (end == start or size + len(texts[end]) + 1 <= 3500):
            size += len(texts[end]) + 1
            end += 1
        part = texts[start:end]
        try:
            got = _gtx("\n".join(t or "." for t in part), to).split("\n")
            if len(got) == len(part):
                for k, t in enumerate(part):
                    if t:
                        out[start + k] = got[k].strip()
        except Exception:
            pass
        start = end
    res, n, i = [], 0, 0
    while i < len(lines):
        if n < len(spans) and i == spans[n][0]:
            res.append(out[n]); i = spans[n][1]; n += 1
        else:
            res.append(lines[i]); i += 1
    text = "\n".join(res)
    if len(_tr_cache) > 20:
        _tr_cache.clear()
    _tr_cache[key] = text
    return text
