"""A fresh WARP address when YouTube refuses the current one."""
import json
import os
import re
import secrets
import subprocess
import threading
import time

from .base import WARP_ROTATE, YT, YT_PROXY, env
from .logs_caches import log

# ---------- self-healing egress: new WARP address when YouTube starts refusing ----------
# Sooner or later every uncached video fails with "Sign in to confirm you're not a bot /
# This helps protect our community" - YouTube has flagged the WARP exit address.
# A warp-cli disconnect/connect hands out a different one and playback comes straight
# back, so do that automatically and replay the request.
ROTATE_GAP = 45            # seconds between two rotations
ROTATE_BURST = (6, 1800)   # at most 6 rotations per 30 min, then pause and log
WARP_CTL = env("HT_WARP_CTL", "")
rot_lock, rot_hist = threading.Lock(), []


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
    """a box's worker whose WARP container isn't up (yet): it can't play anything"""
    return bool(WARP_CTL) and not os.path.exists(WARP_CTL)


def warp_order(what):
    """a box's worker (server/box.py): its WARP runs in a container of its own (deploy/warp-exit.sh), which takes
    orders through a pipe and writes the order's word down when it is done"""
    word = secrets.token_hex(4)
    try:
        with open(os.open(WARP_CTL, os.O_WRONLY | os.O_NONBLOCK), "w") as fh:     # (without a reader: an error, not a wait)
            fh.write("%s %s\n" % (what, word))
    except OSError as ex:                    # that container is just starting: it comes with an address of its own
        log("warp", "no answer from %s: %s" % (WARP_CTL, repr(ex)[:80]), every=60)
        return
    for _ in range(60):
        time.sleep(0.5)
        try:
            with open(WARP_CTL + ".done") as fh:
                if fh.read().strip() == word:
                    return
        except OSError:
            pass


def warp_rotate(why, started, gap=ROTATE_GAP):
    """Get a new WARP exit address. Requests that were already waiting when another
    thread rotated just retry instead of rotating again. Returns True if the caller
    should retry."""
    if not (WARP_ROTATE and YT_PROXY):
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
        log("warp", f"rotated {old} -> {new} ({why}) in {time.time() - now:.1f}s", every=0)
        return True
