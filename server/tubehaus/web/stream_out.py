"""A video's bytes on their way to the player, and downloads."""
import re
import time
import urllib.error
import urllib.parse
import urllib.request

from ..core import base
from ..core.logs_caches import log
from ..youtube.client import VIS_UA
from ..youtube.video import gv_cut_off, sabr_get
from ..streams.googlevideo import (
    GV_SLOW_LEFT, GV_SLOW_S, RA_AHEAD_S, eng_format_size, eng_format_url, gv_current, gv_fetch, gv_open, gv_slow_bps,
    gv_url, ra_serve
)
from ..core.workers import _companion_url, self_stream_ok


class StreamOut:
    """A video's bytes on their way to the player, and downloads."""

    def _pipe_resume(self, req, resp, code, hdrs, t0):
        """Copy an upstream body to the client, resuming with Range when the
        connection is cut short. Nothing is buffered, so length does not matter."""
        want = hdrs.get("Content-Length")
        want = int(want) if want and want.isdigit() else None
        self.send_response(code)
        for h in ("Content-Type", "Content-Range", "Accept-Ranges", "Content-Disposition"):
            if hdrs.get(h):
                self.send_header(h, hdrs[h])
        if want is not None:
            self.send_header("Content-Length", str(want))
        else:
            self.send_header("Connection", "close")
            self.close_connection = True
        self.end_headers()
        sent, resumes = 0, 0
        # bytes go on to the player as they arrive (whole 1 MB reads left it with nothing for 10 s and more on a slow
        # connection, and it gave up: error 1003), and a connection YouTube has slowed to a trickle is left for a new
        # one from where it got to. Only time spent waiting for YouTube counts, so a slow player never looks like a
        # slow YouTube (#286)
        wait_s, wait_b, slow = 0.0, 0, 0
        slow_bps = gv_slow_bps(req.full_url)
        # a resume asks for the rest of what the first answer held, not "bytes=<sent>-" from the file's start: where
        # that starts is in its Content-Range (a suffix range, "bytes=-N", doesn't say), and a 200 is the whole file.
        # With neither, or with the range in the address (range=, where a Range header doesn't apply), there is
        # nothing to resume from (base None)
        m = re.match(r"bytes (\d+)-(\d+)/", hdrs.get("Content-Range") or "")
        base, last = (0, "") if code == 200 else (int(m.group(1)), m.group(2)) if m else (None, "")
        if "range" in urllib.parse.parse_qs(urllib.parse.urlsplit(req.full_url).query):
            base = None
        elif base is not None and last and want is not None and int(last) - base + 1 != want:
            base = None                         # Content-Range and Content-Length disagree: which is right isn't known
        while True:
            try:
                a = time.time()
                chunk = (getattr(resp, "read1", None) or resp.read)(1 << 20)
                wait_s += time.time() - a
                wait_b += len(chunk)
            except Exception as ex:
                log("stream", "cut %s at %dB (%s)" % (
                    self.path.split("?")[0][:40], sent, repr(ex)[:50]), t0)
                getattr(resp, "close", lambda: None)()
                chunk = b""
            if want is not None and len(chunk) > want - sent:
                chunk = chunk[:want - sent]             # never more than the Content-Length the player was promised
            if chunk:
                try:
                    self.wfile.write(chunk)
                except Exception:
                    getattr(resp, "close", lambda: None)()
                    return          # client went away mid-download
                sent += len(chunk)
                if want is not None and sent >= want:
                    # all the player was promised: an answer read to its end is back in the pool already, and anything
                    # more (a replacement longer than asked for) isn't the player's, so it isn't waited for
                    getattr(resp, "close", lambda: None)()
                    break
                if wait_s < GV_SLOW_S:
                    continue
                if wait_b >= slow_bps * wait_s or want is None or base is None or want - sent < GV_SLOW_LEFT or resumes >= 8:
                    wait_s, wait_b = 0.0, 0
                    continue
                slow += 1
                getattr(resp, "close", lambda: None)()
            if want is None or base is None or sent >= want or resumes >= 8:
                break
            wait_s, wait_b = 0.0, 0
            resumes += 1
            r2 = urllib.request.Request(req.full_url, method="GET")
            for k, v in req.header_items():
                if k.lower() != "range":
                    r2.add_header(k, v)
            r2.add_header("Range", "bytes=%d-%s" % (base + sent, last))
            try:
                # WARP sometimes refuses a new tunnel (502 on CONNECT): try again twice before giving up
                for i in range(3):
                    try:
                        resp = gv_fetch(r2.full_url, dict(r2.header_items()), 120)
                        break
                    except urllib.error.HTTPError:
                        raise
                    except Exception:
                        if i == 2:
                            raise
                        time.sleep(0.3 * (i + 1))
                # only an answer that starts where the player's bytes stopped goes on (a 200 is the file from its start)
                if resp.status != 206 or not (resp.headers.get("Content-Range") or "").startswith("bytes %d-" % (base + sent)):
                    getattr(resp, "close", lambda: None)()
                    raise ValueError("answered %s, not bytes from %d" % (resp.status, base + sent))
            except Exception as ex:
                log("stream", "resume FAIL %dB %s" % (sent, repr(ex)[:60]), t0)
                if isinstance(ex, urllib.error.HTTPError) and ex.code == 403:
                    gv_cut_off(r2.full_url, "bytes=%d-" % (base + sent))
                break
        if want is not None and sent < want:
            self.close_connection = True        # cut short: the player sees it end and asks again, rather than wait
        if resumes:
            log("stream", "%dB with %d resume(s)%s %s" % (
                sent, resumes, " (%d for a slow connection)" % slow if slow else "", self.path.split("?")[0][:40]), t0, every=0)
        return

    def stream(self):
        # /companion/videoplayback?<YouTube's query>&host=<its server>: a video or audio stream, through YT_PROXY
        # (a stream only plays from the address it was given to). Ranges pass through; a cut connection resumes.
        url = gv_url(self.path)
        if not url:
            return self.send(400, {"error": "Not a stream address"})
        if not self_stream_ok(self):
            return
        h = {"User-Agent": VIS_UA, "Origin": "https://www.youtube.com", "Referer": "https://www.youtube.com/"}
        if self.headers.get("Range"):
            h["Range"] = self.headers["Range"]
        self._ra_started = False                 # set by ra_serve once its answer has begun
        try:
            if ra_serve(self, url):              # from the read-ahead (HT_READAHEAD), when it's a segment-sized range
                return
        except Exception as ex:
            log("readahead", "ERROR %s" % repr(ex)[:80], every=0)
            if self._ra_started:                  # the answer had begun: the player sees it cut short and asks again
                self.close_connection = True
                return
        if RA_AHEAD_S > 0:
            url = gv_current(url)                # the read-ahead's fresh address after a 403, when there is one
        req = urllib.request.Request(url, headers=h)
        t0 = time.time()
        try:
            r = gv_fetch(url, h, 60)
        except urllib.error.HTTPError as e:
            log("stream", "%d %s" % (e.code, url.split("?")[0][:60]), t0)
            if e.code == 403:
                gv_cut_off(url, h.get("Range"))
            return self.send(e.code, {"error": "YouTube answered %d for the stream" % e.code})
        except Exception as ex:
            log("stream", "FAIL %s" % repr(ex)[:80], t0)
            return self.send(502, {"error": "No connection to YouTube"})
        return self._pipe_resume(req, r, r.status, r.headers, t0)

    def sabr_stream(self):
        # /companion/sabr?v=<id>&itag=<n>[&xtags=]: a format YouTube gives only over SABR, from the helper (ranges pass through)
        if not self_stream_ok(self):
            return
        t0 = time.time()
        try:
            # (without a worker's thw/tht, which are the stream server's and not the helper's)
            q = "&".join(x for x in self.path.split("?", 1)[-1].split("&") if not x.startswith(("thw=", "tht=")))
            r = sabr_get("/track?" + q, self.headers.get("Range"), 90)
        except urllib.error.HTTPError as e:
            log("stream", "SABR %d" % e.code, t0, every=0)
            return self.send(e.code if e.code in (400, 404, 416) else 502, {"error": "No SABR stream"})
        except Exception as ex:
            log("stream", "SABR FAIL %s" % repr(ex)[:80], t0, every=0)
            return self.send(502, {"error": "No SABR stream"})
        self.send_response(r.status)
        for h in ("Content-Type", "Content-Range", "Accept-Ranges", "Content-Length"):
            if r.headers.get(h):
                self.send_header(h, r.headers[h])
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        try:
            while True:
                b = r.read(256 * 1024)
                if not b:
                    break
                self.wfile.write(b)
        except (BrokenPipeError, ConnectionResetError):
            pass
        finally:
            r.close()

    def download(self):
        # Browsers fetch a download in one un-ranged request, which YouTube
        # throttles to a crawl for adaptive formats; pull it in 10 MB ranges instead.
        qs = {k: v[0] for k, v in urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query).items()}
        vid, itag = qs.get("id", ""), qs.get("itag", "")
        if not re.fullmatch(r"[\w-]{11}", vid) or not itag.isdigit():
            return self.send(400, {"error": "bad id/itag"})
        t0 = time.time()
        try:
            url = eng_format_url(vid, itag)
            if not qs.get("title"):
                self.send_response(302)
                self.send_header("Location", _companion_url(url))
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            size = eng_format_size(vid, itag, url)
        except Exception as ex:
            log("download", f"latest_version {vid}/{itag} FAIL 502 {repr(ex)[:120]}", t0, every=0)
            return self.send(502, {"error": f"Couldn't get the video URL: {ex}"})
        log("download", f"latest_version {vid}/{itag} ok clen={size}", t0, every=0)
        name = qs.get("title") or f"{vid}.{itag}"
        if size is None:
            # muxed formats (e.g. itag 18) carry no clen but are ratebypass: pass the single stream through
            try:
                up = gv_open(url, timeout=60)
            except Exception as ex:
                log("download", f"open {vid}/{itag} FAIL 502 {repr(ex)[:120]}", t0, every=0)
                return self.send(502, {"error": f"Download failed: {ex}"})
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            if up.headers.get("Content-Length"):
                self.send_header("Content-Length", up.headers["Content-Length"])
            else:
                self.send_header("Connection", "close")   # unknown length frames by close
            self.send_header("Content-Disposition", "attachment; filename*=UTF-8''" + urllib.parse.quote(name))
            self.end_headers()
            try:
                while chunk := up.read(1 << 16):
                    self.wfile.write(chunk)
            except (BrokenPipeError, ConnectionResetError):
                self.close_connection = True
            except Exception as ex:
                self.close_connection = True
                log("download", f"passthrough {vid}/{itag} FAIL {repr(ex)[:120]}", t0, every=0)
            return
        self.send_response(200)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(size))
        self.send_header("Content-Disposition", "attachment; filename*=UTF-8''" + urllib.parse.quote(name))
        self.end_headers()
        pos, step = 0, 10_000_000
        try:
            while pos < size:
                end = min(pos + step, size) - 1
                for attempt in range(3):
                    try:
                        chunk = gv_open(f"{url}&range={pos}-{end}", timeout=60).read()
                        break
                    except (BrokenPipeError, ConnectionResetError):
                        raise
                    except Exception:
                        if attempt == 2:
                            raise
                self.wfile.write(chunk)
                pos = end + 1
            log("download", f"sent {vid}/{itag} {size}B", t0, every=0)
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True
        except Exception as ex:
            self.close_connection = True
            log("download", f"stream {vid}/{itag} FAIL at {pos}/{size} {repr(ex)[:120]}", t0, every=0)
        if pos < size:
            self.close_connection = True   # short body: the socket must not be reused
