"""A fresh WARP address when YouTube refuses the current one."""
import json
import os
import re
import subprocess
import threading
import time
import urllib.request

from .base import STATE, WARP_ROTATE, YT, YT_FROM, YT_PROXY, YT_WAY, env
from .logs_caches import log

# ---------- self-healing egress: new WARP address when YouTube starts refusing ----------
# Sooner or later every uncached video fails with "Sign in to confirm you're not a bot /
# This helps protect our community" - YouTube has flagged the WARP exit address.
# A warp-cli disconnect/connect hands out a different one and playback comes straight
# back, so do that automatically and replay the request.
ROTATE_GAP = 45            # seconds between two rotations
ROTATE_BURST = (6, 1800)   # at most 6 rotations per 30 min, then pause and log
WARP_CTL = env("HT_WARP_CTL", "")          # a box's worker: where server/ways.py takes orders for its tunnel (http://...?x=<n>)
rot_lock, rot_hist = threading.Lock(), []
# a box's worker begins anew each time its viewers have left: what it changed before that counts on, or each beginning
# would allow six more
_ROT_FILE = os.path.join(STATE, "rotated.json") if YT_FROM else ""
try:
    with open(_ROT_FILE) as _fh:
        rot_hist += [float(t) for t in json.load(_fh)][-20:]
except (OSError, ValueError, TypeError):
    pass
# a box's worker: False while videos don't come over its address (warp_settle); the main server then sends nobody
settled = {"ok": not (YT_FROM and WARP_ROTATE)}


def warp_ip():
    try:
        t = YT.open("https://www.cloudflare.com/cdn-cgi/trace", timeout=8).read().decode()
        return re.search(r"^ip=(.+)$", t, re.M).group(1)
    except Exception:
        return "?"


def yt_blocked(d=None, body=b""):
    """True when YouTube refused us as a bot rather than refusing the video."""
    if d is not None:
        ps = d.get("playabilityStatus") or {}
        text = json.dumps(ps, ensure_ascii=False).lower()
        return ps.get("status") == "LOGIN_REQUIRED" and ("bot" in text or "protect our community" in text or not ps.get("reason")) \
            or "protect our community" in text
    return b"protect our community" in body or b"confirm you\xe2\x80\x99re not a bot" in body or b"not a bot" in body


def yt_sorry(body):
    """True for Google's "Sorry..." page (unusual traffic from this address) where YouTube's answer should be:
    the WARP address is flagged. Search and browse get it as a 403 while playback can still work."""
    b = (body or b"")[:4000].lower()
    return b"<title>sorry...</title>" in b or b"google.com/sorry" in b or b"unusual traffic from your computer" in b


def warp_missing():
    """a box's worker whose tunnel isn't up, or over whose address no video comes: it can't play anything"""
    return bool(YT_FROM) and not (settled["ok"] and os.path.exists(YT_FROM))


def warp_order(what):
    """a box's worker: its tunnel anew ("again": another way in to Cloudflare, "new": a new registration). Over when it is
    done; what came of it shows in warp_ip()"""
    try:
        with urllib.request.urlopen(WARP_CTL.replace("/?", "/%s?" % what), timeout=90) as r:
            r.read()
    except OSError as ex:                    # (503: it doesn't work just now; ways.py goes on trying by itself)
        log("warp", "%s: %s" % (what, repr(ex)[:80]), every=60)


def warp_rotate(why, started, gap=ROTATE_GAP):
    """Get a new WARP exit address. Requests that were already waiting when another
    thread rotated just retry instead of rotating again. Returns True if the caller
    should retry."""
    if not (WARP_ROTATE and YT_WAY):
        return False
    with rot_lock:
        now = time.time()
        if rot_hist and rot_hist[-1] > started:
            return True                              # someone rotated while we waited
        if rot_hist and now - rot_hist[-1] < gap:
            return False
        recent = [t for t in rot_hist if now - t < ROTATE_BURST[1]]
        if len(recent) >= ROTATE_BURST[0]:
            log("warp", f"rotate skipped: {len(recent)} in 30 min ({why})", every=600)
            return False
        old = warp_ip()
        cli = lambda *a: subprocess.run(["warp-cli", "--accept-tos", *a], capture_output=True, timeout=30)

        def wait():
            # until traffic flows again (in a container the status line can stay at
            # "Validating proxy configuration" while the proxy already works)
            for _ in range(40):
                time.sleep(1)
                ip = warp_ip()
                if ip != "?":
                    return ip
            return "?"
        if WARP_CTL:
            warp_order("again")
        else:
            cli("disconnect")
            time.sleep(1)
            cli("connect")
        new = wait()
        # a reconnect often keeps the same address: a new registration is a new one
        if new in (old, "?"):
            if WARP_CTL:
                warp_order("new")
            else:
                port = YT_PROXY.rsplit(":", 1)[-1]
                cli("registration", "delete")
                cli("registration", "new")
                cli("mode", "proxy")
                cli("proxy", "port", port)
                cli("connect")
            new = wait()
        rot_hist.append(time.time())
        del rot_hist[:-20]
        if _ROT_FILE:
            try:
                with open(_ROT_FILE, "w") as fh:
                    json.dump(rot_hist, fh)
            except OSError:
                pass
        log("warp", f"rotated {old} -> {new} ({why}) in {time.time() - now:.1f}s", every=0)
        return True
