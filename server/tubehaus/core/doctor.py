"""The self-check: tubehaus_server.py --doctor."""
import os
import re
import urllib.error
import urllib.request

from .base import STATE, WHISPER_BIN, WHISPER_MODEL, YT, YTDLP, YT_FROM, YT_PROXY, YT_WAY, env, whisper_needs_base
from ..youtube.tv_client import eng_video
from ..youtube.search_channels import eng_search
from ..streams.googlevideo import gv_open

# ---------- self-check: `python3 tubehaus_server.py --doctor` / GET /api/p/health ----------
def doctor():
    """Check every piece TubeHaus depends on and print one line each. Returns the
    number of failed required checks (the exit code), so it can run in scripts."""
    import shutil
    fails = 0

    def line(ok, name, detail, required=True):
        nonlocal fails
        mark = "ok  " if ok else ("FAIL" if required else "warn")
        if not ok and required:
            fails += 1
        print(f"[{mark}] {name:<22} {detail}")

    def get(url, opener=None, timeout=10):
        return (opener or urllib.request.build_opener()).open(url, timeout=timeout).read()

    # 1. WARP, a custom proxy, or a direct connection
    if YT_WAY:
        name = YT_FROM or YT_PROXY
        warp_expected = env("HT_WARP", "1") != "0"
        proxy_name = "WARP proxy" if warp_expected else "HTTP proxy"
        route = "via WARP" if warp_expected else "via HTTP proxy"
        try:
            t = get("https://www.cloudflare.com/cdn-cgi/trace", YT).decode()
            warp = re.search(r"^warp=(\w+)$", t, re.M)
            ip = re.search(r"^ip=(.+)$", t, re.M)
            trace_detail = f"{name} -> ip={ip.group(1) if ip else '?'}"
            if warp_expected:
                warp_status = warp.group(1) if warp else "?"
                line(warp_status in ("on", "plus"), proxy_name, f"{trace_detail} warp={warp_status}")
            else:
                line(True, proxy_name, trace_detail)
        except Exception as ex:
            line(False, proxy_name, f"{name} unreachable ({type(ex).__name__}: {str(ex)[:80]})")
    else:
        route = "direct"
        line(True, "WARP proxy", "disabled (HT_YT_PROXY empty): YouTube is reached directly", required=False)

    # 2. YouTube itself, through the same path
    try:
        get("https://www.youtube.com/generate_204", YT)
        line(True, "YouTube reachable", route)
    except urllib.error.HTTPError as ex:
        line(ex.code == 204, "YouTube reachable", f"HTTP {ex.code}")
    except Exception as ex:
        line(False, "YouTube reachable", f"{type(ex).__name__}: {str(ex)[:80]}")

    # 3. the built-in engine: a search, then a real video with its streams
    try:
        found = eng_search({"q": "me at the zoo", "type": "video"}, "en", "US")
        line(bool(found), "Search", f"{len(found)} results" if found else "no results")
    except Exception as ex:
        line(False, "Search", f"{type(ex).__name__}: {str(ex)[:80]}")
    try:
        d = eng_video("jNQXAC9IVRw")
        n = len(d.get("adaptiveFormats") or [])
        line(n > 0, "Video lookup", f"'{d.get('title', '?')}' -> {n} streams via {d.get('client')}" if n else "no streams")
        if n:
            a = next(f for f in d["adaptiveFormats"] if f["type"].startswith("audio/"))
            got = len(gv_open(a["url"], "bytes=0-9999", 20).read())
            line(got == 10000, "Stream download", f"{got} of 10000 bytes")
    except Exception as ex:
        line(False, "Video lookup", f"{type(ex).__name__}: {str(ex)[:80]}")

    # 5. optional tools
    yt = shutil.which(YTDLP) or (YTDLP if os.path.exists(YTDLP) else "")
    line(bool(yt), "yt-dlp (live streams)", yt or f"not found ({YTDLP})", required=False)
    ff = shutil.which("ffmpeg")
    line(bool(ff), "ffmpeg (HD downloads)", ff or "not found", required=False)
    wok = bool(WHISPER_BIN and WHISPER_MODEL and os.path.exists(WHISPER_BIN) and os.path.exists(WHISPER_MODEL))
    # a whisper-cli built for AVX2 on a processor without it dies at once on every caption piece (#479)
    needs_base = wok and not WHISPER_BIN.endswith("-base") and whisper_needs_base()
    line(wok and not needs_base, "whisper (live captions)",
         "missing one or more of AVX, AVX2, FMA, F16C, BMI2; " + WHISPER_BIN + " may not run on it (build whisper.cpp here, or use an image with whisper-cli-base)" if needs_base
         else f"{WHISPER_BIN} + {os.path.basename(WHISPER_MODEL)}" if wok else
         "not configured (HT_WHISPER_BIN / HT_WHISPER_MODEL)", required=False)

    # 6. state directory
    try:
        os.makedirs(STATE, exist_ok=True)
        probe = os.path.join(STATE, ".doctor")
        open(probe, "w").close()
        os.remove(probe)
        line(True, "State directory", os.path.abspath(STATE))
    except Exception as ex:
        line(False, "State directory", f"{STATE} not writable ({ex})")

    print("\nAll required checks passed." if not fails else f"\n{fails} required check(s) failed.")
    return fails
