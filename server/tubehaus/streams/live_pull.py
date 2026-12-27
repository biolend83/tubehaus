"""Live streams: segments fetched before the player asks."""
import base64
import http.client
import queue
import re
import threading
import time
import urllib.parse

from ..core.base import LIVE_BASE, TLS, YT_PROXY
from ..core.logs_caches import log
from ..captions.ytdlp import LIVE_WINDOW, live_back_lines, live_entry

# ---------- live pull-ahead: segments are fetched before the player asks ----------
# Measured: a 1-second live segment took 1.5 s through a proxy when every fetch
# opened a new TCP + CONNECT + TLS session, 0.45 s on a kept-alive one. So:
#  - GV_POOL keeps HTTPS connections to googlevideo open (through YT_PROXY if set);
#  - a LivePull per watched (video, itag) polls the playlist every second and pulls each
#    new segment into memory with a few parallel workers. The player sits 20-30 s behind
#    the edge (web/y/player.js, defaultPresentationDelay), so slow or failed segments are retried
#    here long before it needs them, and it is served from RAM at LAN speed.

PULL_KEEP = 60        # segments kept per variant (~1 min, ~40 MB at 1080p)
PULL_WORKERS = 4
PULL_IDLE = 30        # stop pulling a variant this long after the player last asked


class GVPool:
    """Keep-alive HTTPS connections to googlevideo hosts, through YT_PROXY when set."""

    def __init__(self, per_host=8):
        self.idle, self.lock, self.per_host = {}, threading.Lock(), per_host

    def get(self, url, timeout=20, hops=3):
        sp = urllib.parse.urlsplit(url)
        host, path = sp.hostname, sp.path + ("?" + sp.query if sp.query else "")
        for attempt in range(2):
            with self.lock:
                lst = self.idle.get(host)
                c = lst.pop() if lst else None
            fresh = c is None
            if fresh:
                if YT_PROXY:
                    ph, pp = YT_PROXY.rsplit(":", 1)
                    c = http.client.HTTPSConnection(ph, int(pp), timeout=timeout, context=TLS)
                    c.set_tunnel(host, 443)
                else:
                    c = http.client.HTTPSConnection(host, 443, timeout=timeout, context=TLS)
            elif c.sock:
                c.sock.settimeout(timeout)
            try:
                c.request("GET", path)
                r = c.getresponse()
                body = r.read()
            except Exception:
                c.close()
                if fresh or attempt:
                    raise
                continue                      # the pooled connection had gone stale
            if r.will_close:
                c.close()
            else:
                with self.lock:
                    lst = self.idle.setdefault(host, [])
                    if len(lst) < self.per_host:
                        lst.append(c)
                    else:
                        c.close()
            if r.status in (301, 302, 303, 307, 308) and hops and r.getheader("Location"):
                return self.get(urllib.parse.urljoin(url, r.getheader("Location")), timeout, hops - 1)
            return r.status, r.getheader("Content-Type"), body


GV_POOL = GVPool()
LIVE_PULL, LIVE_PULL_LOCK = {}, threading.Lock()


def _sq(url):
    m = re.search(r"/sq/(\d+)/", url)
    return int(m.group(1)) if m else None


def ts_first_pts(ts):
    """First video PTS (90 kHz) in an MPEG-TS segment, or None."""
    for i in range(0, min(len(ts), 188 * 4000) - 187, 188):
        pk = ts[i:i + 188]
        if pk[0] != 0x47 or not (pk[1] & 0x40):
            continue
        afc, off = (pk[3] >> 4) & 3, 4
        if afc == 2:
            continue
        if afc == 3:
            off += 1 + pk[4]
        pes = pk[off:]
        if len(pes) < 14 or pes[:3] != b"\x00\x00\x01" or not 0xE0 <= pes[3] <= 0xEF or not pes[7] & 0x80:
            continue
        b = pes[9:14]
        return ((b[0] >> 1) & 7) << 30 | b[1] << 22 | (b[2] >> 1) << 15 | b[3] << 7 | b[4] >> 1
    return None


class LivePull:
    def __init__(self, vid, itag):
        self.vid, self.itag = vid, itag
        self.cond = threading.Condition()
        self.segs = {}            # sq -> (content type, bytes)
        self.inflight = set()     # queued or being fetched
        self.fetching = set()     # being fetched right now
        self.urgent = set()       # re-queued at the front because the player is waiting
        self.tmpl, self.last, self.queued = None, -1, -1
        self.text, self.text_at = None, 0.0
        self.used = time.time()
        self.q = queue.PriorityQueue()
        # per segment: exact duration, discontinuity before it, discontinuity sequence -
        # from YouTube's own playlist while the segment is listed there, else worked
        # out from the video timestamps of the segments we pulled
        self.meta, self.pts = {}, {}
        self.stats = {"pulled": 0, "hit": 0, "miss": 0, "retry": 0, "fail": 0}
        threading.Thread(target=self.watch, name=f"pull-{vid}-{itag}", daemon=True).start()
        for i in range(PULL_WORKERS):
            threading.Thread(target=self.worker, name=f"pullw-{vid}-{itag}-{i}", daemon=True).start()

    # -- the playlist edge
    def watch(self):
        fails = 0
        while time.time() - self.used < PULL_IDLE:
            t0 = time.time()
            try:
                e = live_entry(self.vid)
                st, _, body = GV_POOL.get(e["variants"][self.itag][1], timeout=15)
                if st == 403:
                    live_entry(self.vid, force=True)
                    raise RuntimeError("playlist 403")
                if st != 200:
                    raise RuntimeError(f"playlist {st}")
                text = body.decode()
                segs = [l for l in text.splitlines() if l.startswith("https://")]
                last = _sq(segs[-1]) if segs else None
                if last is None:
                    raise RuntimeError("no segments")
                mm = re.search(r"#EXT-X-DISCONTINUITY-SEQUENCE:(\d+)", text)
                d, dur, disc = int(mm.group(1)) if mm else 0, None, False
                found = {}
                for line in text.splitlines():
                    if line == "#EXT-X-DISCONTINUITY":
                        disc, d = True, d + 1
                    elif line.startswith("#EXTINF:"):
                        dur = float(line[8:].split(",")[0])
                    elif line.startswith("https://"):
                        k = _sq(line)
                        if k is not None and dur:
                            found[k] = {"dur": dur, "disc": disc, "dseq": d}
                        dur, disc = None, False
                with self.cond:
                    self.meta.update(found)
                    self.text, self.text_at, self.tmpl, self.last = text, time.time(), segs[-1], last
                    start = max(self.queued + 1, last - 25)       # first poll: backfill what the player will want
                    for sq in range(start, last + 1):
                        if sq not in self.segs and sq not in self.inflight:
                            self.inflight.add(sq)
                            self.q.put((1, sq))
                    self.queued = max(self.queued, last)
                    for old in [k for k in self.segs if k < last - PULL_KEEP]:
                        del self.segs[old]
                    for dct in (self.meta, self.pts):
                        for old in [k for k in dct if k < last - PULL_KEEP - 5]:
                            del dct[old]
                    self.cond.notify_all()
                fails = 0
            except Exception as ex:
                fails += 1
                log("live", f"pull {self.vid}/{self.itag} playlist FAIL {repr(ex)[:100]}", every=30)
                if fails >= 3:
                    try:
                        live_entry(self.vid, force=True)
                    except Exception:
                        pass
                    fails = 0
            time.sleep(max(0.2, 1.0 - (time.time() - t0)))
        with LIVE_PULL_LOCK:
            if LIVE_PULL.get((self.vid, self.itag)) is self:
                del LIVE_PULL[(self.vid, self.itag)]
        for _ in range(PULL_WORKERS):
            self.q.put((9, -1))
        log("live", f"pull {self.vid}/{self.itag} stopped {self.stats}", every=0)

    # -- segment fetchers
    def worker(self):
        while True:
            _, sq = self.q.get()
            if sq < 0:
                return
            with self.cond:
                if sq in self.segs or sq in self.fetching:
                    continue                                # duplicate of an urgent re-queue
                self.fetching.add(sq)
            got = None
            for attempt in range(5):
                with self.cond:
                    tmpl, last = self.tmpl, self.last
                if sq < last - PULL_KEEP:
                    break                                   # fell out of the window
                if sq > last:
                    time.sleep(0.5)                          # not produced yet
                    continue
                try:
                    st, ctype, body = GV_POOL.get(tmpl.replace("/sq/%d/" % last, "/sq/%d/" % sq, 1), timeout=20)
                    if st == 200 and body:
                        got = (ctype or "video/mp2t", body)
                        break
                    if st == 403:
                        live_entry(self.vid, force=True)
                except Exception:
                    pass
                self.stats["retry"] += 1
                time.sleep(0.3 * (attempt + 1))
            with self.cond:
                self.inflight.discard(sq)
                self.fetching.discard(sq)
                self.urgent.discard(sq)
                if got:
                    self.segs[sq] = got
                    self.stats["pulled"] += 1
                    pts = ts_first_pts(got[1])
                    if pts is not None:
                        self.pts[sq] = pts
                else:
                    self.stats["fail"] += 1
                self.cond.notify_all()

    # -- what the HTTP handler calls
    def playlist(self):
        self.used = time.time()
        with self.cond:
            if self.text is None:
                self.cond.wait(8)
            return self.text if self.text and time.time() - self.text_at < 3 else None

    def window(self, back=True):
        """Our LIVE_WINDOW-segment playlist with YouTube's real durations and
        discontinuities, so the player's timeline matches the video and it never
        jumps a 'gap' that is really a timestamp reset."""
        with self.cond:
            if self.tmpl is None or not self.meta:
                return None
            last, tmpl = self.last, self.tmpl
            first = max(0, last - LIVE_WINDOW + 1, last - PULL_KEEP)
            known = [m["dur"] for m in self.meta.values()]
            typical = max(set(known), key=known.count)
            durs, discs = {}, {}
            for sq in range(first, last + 1):
                m = self.meta.get(sq)
                if m:
                    durs[sq], discs[sq] = m["dur"], m["disc"]
                    continue
                a, b, prev = self.pts.get(sq), self.pts.get(sq + 1), self.pts.get(sq - 1)
                dt = ((b - a) % (1 << 33)) / 90000 if a is not None and b is not None else None
                durs[sq] = dt if dt and 0.3 * typical < dt < 1.7 * typical else typical
                jump = ((a - prev) % (1 << 33)) / 90000 if a is not None and prev is not None else None
                discs[sq] = bool(jump is not None and abs(jump - durs.get(sq - 1, typical)) > 1.0)
            # discontinuity sequence of the first segment, counted back from a known one
            anchor = next((sq for sq in range(first, last + 1) if sq in self.meta), None)
            dseq = 0
            if anchor is not None:
                dseq = self.meta[anchor]["dseq"] - sum(1 for sq in range(first + 1, anchor + 1) if discs[sq])
            start, older = live_back_lines(self.vid, self.itag, first, "%.6f" % typical, back)
            out = ["#EXTM3U", "#EXT-X-VERSION:3",
                   "#EXT-X-TARGETDURATION:%d" % max(1, round(max(durs.values()) + 0.4)),
                   "#EXT-X-MEDIA-SEQUENCE:%d" % start, "#EXT-X-DISCONTINUITY-SEQUENCE:%d" % max(0, dseq)] + older
            for sq in range(first, last + 1):
                if discs[sq] and sq != first:
                    out.append("#EXT-X-DISCONTINUITY")
                u = tmpl.replace("/sq/%d/" % last, "/sq/%d/" % sq, 1)
                out += ["#EXTINF:%.6f," % durs[sq], LIVE_BASE + base64.urlsafe_b64encode(u.encode()).decode().rstrip("=") + ".ts"]
            return "\n".join(out) + "\n"

    def segment(self, sq, timeout=15):
        self.used = time.time()
        deadline = time.time() + timeout
        with self.cond:
            while True:
                if sq in self.segs:
                    self.stats["hit"] += 1
                    return self.segs[sq]
                if self.last >= 0 and (sq < self.last - PULL_KEEP or sq > self.last + 5):
                    break
                if 0 <= sq <= self.last and sq not in self.fetching and sq not in self.urgent:
                    self.inflight.add(sq)
                    self.urgent.add(sq)
                    self.q.put((0, sq))                     # the player is waiting: jump the queue
                left = deadline - time.time()
                if left <= 0:
                    break
                self.cond.wait(left)
        self.stats["miss"] += 1
        return None


def live_pull(vid, itag, create=True):
    with LIVE_PULL_LOCK:
        p = LIVE_PULL.get((vid, itag))
        if p is None and create:
            p = LIVE_PULL[(vid, itag)] = LivePull(vid, itag)
            log("live", f"pull {vid}/{itag} start", every=0)
        return p
