"""A video: streams, details, related videos, and the SABR helper."""
import json
import os
import random
import re
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

from ..core.base import SABR, SABR_PORT, SERVER_DIR, STATE, WARP_ROTATE, YT, YT_FROM, YT_PROXY, YT_WAY, env
from ..streams.video_cache import vid_cache, vid_lk
from ..streams.hls import _qarg, hls_cache, hls_lk
from ..core.logs_caches import log
from ..core.warp import rot_hist, settled, warp_rotate, yt_blocked
from ..recommend.topics import BROWSER_UA
from .client import ENG_PLAYERS, EngError, eng_reroll, it_call, yt_region

# ---- a video: streams, details, related videos ----
# YouTube's "Sign in to confirm you're not a bot" for every client, even after a new address (#184): a burst of
# lookups right then (pre-loading, the app trying again) is what keeps the address flagged. So for a while after:
# no pre-loading, one pass through the clients instead of three, and a video just refused is answered from memory.
BOT_WALL = {"until": 0.0, "n": 0}
BOT_REFUSED = {}          # video id -> (when, the refusal)


def bot_walled():
    return time.time() < BOT_WALL["until"]


def eng_player(vid):
    """the first player answer with streams: each client in turn; all walled -> a new identity, then a new WARP address"""
    now = time.time()
    hit = BOT_REFUSED.get(vid)
    if hit and now - hit[0] < 90:
        return hit[1], None
    d, client = _eng_player(vid, 1 if bot_walled() else 3)
    if client:
        BOT_WALL.update(until=0.0, n=0)
        BOT_REFUSED.pop(vid, None)
    elif yt_blocked(d):
        wait = min(1800, 60 * 2 ** min(BOT_WALL["n"], 5))
        BOT_WALL.update(until=time.time() + wait, n=BOT_WALL["n"] + 1)
        if len(BOT_REFUSED) > 500:
            BOT_REFUSED.clear()
        BOT_REFUSED[vid] = (time.time(), d)
        log("player", "YouTube asks for a sign-in on every client: no pre-loading for %d s" % wait, every=60)
    return d, client


_GONE = re.compile(r"private|removed|terminated|does not exist|no longer available", re.I)


def video_gone(d):
    """the answer says the video is removed, private or not there (not a wall, not an age check)"""
    ps = d.get("playabilityStatus") or {}
    if ps.get("status") in (None, "OK") or yt_blocked(d):
        return False
    texts = [ps.get("reason") or ""] + [m for m in ps.get("messages") or [] if isinstance(m, str)]
    return ps.get("status") == "ERROR" or any(_GONE.search(t) for t in texts)


def _eng_player(vid, tries):
    t0, first = time.time(), None
    for attempt in range(tries):
        walled, refused = True, 0
        for client, cid, ua in ENG_PLAYERS:
            try:
                d = it_call("player", {"videoId": vid, "contentCheckOk": True, "racyCheckOk": True}, client, cid, ua, timeout=20)
            except EngError as e:
                if e.code == 404:
                    raise
                first = first or {"playabilityStatus": {"status": "ERROR", "reason": str(e)}}
                if e.refused:
                    refused += 1
                else:
                    walled = False
                continue
            ps, sd = d.get("playabilityStatus") or {}, d.get("streamingData") or {}
            # now and then the answer is for another video (yt-dlp checks this too): the next client is asked
            if ((d.get("videoDetails") or {}).get("videoId") or vid) != vid:
                log("player", "%s answered for %s instead of %s" % (client["clientName"], d["videoDetails"]["videoId"], vid), every=60)
                continue
            if ps.get("status") == "OK" and (any(f.get("url") for f in sd.get("adaptiveFormats") or []) or sd.get("hlsManifestUrl")):
                return d, client["clientName"]
            if video_gone(d):
                # removed, private or never there: every other client would say the same
                return d, None
            if not yt_blocked(d):
                walled = False
                if first is None or yt_blocked(first) or (first.get("playabilityStatus") or {}).get("status") == "OK":
                    first = d
            elif first is None:
                first = d
        if not walled:
            break
        # a 403 or 429 for every client: YouTube refuses the address itself (whole WARP ranges, 2026-12-22), which no
        # new identity changes
        if refused == len(ENG_PLAYERS):
            if attempt < 2 and warp_rotate("player refused", t0):
                continue
            break
        if attempt == 0 and eng_reroll():
            continue
        if attempt < 2 and warp_rotate("player LOGIN_REQUIRED", t0):
            continue
        break
    return first or {}, None


def address_refused():
    """does YouTube refuse this server's address? For a box's worker also when it answers, but its video servers
    don't give the video itself (some WARP ranges)"""
    client, cid, ua = ENG_PLAYERS[0]
    try:
        d = it_call("player", {"videoId": "jNQXAC9IVRw", "contentCheckOk": True, "racyCheckOk": True},
                    client, cid, ua, timeout=20)
        if yt_blocked(d):
            return True
        if YT_FROM:
            urls = [f["url"] for f in (d.get("streamingData") or {}).get("adaptiveFormats") or [] if f.get("url")]
            if not urls:
                return True
            with yt_open(urls[-1], {"User-Agent": ua, "Range": "bytes=0-65535"}, 20) as r:
                return not r.read()
    except EngError as e:
        return e.refused
    except urllib.error.HTTPError as e:
        return e.code == 403
    except OSError:
        return bool(YT_FROM)
    return False


def yt_open(url, headers, timeout):
    return YT.open(urllib.request.Request(url, headers=headers), timeout=timeout)


def warp_settle(tries=6):
    """at the start: an address YouTube refuses (some WARP ranges get 403 for every video) is changed before a viewer
    meets it. A box's worker that has none that works says so (warp_missing) and looks again later, and later each
    time, with one new address for each look: fifteen workers that each took six in a row (2026-12-30: ninety in twelve
    seconds, from one machine) were refused all the more. Not all of them at the same moment either"""
    if not (WARP_ROTATE and YT_WAY):
        return
    wait = 60
    if YT_FROM:
        tries = 1
    while True:
        while YT_FROM and not os.path.exists(YT_FROM):       # its tunnel isn't up yet
            time.sleep(1)
        bad = True
        for _ in range(tries):
            bad = address_refused()
            if not bad or not warp_rotate("refused at the start", time.time(), gap=0):
                break
        if not bad or not YT_FROM:
            if not YT_FROM:
                del rot_hist[:]      # these don't count against the ones a viewer's video may need
            settled["ok"] = True
            return
        settled["ok"] = False
        time.sleep(wait * random.uniform(0.7, 1.5))
        wait = min(1800, wait * 2)


_doubt = {"at": 0.0, "lk": threading.Lock()}


def warp_doubt():
    """a video didn't come: is it the address? A box's worker looks (at most every 5 min) and says so if it is"""
    if not (YT_FROM and WARP_ROTATE and settled["ok"]):
        return
    with _doubt["lk"]:
        if time.time() - _doubt["at"] < 300:
            return
        _doubt["at"] = time.time()

    def look():
        if address_refused():
            settled["ok"] = False
            log("warp", "no video comes over this address: no viewers until one does", every=0)
            warp_settle()
    threading.Thread(target=look, name="warp-doubt", daemon=True).start()


# ---- SABR: what YouTube's own web player gets ----
# When no client above gives plain stream addresses (or with HT_SABR=first), the helper server/sabr/sabr.mjs
# reads the watch page, makes a web proof-of-origin token (BotGuard in JSDOM, no account) and speaks SABR;
# each format is then a file on this server, /companion/sabr?v=&itag=, with byte ranges like any other.
SABR_DIR = os.path.join(SERVER_DIR, "sabr")
SABR_BOX_WAIT = 12
SABR_BOX = env("HT_SABR_BOX", "")      # server/box.py: where this worker asks for its thread of the shared helper
_sabr = {"proc": None, "ok": False, "fails": 0}


def _deno():
    import shutil
    for c in (env("HT_DENO", ""), "deno", "/usr/local/bin/deno", "/root/.deno/bin/deno", os.path.expanduser("~/.deno/bin/deno")):
        if c and shutil.which(c):
            return shutil.which(c)
    return None


def sabr_loop():
    """keeps the SABR helper running (deno with the npm packages it names, cached under STATE/deno)"""
    import subprocess
    rt = _deno()
    misses = 0
    if SABR != "0" and SABR_BOX:     # one deno for every worker of this machine, looked after by server/box.py
        while True:
            try:
                with urllib.request.urlopen(SABR_BOX.split("/start")[0] + "/health", timeout=10):
                    _sabr["ok"] = True
            except Exception:
                misses += 1
                _sabr["ok"] = _sabr["ok"] and misses < 3     # (it may just be beginning again: sabr_get waits for it)
            else:
                misses = 0
            time.sleep(30 if _sabr["ok"] and not misses else 2)
    if SABR == "0" or not rt:
        log("sabr", "off" if SABR == "0" else "no deno: SABR off", every=0)
        return
    e = dict(os.environ, HT_SABR_PORT=str(SABR_PORT), HT_SABR_DIR=os.path.join(STATE, "sabr"),
             DENO_DIR=env("DENO_DIR", os.path.join(STATE, "deno")), DENO_NO_UPDATE_CHECK="1", NO_COLOR="1")
    if YT_PROXY:
        px = YT_PROXY if "://" in YT_PROXY else "http://" + YT_PROXY
        e.update(HTTPS_PROXY=px, HTTP_PROXY=px, NO_PROXY=",".join(["127.0.0.1", "localhost"] + re.findall(r"//([^:/,]+)", env("HT_SABR_MINTER", ""))))
    from ..core.workers import WORKER_ID
    if WORKER_ID:                    # a viewer who has left leaves nothing behind for long
        e.setdefault("HT_SABR_IDLE_SEC", "120")
    # glibc gives what is freed back to the system, not only to the next video
    e.setdefault("MALLOC_ARENA_MAX", "2")
    e.setdefault("MALLOC_TRIM_THRESHOLD_", "131072")
    # one that borrows its tokens has no heavy JavaScript: 70 MB instead of 220
    small = ["--v8-flags=--expose-gc" + (",--optimize-for-size,--max-semi-space-size=2" if env("HT_SABR_MINTER", "") else "")]
    # deno reads every script once and notes in DENO_DIR what it found, also in the 9 MB library that only a token maker
    # loads. The helper doing that itself held 150 MB more for as long as it ran: a deno that ends does it first
    try:
        subprocess.run([rt, "cache", "--quiet", "--no-lock"] + [os.path.join(SABR_DIR, f) for f in ("sabr.mjs", "bgproc.mjs")],
                       env=e, timeout=300, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    except Exception as ex:
        log("sabr", "deno cache FAIL " + repr(ex)[:120], every=0)
    while True:
        t0 = time.time()
        try:
            proc = subprocess.Popen([rt, "run", "--allow-all", "--quiet", "--no-lock", *small, os.path.join(SABR_DIR, "sabr.mjs")], env=e,
                                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace")
            _sabr["proc"] = proc
            for line in proc.stdout:
                line = line.rstrip()
                if line.startswith("[sabr]"):
                    _sabr["ok"] = True
                    log("sabr", line[7:][:200], every=0)
                elif line and "libEGL" not in line and "TU:" not in line:
                    log("sabr", "| " + line[:200], every=60)
            proc.wait()
        except Exception as ex:
            log("sabr", "start FAIL " + repr(ex)[:120], every=0)
        _sabr["ok"] = False
        # a helper that keeps dying: wait longer before the next start (up to 10 minutes)
        _sabr["fails"] = 0 if time.time() - t0 > 600 else _sabr["fails"] + 1
        time.sleep(min(600, 5 * 2 ** min(_sabr["fails"], 7)))


def sabr_live_first(vid):
    """HT_SABR_LIVE=first: live streams over SABR before the usual HLS (for trying it)"""
    return SABR != "0" and env("HT_SABR_LIVE", "") == "first"


def sabr_port():
    """where the helper listens. On a box: this worker's thread there, begun now unless it runs already; it says on which port"""
    if not SABR_BOX:
        return SABR_PORT
    with urllib.request.urlopen(SABR_BOX, timeout=50) as r:
        return int(r.read())


def sabr_get(path, rng=None, timeout=60):
    h = {"Range": rng} if rng else {}
    until = time.time() + (SABR_BOX_WAIT if SABR_BOX else 0)
    while True:
        try:
            return urllib.request.urlopen(urllib.request.Request("http://127.0.0.1:%d%s" % (sabr_port(), path), headers=h), timeout=timeout)
        except urllib.error.HTTPError:
            raise
        except OSError as ex:
            # nobody there: the thread was just ending because nobody had watched, or its deno begins again (a few seconds)
            if time.time() > until or not isinstance(getattr(ex, "reason", ex), ConnectionError):
                raise
            time.sleep(0.3)


def warp_sorry():
    """True when YouTube's watch page answers with Google's "sorry" check"""
    try:
        with YT.open(urllib.request.Request("https://www.youtube.com/watch?v=jNQXAC9IVRw", headers={"User-Agent": BROWSER_UA}), timeout=10) as r:
            return "google.com/sorry" in r.geturl()
    except urllib.error.HTTPError as ex:
        return "google.com/sorry" in (ex.geturl() or "") or ex.code == 429
    except Exception:
        return False


_AGE_RE = re.compile(r"\bage\b", re.I)


def age_gated(reason):
    """YouTube's age gate ("Sign in to confirm your age", "age-restricted"), not just any reason with "age" in a
    word ("page", "message", "usage")"""
    return bool(_AGE_RE.search(reason or ""))


# videos whose plain (VISIONOS, ...) streams YouTube cut off part way (a 403 past the start of the file): SABR for
# them for a while, whatever HT_SABR says. The stream addresses' id= is how a 403 is traced back to its video.
SABR_PREFER_TTL = 6 * 3600
_sabr_prefer = {}      # video id -> until
_gv_ids = {}           # googlevideo id= -> (video id, client, ts)
_gv_lk = threading.Lock()


def gv_remember(vid, client, formats):
    with _gv_lk:
        now = time.time()
        for f in formats:
            gid = _qarg(f.get("url"), "id")
            if gid:
                _gv_ids[gid] = (vid, client, now)
        if len(_gv_ids) > 4000:
            for k in sorted(_gv_ids, key=lambda k: _gv_ids[k][2])[:1000]:
                del _gv_ids[k]


def sabr_preferred(vid):
    with _gv_lk:
        until = _sabr_prefer.get(vid)
        if until and until < time.time():
            del _sabr_prefer[vid]
            until = None
    return bool(until)


def gv_cut_off(url, rng):
    """a plain stream answered 403 past its start: SABR for that video from now on (for a while), and its cached
    answer dropped, so the player's reload (it reopens once at the same time on a 403) gets SABR addresses"""
    from .tv_client import eng_futs, eng_futs_lk
    m = re.match(r"bytes=(\d+)", rng or "")
    if SABR == "0" or not m or int(m.group(1)) == 0:
        return None          # the whole stream refused: an expired or wrong-address URL, which a reload fixes as it is
    gid = _qarg(url, "id")
    # an address past its expire= time (a video left paused for hours) is refused anywhere in the file, and that
    # is no cut-off (#513): its cached answer is still dropped, so the reload gets fresh plain addresses
    try:
        expired = 0 < int(_qarg(url, "expire") or 0) <= time.time() + 30
    except ValueError:
        expired = False
    with _gv_lk:
        hit = _gv_ids.get(gid)
        if not hit or hit[1] == "WEB_SABR":
            return None
        vid = hit[0]
        fresh = not expired and vid not in _sabr_prefer
        if not expired:
            _sabr_prefer[vid] = time.time() + SABR_PREFER_TTL
        if len(_sabr_prefer) > 2000:
            for k in sorted(_sabr_prefer, key=_sabr_prefer.get)[:500]:
                del _sabr_prefer[k]
    with vid_lk:
        for k in [k for k in vid_cache if k.split("?")[0] == "/api/v1/videos/" + vid]:
            vid_cache.pop(k, None)
    with hls_lk:
        for k in [k for k in hls_cache if k[0] == vid]:
            hls_cache.pop(k, None)
    with eng_futs_lk:
        for k in [k for k in eng_futs if k[0] == vid]:
            eng_futs.pop(k, None)
    if expired:
        log("engine", "video %s: %s address expired, fresh addresses on reload" % (vid, hit[1]), every=0)
    elif fresh:
        log("engine", "video %s: %s stream cut off at %s, SABR from now on" % (vid, hit[1], m.group(1)), every=0)
        # the cut-off came with the visitor identity (2026-12-13: a short one in one of YouTube's trials, fexp 52227522;
        # a fresh one from the home page streams whole): a new identity for the next videos (at most twice in 6 h)
        threading.Thread(target=eng_reroll, daemon=True).start()
    return vid


def _sabr_rotate(why, started):
    try:
        return bool(warp_rotate(why, started))
    except Exception as ex:
        log("warp", "rotate FAIL (%s): %s" % (why, repr(ex)[:120]), started, every=0)
        return False


def eng_sabr(vid, hl="", gl="", retry=False):
    """the watch page's player answer with its formats at /companion/sabr, or None"""
    if SABR == "0":
        return None
    if not _sabr["ok"]:
        # the helper is still starting (a minute after a restart, while deno fetches its packages): wait a little
        # for it when SABR is all this video gets
        for _ in range(30 if SABR == "only" or sabr_preferred(vid) else 0):
            time.sleep(0.5)
            if _sabr["ok"]:
                break
        else:
            log("engine", "video %s SABR not ready yet" % vid, every=60)
            return None
    t0 = time.time()
    q = {"v": vid, "hl": hl or "en", "gl": yt_region(gl)}
    if retry:
        q["fresh"] = "1"
    try:
        with sabr_get("/prepare?" + urllib.parse.urlencode(q), timeout=40) as r:
            d = json.loads(r.read())
    except Exception as ex:
        log("engine", "video %s SABR FAIL %s" % (vid, repr(ex)[:120]), t0, every=0)
        # Google's "sorry" check in place of the watch page: the address is flagged
        if isinstance(ex, urllib.error.HTTPError) and ex.code == 502 and not retry and warp_sorry() and _sabr_rotate("watch page sorry", t0):
            return eng_sabr(vid, hl, gl, retry=True)
        return None
    ps = d.get("playabilityStatus") or {}
    if ps.get("status") != "OK" or not (d.get("streamingData") or {}).get("adaptiveFormats"):
        log("engine", "video %s SABR %s: %s" % (vid, ps.get("status") or "no formats", (ps.get("reason") or "")[:80]), t0, every=0)
        if not retry and yt_blocked(d) and _sabr_rotate("SABR LOGIN_REQUIRED", t0):
            return eng_sabr(vid, hl, gl, retry=True)
        return None
    return d
