"""DASH and HLS lists, and live streams."""
import base64
import gzip
import re
import time
import urllib.error
import urllib.parse
import urllib.request

from ..core.base import LIVE_CACHE, LIVE_ORIGIN, SABR, YT
from ..streams.hls import dash_mpd, hls_master, hls_media
from ..core.logs_caches import log
from ..captions.ytdlp import live_entry, live_segment_retry, live_window
from ..streams.live_pull import live_pull
from ..youtube.video import sabr_get, sabr_live_first
from ..captions.live import live_cc
from ..core.workers import worker_forward


class LiveOut:
    """DASH and HLS lists, and live streams."""

    def send_list(self, text, ctype):
        """a list of streams or pieces; one with thousands of pieces is megabytes, nearly all the same: packed"""
        b = text.encode()
        z = len(b) > 20000 and "gzip" in (self.headers.get("Accept-Encoding") or "")
        if z:
            b = gzip.compress(b, 3)
        self.send_response(200)
        self.send_header("Content-Type", ctype)
        self.send_header("Cache-Control", "no-store")
        if z:
            self.send_header("Content-Encoding", "gzip")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def dash(self, p):
        # /api/p/dash/<id>.mpd: every quality for the web player (dash_mpd)
        if worker_forward(self, self.path.split("?")[0].rstrip("/")):
            return
        m = re.search(r"/dash/([\w-]{11})\.mpd$", p)
        if not m:
            return self.send(404, {"error": "not found"})
        t0 = time.time()
        try:
            text = dash_mpd(m.group(1))
        except Exception as ex:
            log("dash", "%s FAIL %s" % (m.group(1), repr(ex)[:120]), t0)
            return self.send(502, {"error": "Couldn't make the stream list: %s" % ex})
        self.send_list(text, "application/dash+xml")

    def hls(self, p):
        # /api/p/hls/<id>.m3u8 (the list of qualities), /api/p/hls/<id>/<itag>.m3u8 (one of them)
        if worker_forward(self, self.path.split("?")[0].rstrip("/")):
            return
        m = re.search(r"/hls/([\w-]{11})(?:/(\d+(?:-[A-Za-z]{2,3}(?:-[A-Za-z0-9]{1,8})*)?))?\.m3u8$", p)
        if not m:
            return self.send(404, {"error": "not found"})
        t0 = time.time()
        try:
            try:
                h = max(0, min(4320, int(self.qs().get("h") or 0)))
            except ValueError:
                h = 0
            text = hls_media(m.group(1), m.group(2)) if m.group(2) else hls_master(m.group(1), h)
        except Exception as ex:
            log("hls", "%s FAIL %s" % (p.rsplit("/hls/", 1)[-1][:24], repr(ex)[:120]), t0)
            return self.send(502, {"error": "Couldn't make the stream list: %s" % ex})
        self.send_list(text, "application/vnd.apple.mpegurl")

    def sabr_live(self, part, t0, vid=None):
        """/api/p/live/sabr/<master.m3u8|media.m3u8|seg>?v=..: the SABR helper's live HLS, its relative
        addresses kept relative (they resolve under /api/p/live/sabr/)"""
        q = urllib.parse.urlsplit(self.path).query if vid is None else urllib.parse.urlencode({"v": vid})
        try:
            r = sabr_get("/live/%s?%s" % (part, q), None, 40)
            b = r.read()
        except urllib.error.HTTPError as e:
            log("live", "SABR %s %d" % (part, e.code), t0, every=0)
            return self.send(e.code if e.code in (400, 404) else 502, {"error": "No live SABR stream"})
        except Exception as ex:
            log("live", "SABR %s FAIL %s" % (part, repr(ex)[:80]), t0, every=0)
            return self.send(502, {"error": "No live SABR stream"})
        if vid is not None:                            # the master, asked at /api/p/live/<id>.m3u8: addresses from the root
            b = re.sub(rb"(?m)^(media\.m3u8\?)", ("%s/api/p/live/sabr/" % LIVE_ORIGIN).encode() + rb"\1", b)
            b = b.replace(b'URI="media.m3u8?', ('URI="%s/api/p/live/sabr/media.m3u8?' % LIVE_ORIGIN).encode())
        self.send_response(200)
        self.send_header("Content-Type", r.headers.get("Content-Type") or "application/octet-stream")
        self.send_header("Cache-Control", r.headers.get("Cache-Control") or "no-cache")
        self.send_header("Content-Length", str(len(b)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        self.wfile.write(b)

    def live(self, p):
        qs = urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query)
        t0 = time.time()
        try:
            ms = re.search(r"/live/sabr/(master\.m3u8|media\.m3u8|seg\.mp4)$", p)
            if ms:                                     # a live stream over SABR (the helper's HLS)
                return self.sabr_live(ms.group(1), t0)
            mq = re.search(r"/live/q/([\w-]{11})/(\d+)/(\d+)\.ts$", p)
            if "/live/s/" in p or mq:                  # media segment
                if mq:                                 # an older one by number (live_back_lines): the newest's address with it
                    vid, itag, sq = mq.group(1), mq.group(2), int(mq.group(3))
                    pl = live_pull(vid, itag, create=False)
                    tmpl = pl.tmpl if pl else None
                    if not tmpl:
                        text = YT.open(live_entry(vid)["variants"][itag][1], timeout=20).read().decode()
                        tmpl = [l for l in text.splitlines() if l.startswith("https://")][-1]
                    m0 = re.search(r"/sq/(\d+)/", tmpl)
                    if not m0:
                        return self.send(404, {"error": "segment"})
                    u = tmpl.replace(m0.group(0), "/sq/%d/" % sq, 1)
                else:
                    b = p.rsplit("/", 1)[1].removesuffix(".ts")
                    u = base64.urlsafe_b64decode(b + "=" * (-len(b) % 4)).decode()
                if not re.match(r"^https://[\w.-]+\.googlevideo\.com/videoplayback/", u):
                    return self.send(400, {"error": "bad url"})
                mk = re.search(r"/id/([\w-]{11})[^/]*/itag/(\d+)/.*?/sq/(\d+)/", u)
                pl = live_pull(mk.group(1), mk.group(2), create=False) if mk else None
                got = pl.segment(int(mk.group(3))) if pl else None
                if got:
                    self.send_response(200)
                    self.send_header("Content-Type", got[0])
                    self.send_header("Content-Length", str(len(got[1])))
                    self.send_header("Cache-Control", "no-store")
                    self.end_headers()
                    self.wfile.write(got[1])
                    return
                try:
                    r = YT.open(urllib.request.Request(u), timeout=30)
                except urllib.error.HTTPError as he:
                    m2 = re.search(r"/id/([\w-]{11})", u)
                    if he.code == 403 and m2 and m2.group(1) in LIVE_CACHE:
                        LIVE_CACHE[m2.group(1)]["at"] = 0
                        log("live", f"segment 403 {m2.group(1)} -> forcing re-resolve", t0, every=0)
                    else:
                        log("live", f"segment {he.code}", t0)
                    # rebuild the same segment from a fresh playlist instead of failing the player
                    r = live_segment_retry(u, he.code)
                    if r is None:
                        raise
                self.send_response(200)
                self.send_header("Content-Type", r.headers.get("Content-Type") or "video/mp2t")
                if r.headers.get("Content-Length"):
                    self.send_header("Content-Length", r.headers["Content-Length"])
                else:
                    self.send_header("Connection", "close")   # unknown length frames by close
                self.end_headers()
                while True:
                    chunk = r.read(65536)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                return
            mc = re.search(r"/live/([\w-]{11})/cc\.json$", p)
            if mc:                                     # live captions
                q = {k: v[0] for k, v in qs.items()}
                try:
                    lo, hi = int(q.get("from", "0")), int(q.get("to", "0"))
                except ValueError:
                    return self.send(400, {"error": "bad range"})
                c = live_cc(mc.group(1), q.get("engine"))
                return self.send(200, {"status": c.status, "lag": c.lag, "cues": c.get(lo, min(hi, lo + 40))})
            m = re.search(r"/live/([\w-]{11})(?:\.m3u8)?(?:/(\d+)(?:\.m3u8)?)?$", p)
            if not m:
                return self.send(400, {"error": "video id"})
            vid, itag = m.group(1), m.group(2)
            if itag is None and sabr_live_first(vid):
                return self.sabr_live("master.m3u8", t0, vid)
            try:
                e = live_entry(vid)
            except Exception as ex:
                # no HLS from the usual clients: SABR, the way youtube.com itself plays it
                if itag is None and SABR != "0":
                    log("live", "%s no HLS (%s) -> SABR" % (vid, repr(ex)[:80]), t0, every=0)
                    return self.sabr_live("master.m3u8", t0, vid)
                raise
            if itag is None:                           # master playlist
                lines = ["#EXTM3U", "#EXT-X-INDEPENDENT-SEGMENTS"]
                for t, (inf, _) in sorted(e["variants"].items(), key=lambda kv: int(kv[0])):
                    inf = re.sub(r',SUBTITLES="[^"]*"', "", inf)
                    lines += [inf, f"{LIVE_ORIGIN}/api/p/live/{vid}/{t}.m3u8"]
                body = ("\n".join(lines) + "\n").encode()
            else:                                      # media playlist
                pl = live_pull(vid, itag) if itag in e["variants"] else None
                text = pl.playlist() if pl else None
                # Apple's own player (AVPlayer: the Apple apps, Safari on iPhone and iPad) stops following a live
                # playlist with the hour of history in front (#466): it gets the plain live window
                back = "AppleCoreMedia" not in (self.headers.get("User-Agent") or "")
                win = pl.window(back) if text else None
                if win:
                    body = win.encode()
                elif text:
                    body = live_window(text, vid, itag, back).encode()
                else:
                  try:
                    text = YT.open(e["variants"][itag][1], timeout=20).read().decode()
                  except Exception as ex:
                    log("live", f"playlist {vid}/{itag} stale ({repr(ex)[:80]}) -> re-resolve", t0, every=0)
                    e = live_entry(vid, force=True)
                    text = YT.open(e["variants"][itag][1], timeout=20).read().decode()
                  body = live_window(text, vid, itag, back).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/vnd.apple.mpegurl")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True
        except Exception as ex:
            log("live", f"502 {p[:60]} {type(ex).__name__}: {str(ex)[:120]}", t0, every=0)
            self.close_connection = True   # headers may already be out
            try:
                self.send(502, {"error": str(ex)[:300]})
            except Exception:
                pass
