"""Usage counts, and what a public instance's visitors may ask for and how often."""
import hmac
import re
import secrets
import threading
import time
import urllib.parse

from . import base
from ..accounts import oidc
from .base import STATE, VERSION, WARP_ROTATE, YT_PROXY
from .logs_caches import log
from ..captions.ytdlp import jload, jsave
from .warp import rot_hist, warp_missing
from ..library.library import MUSIC_LISTS, guest, own_lib, yt_feed
from ..library.import_export import UCID
from ..youtube.replayed_dearrow import yt_feed_one
from ..library.feed import live_forget, live_gens, with_live, yt_feed_lives
from ..captions.live import LIVECC_ENGINES
from ..accounts.accounts import USERS
from ..accounts.server_settings import setup

# ---------- usage counts (public instances only) ----------
# How many people visit and watch, per hour, so the operator can see how the instance is used.
# Only numbers are kept: no addresses, accounts or videos. People are told apart within an hour
# by a hash with a key that exists only in memory, so the counts can't be tied to anyone later.
STATS = f"{STATE}/stats.json"
STATS_DAYS = 60
stats_lk = threading.Lock()
stats = {}                                    # "2026-10-24T11" (UTC) -> {"visitors": 3, "plays": 5, ...}
stats_seen = {"hour": "", "visitors": set(), "watchers": set()}
STATS_KEY = secrets.token_bytes(16)


def stat(kind, ip=""):
    """Count one event: visitors and watchers once per person an hour; plays, signups and logins each time."""
    if not base.PUBLIC_MODE:
        return
    hour = time.strftime("%Y-%m-%dT%H", time.gmtime())
    with stats_lk:
        if stats_seen["hour"] != hour:
            stats_seen.update(hour=hour, visitors=set(), watchers=set())
        if kind in ("visitors", "watchers"):
            h = hmac.new(STATS_KEY, ip.encode(), "sha256").digest()[:8]
            if h in stats_seen[kind]:
                return
            stats_seen[kind].add(h)
        row = stats.setdefault(hour, {})
        row[kind] = row.get(kind, 0) + 1


def stats_loop():
    """Keeps the counts on disk every five minutes, the last STATS_DAYS days of them."""
    if not base.PUBLIC_MODE:
        return
    with stats_lk:
        for h, row in jload(STATS, {}).items():
            if isinstance(row, dict):
                stats.setdefault(h, {}).update({k: v for k, v in row.items() if k not in stats.get(h, {})})
    while True:
        time.sleep(300)
        cut = time.strftime("%Y-%m-%dT%H", time.gmtime(time.time() - STATS_DAYS * 86400))
        with stats_lk:
            for h in [h for h in stats if h < cut]:
                del stats[h]
            snap = {h: dict(r) for h, r in sorted(stats.items())}
        try:
            jsave(STATS, snap)
        except Exception as ex:
            log("stats", "save FAIL %s" % repr(ex)[:80])


admin_fails = {}                              # ip -> times of wrong admin keys (last 10 minutes)


def admin_stats():
    """Everything the usage page shows: live numbers, the hourly counts and sign-ups per day."""
    now = time.time()
    with stats_lk:
        hours = {h: dict(r) for h, r in stats.items()}
    with load_lk:
        watching = len([1 for t in viewers.values() if now - t < 180])
    users = jload(USERS, {}) if base.ACCOUNTS else {}
    by_day = {}
    for u in users.values():
        c = u.get("created") if isinstance(u, dict) else None
        if c:
            d = time.strftime("%Y-%m-%d", time.gmtime(c))
            by_day[d] = by_day.get(d, 0) + 1
    return {"now": int(now), "watching": watching, "max_viewers": base.MAX_VIEWERS or None,
            "accounts": len(users), "signups_by_day": by_day, "hours": hours}


def health():
    from .workers import EGRESS_HARD, WORKER_ID, cpu_load, egress_state, stream_choices
    now = time.time()
    return {"ok": not warp_missing(), "worker": WORKER_ID or None, "warp_proxy": bool(YT_PROXY), "warp_rotate": WARP_ROTATE,
            "warp_rotations_30min": len([t for t in rot_hist if now - t < 1800]),
            "live_captions": bool(LIVECC_ENGINES), "live_caption_engines": list(LIVECC_ENGINES), "public": base.PUBLIC_MODE,
            "max_height": base.MAX_HEIGHT or None, "viewers": len([1 for t in list(viewers.values()) if now - t < 180]),
            "max_viewers": base.MAX_VIEWERS or None, "accounts": base.ACCOUNTS, "name": base.NAME or None, "logo": base.LOGO or None, "links": base.LINKS, "defaults": base.CLIENT_DEFAULTS or None,
            "sso": oidc.OIDC_NAME if oidc.OIDC else None, "app_sign_in": base.ACCOUNTS, "guests": base.GUESTS, "invite_only": base.INVITE_ONLY,
            "keep_on_server": not base.PUBLIC_MODE, "library_on_server": base.PUBLIC_MODE and base.ACCOUNTS, "version": VERSION, "music_likes_max": MUSIC_LISTS["likes"],
            "setup": setup["needed"], "egress": egress_state() if WORKER_ID and EGRESS_HARD else None,
            "load": cpu_load() if WORKER_ID else None, "stream_servers": stream_choices()}


viewers, rate, load_lk = {}, {}, threading.Lock()   # ip -> last seen / (tokens, time)


def viewer_admit(ip):
    """False when the server already has MAX_VIEWERS people watching and this is someone new."""
    if not base.MAX_VIEWERS:
        return True
    now = time.time()
    with load_lk:
        for k in [k for k, t in viewers.items() if now - t > 180]:
            del viewers[k]
        if ip not in viewers and len(viewers) >= base.MAX_VIEWERS:
            stat("turned_away")
            return False
        viewers[ip] = now
    stat("watchers", ip)
    return True


def rate_ok(ip):
    """Token bucket per IP: RATE_PER_MIN requests a minute, bursts up to the same number."""
    if not base.RATE_PER_MIN:
        return True
    now = time.time()
    with load_lk:
        tokens, last = rate.get(ip, (base.RATE_PER_MIN, now))
        tokens = min(base.RATE_PER_MIN, tokens + (now - last) * base.RATE_PER_MIN / 60)
        if len(rate) > 20000:
            # a full bucket after a quiet minute is the same as no entry, so only those go
            for k in [k for k, (_, t) in rate.items() if now - t > 60]:
                del rate[k]
            if len(rate) > 20000:
                rate.clear()
        if tokens < 1:
            rate[ip] = (tokens, now)
            return False
        rate[ip] = (tokens - 1, now)
        return True


def public_blocked(method, path):
    """On a public instance (and for guests) only the stateless parts of /api/p/yt/ stay open. A public instance's
    accounts have their library on it; what keeps files on the server (downloads, saved videos) stays closed."""
    if not (base.PUBLIC_MODE or guest()):
        return False
    path = path.split("?")[0]
    if base.PUBLIC_MODE and own_lib() and not (path.endswith("/latest_version") or "/yt/dl" in path or "/yt/saved" in path):
        return False
    if "/yt/" not in path and not path.endswith("/latest_version"):
        return False
    # the handlers go by how a path ends (or what it holds), so only /api/p/yt/<part> itself, with nothing routed in
    # front of it or behind it, can be one of the open parts (/api/p/x/yt/lib, /yt/dl, /api/p/auth/x/yt/saved: closed)
    if "/yt/" in path and not _only(path, "/api/p/yt/"):
        return True
    allowed = (
        ("GET", (
            "/yt/feed", 
            "/yt/shorts/next", 
            "/yt/topic", 
            "/yt/heat", 
            "/yt/dathumb",
            *(() if base.PUBLIC_MODE else ("/yt/party/wait",))  # guests who are not on a public instance should be able to join and use a room
        )),
        ("POST", (
            "/yt/import",
            "/yt/export",
            *(() if base.PUBLIC_MODE else (
                "/yt/party/join",
                "/yt/party/update"
            ))
        ))
    )
    # the music pages only look things up (YouTube Music, LRCLIB, covers); what was played stays in /yt/mstate.
    # The whole path: their handler takes any path holding /yt/music/ and reads only its last part
    if method == "GET" and path in {"/api/p/yt/music/" + w for w in ("search", "album", "artist", "mix", "lyrics", "song", "img")}:
        return False
    return not any(method == m and path.endswith(suffix) for m, suffix in allowed)


yt_feed_at = {}              # cid -> last RSS fetch (public mode: feeds for any visitor's channels)
feed_busy = set()


def feed_for(chs):
    """Public mode: the visitor sends their channel list, the server only fetches the feeds."""
    from concurrent.futures import ThreadPoolExecutor
    chs = list(dict.fromkeys(c for c in chs if UCID.fullmatch(c)))[:300]
    now = time.time()
    gens = live_gens(chs)
    with load_lk:      # a channel another visitor is already fetching isn't fetched twice
        stale = [c for c in chs if now - yt_feed_at.get(c, 0) > 900 and c not in feed_busy][:60]
        feed_busy.update(stale)
    if stale:
        try:
            with ThreadPoolExecutor(6) as ex:
                list(ex.map(yt_feed_one, stale))
            for c in stale:
                yt_feed_at[c] = time.time()
        finally:
            with load_lk:
                feed_busy.difference_update(stale)
    with ThreadPoolExecutor(6) as ex:     # by when each was last read, not with the RSS batch: each gets its turn
        yt_feed_lives(chs, ex, gens)
    if len(yt_feed_at) > 2000:           # ~40 KB a channel
        for c in sorted(yt_feed_at, key=yt_feed_at.get)[:400]:
            yt_feed_at.pop(c, None)
            yt_feed["items"].pop(c, None)
            live_forget(c)
    items = sorted((e for c in chs for e in yt_feed["items"].get(c, [])), key=lambda e: -e["published"])
    return {"items": with_live(items, chs)[:400], "updated": now, "updating": any(c not in yt_feed_at for c in chs)}


# The personal parts (library, history, downloads, casting, sign-in, usage) answer only pages of
# TubeHaus' own address: another web site open in the same browser can neither read nor change
# them. The playback parts below stay open to every origin, like Invidious' API, because players
# on other origins (Invidious' own page for live streams) load them.
# Requests are routed by how their path ends or what it contains, so a path is open only when it is
# nothing but one open part: no second part (/api/p/sub/x/api/p/yt/hist, /api/p/auth/x/yt/lib)
# hides a personal one behind it, and a personal part without /api/p/ in front is still personal.
_MARKS = ("/api/p/", "/yt/", "/cast/", "/server/", "/admin/", "/auth/", "/stat/")
_OPEN = re.compile(r"/api/p/(health|plog|yt/dathumb|yt/music/img|auth/check|live|hls|dash|sub)(?=/|$)")
_OPEN_EXACT = ("health", "plog", "yt/dathumb", "yt/music/img", "auth/check")


def _only(p, part):
    """p is /api/p/<part>... and nothing else that is routed (in front of it or after it)"""
    i = p.find("/api/p/")
    if i < 0 or not p.startswith(part, i) or any(m in p[:i] for m in _MARKS):
        return False
    return not any(m in p[i + len(part) - 1:] for m in _MARKS)     # (part ends in "/": kept, so /yt/ right after it counts)


# every address of the sign-in API, whole. The reverse proxy lets /api/p/auth/* past its account check, so nothing else
# may answer there: a stream's part behind it (/api/p/auth/hls/<id>.m3u8) played videos without an account
_AUTH = {"/api/p/auth/" + w for w in (
    "check", "me", "login", "signup", "logout", "password", "delete", "invite", "signins", "basic-gate", "basic-fail",
    "app", "app/start", "app/poll", "app/allow", "oidc", "oidc/callback",
    "code/start", "code/poll", "code/cancel", "code/look", "code/allow", "code/deny")}


def odd_path(p):
    """an address the reverse proxy may read as another one than we do, or one under /api/p/auth/ that isn't part of
    the sign-in API: not answered. The proxy compares addresses decoded, tidied (no // or ..) and in small letters"""
    d = urllib.parse.unquote(p)
    if any(s in (".", "..") for s in d.replace("\\", "/").split("/")):
        return True
    i = re.sub(r"/{2,}", "/", d).lower().find("/api/p/auth/")
    return i >= 0 and p[max(p.find("/api/p/auth/"), 0):] not in _AUTH


def personal(path):
    p = path.split("?")[0]
    i = p.find("/api/p/")
    if i < 0:
        return any(m in p for m in _MARKS)
    m = _OPEN.match(p, i)
    if not m or any(x in p[:i] for x in _MARKS):
        return True
    rest = p[m.end():]
    if m.group(1) in _OPEN_EXACT:
        return rest != ""
    return any(x in rest for x in _MARKS)


def _private_peer(ip):
    import ipaddress
    try:
        a = ipaddress.ip_address(ip)
    except ValueError:
        return False
    a = getattr(a, "ipv4_mapped", None) or a
    return not a.is_global          # this machine, a home or Docker network, Tailscale's 100.64/10, ...
