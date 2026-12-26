"""Stream workers: other servers that carry the video traffic of this one."""
import bisect
import concurrent.futures
import gzip
import hmac
import http.client
import ipaddress
import json
import os
import re
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import zlib

from .base import STATE, TLS, env, env_int
from ..streams.hls import _companion_url_plain, _qarg, _video_json_whole
from .logs_caches import log
from ..captions.ytdlp import jload, jsave
from ..library.library import _req

# ---------- stream workers (a public instance spread over several servers) ----------
# One server (the main one) has the pages, search, accounts and the library. The videos themselves, the most traffic
# by far, can come from other servers, "workers", each near its viewers: the main one picks one for each viewer by
# where their address is (HT_WORKER_ROUTES) and hands the player that worker's stream addresses.
#
# A stream address only plays from the address that asked YouTube for it (and a SABR stream is the asking server's
# own), so a worker asks YouTube itself: the main server passes the player's request for a video's formats
# (/api/v1/videos/<id>, /api/p/dash/<id>.mpd, /api/p/hls/...) on to the worker with the key they share, and the
# answer's streams point at the worker. The bytes never pass through the main server (whose traffic is what the
# operator pays for, or has a monthly allowance of: HT_EGRESS_*).
#
# Main:   HT_WORKERS="ca1=https://ca.example.org/w1,ca2=https://ca.example.org/w2,de1=..."  HT_WORKER_KEY=<long random>
#         HT_WORKERS_FILE=/data/workers.txt  (optional: the same list in a file, commas or one per line, # for notes;
#         read again within 30 s of a change, so workers come and go without a restart. It wins over HT_WORKERS)
#         HT_WORKER_ROUTES="na=ca*,de*;eu=de*,ca*;as=self"  (region=groups to try in order; ca* = ca1, ca2...; "self" = this server)
#         (a line "routes na=ca*,de*;eu=..." in HT_WORKERS_FILE wins over HT_WORKER_ROUTES, without a restart too)
#         HT_WORKER_BUSY=70  (a box whose processor is this busy, in percent, is full: its new viewers go to the next
#         group on their route until it is 20 points below that; 0 turns this off)
#         HT_SELF_MAX_HEIGHT=720  (the highest quality this server streams itself)
#         HT_LOCAL_WORKERS=kr  (workers on this same box, kr1, kr2...: their traffic is this server's, so past
#         HT_EGRESS_SOFT_GB they are left like "self")
#         HT_EGRESS_TX=/host/tx_bytes  HT_EGRESS_SOFT_GB=7500  HT_EGRESS_HARD_GB=8000
# Worker: HT_WORKER_ID=ca  HT_WORKER_URL=https://ca.example.org  HT_WORKER_KEY=<the same>
#         HT_SELF_MAX_HEIGHT=1080  (optional: the highest quality this worker streams)
#         HT_EGRESS_TX=/host/tx_bytes  HT_EGRESS_HARD_GB=2000  (optional: past this in a month the box's workers say so
#         in their health and the main server sends nobody to them; HT_EGRESS_FILE keeps the count per worker)
#         HT_PUBLIC_URL=<the main server's address> (so what a worker leaves to the main one, live streams,
#         captions and pictures, points there)

WORKER_KEY = env("HT_WORKER_KEY", "").strip()
WORKER_ID = re.sub(r"[^a-z0-9]", "", env("HT_WORKER_ID", "").strip().lower())[:12] if WORKER_KEY else ""
WORKER_URL = env("HT_WORKER_URL", "").strip().rstrip("/")


def _workers_parse(s):
    out = {}
    for part in (s or "").split(","):
        k, _, u = part.strip().partition("=")
        k = re.sub(r"[^a-z0-9]", "", k.strip().lower())[:12]
        u = u.strip().rstrip("/")
        if k and k != "self" and re.match(r"https?://[\w.-]+(:\d+)?(/[\w.-]+)*$", u):   # a path: one of several on a box
            out[k] = u
    return out


WORKERS = _workers_parse(env("HT_WORKERS", "")) if WORKER_KEY and not WORKER_ID else {}


def _routes_parse(s):
    """"na=ca*,de*;eu=de*,ca*;as=self" -> {"na": [["ca1", "ca2"], ["de1"]], ...}: groups in order of preference; a
    viewer stays on one worker of a group (several workers on one box, each with its own WARP address, share it).
    "ca" alone is the worker ca; "ca*" every worker whose name starts with ca; a worker not in HT_WORKERS is left out"""
    out = {}
    for part in (s or "").split(";"):
        k, _, v = part.strip().partition("=")
        k = k.strip().lower()
        if k not in ("na", "eu", "as"):
            continue
        groups = []
        for x in (x.strip().lower() for x in v.split(",")):
            if x == "self":
                g = ["self"]
            elif x.endswith("*"):
                g = sorted(w for w in WORKERS if w.startswith(x[:-1]))
            else:
                g = [x] if x in WORKERS else []
            if g:
                groups.append(g)
        out[k] = groups
    return out


# (empty, as docker compose passes an unset one, means the default)
ROUTES_SRC = env("HT_WORKER_ROUTES", "").strip() or "na=ca*,de*;eu=de*,ca*;as=self"
WORKER_ROUTES = _routes_parse(ROUTES_SRC)
WORKERS_FILE = env("HT_WORKERS_FILE", "").strip() if WORKER_KEY and not WORKER_ID else ""
_workers_seen = None
_file_routes = ""


def workers_reload():
    """HT_WORKERS_FILE changed: the new list, and the routes built again from it (new dicts, not changed in place,
    so a request that is using the old ones finishes with them)"""
    global WORKERS, WORKER_ROUTES, _workers_seen, _file_routes
    if not WORKERS_FILE:
        return
    try:
        st = os.stat(WORKERS_FILE)
        if (st.st_mtime, st.st_size) == _workers_seen:
            return
        _workers_seen = (st.st_mtime, st.st_size)
        with open(WORKERS_FILE, encoding="utf-8") as f:
            lines = [l.split("#", 1)[0].strip() for l in f.read().splitlines()]
        new = _workers_parse(",".join(l for l in lines if not l.startswith("routes ")))
        _file_routes = next((l[7:].strip() for l in lines if l.startswith("routes ")), "")
    except (OSError, ValueError):
        return                                     # no file (yet): HT_WORKERS stays
    if new != WORKERS:
        log("workers", "list now %s" % (",".join(sorted(new)) or "empty"), every=0)
    WORKERS = new
    WORKER_ROUTES = _routes_parse(_file_routes or ROUTES_SRC)
    for d in (worker_up, worker_load):
        for w in [w for w in d if w not in new]:
            d.pop(w, None)


SELF_MAX_HEIGHT = env_int("HT_SELF_MAX_HEIGHT", 720 if WORKERS else 0)
LOCAL_WORKERS = tuple(x for x in (re.sub(r"[^a-z0-9]", "", x.lower()) for x in env("HT_LOCAL_WORKERS", "").split(",")) if x)


def _here(g):
    """a group of workers that streams from this box: "self", or workers named in HT_LOCAL_WORKERS"""
    return g == ["self"] or bool(LOCAL_WORKERS) and all(w.startswith(LOCAL_WORKERS) for w in g)


# ---- where a viewer is: country (DB-IP's free list, CC BY 4.0) -> region ----
# na: the Americas. eu: Europe, Africa and the Middle East. as: the rest (Asia, Oceania) and anything unknown.
_NA = set("AG AI AR AW BB BL BM BO BQ BR BS BZ CA CL CO CR CU CW DM DO EC FK GD GF GL GP GS GT GY HN HT JM KN KY LC "
          "MF MQ MS MX NI PA PE PM PR PY SR SV SX TC TT UM US UY VC VE VG VI".split())
_EU = set("AD AL AT AX BA BE BG BY CH CY CZ DE DK EE ES FI FO FR GB GG GI GR HR HU IE IM IS IT JE LI LT LU LV MC MD "
          "ME MK MT NL NO PL PT RO RS RU SE SI SJ SK SM UA VA XK "
          "AE AM AZ BH EG GE IL IQ IR JO KW LB OM PS QA SA SY TR YE "
          "AO BF BI BJ BW CD CF CG CI CM CV DJ DZ EH ER ET GA GH GM GN GQ GW KE KM LR LS LY MA MG ML MR MU MW MZ NA "
          "NE NG RE RW SC SD SH SL SN SO SS ST SZ TD TG TN TZ UG YT ZA ZM ZW".split())


def region_of_country(cc):
    cc = (cc or "").upper()
    return "na" if cc in _NA else "eu" if cc in _EU else "as"


GEO_DIR = os.path.join(STATE, "geo")
_geo = {"v4": ([], []), "v6": ([], []), "month": ""}
_geo_lk = threading.Lock()


def geo_load(path):
    """DB-IP's "IP to Country Lite" CSV (start,end,country; gzipped): two sorted lists per address family"""
    v4s, v4c, v6s, v6c = [], [], [], []
    with gzip.open(path, "rt", encoding="utf-8", errors="replace") as fh:
        for line in fh:
            a, _, rest = line.strip().partition(",")
            _b, _, cc = rest.partition(",")
            try:
                ip = ipaddress.ip_address(a)
            except ValueError:
                continue
            cc = sys.intern(cc.strip().strip('"').upper()[:2])
            if ip.version == 4:
                v4s.append(int(ip))
                v4c.append(cc)
            else:
                v6s.append(int(ip))
                v6c.append(cc)
    # the file is in order already; sorted anyway (a lookup on an unsorted list answers wrong, quietly)
    if v4s != sorted(v4s):
        v4c = [c for _, c in sorted(zip(v4s, v4c))]
        v4s.sort()
    if v6s != sorted(v6s):
        v6c = [c for _, c in sorted(zip(v6s, v6c))]
        v6s.sort()
    return {"v4": (v4s, v4c), "v6": (v6s, v6c)}


def country_of(ip):
    try:
        a = ipaddress.ip_address(ip)
    except ValueError:
        return ""
    if a.is_private or a.is_loopback:
        return ""
    starts, ccs = _geo["v4" if a.version == 4 else "v6"]
    i = bisect.bisect_right(starts, int(a)) - 1
    return ccs[i] if i >= 0 else ""


def geo_refresh():
    """this month's list (DB-IP makes a new one each month), downloaded once and kept; last month's until it's there"""
    month = time.strftime("%Y-%m", time.gmtime())
    if _geo["month"] == month:
        return
    os.makedirs(GEO_DIR, exist_ok=True)
    path = os.path.join(GEO_DIR, "dbip-country-lite-%s.csv.gz" % month)
    if not os.path.exists(path):
        try:
            req = urllib.request.Request("https://download.db-ip.com/free/dbip-country-lite-%s.csv.gz" % month,
                                         headers={"User-Agent": "TubeHaus"})
            with urllib.request.urlopen(req, timeout=120) as r:
                data = r.read(64 << 20)
            if data[:2] != b"\x1f\x8b":
                raise ValueError("not a gzip file")
            with open(path + ".part", "wb") as fh:
                fh.write(data)
            os.replace(path + ".part", path)
        except Exception as ex:
            log("workers", "country list download FAIL %s" % repr(ex)[:80], every=3600)
    have = sorted(n for n in os.listdir(GEO_DIR) if n.startswith("dbip-country-lite-") and n.endswith(".csv.gz"))
    if not have:
        return
    newest = os.path.join(GEO_DIR, have[-1])
    got = have[-1][len("dbip-country-lite-"):-len(".csv.gz")]
    if got == _geo["month"]:
        return
    try:
        t0 = time.time()
        g = geo_load(newest)
        with _geo_lk:
            _geo.update(g, month=got)
        log("workers", "country list %s: %d + %d ranges" % (got, len(g["v4"][0]), len(g["v6"][0])), t0, every=0)
        for n in have[:-1]:                       # older months
            try:
                os.remove(os.path.join(GEO_DIR, n))
            except OSError:
                pass
    except Exception as ex:
        log("workers", "country list read FAIL %s" % repr(ex)[:80], every=0)


# ---- this server's own traffic out, this month (HT_EGRESS_TX: the host's tx_bytes counter, mounted in) ----
EGRESS_TX = env("HT_EGRESS_TX", "").strip()
EGRESS_SOFT = env_int("HT_EGRESS_SOFT_GB", 0) * 10**9     # past this, viewers this server would stream to go to a worker
EGRESS_HARD = env_int("HT_EGRESS_HARD_GB", 0) * 10**9     # past this, it streams nothing itself
EGRESS_FILE = env("HT_EGRESS_FILE", "").strip() or os.path.join(STATE, "egress.json")
egress = {"month": "", "bytes": 0, "last": None}
_egress_lk = threading.Lock()


def egress_tick(now_tx=None):
    """adds what the counter grew by since the last look to this month's total (a counter that went back, after a
    restart of the machine, counts from zero); a new month starts from zero"""
    if now_tx is None:
        try:
            with open(EGRESS_TX) as fh:
                now_tx = int(fh.read().strip())
        except (OSError, ValueError):
            return
    month = time.strftime("%Y-%m", time.gmtime())
    with _egress_lk:
        if egress["month"] != month:
            egress.update(month=month, bytes=0)
        last = egress["last"]
        if last is not None:
            egress["bytes"] += now_tx - last if now_tx >= last else now_tx
        egress["last"] = now_tx


def egress_state():
    """"ok", "soft" (past HT_EGRESS_SOFT_GB) or "hard" (past HT_EGRESS_HARD_GB)"""
    b = egress["bytes"] if egress["month"] == time.strftime("%Y-%m", time.gmtime()) else 0
    if EGRESS_HARD and b >= EGRESS_HARD:
        return "hard"
    if EGRESS_SOFT and b >= EGRESS_SOFT:
        return "soft"
    return "ok"


# ---- which workers answer ----
worker_up = {}                                    # id -> True/False (unknown counts as up)
worker_load = {}                                  # id -> its box's processor, in percent (None: it doesn't say)
WORKER_BUSY = env_int("HT_WORKER_BUSY", 70)
_groups_full = set()                              # the first worker of each group that is full
_cpu_last = {"t": 0.0, "busy": 0, "all": 0, "pct": None}
_cpu_lk = threading.Lock()


def cpu_load(line=None):
    """how busy this box's processor was since the last look, in percent (looked at every 10 s at most); in a
    container /proc/stat is the whole box's. None where there is none"""
    with _cpu_lk:
        now = time.time()
        if line is None:
            if now - _cpu_last["t"] < 10:
                return _cpu_last["pct"]
            try:
                with open("/proc/stat") as fh:
                    line = fh.readline()
            except OSError:
                return None
        try:
            v = [int(x) for x in line.split()[1:9]]
            total, busy = sum(v), sum(v) - v[3] - v[4]      # less idle and waiting for the disk
        except (ValueError, IndexError):
            return None
        d = total - _cpu_last["all"]
        if _cpu_last["t"] and d > 0:
            _cpu_last["pct"] = max(0, min(100, round(100 * (busy - _cpu_last["busy"]) / d)))
        _cpu_last.update(t=now, busy=busy, all=total)
        return _cpu_last["pct"]


def group_full(g):
    """the box this group of workers is on has no room for more viewers: full at WORKER_BUSY percent, not again until
    20 points below, so viewers don't go back and forth"""
    loads = [worker_load[w] for w in g if worker_load.get(w) is not None]
    if not WORKER_BUSY or not loads:
        return False
    load, was = sum(loads) / len(loads), g[0] in _groups_full
    full = load >= (WORKER_BUSY - 20 if was else WORKER_BUSY)
    if full != was:
        (_groups_full.add if full else _groups_full.discard)(g[0])
        log("workers", "%s ... %s (%d%%)" % (g[0], "full, new viewers go on to the next" if full else "has room again", load), every=0)
    return full


workers_reload()


# Connections to the workers are kept open and used again. A new one for each question cost this server's processor
# 50 ms (mostly reading the list of certificates): with dozens of workers asked every 30 s the pages stood still for
# seconds, and a viewer on another continent waited two round trips more for each video.
_wk_idle = {}                                     # (scheme, host:port) -> [(when, connection)], the last used at the end
_wk_lk = threading.Lock()
WK_KEEP, WK_IDLE_S = 8, 60


def _worker_conn(key, timeout):
    """a connection to a worker's box, and whether it has been used before"""
    now = time.time()
    with _wk_lk:
        pool = _wk_idle.get(key) or []
        while pool:
            when, c = pool.pop()
            if now - when < WK_IDLE_S and c.sock is not None:
                c.sock.settimeout(timeout)
                return c, True
            c.close()
    c = http.client.HTTPSConnection(key[1], timeout=timeout, context=TLS) if key[0] == "https" else \
        http.client.HTTPConnection(key[1], timeout=timeout)
    try:
        c.connect()
    except Exception as ex:
        c.close()
        raise urllib.error.URLError(ex)
    return c, False


def _worker_ask(url, headers, timeout, limit=32 << 20):
    """(status, headers, body) of a GET from a worker, an error's too. URLError: it can't be reached; TimeoutError: it
    can, but doesn't answer in time"""
    u = urllib.parse.urlsplit(url)
    if urllib.request.getproxies().get(u.scheme) and not urllib.request.proxy_bypass(u.hostname or ""):
        try:                                      # through the proxy of the environment, as urllib does it
            with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=timeout) as r:
                return r.status, r.headers, r.read(limit)
        except urllib.error.HTTPError as e:
            return e.code, e.headers, e.read(limit)
    key = u.scheme, u.netloc
    while True:
        c, used = _worker_conn(key, timeout)
        try:
            c.request("GET", (u.path or "/") + ("?" + u.query if u.query else ""), headers=headers)
            r = c.getresponse()
            body = r.read(limit)
        except TimeoutError:
            c.close()
            with _wk_lk:                          # the network may have gone from under the others too
                old = _wk_idle.pop(key, [])
            for _, x in old:
                x.close()
            raise
        except Exception as ex:
            c.close()
            if used and isinstance(ex, (OSError, http.client.RemoteDisconnected, http.client.BadStatusLine, http.client.CannotSendRequest)):
                continue                          # the worker had closed it meanwhile: the next one, in the end a new one
            raise
        keep = r.isclosed() and not r.will_close
        with _wk_lk:
            pool = _wk_idle.setdefault(key, [])
            if keep and len(pool) < WK_KEEP:
                pool.append((time.time(), c))
                c = None
        if c is not None:
            c.close()
        return r.status, r.headers, body


def _worker_ping(wid):
    try:
        code, _, body = _worker_ask(WORKERS.get(wid, "") + "/api/p/health", {"X-TH-Key": WORKER_KEY}, 8, 65536)
        d = json.loads(body)
        ok = code == 200 and d.get("worker") == wid and d.get("egress") != "hard"   # its box's month is used up
        if code == 200:
            worker_load[wid] = d.get("load") if isinstance(d.get("load"), (int, float)) else None
    except Exception:
        ok = False
    if worker_up.get(wid, True) != ok:
        log("workers", "%s is %s" % (wid, "back" if ok else "DOWN"), every=0)
    worker_up[wid] = ok


def workers_loop():
    """main server: the country list, the traffic counter and the workers' health, every 30 s"""
    if not WORKERS and not EGRESS_TX and not WORKERS_FILE:
        return
    saved = jload(EGRESS_FILE, {})
    if isinstance(saved, dict) and saved.get("month") == time.strftime("%Y-%m", time.gmtime()):
        egress.update(month=saved["month"], bytes=int(saved.get("bytes") or 0))
    n = 0
    while True:
        workers_reload()
        if WORKERS:
            try:
                geo_refresh()
            except Exception as ex:
                log("workers", "country list FAIL %s" % repr(ex)[:80], every=3600)
            # several at once: one after another, dozens of them on another continent took longer than the 30 s
            with concurrent.futures.ThreadPoolExecutor(8) as ex:
                list(ex.map(_worker_ping, list(WORKERS)))
        if EGRESS_TX:
            egress_tick()
            if n % 10 == 0:                        # every five minutes
                try:
                    jsave(EGRESS_FILE, {"month": egress["month"], "bytes": egress["bytes"]})
                except Exception:
                    pass
        n += 1
        time.sleep(30)


SERVER_COOKIE = "th_server"


def stream_choices():
    """the regions a viewer may pick in the settings ("Video server"): those whose first servers differ. Empty: no choice"""
    out, seen = [], set()
    for r in ("as", "eu", "na") if WORKERS and not WORKER_ID else ():
        g = (WORKER_ROUTES.get(r) or [["self"]])[0]
        if g[0] not in seen:
            seen.add(g[0])
            out.append(r)
    return out if len(out) > 1 else []


def worker_for(ip, choice="", skip=()):
    """the worker this viewer's videos come from: an id, or "self" (this server), or None (nobody can: too much
    traffic out this month and no worker answering). choice: the region picked in the settings, whose route is then
    used, with the same next ones when it is full or down. skip: workers that have just failed this very request"""
    region = choice if choice and choice in stream_choices() else region_of_country(country_of(ip)) if WORKERS else "as"
    order = [list(g) for g in (WORKER_ROUTES.get(region) or [["self"]])]
    state = egress_state()
    if state != "ok":
        # past the allowance: this server's viewers (and its own box's workers') go to whichever other worker
        # answers, this box last or never
        here = [g for g in order if _here(g)]
        order = [g for g in order if not _here(g)]
        named = {w for g in order for w in g}
        order += [[w] for w in WORKERS if w not in named and not _here([w])]
        if state == "soft":
            order += here or [["self"]]
    pick = zlib.crc32((ip or "").encode())
    # boxes with room first, in the route's order; when every one is full, the same as if none were
    full = [g for g in order if group_full(g)]
    if any(_here(g) for g in full):               # this box is full: so is this server
        full += [g for g in order if g == ["self"]]
    for g in [g for g in order if g not in full] + full:
        if g == ["self"]:
            return "self"
        up = [w for w in g if worker_up.get(w, True) and w not in skip]
        if up:
            return up[pick % len(up)]          # the same one for this viewer while it answers
    return None


# ---- main server: a video's formats from the worker ----
VIDEO_ROUTE = re.compile(r"(/api/v1/videos/[\w-]{11}$|/api/p/dash/[\w-]{11}\.mpd$|/api/manifest/dash/id/[\w-]{11}$"
                         r"|/api/p/hls/[\w-]{11}(/[\w-]+)?\.m3u8$)")


def _worker_said(ctype, body):
    """a failure the worker itself reports, {"error": ...}: it runs, only this video didn't work. (The web server
    in front of a worker that is gone answers 502 too, without that.)"""
    if "json" not in (ctype or ""):
        return False
    try:
        return bool(json.loads(body).get("error"))
    except Exception:
        return False


def worker_forward(h, p):
    """True when the request has been answered: from a worker, or with a 503 when nobody can stream it.
    Otherwise this server answers, at most SELF_MAX_HEIGHT high (_req.cap).
    A worker that can't be reached counts as down until its next ping. One that answers but has no luck with this
    video (or takes too long over it, or gets YouTube's bot check) stays up: one video that never plays must not take the workers away from
    everybody, one after the other. That video gets one more worker (another address to YouTube), and that's it."""
    _req.cap = SELF_MAX_HEIGHT if WORKER_ID else 0   # a worker: its own limit, if it has one
    if WORKER_ID or not (WORKERS or EGRESS_HARD or SELF_MAX_HEIGHT) or not VIDEO_ROUTE.search(p):
        return False
    ip = h.client_ip()
    hdr = {"X-TH-Key": WORKER_KEY, "User-Agent": "TubeHaus"}
    if h.headers.get("Accept-Language"):
        hdr["Accept-Language"] = h.headers["Accept-Language"]
    if "gzip" in (h.headers.get("Accept-Encoding") or ""):
        hdr["Accept-Encoding"] = "gzip"
    tried, said = [], None                       # the workers this video failed on, and what the last one said
    for _ in range(len(WORKERS) + 1):            # a worker that doesn't answer: the next one, as worker_for orders them
        w = worker_for(ip, h.cookie_value(SERVER_COOKIE), tried) if len(tried) < 2 else None
        if w == "self":
            _req.cap = SELF_MAX_HEIGHT
            return False
        if w is None and tried:
            break
        if w is None:
            h.send(503, {"error": "This server is busy right now. Please try again in a few minutes"})
            return True
        t0 = time.time()
        base = WORKERS.get(w)
        if not base:                                # just taken off the list
            continue
        try:
            code, got, body = _worker_ask(base + h.path, hdr, 20 if tried else 40)
            ctype = got.get("Content-Type") or "application/json"
            enc = got.get("Content-Encoding")
            if code >= 300:
                enc = None
                # YouTube asking this worker's address to prove it's no bot: another worker has another address
                wall = code == 403 and b"not a bot" in body
                if wall or code >= 500 and code != 503:
                    if not _worker_said(ctype, body):
                        raise urllib.error.HTTPError(base, code, http.client.responses.get(code, ""), got, None)
                    log("workers", "%s: %d for %s" % (w, code, p[-24:]), t0, every=60)
                    tried.append(w)
                    said = code, ctype, body
                    continue
        except TimeoutError as ex:                      # connected, but no answer in time (its ping says whether it's down)
            log("workers", "%s: %s for %s" % (w, repr(ex)[:60], p[-24:]), t0, every=60)
            tried.append(w)
            continue
        except Exception as ex:
            log("workers", "%s FAIL %s" % (w, repr(ex)[:80]), t0, every=60)
            worker_up[w] = False                    # until its next ping says it's back
            continue
        h.send_response(code)
        h.send_header("Content-Type", ctype)
        h.send_header("Cache-Control", "no-store")
        h.send_header("Access-Control-Allow-Origin", "*")
        if enc:
            h.send_header("Content-Encoding", enc)
        h.send_header("Content-Length", str(len(body)))
        h.end_headers()
        h.wfile.write(body)
        return True
    if tried:
        code, ctype, body = said or (504, "application/json", b'{"error": "YouTube took too long to answer"}')
        h.send(code, json.loads(body))
        return True
    h.send(503, {"error": "This server is busy right now. Please try again in a few minutes"})
    return True


def cap_formats(d, cap):
    """a video's answer without the formats higher than cap (a copy; the cached one stays whole)"""
    if not cap or not isinstance(d, dict):
        return d
    def low(f):
        m = re.search(r"x(\d{1,5})(?!\d)", str(f.get("size") or "")) or re.match(r"(\d{1,5})p", str(f.get("qualityLabel") or f.get("resolution") or ""))
        return not m or int(m.group(1)) <= cap or not str(f.get("type") or "video/").startswith("video/")
    return dict(d, **{k: [f for f in d.get(k) or [] if low(f)] for k in ("adaptiveFormats", "formatStreams") if k in d})


# ---- main server: a stream asked for here that belongs to a worker ----
def worker_redirect(h):
    """an app built the stream's address on this server (its /companion/ path, from the worker's answer): over to
    the worker, which alone can play it (thw= in the address says which). True when answered."""
    if WORKER_ID or not WORKERS:
        return False
    wid = _qarg(h.path, "thw")
    if not wid:
        return False
    base = WORKERS.get(wid)
    if not base:
        h.send(404, {"error": "No such stream server"})
        return True
    h.send_response(307)
    h.send_header("Location", base + h.path.replace("\r", "").replace("\n", ""))
    h.send_header("Access-Control-Allow-Origin", "*")
    h.send_header("Cache-Control", "no-store")
    h.send_header("Content-Length", "0")
    h.end_headers()
    return True


def self_stream_ok(h):
    """past HT_EGRESS_HARD_GB this server sends no more video itself; True when it may"""
    if EGRESS_HARD and egress_state() == "hard":
        h.send(503, {"error": "This server is busy right now. Please try again in a few minutes"})
        return False
    return True


# ---- worker: who may ask, and its answers pointing at itself ----
def worker_key_ok(h):
    k = h.headers.get("X-TH-Key") or ""
    return bool(WORKER_KEY) and hmac.compare_digest(k.encode(), WORKER_KEY.encode())


WORKER_OPEN = re.compile(r"(/companion/videoplayback|/videoplayback|/companion/sabr|/api/p/health)$")


def worker_gate(h, p):
    """a worker streams for the main server's viewers and nothing else: the streams themselves (an address from
    YouTube is its own key; a SABR one is signed), the formats for the main server (with the key), its health.
    True when the request has been answered (refused)."""
    if not WORKER_ID:
        return False
    if WORKER_OPEN.search(p):
        if p.endswith("/companion/sabr") and not sabr_sig_ok(h.path):
            h.send(403, {"error": "Not a stream of this server"})
            return True
        return False
    if VIDEO_ROUTE.search(p) and worker_key_ok(h):
        return False
    h.send(404, {"error": "not found"})
    return True


def _sabr_sig(v, itag, exp):
    return hmac.new(WORKER_KEY.encode(), ("%s|%s|%d" % (v, itag, exp)).encode(), "sha256").hexdigest()[:24]


def sabr_sig_ok(path):
    v, itag, t = _qarg(path, "v"), _qarg(path, "itag"), _qarg(path, "tht")
    exp, _, sig = t.partition(".")
    if not (exp.isdigit() and int(exp) > time.time() and sig):
        return False
    return hmac.compare_digest(sig, _sabr_sig(v, itag, int(exp)))


def worker_mark(url, absolute):
    """a stream address in a worker's answer: thw= (whose it is), and for a SABR one its signature; absolute: as
    the worker's own /companion/ address (lists the player reads, DASH and HLS), else as it was (the apps make
    their own)"""
    if not WORKER_ID or not url:
        return url
    if url.startswith("/companion/sabr?"):
        exp = int(time.time()) + 6 * 3600
        url += "&thw=%s&tht=%d.%s" % (WORKER_ID, exp, _sabr_sig(_qarg(url, "v"), _qarg(url, "itag"), exp))
        return WORKER_URL + url if absolute else url
    if "thw=" not in url:
        url += ("&" if "?" in url else "?") + "thw=" + WORKER_ID
    return WORKER_URL + url if absolute and url.startswith("/") else url


def worker_json(body):
    """a worker's /api/v1/videos answer: every stream marked as the worker's"""
    if not WORKER_ID:
        return body
    try:
        d = json.loads(body)
    except Exception:
        return body
    if not isinstance(d, dict):
        return body
    for k in ("adaptiveFormats", "formatStreams"):
        for f in d.get(k) or []:
            if isinstance(f, dict) and f.get("url"):
                f["url"] = worker_mark(f["url"], False)
    return json.dumps(d, ensure_ascii=False).encode()


def _companion_url(url):
    """(on a worker) its own full address, marked; elsewhere as before"""
    u = _companion_url_plain(url)
    return worker_mark(u, True) if WORKER_ID else u


def _video_json(vid):
    """(on the main server, answering itself) without what's higher than SELF_MAX_HEIGHT"""
    return cap_formats(_video_json_whole(vid), getattr(_req, "cap", 0))
