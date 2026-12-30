"""The video bytes: connections to YouTube's stream servers, kept open and read ahead."""
import http.client
import json
import re
import select
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

from ..core.base import TLS, YT, YT_PROXY, env_int
from .video_cache import vid_cache, vid_lk
from .hls import _atrack, _qarg, hls_cache, hls_lk
from ..core.logs_caches import log
from ..youtube.client import ENG_PLAYERS, ENG_VR, EngError, VIS_UA
from ..youtube.video import _gv_ids, sabr_get
from ..youtube.tv_client import eng_caps, eng_caps_lk
from ..youtube.trending_cache import eng_api


def gv_url(path):
    """/companion/videoplayback?<query>&host=<YouTube's host> (the stream addresses the web player and the apps use) ->
    YouTube's address of that stream, or None when it isn't one"""
    u = urllib.parse.urlsplit(path)
    q = urllib.parse.parse_qsl(u.query, keep_blank_values=True)
    host = next((v for k, v in q if k == "host"), "")
    if not re.fullmatch(r"[\w-]+(\.[\w-]+)*\.googlevideo\.com", host or ""):
        return None
    # thw/tht: which stream server an address belongs to and its signature (workers), not YouTube's
    rest = urllib.parse.urlencode([(k, v) for k, v in q if k not in ("host", "thw", "tht")])
    return "https://%s/videoplayback?%s" % (host, rest)


def gv_agent(url):
    """the User-Agent of the client a stream address was made for (its c=): YouTube may refuse another one"""
    c = _qarg(url, "c") or ""
    for client, _cid, ua in ENG_PLAYERS + [ENG_VR]:
        if client["clientName"] == c:
            return ua
    return VIS_UA


def gv_open(url, rng=None, timeout=60):
    """one stream (a googlevideo.com address or our /companion/ path for it) through YT_PROXY, the address it was given to"""
    if url.startswith("/companion/sabr?"):
        m = re.search(r"&range=(\d+-\d*)$", url)
        if m:
            url, rng = url[:m.start()], "bytes=" + m.group(1)
        return sabr_get("/track?" + url.split("?", 1)[1], rng, timeout)
    if url.startswith("/"):
        url = gv_url(url) or ""
    if not url.startswith("https://"):
        raise ValueError("not a stream address")
    h = {"User-Agent": gv_agent(url), "Origin": "https://www.youtube.com", "Referer": "https://www.youtube.com/"}
    if rng:
        h["Range"] = rng
    return gv_fetch(url, h, timeout)


_gv_idle = {}                 # host -> [(when, connection)]: kept-open tunnels to googlevideo.com servers
# a stream YouTube sends slower than this (bytes a second, over GV_SLOW_S seconds of waiting for it) while more than
# GV_SLOW_LEFT bytes are still to come goes on over a new connection (#286)
GV_SLOW_S, GV_SLOW_BPS, GV_SLOW_LEFT = 3.0, 256e3, 1 << 20
# and "slower than" is relative to the stream too: a stream has to arrive at GV_SLOW_X times its own average bitrate
# (clen and dur in its address) for the player's buffer to fill, so a connection fast enough for a small stream but
# not for an HD one (5 Mbit/s and more at 1080p60) goes on over a new one as well. Never more than GV_SLOW_MAX
# (24 Mbit/s), so that a 4K stream doesn't drop connections a link can't do better than
GV_SLOW_X, GV_SLOW_MAX = 3.0, 3e6


def gv_slow_bps(url):
    """the slowest (bytes a second) a stream may arrive before it goes on over a new connection"""
    q = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)
    try:
        clen, dur = int(q["clen"][0]), float(q["dur"][0])
        bps = GV_SLOW_X * clen / dur
    except (KeyError, ValueError, OverflowError, ZeroDivisionError):
        return GV_SLOW_BPS
    if clen <= 0 or not 0 < bps < float("inf"):        # not usable, or two negatives cancelling
        return GV_SLOW_BPS
    return min(GV_SLOW_MAX, max(GV_SLOW_BPS, bps))


_gv_lk = threading.Lock()
GV_KEEP, GV_IDLE_S = 6, 50    # per host; YouTube drops an idle connection after about a minute


def _gv_conn(host, timeout):
    now = time.time()
    with _gv_lk:
        kept = _gv_idle.get(host) or []
        while kept:
            at, c = kept.pop()
            if now - at < GV_IDLE_S and c.sock:
                c.timeout = timeout
                c.sock.settimeout(timeout)
                return c, True
            c.close()
    if YT_PROXY:
        ph, _, pp = YT_PROXY.rpartition(":")
        c = http.client.HTTPSConnection(ph, int(pp), timeout=timeout, context=TLS)
        c.set_tunnel(host, 443)
    else:
        c = http.client.HTTPSConnection(host, 443, timeout=timeout, context=TLS)
    return c, False


def _gv_keep(host, c):
    with _gv_lk:
        kept = _gv_idle.setdefault(host, [])
        if len(kept) < GV_KEEP:
            kept.append((time.time(), c))
            return
    c.close()


class _GvResp:
    """an answer on a kept-open connection; the connection goes back to the pool once the body is read to its end,
    and is closed if the reader stops early"""
    def __init__(self, url, host, c, r):
        self.url, self.host, self.c, self.r = url, host, c, r
        self.status = self.code = r.status
        self.headers = r.headers
        self.done = False

    def read(self, n=-1, _one=False):
        try:
            data = self.r.read1(n) if _one else self.r.read() if n is None or n < 0 else self.r.read(n)
        except Exception:
            self.close()
            raise
        # the whole body read: Python before 3.12 (the Docker image has 3.11) leaves an answer read with read1 open
        # at its end, so the connection never went back to the pool and every chunk paid for a new TLS connection
        if not self.done and (self.r.isclosed() or self.r.length == 0):
            self.r.close()
            self.done = True
            if self.r.will_close:
                self.c.close()
            else:
                _gv_keep(self.host, self.c)
        return data

    def read1(self, n=-1):
        # what has arrived (up to n), without waiting for all n: the player sees each piece as it comes. TLS hands over
        # 16 kB at a time; what else is there already goes along, so the write to the player, and everything the web
        # server in front does for each write, happens for 256 kB at once
        out = [self.read(n, True)]
        size = len(out[0])
        while out[-1] and not self.done and size < min(n, 1 << 18) and self._more():
            try:
                out.append(self.read(min(n, 1 << 18) - size, True))
            except OSError:
                break                # (what came before it still goes to the player; the next read says it again)
            size += len(out[-1])
        return out[0] if len(out) == 1 else b"".join(out)

    def _more(self):
        s = self.c.sock
        try:
            return bool(s and (s.pending() or select.select([s], [], [], 0)[0]))
        except (OSError, ValueError, AttributeError):
            return False

    def geturl(self):
        return self.url

    def close(self):
        if not self.done:
            self.done = True
            self.c.close()

    def __enter__(self):
        return self

    def __exit__(self, *a):
        self.close()


GV_CONNECT_S = 8              # a googlevideo server that doesn't answer is given up on after this, not after the read timeout


def gv_mirrors(url):
    """other servers that hold the same stream: YouTube names them in the address (mn=, the first being its own
    host's), and a player that can't reach its server goes to one of these (#642: some of YouTube's servers
    unreachable from one home connection, every stream sent there hanging for a minute and then failing)"""
    u = urllib.parse.urlsplit(url)
    m = re.fullmatch(r"(rr\d{1,4})---(sn-[\w-]{1,60})\.googlevideo\.com", u.hostname or "")
    mn = (_qarg(url, "mn") or "").split(",")
    if not m:
        return []
    return ["%s---%s.googlevideo.com" % (m.group(1), n) for n in mn if re.fullmatch(r"sn-[\w-]{1,60}", n) and n != m.group(2)]


def gv_fetch(url, headers, timeout=60):
    """GET a googlevideo.com stream on a kept-open tunnel (a new one costs ~150 ms of CONNECT + TLS through WARP,
    a kept one ~35 ms); redirects and anything odd go the old way. HTTPError like urllib for 4xx/5xx. A server that
    can't be reached within GV_CONNECT_S: the same stream from another of its servers (gv_mirrors)."""
    u = urllib.parse.urlsplit(url)
    host = u.hostname or ""
    if u.scheme != "https" or not host.endswith(".googlevideo.com"):
        return YT.open(urllib.request.Request(url, headers=headers), timeout=timeout)
    path = u.path + ("?" + u.query if u.query else "")
    hosts = [host] + gv_mirrors(url)[:2]
    for i, hst in enumerate(hosts):
        for attempt in range(2):
            c, reused = _gv_conn(hst, timeout)
            try:
                if not reused:
                    # connecting gets a short time of its own; the stream then the whole read timeout
                    c.timeout = min(timeout, GV_CONNECT_S)
                    c.connect()
                    c.sock.settimeout(timeout)
                    c.timeout = timeout
            except (http.client.HTTPException, OSError) as ex:
                c.close()
                if i + 1 < len(hosts):
                    log("stream", "%s unreachable (%s), trying %s" % (hst, type(ex).__name__, hosts[i + 1]), every=60)
                    break
                raise
            try:
                c.request("GET", path, headers=headers)
                r = c.getresponse()
            except (http.client.HTTPException, OSError):
                c.close()
                if reused and attempt == 0:
                    continue
                raise
            if 300 <= r.status < 400:
                c.close()
                return YT.open(urllib.request.Request("https://%s%s" % (hst, path), headers=headers), timeout=timeout)
            resp = _GvResp("https://%s%s" % (hst, path) if hst != host else url, hst, c, r)
            if r.status >= 400:
                body = resp.read()
                raise urllib.error.HTTPError(url, r.status, r.reason, r.headers, __import__("io").BytesIO(body))
            return resp
    raise OSError("no connection")


def eng_format_url(vid, itag):
    """YouTube's address of one format of a video (for downloads). A sound itag may come once per audio track (dubs,
    auto-dubs, stable volume), and YouTube does not always list the original first: the original track, not drc"""
    from ..core.workers import _video_json
    d = _video_json(vid)
    same = [f for f in (d.get("adaptiveFormats") or []) + (d.get("formatStreams") or []) if str(f.get("itag")) == str(itag) and f.get("url")]
    if not same:
        raise ValueError("no such format")
    for f in same:
        t = _atrack(f) if f.get("audioTrack") or "xtags=" in f["url"] else None
        if t and t["orig"] and not t["drc"]:
            return f["url"]
    for f in same:                                      # no original marked: at least not the stable-volume copy
        t = _atrack(f) if f.get("audioTrack") or "xtags=" in f["url"] else None
        if not t or not t["drc"]:
            return f["url"]
    return same[0]["url"]




def eng_format_size(vid, itag, url):
    """the byte size of one format: in its address (clen=), or, for one that has none there (a SABR format at
    /companion/sabr), in the format's own entry; None when neither says"""
    from ..core.workers import _video_json
    m = re.search(r"clen=(\d+)", url or "")
    if m:
        return int(m.group(1))
    try:
        d = _video_json(vid)
    except Exception:
        return None
    for f in (d.get("adaptiveFormats") or []) + (d.get("formatStreams") or []):
        if str(f.get("itag")) == str(itag) and f.get("url") == url:
            n = str(f.get("clen") or f.get("contentLength") or "")
            return int(n) if n.isdigit() and int(n) > 0 else None
    return None


def eng_json(path, timeout=None):
    """an Invidious API path as the JSON text Invidious would have sent (for the parts of this file that used to ask it)"""
    u = urllib.parse.urlsplit(path)
    code, obj = eng_api(u.path, dict(urllib.parse.parse_qsl(u.query)))
    if code != 200:
        raise EngError((obj or {}).get("error") or "HTTP %d" % code, code)
    return json.dumps(obj, ensure_ascii=False).encode()


def eng_caption_list(vid):
    """the caption tracks of a video: [{"label", "languageCode", "kind"}] (the original language's first)"""
    from ..core.workers import _video_json
    with eng_caps_lk:
        hit = eng_caps.get(vid)
    if not hit or time.time() - hit[0] > 3 * 3600:
        _video_json(vid)
        with eng_caps_lk:
            hit = eng_caps.get(vid)
    return [{"label": c["label"], "languageCode": c["language_code"], "kind": c["kind"],
             "url": "/companion/api/v1/captions/%s?label=%s" % (vid, urllib.parse.quote_plus(c["label"]))} for c in (hit[1] if hit else [])]


# ---------- read-ahead (#505) ----------
# Now and then a stream's server sends one connection at 1-3 Mbit/s for 10-30 s, while other connections through the
# same address run at 100 Mbit/s, and Apple's player answers one slow segment by dropping to 144p. So the server can read a stream
# ahead of the player, on one connection, and the player gets its segments from memory: a slow stretch only eats into
# the read-ahead. Only segment-sized closed ranges of a stream with clen and dur in its address (Apple's HLS player
# asks for those, and so does the web player's DASH). HT_READAHEAD: seconds
# ahead (180 is what was tested); 0, the default for now, turns it off.
RA_AHEAD_S = env_int("HT_READAHEAD", 0)
RA_MIN, RA_MAX_REQ, RA_BEHIND = 8 << 20, 16 << 20, 4 << 20   # bytes: least read-ahead, largest range asked, kept behind
RA_MIN_REQ = 256 << 10                   # smaller ranges (a stream's header, its index) go the old way: they aren't playback
RA_TOTAL, RA_IDLE = 768 << 20, 120       # bytes for all streams (checked on each request); idle seconds before a stream is dropped
RA_SLOW_S, RA_SLOW_X = 3.0, 3.0          # under RA_SLOW_X times the stream's bitrate over RA_SLOW_S s: a new connection
                                         # (never more than GV_SLOW_MAX asked for; RA_SLOW_S doubles, up to 8x, for each
                                         # slow one in a row, so a long slow stretch doesn't mean a new connection every 3 s)
RA_CHUNK = 4 << 20                       # bytes asked for at a time: a large range comes at about playback speed
_ra, _ra_lk = {}, threading.Lock()
_ra_n, _ra_n_lk = [0], threading.Lock()  # bytes held by all streams (its lock is taken last, never held while waiting)


def _ra_held(delta):
    with _ra_n_lk:
        _ra_n[0] += delta
        return _ra_n[0]

# A 403 while reading ahead (an address that has expired, or been taken back): the server gets fresh
# addresses for the video and fetches from them in place of the player's (the same file: same itag, audio track and
# length, so the same bytes); the player's playlist stays as it is. Only on a 403: during a long throttled stretch
# fresh addresses are throttled too, and each fetch is another request for the video.
RA_FRESH_GAP = 20                        # seconds: fresh addresses at most this often for a video
_gv_fresh, _gv_fresh_lk = {}, threading.Lock()   # video id -> (when, {(itag, xtags, clen): address})


def _gv_stream_key(url):
    q = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)
    g = lambda k: (q.get(k) or [""])[0]
    return g("id"), (g("itag"), g("xtags"), g("clen"))


def _gv_vid(gid):
    with _gv_lk:
        hit = _gv_ids.get(gid)
    return hit[0] if hit else None


def gv_current(url):
    """the address to fetch a stream from: a fresh one in place of url when there is one"""
    gid, k = _gv_stream_key(url)
    vid = _gv_vid(gid)
    with _gv_fresh_lk:
        f = _gv_fresh.get(vid)
    fresh = f[1].get(k) if f else None
    if not fresh:
        return url
    try:   # only while it's good, and not in place of an address the player got later than it
        fx, ux = int(_qarg(fresh, "expire") or 0), int(_qarg(url, "expire") or 0)
    except ValueError:
        return url
    return fresh if fx > time.time() + 30 and fx >= ux else url


def gv_refresh(url, why):
    """fresh addresses for the video url is a stream of: True when there's one for this stream"""
    from ..core.workers import _video_json
    gid, k = _gv_stream_key(url)
    vid = _gv_vid(gid)
    if not vid:
        return False
    with _gv_fresh_lk:
        f = _gv_fresh.get(vid)
        if f and time.time() - f[0] < RA_FRESH_GAP:
            return k in f[1]
        _gv_fresh[vid] = (time.time(), f[1] if f else {})
    with vid_lk:
        for c in [c for c in vid_cache if c.split("?")[0] == "/api/v1/videos/" + vid]:
            vid_cache.pop(c, None)
    with hls_lk:
        for c in [c for c in hls_cache if c[0] == vid]:
            hls_cache.pop(c, None)
    t0 = time.time()
    try:
        d = _video_json(vid)
    except Exception as ex:
        log("readahead", "fresh addresses for %s FAILED (%s): %s" % (vid, why, repr(ex)[:60]), t0, every=0)
        return False
    m = {}
    for fm in (d.get("adaptiveFormats") or []) + (d.get("formatStreams") or []):
        u = fm.get("url") or ""
        if u.startswith("https://"):
            m[_gv_stream_key(u)[1]] = u
    with _gv_fresh_lk:
        _gv_fresh[vid] = (time.time(), m)
        for old in sorted(_gv_fresh, key=lambda v: _gv_fresh[v][0])[:-200]:
            del _gv_fresh[old]
    log("readahead", "fresh addresses for %s (%s)%s" % (vid, why, "" if k in m else ", but not for itag %s" % k[0]), t0, every=0)
    return k in m


class _ReadAhead:
    """one stream's bytes start..start+len(buf)-1, read up to end by one thread on one connection"""

    def __init__(self, url, clen, bps):
        self.url, self.clen, self.bps = url, clen, bps
        self.cv = threading.Condition()
        self.start, self.buf, self.end = 0, bytearray(), -1
        self.gen, self.err, self.used, self.alive, self.need = 0, None, time.time(), True, -1
        self.thread = threading.Thread(target=self._run, name="ra-itag" + _qarg(url, "itag"), daemon=True)
        self.thread.start()

    def have(self):
        return self.start + len(self.buf)

    def stop(self):
        with self.cv:
            _ra_held(-len(self.buf))
            self.alive, self.buf = False, bytearray()
            self.cv.notify_all()

    def want(self, a, b):
        """the player asks for a..b: move there if that's elsewhere (a seek), drop what's well behind, read ahead of b"""
        with self.cv:
            self.used = time.time()
            if not (self.start <= a <= self.have() + RA_MIN):
                self.gen += 1
                _ra_held(-len(self.buf))
                self.start, self.buf, self.end, self.err, self.need = a, bytearray(), -1, None, -1
            elif self.err is not None and getattr(self.err, "code", None) != 403:
                self.err = None                   # a passing failure: try again; a 403 goes the old way until a seek
            if a - RA_BEHIND > self.start:
                n = min(a - RA_BEHIND - self.start, len(self.buf))    # never past what's here: have() stays put
                del self.buf[:n]
                self.start += n
                _ra_held(-n)
            self.need = max(self.need, b)
            self.end = min(self.clen - 1, max(self.end, b + max(RA_MIN, int(self.bps * RA_AHEAD_S))))
            self.cv.notify_all()

    def bytes_from(self, pos, upto, timeout):
        """what's here from pos on (at most to upto), waiting up to timeout for some; b"" if none or it's gone"""
        dl = time.time() + timeout
        with self.cv:
            while self.alive and self.err is None and self.start <= pos and self.have() <= pos:
                left = dl - time.time()
                if left <= 0:
                    return b""
                self.cv.wait(min(left, 5))
            if not (self.start <= pos < self.have()):
                return b""
            self.used = time.time()
            return bytes(self.buf[pos - self.start:min(self.have(), upto + 1) - self.start])

    def _failed(self, ex, pos, gen, fails, final):
        """after a failed request: the player's requests go the old way when it's final or the 4th in a row (the
        old way knows what to do), otherwise a pause before the next try; the count of failures in a row"""
        if final or fails >= 4:
            log("readahead", "FAIL at %d: %s" % (pos, repr(ex)[:70]), every=0)
            with self.cv:
                if gen == self.gen:
                    self.err = ex
                self.cv.notify_all()
            return 0
        time.sleep(0.5 * fails)                    # the proxy sometimes refuses a new tunnel
        return fails

    def _run(self):
        fails, fresh_403, slow_run = 0, 0.0, 0
        while True:
            with self.cv:
                while self.alive:
                    if time.time() - self.used > RA_IDLE:
                        _ra_held(-len(self.buf))
                        self.alive, self.buf = False, bytearray()     # nobody is asking any more: free the memory
                        break
                    if self.have() <= self.end and self.err is None:
                        # past what the player has asked for, only while all streams together hold under RA_TOTAL
                        if self.have() <= self.need or _ra_held(0) + RA_CHUNK <= RA_TOTAL:
                            break
                        self.cv.wait(1)
                    else:
                        self.cv.wait(5)
                if not self.alive:
                    return
                pos, gen = self.have(), self.gen
                end = min(self.end, pos + RA_CHUNK - 1)
            got, slow = 0, False
            slow_s = RA_SLOW_S * 2 ** min(slow_run, 3)
            try:
                r = gv_open(gv_current(self.url), "bytes=%d-%d" % (pos, end), 30)
                if r.status != 206 or not (r.headers.get("Content-Range") or "").startswith("bytes %d-" % pos):
                    r.close()                      # not the bytes asked for (a server may answer a range with all of it)
                    raise ValueError("answered %s, not bytes from %d" % (r.status, pos))
            except Exception as ex:
                fails += 1
                # an address that has expired or been taken back: fresh ones (gv_refresh limits how often)
                if getattr(ex, "code", None) == 403 and time.time() - fresh_403 > RA_FRESH_GAP:
                    fresh_403 = time.time()
                    if gv_refresh(self.url, "403"):
                        fails = 0
                        continue
                fails = self._failed(ex, pos, gen, fails, isinstance(ex, (urllib.error.HTTPError, ValueError)))
                continue
            ws, wb = 0.0, 0
            try:
                while True:
                    a = time.time()
                    chunk = r.read1(256 << 10)
                    ws += time.time() - a
                    wb += len(chunk)
                    if not chunk:
                        break
                    with self.cv:
                        if gen != self.gen or not self.alive:
                            break
                        self.buf += chunk
                        _ra_held(len(chunk))
                        self.cv.notify_all()
                    got += len(chunk)
                    fails = 0
                    if ws >= slow_s:
                        if wb < min(RA_SLOW_X * self.bps, GV_SLOW_MAX) * ws and end - pos - got > (1 << 20):
                            slow = True
                            break
                        ws, wb = 0.0, 0
            except Exception as ex:
                log("readahead", "cut at %d: %s" % (pos + got, repr(ex)[:60]), every=0)
                fails = self._failed(ex, pos + got, gen, fails + 1, False)
            finally:
                r.close()
            if slow:
                slow_run += 1
                log("readahead", "slow connection (%.1f Mbit/s): a new one at %d" % (wb * 8 / ws / 1e6, pos + got), every=0)
            elif got:
                slow_run = 0


def ra_serve(h, url):
    """h's request for url, from the read-ahead: False when it isn't one to read ahead for (h is untouched then)"""
    if RA_AHEAD_S <= 0:
        return False
    m = re.fullmatch(r"bytes=(\d+)-(\d+)", (h.headers.get("Range") or "").strip())
    q = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)
    try:
        clen, dur = int(q["clen"][0]), float(q["dur"][0])
        bps = clen / dur
    except (KeyError, ValueError, OverflowError, ZeroDivisionError):
        return False
    if not m or clen <= 0 or not 0 < bps < float("inf"):
        return False
    a, b = int(m.group(1)), min(int(m.group(2)), clen - 1)
    if a > b or not RA_MIN_REQ <= b - a + 1 <= RA_MAX_REQ:
        return False
    now = time.time()
    with _ra_lk:
        for k, x in list(_ra.items()):
            if now - x.used > RA_IDLE or not x.alive:
                x.stop()
                del _ra[k]
        ra = _ra.get(url)
        if ra is None:
            ra = _ra[url] = _ReadAhead(url, clen, bps)
            log("readahead", "itag %s at %d%% (%d streams)" % (q.get("itag", ["?"])[0], 100 * a // clen, len(_ra)), every=0)
        total = sum(len(x.buf) for x in _ra.values())
        for k, x in sorted(_ra.items(), key=lambda kv: kv[1].used):
            if total <= RA_TOTAL:
                break
            if x is not ra:                       # over the cap: the streams asked for longest ago go first
                total -= len(x.buf)
                x.stop()
                del _ra[k]
    ra.want(a, b)
    data = ra.bytes_from(a, b, 60)
    if not data:
        # a 403, nothing for a minute, or another request moved the window away (the player asks for two places at
        # once when it starts): this one goes the old way
        log("readahead", "itag %s %d-%d the old way (%s)" % (q.get("itag", ["?"])[0], a, b, "error" if ra.err is not None else "not here"), every=0)
        return False
    h._ra_started = True
    h.send_response(206)
    mime = (q.get("mime") or [""])[0]
    h.send_header("Content-Type", mime if re.fullmatch(r"[\w.+-]+/[\w.+-]+", mime, re.ASCII) else "application/octet-stream")
    h.send_header("Content-Range", "bytes %d-%d/%d" % (a, b, clen))
    h.send_header("Accept-Ranges", "bytes")
    h.send_header("Content-Length", str(b - a + 1))
    h.end_headers()
    pos = a
    try:
        while True:
            h.wfile.write(data)
            pos += len(data)
            if pos > b:
                break
            data = ra.bytes_from(pos, b, 30)
            if not data:
                h.close_connection = True      # the player sees a short answer and asks again
                log("readahead", "gave up at %d of %d-%d" % (pos, a, b), every=0)
                break
    except OSError:
        h.close_connection = True              # the player went away
    return True
