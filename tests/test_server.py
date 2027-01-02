"""Unit tests for the parts of the TubeHaus server that don't need the network.

    python3 -m unittest discover -s tests
"""
import base64
import concurrent.futures
import contextlib
import gzip
import http.client
import http.server
import importlib.util
import io
import json
import os
import pathlib
import platform
import re
import shutil
import socket
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.parse

STATE = tempfile.mkdtemp(prefix="tubehaus-test-")
os.environ.update(HT_STATE=STATE, HT_YT_PROXY="", HT_WARP_ROTATE="0")
from unittest import mock

from server_modules import load      # (after the environment above: the settings are read as it loads)

ts = load()


class VisitorIdentity(unittest.TestCase):
    """a short identity (the home page failed) is used an hour, then the home page is asked again, while running"""
    def setUp(self):
        self.real = ts._eng_fetch_visitor
        self.saved = dict(ts._vis)

    def tearDown(self):
        ts._eng_fetch_visitor = self.real
        ts._vis.clear(); ts._vis.update(self.saved)

    def test_short_identity_is_replaced_after_an_hour(self):
        long_v = "L" * 450
        got = iter(["s" * 60, long_v])
        ts._eng_fetch_visitor = lambda: next(got)
        ts._vis.clear(); ts._vis.update(v=None)
        ts.jsave(ts.ENG_VISITOR, {})
        self.assertEqual(ts.eng_visitor(), "s" * 60)
        self.assertEqual(ts.eng_visitor(), "s" * 60)          # within the hour: kept
        ts._vis["until"] = time.time() - 1                    # the hour is up
        self.assertEqual(ts.eng_visitor(), long_v)
        self.assertGreater(ts._vis["until"], time.time() + 6 * 86400)

    def test_failed_refresh_keeps_the_old_one(self):
        ts._eng_fetch_visitor = lambda: None
        ts._vis.clear(); ts._vis.update(v="s" * 60, until=time.time() - 1)
        self.assertEqual(ts.eng_visitor(), "s" * 60)
        self.assertGreater(ts._vis["until"], time.time() + 500)


class BotDetection(unittest.TestCase):
    def test_bot_wall(self):
        d = {"playabilityStatus": {"status": "LOGIN_REQUIRED",
                                   "reason": "Sign in to confirm you're not a bot"}}
        self.assertTrue(ts.yt_blocked(d))

    def test_login_required_without_reason_is_the_bot_wall(self):
        self.assertTrue(ts.yt_blocked({"playabilityStatus": {"status": "LOGIN_REQUIRED"}}))

    def test_age_gate_is_not_a_bot_wall(self):
        d = {"playabilityStatus": {"status": "LOGIN_REQUIRED",
                                   "reason": "Sign in to confirm your age"}}
        self.assertFalse(ts.yt_blocked(d))

    def test_unavailable_video_is_not_a_bot_wall(self):
        self.assertFalse(ts.yt_blocked({"playabilityStatus": {"status": "ERROR", "reason": "Video unavailable"}}))

    def test_html_body(self):
        self.assertTrue(ts.yt_blocked(body="Sign in to confirm you’re not a bot".encode()))
        self.assertFalse(ts.yt_blocked(body=b"<html>ok</html>"))


class SorryPage(unittest.TestCase):
    """Google's "Sorry..." page in place of an InnerTube answer (a flagged WARP address): one new address, same
    request again (no network)"""
    SORRY = (b'<html><head><meta http-equiv="content-type" content="text/html; charset=utf-8"/><title>Sorry...</title>'
             b'</head><body>Our systems have detected unusual traffic from your computer network.</body></html>')

    def setUp(self):
        self.real = ts._it_post, ts.warp_rotate
        self.rotations, self.gaps = [], []

    def tearDown(self):
        ts._it_post, ts.warp_rotate = self.real

    def answers(self, *got):
        got = iter(got)
        self.asked = 0

        def post(*a, **k):
            self.asked += 1
            return next(got)
        ts._it_post = post

    def rotate(self, ok=True):
        def rot(why, started, gap=None):
            self.rotations.append(why)
            self.gaps.append(gap)
            return ok
        ts.warp_rotate = rot

    def test_the_page_is_recognised(self):
        self.assertTrue(ts.yt_sorry(self.SORRY))
        self.assertTrue(ts.yt_sorry(b"<a href='https://www.google.com/sorry/index?continue=x'>"))
        self.assertFalse(ts.yt_sorry(b'{"error": {"code": 403, "message": "The caller does not have permission"}}'))
        self.assertFalse(ts.yt_sorry(b""))
        self.assertFalse(ts.yt_sorry(None))

    def test_new_address_then_the_same_request_again(self):
        self.answers((403, self.SORRY), (200, b'{"ok": 1}'))
        self.rotate()
        self.assertEqual(ts.it_call("search", {"query": "x"}, visitor=False), {"ok": 1})
        self.assertEqual((self.asked, self.rotations), (2, ["search sorry"]))

    def test_the_new_address_can_be_flagged_too(self):
        self.answers((403, self.SORRY), (403, self.SORRY), (200, b'{"ok": 1}'))
        self.rotate()
        self.assertEqual(ts.it_call("search", {"query": "x"}, visitor=False), {"ok": 1})
        self.assertEqual((self.asked, len(self.rotations)), (3, 2))
        self.assertEqual(self.gaps, [ts.ROTATE_GAP, 0])     # the second one right away

    def test_at_most_two_new_addresses_per_request(self):
        self.answers((403, self.SORRY), (403, self.SORRY), (403, self.SORRY))
        self.rotate()
        with self.assertRaises(ts.EngError) as e:
            ts.it_call("search", {"query": "x"}, visitor=False)
        self.assertEqual((e.exception.args[0], self.asked, len(self.rotations)), ("YouTube answered 403", 3, 2))

    def test_no_rotation_allowed_answers_as_before(self):
        self.answers((403, self.SORRY))
        self.rotate(ok=False)       # no WARP, or rotated too recently
        self.assertRaises(ts.EngError, ts.it_call, "browse", {"browseId": "x"}, visitor=False)
        self.assertEqual(self.asked, 1)

    def test_a_plain_403_does_not_rotate(self):
        self.answers((403, b'{"error": {"code": 403}}'))
        self.rotate()
        self.assertRaises(ts.EngError, ts.it_call, "browse", {"browseId": "x"}, visitor=False)
        self.assertEqual((self.asked, self.rotations), (1, []))


class ClientDefaults(unittest.TestCase):
    def test_only_plain_values_under_short_names_are_kept(self):
        d = ts._client_defaults('{"theme": "dark", "autoplay": false, "speed": 1.5, "x-y": 1, "o": {"a": 1}, "s": "%s"}' % ("a" * 300))
        self.assertEqual(d, {"theme": "dark", "autoplay": False, "speed": 1.5})
        self.assertEqual(ts._client_defaults("not json"), {})
        self.assertEqual(ts._client_defaults("[1]"), {})

    def test_setting_value(self):
        self.assertEqual(ts._setting_value("HT_CLIENT_DEFAULTS", "  "), "")
        self.assertEqual(json.loads(ts._setting_value("HT_CLIENT_DEFAULTS", {"theme": "dark"})), {"theme": "dark"})
        with self.assertRaises(ValueError):
            ts._setting_value("HT_CLIENT_DEFAULTS", "{nope")


class LocalizedTitle(unittest.TestCase):
    def test_watch_page_title_comes_before_the_uploaded_one(self):
        vd = {"title": "Sonic tiene cosas que NO tienen ningún sentido"}
        primary = {"title": {"runs": [{"text": "أشياء في Sonic لا منطق لها"}]}}
        self.assertEqual(ts.eng_title(vd, primary), "أشياء في Sonic لا منطق لها")

    def test_uploaded_title_when_the_watch_page_has_none(self):
        vd = {"title": "Sonic tiene cosas que NO tienen ningún sentido"}
        self.assertEqual(ts.eng_title(vd, {}), vd["title"])
        self.assertEqual(ts.eng_title({}, {}), "")


class TreeWalks(unittest.TestCase):
    def test_first_is_the_first_of_all_and_stops_there(self):
        class Unwalked(dict):
            def items(self):
                raise AssertionError("walked past the first hit")
        self.assertEqual(ts._first([{"a": {"k": 1}}, Unwalked(k=2)], "k"), 1)
        self.assertEqual(ts._first({"a": {"k": 1}, "k": 2}, "k"), 1)            # document order, as _all
        self.assertIsNone(ts._first({"k": None, "a": {"k": 1}}, "k"))             # a null first is the first
        self.assertEqual(ts._first({"k": {"k": 3}}, "k"), {"k": 3})
        self.assertIsNone(ts._first([{"a": 1}], "k"))

    def test_continuation_walks_the_list_once(self):
        walks = []

        class Counted(dict):
            def items(self):
                walks.append(1)
                return super().items()
        cir = lambda t, **more: {"continuationItemRenderer": {"continuationEndpoint": {"continuationCommand": {"token": t}}, **more}}
        root = Counted(contents=[cir("A"), cir("B")])
        self.assertEqual(ts.eng_cont(root), "B")
        self.assertEqual(len(walks), 1)
        # a view model's token wins over the renderers', also one found inside a renderer
        vm = {"continuationItemViewModel": {"token": "VM"}}
        self.assertEqual(ts.eng_cont({"contents": [cir("A", inner=vm), cir("B")]}), "VM")
        self.assertEqual(ts.eng_cont({"contents": [cir(7)]}), None)

    def test_url_arg_reads_as_parse_qs(self):
        for url in ("https://h/videoplayback?expire=1&id=o-abc&itag=140", "/companion/videoplayback?id=a%2Bb+c&host=h",
                    "https://h/p?id=&id=second", "https://h/p?xid=1&id", "https://h/p#?id=frag", "https://h/p?a=1&id=x#y",
                    "https://h/p?xtags=acont%3Ddubbed%3Alang%3Dko&id=1", "https://h/p", ""):
            for name in ("id", "xtags"):
                self.assertEqual(ts._qarg(url, name),
                                 (urllib.parse.parse_qs(urllib.parse.urlsplit(url).query).get(name) or [""])[0], (url, name))


class AgeGateAndSabrFallback(unittest.TestCase):
    def test_age_gate_matches_the_word_only(self):
        self.assertTrue(ts.age_gated("Sign in to confirm your age"))
        self.assertTrue(ts.age_gated("This video is age-restricted"))
        for r in ("Please reload the page", "An error message", "Data usage", None, ""):
            self.assertFalse(ts.age_gated(r), r)

    def test_cut_off_stream_switches_the_video_to_sabr(self):
        url = "https://rr1---sn-x.googlevideo.com/videoplayback?id=o-abc&itag=140"
        ts.gv_remember("IltsOcCj1Ak", "VISIONOS", [{"url": url}])
        ts.vid_cache["/api/v1/videos/IltsOcCj1Ak"] = (time.time(), 200, b"{}")
        ts.vid_cache["/api/v1/videos/IltsOcCj1Ak?hl=en"] = (time.time(), 200, b"{}")
        ts.vid_cache["/api/v1/videos/jNQXAC9IVRw"] = (time.time(), 200, b"{}")
        self.assertIsNone(ts.gv_cut_off(url, "bytes=0-"))           # refused from the start: an expired URL
        self.assertFalse(ts.sabr_preferred("IltsOcCj1Ak"))
        self.assertIsNone(ts.gv_cut_off(url.replace("o-abc", "o-zzz"), "bytes=500-"))   # not one we gave out
        self.assertEqual(ts.gv_cut_off(url, "bytes=1400000-"), "IltsOcCj1Ak")
        self.assertTrue(ts.sabr_preferred("IltsOcCj1Ak"))
        self.assertNotIn("/api/v1/videos/IltsOcCj1Ak", ts.vid_cache)
        self.assertNotIn("/api/v1/videos/IltsOcCj1Ak?hl=en", ts.vid_cache)
        self.assertIn("/api/v1/videos/jNQXAC9IVRw", ts.vid_cache)
        ts._sabr_prefer["IltsOcCj1Ak"] = time.time() - 1             # expires
        self.assertFalse(ts.sabr_preferred("IltsOcCj1Ak"))

    def test_an_expired_address_is_no_cut_off(self):
        # #513: a video paused past its address's expire= time is refused anywhere; a reload fixes it, SABR doesn't
        url = "https://rr1---sn-x.googlevideo.com/videoplayback?id=o-old&itag=140&expire=%d" % (time.time() - 3600)
        ts.gv_remember("dQw4w9WgXcQ", "VISIONOS", [{"url": url}])
        ts.vid_cache["/api/v1/videos/dQw4w9WgXcQ"] = (time.time(), 200, b"{}")
        self.assertEqual(ts.gv_cut_off(url, "bytes=8214678607-"), "dQw4w9WgXcQ")
        self.assertFalse(ts.sabr_preferred("dQw4w9WgXcQ"))
        self.assertNotIn("/api/v1/videos/dQw4w9WgXcQ", ts.vid_cache)   # the reload gets fresh plain addresses

    def test_sabr_streams_are_not_switched(self):
        url = "https://rr1---sn-x.googlevideo.com/videoplayback?id=o-sabr"
        ts.gv_remember("GCvt9C4FLgA", "WEB_SABR", [{"url": url}])
        self.assertIsNone(ts.gv_cut_off(url, "bytes=9-"))


class GooglevideoPool(unittest.TestCase):
    """a stream read to its end gives its connection back for the next chunk (read1 is what the stream proxy uses)"""
    def setUp(self):
        import http.client
        import http.server

        class H(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_GET(self):
                body = b"x" * 70000
                self.send_response(206)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *a):
                pass
        self.srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), H)
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()
        self.http = http.client
        self.host = "rr9---sn-test.googlevideo.com"

    def tearDown(self):
        for _, c in ts._gv_idle.pop(self.host, []):
            c.close()
        self.srv.shutdown()
        self.srv.server_close()

    def test_read1_to_the_end_keeps_the_connection(self):
        c = self.http.HTTPConnection("127.0.0.1", self.srv.server_address[1], timeout=5)
        for _ in range(2):
            c.request("GET", "/videoplayback?range=0-69999")
            r = ts._GvResp("https://%s/videoplayback" % self.host, self.host, c, c.getresponse())
            got = b""
            while True:
                b = r.read1(1 << 14)
                if not b:
                    break
                got += b
            self.assertEqual(len(got), 70000)
            self.assertEqual([k for _, k in ts._gv_idle.get(self.host, [])], [c])
            self.assertIs(ts._gv_conn(self.host, 5)[0], c)     # taken from the pool: the next chunk asks on it
        c.close()


class WhisperCpu(unittest.TestCase):
    """#479: a processor without AVX2 is told from /proc/cpuinfo"""
    def check(self, flags):
        import tempfile
        with tempfile.NamedTemporaryFile("w", suffix=".txt", delete=False) as f:
            f.write("processor\t: 0\nflags\t\t: %s\n" % flags)
        self.addCleanup(os.unlink, f.name)
        return ts.whisper_needs_base(f.name)

    def test_partial_cpu_flags_in_a_virtual_machine(self):
        flags = "fpu sse4_2 avx avx2 fma f16c bmi2".split()
        for missing in ("avx", "avx2", "fma", "f16c", "bmi2"):
            with self.subTest(missing=missing):
                self.assertTrue(self.check(" ".join(f for f in flags if f != missing)))

    def test_flags(self):
        self.assertFalse(self.check("fpu sse4_2 avx avx2 fma f16c bmi2"))
        self.assertTrue(self.check("fpu sse4_2 aes"))              # a Celeron J4125
        self.assertTrue(self.check("fpu sse4_2 avx"))              # Sandy Bridge: AVX, no AVX2
        self.assertFalse(ts.whisper_needs_base("/no/such/file"))


class GooglevideoMirrors(unittest.TestCase):
    """#642: a googlevideo server that can't be reached is given up on in seconds, and the stream comes from another
    of the servers its address names (mn=)"""
    def test_mirrors_from_the_address(self):
        u = "https://rr3---sn-aaa1.googlevideo.com/videoplayback?mn=sn-aaa1%2Csn-bbb2,sn-ccc3&itag=18"
        self.assertEqual(ts.gv_mirrors(u), ["rr3---sn-bbb2.googlevideo.com", "rr3---sn-ccc3.googlevideo.com"])
        self.assertEqual(ts.gv_mirrors("https://redirector.googlevideo.com/videoplayback?mn=sn-x"), [])
        self.assertEqual(ts.gv_mirrors("https://rr3---sn-aaa1.googlevideo.com/videoplayback?itag=18"), [])

    def test_unreachable_server_goes_to_a_mirror(self):
        import http.client
        import http.server

        class H(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_GET(self):
                self.send_response(206)
                self.send_header("Content-Length", "3")
                self.end_headers()
                self.wfile.write(b"abc")

            def log_message(self, *a):
                pass
        srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), H)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        self.addCleanup(lambda: (srv.shutdown(), srv.server_close()))
        tried = []

        class Dead(http.client.HTTPConnection):
            def connect(self):
                raise TimeoutError("no SYN-ACK")
        real = ts._gv_conn

        def conn(host, timeout):
            tried.append(host)
            if "sn-dead" in host:
                return Dead("127.0.0.1", 9, timeout=timeout), False
            return http.client.HTTPConnection("127.0.0.1", srv.server_address[1], timeout=timeout), False
        ts._gv_conn = conn
        self.addCleanup(setattr, ts, "_gv_conn", real)
        r = ts.gv_fetch("https://rr1---sn-dead.googlevideo.com/videoplayback?mn=sn-dead,sn-live&itag=18", {}, 30)
        self.assertEqual(r.read(), b"abc")
        self.assertEqual(tried, ["rr1---sn-dead.googlevideo.com", "rr1---sn-live.googlevideo.com"])
        with self.assertRaises(OSError):                 # none left: the error, as before
            ts.gv_fetch("https://rr1---sn-dead.googlevideo.com/videoplayback?itag=18", {}, 30)


class SlowConnection(unittest.TestCase):
    """a connection is slow relative to its stream: under GV_SLOW_X times the stream's bitrate, never under
    GV_SLOW_BPS and never over GV_SLOW_MAX (#286)"""
    U = "https://media.example/videoplayback?id=o-X&itag=299&clen=%s&dur=%s"

    def test_hd_stream_needs_more_than_the_floor(self):
        bps = ts.gv_slow_bps(self.U % (60000000, "80.0"))        # 750 KB/s: 6 Mbit/s, about 1080p60
        self.assertAlmostEqual(bps, ts.GV_SLOW_X * 750000)
        self.assertGreater(bps, ts.GV_SLOW_BPS)

    def test_small_stream_keeps_the_floor(self):
        self.assertEqual(ts.gv_slow_bps(self.U % (1600000, "100.0")), ts.GV_SLOW_BPS)   # 16 KB/s, audio

    def test_no_size_or_length_keeps_the_floor(self):
        for u in ("https://media.example/videoplayback?id=o-X", self.U % (60000000, "0"), self.U % (60000000, "x"),
                  self.U % ("", "80.0"), self.U % (60000000, "nan"), self.U % (60000000, "-80")):
            self.assertEqual(ts.gv_slow_bps(u), ts.GV_SLOW_BPS, u)
        self.assertEqual(ts.gv_slow_bps(self.U % (-60000000, "-80")), ts.GV_SLOW_BPS)   # two wrongs don't cancel
        self.assertEqual(ts.gv_slow_bps(self.U % ("9" * 400, "80.0")), ts.GV_SLOW_BPS)  # too big for a float
        self.assertEqual(ts.gv_slow_bps(self.U % (60000000, "1e-320")), ts.GV_SLOW_BPS)

    def test_4k_stream_is_capped(self):
        self.assertEqual(ts.gv_slow_bps(self.U % (300000000, "100.0")), ts.GV_SLOW_MAX)   # 3 MB/s: 24 Mbit/s


class StreamPieces(unittest.TestCase):
    """a range over 10 MiB, which YouTube sends slowly, is asked for in pieces; the player sees one answer"""
    SRC = bytes(range(251)) * 100000                                      # 25.1 MB
    MB10 = 10 << 20

    def setUp(self):
        self.saved = {k: getattr(ts, k) for k in ("gv_fetch", "log", "gv_url", "self_stream_ok", "ra_serve")}
        ts.log = lambda *a, **k: None
        ts.gv_url = lambda path: "https://media.example/videoplayback?id=o-X"
        ts.self_stream_ok = lambda h: True
        ts.ra_serve = lambda h, url: False
        self.asked, self.cut, self.fail_at = [], None, None
        src, test = self.SRC, self

        class Resp:
            def __init__(r, a, b, whole):
                r.p, r.b, r.status = a, b, 200 if whole else 206
                r.headers = {"Content-Type": "video/webm", "Content-Length": str(b - a + 1)}
                if not whole:
                    r.headers["Content-Range"] = "bytes %d-%d/%d" % (a, b, len(src))

            def read1(r, n):
                if test.cut is not None and r.p >= test.cut:
                    test.cut = None
                    raise OSError("connection reset")
                d = src[r.p:min(r.p + n, r.b + 1, test.cut or len(src))]
                r.p += len(d)
                return d

            def close(r):
                pass

        def fetch(url, h, timeout):
            rng = h.get("Range")
            test.asked.append(rng)
            m = re.match(r"bytes=(\d+)-(\d*)$", rng or "")
            if not m:
                return Resp(0, len(src) - 1, True)
            if test.fail_at == int(m.group(1)):
                raise urllib.error.HTTPError(url, 404, "gone", {}, None)
            return Resp(int(m.group(1)), min(int(m.group(2) or len(src)), len(src) - 1), False)
        ts.gv_fetch = fetch

    def tearDown(self):
        for k, v in self.saved.items():
            setattr(ts, k, v)

    def get(self, rng):
        h = object.__new__(ts.H)
        h.path, h.wfile, h.close_connection, h.hd = "/companion/videoplayback?id=o-X", io.BytesIO(), False, {}
        h.headers = {"Range": rng} if rng else {}
        h.send_response = lambda c: h.hd.__setitem__("code", c)
        h.send_header = lambda k, v: h.hd.__setitem__(k, v)
        h.end_headers = lambda: None
        h.stream()
        return h

    def whole(self, h, a, b):
        self.assertEqual(h.hd["code"], 206)
        self.assertEqual(h.hd["Content-Range"], "bytes %d-%d/%d" % (a, b, len(self.SRC)))
        self.assertEqual(h.hd["Content-Length"], str(b - a + 1))
        self.assertEqual(h.hd["Content-Type"], "video/webm")
        self.assertTrue(h.wfile.getvalue() == self.SRC[a:b + 1])
        self.assertFalse(h.close_connection)

    def test_large_range_in_pieces(self):
        a, b = 1000, 1000 + 2 * self.MB10 + 499
        self.whole(self.get("bytes=%d-%d" % (a, b)), a, b)
        self.assertEqual(self.asked, ["bytes=%d-%d" % (a, a + self.MB10 - 1), "bytes=%d-%d" % (a + self.MB10, a + 2 * self.MB10 - 1),
                                      "bytes=%d-%d" % (a + 2 * self.MB10, b)])

    def test_up_to_10_mib_whole(self):
        self.whole(self.get("bytes=5-%d" % (self.MB10 + 4)), 5, self.MB10 + 4)
        self.assertEqual(self.asked, ["bytes=5-%d" % (self.MB10 + 4)])

    def test_past_the_end_of_the_file(self):
        n = len(self.SRC)
        self.whole(self.get("bytes=1000-%d" % (n + 5000000)), 1000, n - 1)
        self.asked.clear()
        self.whole(self.get("bytes=%d-%d" % (n - 1000, n + 20000000)), n - 1000, n - 1)    # the first piece is all of it
        self.assertEqual(len(self.asked), 1)

    def test_cut_inside_a_piece(self):
        self.cut = 3000000
        self.whole(self.get("bytes=0-14999999"), 0, 14999999)
        self.assertEqual(self.asked, ["bytes=0-%d" % (self.MB10 - 1), "bytes=3000000-%d" % (3000000 + self.MB10 - 1), "bytes=13485760-14999999"])

    def test_piece_that_fails_ends_the_connection(self):
        self.fail_at = self.MB10
        h = self.get("bytes=0-14999999")
        self.assertEqual(len(h.wfile.getvalue()), self.MB10)
        self.assertTrue(h.close_connection)

    def test_open_ended_and_none_are_left_alone(self):
        self.get("bytes=0-")
        self.get(None)
        self.assertEqual(self.asked, ["bytes=0-", None])


class PipeResume(unittest.TestCase):
    """a connection cut short goes on over a new one only from where it stopped, and an answer the player can't get
    whole ends its connection (#286)"""
    SRC = bytes(range(256)) * 16384                                       # 4 MB

    def setUp(self):
        self.saved = {k: getattr(ts, k) for k in ("gv_fetch", "log")}
        ts.log = lambda *a, **k: None
        self.answers = []
        src, test = self.SRC, self

        class Resp:
            def __init__(r, a, status=206, cut=None):
                r.p, r.status, r.cut = a, status, cut
                r.headers = {"Content-Range": "bytes %d-%d/%d" % (a, len(src) - 1, len(src))} if status == 206 else {}

            def read1(r, n):
                if r.cut is not None and r.p >= r.cut:
                    raise OSError("connection reset")
                d = src[r.p:min(r.p + n, len(src), r.cut or len(src))]
                r.p += len(d)
                return d

            def close(r):
                r.closed = True
        self.Resp = Resp
        self.given, self.ranges = [], []

        def fetch(url, h, timeout):
            test.ranges.append(h["Range"])
            a = int(re.match(r"bytes=(\d+)-", h["Range"]).group(1))
            what = test.answers.pop(0)
            if isinstance(what, Exception):
                raise what
            r = Resp(a, 206) if what == "long" else Resp(0 if what == 200 else a, what)   # long: the range's end ignored
            test.given.append(r)
            return r
        ts.gv_fetch = fetch

    def tearDown(self):
        for k, v in self.saved.items():
            setattr(ts, k, v)

    def pipe(self, start=0, code=206, rng="bytes=0-", length=None, url="https://media.example/videoplayback?id=o-X",
             content_range=True):
        h = object.__new__(ts.H)
        h.path, h.wfile, h.close_connection, h.hd = "/companion/videoplayback", io.BytesIO(), False, {}
        h.send_response = lambda c: None
        h.send_header = lambda k, v: h.hd.__setitem__(k, v)
        h.end_headers = lambda: None
        req = urllib.request.Request(url, headers={"Range": rng})
        first = self.Resp(start, cut=start + (1 << 20))                   # cut after 1 MB
        hdrs = {"Content-Length": str(length or len(self.SRC) - start)}
        if code == 206 and isinstance(content_range, str):
            hdrs["Content-Range"] = content_range                         # as given, even if it disagrees
        elif code == 206 and content_range:
            end = start + int(hdrs["Content-Length"]) - 1
            hdrs["Content-Range"] = "bytes %d-%d/%d" % (start, end, len(self.SRC))
        h._pipe_resume(req, first, code, hdrs, time.time())
        return h

    def test_resumes_where_it_stopped(self):
        self.answers = [206]
        h = self.pipe()
        self.assertEqual(h.wfile.getvalue(), self.SRC)
        self.assertFalse(h.close_connection)

    def test_suffix_range_resumes_from_where_its_answer_started(self):
        self.answers = [206]
        h = self.pipe(start=1 << 21, rng="bytes=-%d" % (len(self.SRC) - (1 << 21)))   # the last 2 MB
        self.assertEqual(h.wfile.getvalue(), self.SRC[1 << 21:])
        self.assertFalse(h.close_connection)

    def test_whole_file_first_answer_resumes_from_where_it_stopped(self):
        self.answers = [206]
        h = self.pipe(code=200, rng="bytes=1000-")                         # the range ignored: the whole file
        self.assertEqual(h.wfile.getvalue(), self.SRC)
        self.assertFalse(h.close_connection)

    def test_never_more_than_the_length_promised(self):
        self.answers = ["long"]
        h = self.pipe(rng="bytes=0-%d" % ((2 << 20) - 1), length=2 << 20)
        self.assertEqual(h.wfile.getvalue(), self.SRC[:2 << 20])
        self.assertFalse(h.close_connection)
        self.assertTrue(getattr(self.given[0], "closed", False))           # the rest of it is left unread
        self.assertEqual(self.given[0].p, 2 << 20)                          # not even waited for
        self.assertEqual(self.ranges, ["bytes=%d-%d" % (1 << 20, (2 << 20) - 1)])   # asked up to the first answer's end

    def test_no_resume_without_a_known_start(self):
        for kw in ({"content_range": False}, {"url": "https://media.example/videoplayback?id=o-X&range=0-4194303"},
                   {"length": 3 << 20, "content_range": "bytes 0-%d/%d" % ((2 << 20) - 1, len(self.SRC))}):
            self.answers = [206]
            h = self.pipe(**kw)
            self.assertEqual(len(h.wfile.getvalue()), 1 << 20, kw)
            self.assertEqual(self.answers, [206], kw)                     # nothing asked again
            self.assertTrue(h.close_connection, kw)

    def test_whole_file_answer_is_not_sent_on(self):
        self.answers = [200]
        h = self.pipe()
        self.assertEqual(h.wfile.getvalue(), self.SRC[:1 << 20])            # not the file again from its start
        self.assertTrue(h.close_connection)

    def test_expired_resume_403_drops_cached_addresses_without_preferring_sabr(self):
        # #513: the original request started at zero, but the failed retry starts a megabyte in.
        for k in ("_gv_ids", "_sabr_prefer", "vid_cache", "hls_cache", "eng_futs"):
            self.saved[k] = getattr(ts, k)
            setattr(ts, k, {})
        vid = "expiredTest"
        url = "https://media.example/videoplayback?id=o-old&expire=%d" % (time.time() - 3600)
        ts.gv_remember(vid, "VISIONOS", [{"url": url}])
        key = "/api/v1/videos/" + vid
        ts.vid_cache[key] = (time.time(), 200, b"{}")
        ts.hls_cache[vid, "en"] = ts.eng_futs[vid, "en"] = object()
        self.answers = [urllib.error.HTTPError(url, 403, "Forbidden", {}, None)]
        h = self.pipe(url=url)
        self.assertTrue(h.close_connection)
        self.assertNotIn(key, ts.vid_cache)
        self.assertNotIn((vid, "en"), ts.hls_cache)
        self.assertNotIn((vid, "en"), ts.eng_futs)
        self.assertFalse(ts.sabr_preferred(vid))

    def test_failed_resume_ends_the_connection(self):
        self.answers = [OSError("refused")] * 3
        h = self.pipe()
        self.assertEqual(len(h.wfile.getvalue()), 1 << 20)
        self.assertTrue(h.close_connection)


class ReadAhead(unittest.TestCase):
    """HT_READAHEAD: HLS segments come from a stream read ahead on one connection, a slow connection is replaced,
    and a 403 gets fresh addresses for the same file (#505)"""
    SEG = 1 << 20

    @classmethod
    def setUpClass(cls):
        cls.SRC = os.urandom(24 << 20)                     # a 24 MB stream, 24 s long: 1 MB/s
        cls.T = int(time.time())

    def url(self, gid="o-OLD", itag=299, expire=None, mime="video%2Fmp4"):
        return ("https://media.example/videoplayback?id=%s&itag=%d&expire=%d&mime=%s&clen=%d&dur=24.0"
                % (gid, itag, expire or self.T + 21600, mime, len(self.SRC)))

    def setUp(self):
        self.saved = {k: getattr(ts, k) for k in ("gv_fetch", "_video_json", "log", "RA_AHEAD_S", "RA_SLOW_S", "RA_IDLE",
                                                "RA_TOTAL", "GV_SLOW_MAX")}
        self.fetched, self.logs, self.slow, self.refuse, self.cut = [], [], set(), set(), False
        self.whole = False
        src, test = self.SRC, self

        class Resp:
            def __init__(r, a, b, slow, status=206):
                r.p, r.b, r.slow, r.status = a, b, slow, status
                r.headers = {"Content-Range": "bytes %d-%d/%d" % (a, b, len(src))} if status == 206 else {}

            def read1(r, n):
                if test.cut:
                    raise OSError("connection reset")
                if r.p > r.b:
                    return b""
                if r.slow:
                    time.sleep(0.1)
                    n = min(n, 10000)                      # 100 KB/s, under the stream's bitrate
                d = src[r.p:min(r.b + 1, r.p + n)]
                r.p += len(d)
                return d

            def close(r):
                pass

        def fetch(url, h, timeout):
            gid = _gid(url)
            self.fetched.append(gid)
            if gid in self.refuse:
                raise urllib.error.HTTPError(url, 403, "Forbidden", {}, io.BytesIO())
            a, b = map(int, re.match(r"bytes=(\d+)-(\d+)", h["Range"]).groups())
            slow = len(self.fetched) in self.slow
            if self.whole:
                return Resp(0, len(src) - 1, slow, 200)                  # the range ignored: all of it
            return Resp(a, b, slow)
        _gid = lambda u: urllib.parse.parse_qs(urllib.parse.urlsplit(u).query)["id"][0]
        ts.gv_fetch = fetch
        ts.log = lambda tag, msg, *a, **k: self.logs.append(msg)
        ts.RA_AHEAD_S, ts.RA_SLOW_S = 30, 0.3

    def tearDown(self):
        with ts._ra_lk:
            for x in ts._ra.values():
                x.stop()
            ts._ra.clear()
        for t in threading.enumerate():                                  # no reader left to use the next test's fakes
            if t.name.startswith("ra-itag"):
                t.join(5)
        ts._ra_n[0] = 0
        ts._gv_fresh.clear()
        with ts._gv_lk:
            for k in ("o-OLD", "o-NEW"):
                ts._gv_ids.pop(k, None)
        for k, v in self.saved.items():
            setattr(ts, k, v)

    class H:
        def __init__(self, a, b):
            self.headers = {"Range": "bytes=%d-%d" % (a, b)}
            self.wfile, self.code, self.hd, self.close_connection = io.BytesIO(), None, {}, False

        def send_response(self, c):
            self.code = c

        def send_header(self, k, v):
            self.hd[k] = v

        def end_headers(self):
            pass

    def get(self, a, b, url=None):
        h = self.H(a, b)
        return ts.ra_serve(h, url or self.url()), h

    def test_unusable_size_or_length_goes_the_old_way(self):
        base = "https://media.example/videoplayback?id=o-OLD&itag=299&expire=%d&clen=%s&dur=%s"
        for clen, dur in (("9" * 400, "24.0"), (len(self.SRC), "1e-320"), (-len(self.SRC), "-24"), (len(self.SRC), "0")):
            ok, h = self.get(0, self.SEG - 1, base % (self.T + 21600, clen, dur))
            self.assertFalse(ok, (clen, dur))
        self.assertEqual(self.fetched, [])

    def test_off_by_default(self):
        if not os.environ.get("HT_READAHEAD"):
            self.assertEqual(self.saved["RA_AHEAD_S"], 0)
        ts.RA_AHEAD_S = 0
        ok, h = self.get(0, self.SEG - 1)
        self.assertFalse(ok)
        self.assertIsNone(h.code)
        self.assertEqual(self.fetched, [])

    def test_segments_come_from_one_read_ahead(self):
        for i in range(4):
            a, b = i * self.SEG, (i + 1) * self.SEG - 1
            ok, h = self.get(a, b)
            self.assertTrue(ok)
            self.assertEqual(h.code, 206)
            self.assertEqual(h.hd["Content-Range"], "bytes %d-%d/%d" % (a, b, len(self.SRC)))
            self.assertEqual(h.hd["Content-Type"], "video/mp4")
            self.assertEqual(h.wfile.getvalue(), self.SRC[a:b + 1])
        deadline = time.time() + 5
        while time.time() < deadline and ts._ra[self.url()].have() < len(self.SRC):
            time.sleep(0.05)
        self.assertEqual(ts._ra[self.url()].have(), len(self.SRC))       # read to the end, 30 s ahead
        self.assertEqual(len(self.fetched), 6)                           # in 4 MB pieces

    def test_a_slow_connection_is_replaced(self):
        self.slow = {1}
        t = time.time()
        ok, h = self.get(0, 6 * self.SEG - 1)
        self.assertTrue(ok)
        self.assertEqual(h.wfile.getvalue(), self.SRC[:6 * self.SEG])
        self.assertLess(time.time() - t, 3)
        self.assertTrue(any(m.startswith("slow connection") for m in self.logs), self.logs)

    def test_no_connection_is_slow_above_the_cap(self):
        self.slow = {1}                                                   # 100 KB/s, under 3x the stream's 1 MB/s
        ts.GV_SLOW_MAX = 50e3                                             # but over the cap
        ok, h = self.get(0, ts.RA_MIN_REQ - 1)
        self.assertTrue(ok)
        self.assertEqual(h.wfile.getvalue(), self.SRC[:ts.RA_MIN_REQ])
        self.assertFalse(any(m.startswith("slow connection") for m in self.logs), self.logs)
        self.assertEqual(len(self.fetched), 1)

    def test_small_ranges_and_open_ranges_go_the_old_way(self):
        self.assertFalse(self.get(0, 722)[0])
        h = self.H(0, 0)
        h.headers["Range"] = "bytes=0-"
        self.assertFalse(ts.ra_serve(h, self.url()))
        self.assertEqual(self.fetched, [])

    def test_an_idle_stream_frees_its_memory(self):
        ts.RA_IDLE = 0.5
        self.assertTrue(self.get(0, self.SEG - 1)[0])
        ra = ts._ra[self.url()]
        deadline = time.time() + 8
        while time.time() < deadline and ra.alive:
            time.sleep(0.1)
        self.assertFalse(ra.alive)
        self.assertEqual(len(ra.buf), 0)
        self.assertTrue(self.get(self.SEG, 2 * self.SEG - 1)[0])         # asked for again: a new reader
        self.assertIsNot(ts._ra[self.url()], ra)

    def test_a_request_past_the_bytes_here_keeps_offsets_right(self):
        ra = ts._ReadAhead.__new__(ts._ReadAhead)                        # the window alone, no reader thread
        ra.cv, ra.clen, ra.bps = threading.Condition(), len(self.SRC), 1 << 20
        ra.start, ra.buf, ra.end, ra.gen, ra.err, ra.used, ra.need = 0, bytearray(self.SRC[:self.SEG]), -1, 0, None, 0, -1
        ra.want(6 * self.SEG, 7 * self.SEG - 1)                          # within RA_MIN of have(): not a seek
        self.assertEqual(ra.gen, 0)
        self.assertEqual(ra.have(), self.SEG)                            # the running connection's next byte
        self.assertEqual(bytes(ra.buf), self.SRC[ra.start:ra.have()])

    def test_an_odd_mime_isnt_sent_as_it_is(self):
        for mime in ("video%2Fmp4%0D%0AX-Evil%3A%201", "video%2F%C4%80"):
            ok, h = self.get(0, self.SEG - 1, self.url(mime=mime))
            self.assertTrue(ok)
            self.assertEqual(h.hd["Content-Type"], "application/octet-stream")

    def test_all_streams_together_stay_under_the_cap(self):
        ts.RA_TOTAL = 6 * self.SEG
        self.assertTrue(self.get(0, self.SEG - 1)[0])
        time.sleep(1)
        ra = ts._ra[self.url()]
        self.assertLessEqual(ra.have(), 6 * self.SEG + ts.RA_CHUNK)         # not the whole 24 MB
        self.assertEqual(ts._ra_held(0), len(ra.buf))
        ok, h = self.get(12 * self.SEG, 13 * self.SEG - 1)                 # what the player asks for still comes
        self.assertTrue(ok)
        self.assertEqual(h.wfile.getvalue(), self.SRC[12 * self.SEG:13 * self.SEG])

    def test_an_answer_that_isnt_the_range_goes_the_old_way(self):
        self.whole = True
        a = 5 * self.SEG
        ok, h = self.get(a, a + self.SEG - 1)
        self.assertFalse(ok)                                             # nothing stored at the wrong place
        self.assertIsNone(h.code)
        self.assertEqual(len(self.fetched), 1)

    def test_broken_connections_give_up_after_four(self):
        self.cut = True
        ok, h = self.get(0, self.SEG - 1)
        self.assertFalse(ok)                                             # the old way answers
        self.assertEqual(len(self.fetched), 4)
        self.assertTrue(any(m.startswith("FAIL") for m in self.logs), self.logs)

    def test_a_seek_moves_the_read_ahead(self):
        ts.RA_AHEAD_S = 2                                                # 8 MB ahead (RA_MIN), so 20 MB is elsewhere
        self.assertTrue(self.get(0, self.SEG - 1)[0])
        a = 20 * self.SEG
        ok, h = self.get(a, a + self.SEG - 1)
        self.assertTrue(ok)
        self.assertEqual(h.wfile.getvalue(), self.SRC[a:a + self.SEG])
        self.assertEqual(ts._ra[self.url()].start, a)

    def test_a_403_gets_fresh_addresses_for_the_same_file(self):
        self.refuse = {"o-OLD"}
        with ts._gv_lk:
            ts._gv_ids["o-OLD"] = ("VIDEO_ID_1", "IOS", time.time())
        audio = self.url(itag=140)
        new = self.T + 30000                                             # handed out later than the player's
        ts._video_json = lambda vid: {"adaptiveFormats": [{"itag": 299, "url": self.url("o-NEW", expire=new)},
                                                          {"itag": 140, "url": self.url("o-NEW", 140, new)}]}
        ok, h = self.get(0, self.SEG - 1)
        self.assertTrue(ok)
        self.assertEqual(h.wfile.getvalue(), self.SRC[:self.SEG])
        self.assertEqual(self.fetched[:2], ["o-OLD", "o-NEW"])
        self.assertIn("o-NEW", ts.gv_current(audio))                     # the old way gets the fresh address too
        self.assertEqual(ts.gv_current(self.url("o-OTHER")), self.url("o-OTHER"))
        later = self.url("o-OLD", expire=new + 60)                       # the player has a newer address since
        self.assertEqual(ts.gv_current(later), later)
        with ts._gv_fresh_lk:                                            # the fresh one has expired
            ts._gv_fresh["VIDEO_ID_1"] = (0, {k: u.replace("expire=%d" % new, "expire=%d" % (self.T - 60))
                                              for k, u in ts._gv_fresh["VIDEO_ID_1"][1].items()})
        self.assertEqual(ts.gv_current(audio), audio)

    def test_a_403_without_fresh_addresses_goes_the_old_way(self):
        self.refuse = {"o-OLD"}

        def fail(vid):
            raise ValueError("HTTP 403")
        ts._video_json = fail
        with ts._gv_lk:
            ts._gv_ids["o-OLD"] = ("VIDEO_ID_1", "IOS", time.time())
        ok, h = self.get(0, self.SEG - 1)
        self.assertFalse(ok)
        self.assertIsNone(h.code)                                        # nothing sent: the old way answers


class InnerTubePool(unittest.TestCase):
    """kept-open connections YouTube closed while they sat idle: the retry asks on a new one (no network)"""
    def test_the_retry_opens_a_new_connection_not_the_next_idle_one(self):
        made, http = [], ts.http.client

        class C:
            sock, timeout, status, will_close, dead = None, 0, 200, False, False

            def __init__(self, *a, **k):
                made.append(self)

            def request(self, *a, **k):
                pass

            def getresponse(self):
                if self.dead:
                    raise http.RemoteDisconnected("Remote end closed connection without response")
                return self

            def read(self):
                return b'{"ok": 1}'

            def getheader(self, k, d=None):
                return d

            def close(self):
                pass

        def pool(n):
            while not ts._it_idle.empty():
                ts._it_idle.get_nowait()
            for _ in range(n):
                c = C()
                c.dead = True
                ts._it_idle.put(c)
            made.clear()

        old = http.HTTPSConnection
        http.HTTPSConnection = C
        try:
            pool(8)
            self.assertEqual(ts.it_call("browse", {"browseId": "x"}, visitor=False), {"ok": 1})
            self.assertEqual(len(made), 1)
            pool(2)
            C.dead = True       # the new one fails too: give up, not on to the next idle one
            self.assertRaises(http.RemoteDisconnected, ts._it_post, "/youtubei/v1/browse", b"{}", {}, 5)
            self.assertEqual((len(made), ts._it_idle.qsize()), (1, 1))
        finally:
            http.HTTPSConnection = old
            pool(0)


class StreamsFromQuickAnswer(unittest.TestCase):
    """the list of qualities (DASH, HLS) takes the streams from the quick answer when no full one is kept"""
    vid = "qUiCkStArT1"

    def setUp(self):
        self.saved, self.fetch = dict(ts.vid_cache), ts.vid_fetch_once
        ts.vid_fetch_once = lambda key: self.fail("asked YouTube again: " + key)

    def tearDown(self):
        ts.vid_cache.clear()
        ts.vid_cache.update(self.saved)
        ts.vid_fetch_once = self.fetch

    def put(self, query, age, **d):
        ts.vid_cache["/api/v1/videos/%s%s" % (self.vid, query)] = (time.time() - age, 200, json.dumps(dict(videoId=self.vid, **d)).encode())

    def test_quick_copy_is_enough(self):
        self.put("?hl=it&fast=1", 0, partial=True)
        self.assertTrue(ts._video_json(self.vid)["partial"])

    def test_full_copy_first(self):
        self.put("?hl=en", 60)
        self.put("?hl=en&fast=1", 0, partial=True)
        self.assertNotIn("partial", ts._video_json(self.vid))

    def test_stale_full_copy_is_not_used(self):
        self.put("?hl=en", ts.VID_STALE + 1, old=True)
        self.put("?hl=en&fast=1", 0, partial=True)
        self.assertTrue(ts._video_json(self.vid)["partial"])

    def test_answer_cut_to_fields_is_not_used(self):
        # ?fields= keeps only some keys: the streams may be gone, so the streams are asked for again
        self.put("?fast=1&fields=videoId%2Ctitle", 0, partial=True)
        ts.vid_fetch_once = lambda key: (200, json.dumps(dict(videoId=self.vid, fetched=True)).encode())
        self.assertTrue(ts._video_json(self.vid)["fetched"])


class Loudness(unittest.TestCase):
    def test_perceptual_over_target(self):
        d = {"playerConfig": {"audioConfig": {"perceptualLoudnessDb": -13.01, "loudnessTargetLkfs": -14}}}
        self.assertAlmostEqual(ts.eng_loudness(d), 0.99)

    def test_quiet_video_is_negative(self):
        d = {"playerConfig": {"audioConfig": {"perceptualLoudnessDb": -23.67}}}
        self.assertAlmostEqual(ts.eng_loudness(d), -9.67)

    def test_format_loudness_and_fallback_answer(self):
        web = {"streamingData": {"adaptiveFormats": [{"mimeType": "video/mp4"}, {"mimeType": "audio/mp4", "loudnessDb": 2.5}]}}
        self.assertEqual(ts.eng_loudness({}, web), 2.5)
        self.assertIsNone(ts.eng_loudness({}, None))


class LiveWindow(unittest.TestCase):
    def playlist(self, last):
        lines = ["#EXTM3U", "#EXT-X-MEDIA-SEQUENCE:%d" % (last - 2)]
        for sq in range(last - 2, last + 1):
            lines += ["#EXTINF:1.0,", "https://rr1.googlevideo.com/videoplayback/sq/%d/goap/x" % sq]
        return "\n".join(lines) + "\n"

    def decode(self, line):
        b64 = line[len(ts.LIVE_BASE):-len(".ts")]
        return base64.urlsafe_b64decode(b64 + "=" * (-len(b64) % 4)).decode()

    def test_window_is_rebuilt_ending_at_the_newest_segment(self):
        out = ts.live_window(self.playlist(500))
        segs = [l for l in out.splitlines() if l.startswith(ts.LIVE_BASE)]
        self.assertEqual(len(segs), ts.LIVE_WINDOW)
        first = 500 - ts.LIVE_WINDOW + 1
        self.assertIn("#EXT-X-MEDIA-SEQUENCE:%d" % first, out)
        self.assertEqual([ts._sq(self.decode(s)) for s in segs], list(range(first, 501)))

    def test_window_never_goes_below_zero(self):
        out = ts.live_window(self.playlist(5))
        self.assertIn("#EXT-X-MEDIA-SEQUENCE:0", out)
        self.assertEqual(sum(1 for l in out.splitlines() if l.startswith(ts.LIVE_BASE)), 6)

    def test_older_segments_are_listed_by_number_in_front(self):
        out = ts.live_window(self.playlist(10000), "abcdefghijk", "301")
        first = 10000 - ts.LIVE_WINDOW + 1
        back = [l for l in out.splitlines() if "/api/p/live/q/" in l]
        self.assertEqual(len(back), ts.LIVE_BACK)
        self.assertTrue(back[0].endswith("/api/p/live/q/abcdefghijk/301/%d.ts" % (first - ts.LIVE_BACK)))
        self.assertTrue(back[-1].endswith("/%d.ts" % (first - 1)))
        self.assertIn("#EXT-X-MEDIA-SEQUENCE:%d" % (first - ts.LIVE_BACK), out)
        # a young stream: only back to its first segment
        self.assertIn("#EXT-X-MEDIA-SEQUENCE:0", ts.live_window(self.playlist(100), "abcdefghijk", "301"))

    def test_playlist_without_sq_is_only_proxied(self):
        text = "#EXTM3U\n#EXTINF:1.0,\nhttps://example.com/seg1.ts\n"
        out = ts.live_window(text)
        seg = [l for l in out.splitlines() if l.startswith(ts.LIVE_BASE)]
        self.assertEqual([self.decode(s) for s in seg], ["https://example.com/seg1.ts"])


class TransportStream(unittest.TestCase):
    @staticmethod
    def packet(pts):
        b = bytes([0x21 | ((pts >> 29) & 0x0E), (pts >> 22) & 0xFF, 0x01 | ((pts >> 14) & 0xFE),
                   (pts >> 7) & 0xFF, 0x01 | ((pts << 1) & 0xFE)])
        pes = b"\x00\x00\x01\xe0\x00\x00\x80\x80\x05" + b
        pk = bytes([0x47, 0x40, 0x100 >> 8 & 0x1F, 0x10]) + pes
        return pk + b"\xff" * (188 - len(pk))

    def test_first_video_pts(self):
        for pts in (0, 90000, 2**32 + 12345):
            self.assertEqual(ts.ts_first_pts(self.packet(pts)), pts)

    def test_no_video_packet(self):
        self.assertIsNone(ts.ts_first_pts(b"\x47" + b"\x00" * 187))


class Subtitles(unittest.TestCase):
    def test_vtt_cues(self):
        vtt = "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHello\nworld\n\n00:00:03.000 --> 00:00:04.000\nBye\n"
        self.assertEqual(ts._vtt_cues(vtt), [("00:00:01.000 --> 00:00:02.000", ["Hello", "world"]),
                                             ("00:00:03.000 --> 00:00:04.000", ["Bye"])])

    def test_subtitle_cache_path_cannot_escape(self):
        for vid, tl in (("../../etc/x", "en"), ("jNQXAC9IVRw", "../../x"), ("jNQXAC9IVRw", "en/../..")):
            with self.assertRaises(ValueError):
                ts.sub_vtt(vid, tl)

    def test_cc_time(self):
        self.assertAlmostEqual(ts._cc_time("01:02:03.500"), 3723.5)

    def test_translate_splits_chunks_by_url_length_and_tracks_offsets(self):
        lines = ["안녕하세요 자막 번역 테스트를 위한 조금 더 긴 한국어 문장 번호 %02d 입니다 오늘도 좋은 하루 보내세요" % i for i in range(20)]
        seen_urls = []
        placed = [None] * len(lines)

        class FakeResp:
            def __init__(self, body):
                self._body = body
            def read(self):
                return self._body
            def __enter__(self):
                return self
            def __exit__(self, *a):
                return False

        def fake_urlopen(req, timeout=60):
            url = req.full_url
            seen_urls.append(url)
            qs = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)
            out = ["TR:" + q for q in qs.get("q", [])]
            return FakeResp(json.dumps(out).encode("utf-8"))

        def on_chunk(at, texts):
            placed[at:at + len(texts)] = texts

        real_urlopen = ts.urllib.request.urlopen
        ts.urllib.request.urlopen = fake_urlopen
        try:
            got = ts._translate(lines, tl="en", on_chunk=on_chunk)
        finally:
            ts.urllib.request.urlopen = real_urlopen

        expected = ["TR:" + x for x in lines]
        self.assertGreater(len(seen_urls), 1)
        self.assertTrue(all(len(u) <= 7000 for u in seen_urls))
        self.assertEqual(got, expected)
        self.assertEqual(placed, expected)

    def test_sub_vtt_uses_track_source_language(self):
        vid = "jaSubTest01"
        cache = os.path.join(ts.SUBS, "%s.en.vtt" % vid)
        if os.path.exists(cache):
            os.remove(cache)
        seen_sl = []

        class FakeResp:
            def __init__(self, body):
                self._body = body
            def read(self):
                return self._body
            def __enter__(self):
                return self
            def __exit__(self, *a):
                return False

        def fake_urlopen(req, timeout=60):
            qs = urllib.parse.parse_qs(urllib.parse.urlsplit(req.full_url).query)
            seen_sl.append((qs.get("sl", [""])[0], qs.get("tl", [""])[0]))
            return FakeResp(json.dumps(["Hello"]).encode("utf-8"))

        real_list, real_cap, real_open = ts.eng_caption_list, ts.eng_caption, ts.urllib.request.urlopen
        ts.eng_caption_list = lambda v: [{"label": "Japanese", "languageCode": "ja"}]
        ts.eng_caption = lambda v, lbl: b"WEBVTT\n\n00:00:01.000 --> 00:00:02.000\n\xe3\x81\x93\xe3\x82\x93\xe3\x81\xab\xe3\x81\xa1\xe3\x81\xaf\n"
        ts.urllib.request.urlopen = fake_urlopen
        try:
            vtt = ts.sub_vtt(vid, "en").decode("utf-8")
        finally:
            ts.eng_caption_list, ts.eng_caption, ts.urllib.request.urlopen = real_list, real_cap, real_open
            if os.path.exists(cache):
                os.remove(cache)

        self.assertEqual(seen_sl, [("ja", "en")])
        self.assertIn("Hello", vtt)

        seen_sl.clear()
        vid2 = "unSubTest02"
        cache2 = os.path.join(ts.SUBS, "%s.en.vtt" % vid2)
        if os.path.exists(cache2):
            os.remove(cache2)
        ts.eng_caption_list = lambda v: [{"label": "Unknown"}]
        ts.eng_caption = lambda v, lbl: b"WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nBonjour\n"
        ts.urllib.request.urlopen = fake_urlopen
        try:
            ts.sub_vtt(vid2, "en")
        finally:
            ts.eng_caption_list, ts.eng_caption, ts.urllib.request.urlopen = real_list, real_cap, real_open
            if os.path.exists(cache2):
                os.remove(cache2)

        self.assertEqual(seen_sl, [("auto", "en")])


class Library(unittest.TestCase):
    def setUp(self):
        if os.path.exists(ts.YTLIB):
            os.remove(ts.YTLIB)

    def test_resume_position_and_history(self):
        meta = {"id": "jNQXAC9IVRw", "title": "Me at the zoo", "author": "jawed", "len": 19}
        code, _ = ts.ytlib_post("/api/p/yt/pos", {"id": "jNQXAC9IVRw", "t": 7, "len": 19, "meta": meta})
        self.assertEqual(code, 200)
        self.assertEqual(ts.ytlib_query("/api/p/yt/pos", {"ids": "jNQXAC9IVRw"}), {"jNQXAC9IVRw": [7, 19]})
        hist = ts.ytlib_query("/api/p/yt/hist", {})
        self.assertEqual(hist["total"], 1)
        self.assertEqual(hist["items"][0]["title"], "Me at the zoo")

    def test_bad_ids_are_rejected(self):
        self.assertEqual(ts.ytlib_post("/api/p/yt/pos", {"id": "../../etc", "t": 1})[0], 400)
        self.assertEqual(ts.ytlib_post("/api/p/yt/sub", {"id": "not-a-channel", "on": True})[0], 400)
        self.assertEqual(ts.ytlib_query("/api/p/yt/pos", {"ids": "bad,also bad"}), {})

    def test_a_failed_save_keeps_the_old_file_and_leaves_no_tmp(self):
        ts.jsave(ts.YTLIB, {"hist": [{"id": "jNQXAC9IVRw", "title": "Ärger 한국"}]})
        with open(ts.YTLIB, encoding="utf-8") as f:     # unchanged format: UTF-8, default separators
            self.assertEqual(f.read(), '{"hist": [{"id": "jNQXAC9IVRw", "title": "Ärger 한국"}]}')
        with self.assertRaises(TypeError):
            ts.jsave(ts.YTLIB, {"hist": [], "bad": object()})
        self.assertEqual(ts.jload(ts.YTLIB, None)["hist"][0]["title"], "Ärger 한국")
        self.assertFalse(os.path.exists(ts.YTLIB + ".tmp"))

    def test_blocked_channels_are_kept_for_every_device(self):
        cid = "UC" + "x" * 22
        self.assertEqual(ts.ytlib_post("/api/p/yt/block", {"id": "nope", "on": True})[0], 400)
        code, r = ts.ytlib_post("/api/p/yt/block", {"id": cid, "name": "Loud", "on": True})
        self.assertEqual(code, 200)
        self.assertEqual(ts.ytlib_get()["blocked"], {cid: "Loud"})
        ts.ytlib_post("/api/p/yt/block", {"id": cid, "on": False})
        self.assertEqual(ts.ytlib_get()["blocked"], {})

    def test_blocked_channels_come_back_from_a_backup(self):
        a, b, c = ("UC" + x * 22 for x in "abc")
        ts.jsave(ts.YTLIB, {"blocked": {a: "Loud", b: "Louder"}})
        backup = json.loads(ts.ytlib_export("tubehaus")[2])
        self.assertEqual(backup["blocked"], {a: "Loud", b: "Louder"})
        # into an empty library, from a backup with nothing else in it
        ts.jsave(ts.YTLIB, {})
        code, r = ts.ytlib_import({"text": json.dumps(backup)})
        self.assertEqual((code, r.get("blocked")), (200, 2))
        self.assertEqual(ts.ytlib_get()["blocked"], {a: "Loud", b: "Louder"})
        # added to those hidden here, whose names stay; anything that isn't a channel is left out
        ts.jsave(ts.YTLIB, {"blocked": {a: "Mine"}})
        backup["blocked"] = {a: "Theirs", c: None, "nope": "Bad", "../../etc/passwd": "Bad"}
        self.assertEqual(ts.ytlib_import({"text": json.dumps(backup)})[1].get("blocked"), 1)
        self.assertEqual(ts.ytlib_get()["blocked"], {a: "Mine", c: c})
        # at most 5,000, as when they are hidden one by one
        ts.jsave(ts.YTLIB, {"blocked": {"UC%022d" % i: "x" for i in range(4999)}})
        backup["blocked"] = {a: "Loud", b: "Louder"}
        self.assertEqual(ts.ytlib_import({"text": json.dumps(backup)})[1].get("blocked"), 1)
        self.assertEqual(len(ts.ytlib_get()["blocked"]), 5000)
        # a damaged list doesn't stop the rest of the backup
        backup.update(blocked=["x"], likes=[{"id": "lllllllllll", "title": "L"}])
        self.assertEqual(ts.ytlib_import({"text": json.dumps(backup)})[0], 200)

    def test_videos_not_interested_are_kept_for_every_device(self):
        # #622: an old library without the list reads as an empty one
        ts.jsave(ts.YTLIB, {"subs": {}})
        self.assertEqual(ts.ytlib_get()["hidden"], [])
        for bad in ({"id": "nope"}, {"id": "../../etc/pa"}, {"id": "ääääääääääá"}, {}):
            self.assertEqual(ts.ytlib_post("/api/p/yt/hide", bad), (400, {"error": "bad video"}))
        self.assertEqual(ts.ytlib_post("/api/p/yt/hide", {"id": "aaaaaaaaaaa"}), (200, {"ok": True, "hidden": 1}))
        ts.ytlib_post("/api/p/yt/hide", {"id": "bbbbbbbbbbb", "on": True})
        ts.ytlib_post("/api/p/yt/hide", {"id": "aaaaaaaaaaa", "on": True})          # there already: stays where it is
        self.assertEqual(ts.ytlib_get()["hidden"], ["aaaaaaaaaaa", "bbbbbbbbbbb"])
        self.assertEqual(ts.ytlib_post("/api/p/yt/hide", {"id": "aaaaaaaaaaa", "on": False})[1]["hidden"], 1)
        self.assertEqual(ts.ytlib_get()["hidden"], ["bbbbbbbbbbb"])
        # many at once: the bad ones are left out
        code, r = ts.ytlib_post("/api/p/yt/hide", {"ids": ["ccccccccccc", "bad", 5, "ddddddddddd", "ccccccccccc"], "on": True})
        self.assertEqual((code, r["hidden"]), (200, 3))
        self.assertEqual(ts.ytlib_get()["hidden"], ["bbbbbbbbbbb", "ccccccccccc", "ddddddddddd"])
        ts.ytlib_post("/api/p/yt/hide", {"ids": ["bbbbbbbbbbb", "ddddddddddd"], "on": False})
        self.assertEqual(ts.ytlib_get()["hidden"], ["ccccccccccc"])
        # full: the oldest go
        many = ["v%010d" % i for i in range(ts.HIDDEN_MAX)]
        self.assertEqual(ts.ytlib_post("/api/p/yt/hide", {"ids": many})[1]["hidden"], ts.HIDDEN_MAX)
        self.assertEqual(ts.ytlib_get()["hidden"][0], "v0000000000")              # ccccccccccc went
        ts.ytlib_post("/api/p/yt/hide", {"id": "eeeeeeeeeee"})
        hidden = ts.ytlib_get()["hidden"]
        self.assertEqual((len(hidden), hidden[0], hidden[-1]), (ts.HIDDEN_MAX, "v0000000001", "eeeeeeeeeee"))
        # in the backup, and back in with an import (both lists, still at most 5,000)
        ts.jsave(ts.YTLIB, {"hidden": ["fffffffffff"]})
        backup = json.loads(ts.ytlib_export("tubehaus")[2])
        self.assertEqual(backup["hidden"], ["fffffffffff"])
        backup.update(hidden=["ggggggggggg", "fffffffffff", "bad"], likes=[{"id": "lllllllllll", "title": "L"}])
        code, r = ts.ytlib_import({"text": json.dumps(backup)})
        self.assertEqual((code, r["hidden"], r["likes"]), (200, 1, 1))         # the import says how many it added
        self.assertEqual(ts.ytlib_get()["hidden"], ["ggggggggggg", "fffffffffff"])
        # too many together, one in both: it is the library's, so the cap drops the backup's oldest and not it
        mine = ["fffffffffff", "zzzzzzzzzzz"]
        ts.jsave(ts.YTLIB, {"hidden": mine})
        theirs = ["fffffffffff"] + ["b%010d" % i for i in range(ts.HIDDEN_MAX - 1)]
        code, r = ts.ytlib_import({"text": json.dumps({"format": "tubehaus-backup", "hidden": theirs})})
        self.assertEqual((code, r["hidden"]), (200, ts.HIDDEN_MAX - 2))       # only the new ones that fit count
        hidden = ts.ytlib_get()["hidden"]
        self.assertEqual((len(hidden), hidden[-2:]), (ts.HIDDEN_MAX, mine))
        self.assertNotIn("b0000000000", hidden)
        # a backup with nothing else is taken in too, by the server and by a browser keeping its own library
        ts.jsave(ts.YTLIB, {"hidden": mine})
        backup = {"format": "tubehaus-backup", "hidden": ["iiiiiiiiiii", "bad"]}
        self.assertEqual(ts.ytlib_import({"text": json.dumps(backup)})[:2],
                         (200, {"format": "tubehaus", "subs": 0, "hist": 0, "playlists": 0, "wl": 0, "likes": 0,
                                "hidden": 1, "videos": 0}))       # not "0 everything"
        self.assertEqual(ts.ytlib_get()["hidden"], ["iiiiiiiiiii"] + mine)
        self.assertEqual(ts.ytlib_import({"text": json.dumps(backup)})[1]["hidden"], 0)      # there already
        self.assertEqual(ts.ytlib_import({"text": json.dumps(backup), "dry": True})[1]["hidden"], ["iiiiiiiiiii"])
        # a public visitor's backup, made from what their browser sent (only video ids)
        backup = json.loads(ts.ytlib_export("tubehaus", {"hidden": ["hhhhhhhhhhh", "../x", 5]})[2])
        self.assertEqual(backup["hidden"], ["hhhhhhhhhhh"])
        self.assertEqual(json.loads(ts.ytlib_export("tubehaus", {"hidden": "hhhhhhhhhhh"})[2])["hidden"], [])

    def test_hide_is_closed_where_block_is(self):
        saved = (ts.PUBLIC_MODE, ts.GUESTS, ts.ACCOUNTS, getattr(ts._req, "user", None))
        try:
            for mode in ((True, False, False, None), (False, True, True, None)):        # public visitor, guest
                ts.PUBLIC_MODE, ts.GUESTS, ts.ACCOUNTS, ts._req.user = mode
                self.assertTrue(ts.public_blocked("POST", "/api/p/yt/block"))
                self.assertTrue(ts.public_blocked("POST", "/api/p/yt/hide"))
            ts.PUBLIC_MODE, ts.GUESTS, ts.ACCOUNTS, ts._req.user = False, False, False, None
            self.assertFalse(ts.public_blocked("POST", "/api/p/yt/hide"))
        finally:
            ts.PUBLIC_MODE, ts.GUESTS, ts.ACCOUNTS, ts._req.user = saved

    def test_app_playlists_keep_their_id_and_reorder(self):
        pid = "HP" + "1" * 16
        code, r = ts.ytlib_post("/api/p/yt/pl/new", {"title": "Mix", "id": pid, "video": {"id": "aaaaaaaaaaa"}})
        self.assertEqual((code, r["id"]), (200, pid))
        code, r = ts.ytlib_post("/api/p/yt/pl/new", {"title": "Again", "id": pid})    # taken: the server picks one
        self.assertNotEqual(r["id"], pid)
        ts.ytlib_post("/api/p/yt/list", {"list": pid, "on": True, "video": {"id": "bbbbbbbbbbb"}})
        ts.ytlib_post("/api/p/yt/list", {"list": pid, "on": True, "video": {"id": "ccccccccccc"}})
        self.assertEqual(ts.ytlib_post("/api/p/yt/pl/move", {"id": pid, "from": 2, "to": 0})[0], 200)
        self.assertEqual(ts.ytlib_query("/api/p/yt/pl", {"id": pid})["items"][0]["id"], "ccccccccccc")
        self.assertEqual(ts.ytlib_post("/api/p/yt/pl/move", {"id": pid, "from": 9, "to": 0})[0], 400)

    def test_history_search_and_delete(self):
        for vid, title in (("aaaaaaaaaaa", "Cooking pasta"), ("bbbbbbbbbbb", "Live news")):
            ts.ytlib_post("/api/p/yt/pos", {"id": vid, "t": 1, "len": 60, "meta": {"id": vid, "title": title}})
        self.assertEqual(ts.ytlib_query("/api/p/yt/hist", {"q": "pasta"})["total"], 1)
        ts.ytlib_post("/api/p/yt/hist/del", {"id": "aaaaaaaaaaa"})
        self.assertEqual([x["id"] for x in ts.ytlib_query("/api/p/yt/hist", {})["items"]], ["bbbbbbbbbbb"])

    def test_resume_points_clear_without_the_history(self):
        for vid in ("aaaaaaaaaaa", "bbbbbbbbbbb", "ccccccccccc"):
            ts.ytlib_post("/api/p/yt/pos", {"id": vid, "t": 90, "len": 600, "meta": {"id": vid, "title": vid}})
        ids = "aaaaaaaaaaa,bbbbbbbbbbb,ccccccccccc"
        self.assertEqual(ts.ytlib_post("/api/p/yt/pos/del", {"ids": ["aaaaaaaaaaa"]})[0], 200)
        self.assertEqual(sorted(ts.ytlib_query("/api/p/yt/pos", {"ids": ids})), ["bbbbbbbbbbb", "ccccccccccc"])
        self.assertEqual(ts.ytlib_post("/api/p/yt/pos/del", {"ids": "aaaaaaaaaaa"})[0], 400)
        ts.ytlib_post("/api/p/yt/pos/del", {"all": True})
        self.assertEqual(ts.ytlib_query("/api/p/yt/pos", {"ids": ids}), {})
        self.assertEqual(ts.ytlib_query("/api/p/yt/hist", {})["total"], 3)


    def test_music_state(self):
        song = {"id": "aaaaaaaaaaa", "title": "Song", "artist": "Band", "len": 200}
        self.assertEqual(ts.ytlib_post("/api/p/yt/mstate", {"k": "recent", "item": song})[0], 200)
        ts.ytlib_post("/api/p/yt/mstate", {"k": "recent", "item": dict(song, id="bbbbbbbbbbb")})
        ts.ytlib_post("/api/p/yt/mstate", {"k": "recent", "item": song})          # played again: first again
        ts.ytlib_post("/api/p/yt/mstate", {"k": "searches", "item": {"id": "iu blueming"}})
        m = ts.ytlib_query("/api/p/yt/mstate", {})
        self.assertEqual([x["id"] for x in m["recent"]], ["aaaaaaaaaaa", "bbbbbbbbbbb"])
        self.assertEqual(m["searches"], [{"id": "iu blueming"}])
        ts.ytlib_post("/api/p/yt/mstate", {"k": "recent", "drop": "aaaaaaaaaaa"})
        # a device's whole lists: the server's stay first
        ts.ytlib_post("/api/p/yt/mstate", {"lists": {"recent": [{"id": "ccccccccccc"}, {"id": "bbbbbbbbbbb"}]}})
        self.assertEqual([x["id"] for x in ts.ytlib_query("/api/p/yt/mstate", {})["recent"]], ["bbbbbbbbbbb", "ccccccccccc"])
        self.assertEqual(ts.ytlib_post("/api/p/yt/mstate", {"k": "recent", "item": {"id": "../x"}})[0], 400)
        self.assertEqual(ts.ytlib_post("/api/p/yt/mstate", {"k": "nope", "item": song})[0], 400)


class WatchedState(unittest.TestCase):
    CH = "UC" + "w" * 22

    def setUp(self):
        import shutil
        self.saved = (ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, getattr(ts._req, "user", None))
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE = False, False, False
        ts._req.user = None
        for p in (ts.YTLIB, ts.USERS):
            if os.path.exists(p):
                os.remove(p)
        users_dir = os.path.join(ts.STATE, "users")
        if os.path.isdir(users_dir):
            shutil.rmtree(users_dir)

    def tearDown(self):
        import shutil
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, ts._req.user = self.saved
        users_dir = os.path.join(ts.STATE, "users")
        if os.path.isdir(users_dir):
            shutil.rmtree(users_dir)

    def _seed_library_items(self):
        vid_wl = "wwwwwwwwwww"
        vid_like = "lllllllllll"
        vid_pl = "ppppppppppp"
        ts.ytlib_post("/api/p/yt/sub", {"id": self.CH, "name": "Test Chan", "on": True})
        ts.ytlib_post("/api/p/yt/groups", {"groups": [{"name": "Tech", "channels": [self.CH]}]})
        ts.ytlib_post("/api/p/yt/list", {"list": "wl", "on": True, "video": {"id": vid_wl, "title": "WL Vid", "len": 600}})
        ts.ytlib_post("/api/p/yt/list", {"list": "likes", "on": True, "video": {"id": vid_like, "title": "Liked Vid", "len": 300}})
        _, pl = ts.ytlib_post("/api/p/yt/pl/new", {"title": "Saved Pl", "video": {"id": vid_pl, "title": "Pl Vid", "len": 120}})
        ts.ytlib_post("/api/p/yt/list", {"list": "dislikes", "on": True, "video": {"id": "ddddddddddd", "title": "Disliked"}})
        return vid_wl, vid_like, vid_pl, pl["id"]

    def _snapshot_non_watch(self):
        d = ts._yt_load()
        return {k: d[k] for k in ("subs", "wl", "likes", "dislikes", "playlists", "groups")}

    def test_mark_watched_and_not_watched_semantics_and_reload(self):
        vid_wl, _, _, _ = self._seed_library_items()
        before = self._snapshot_non_watch()

        lib_before = ts.ytlib_get()
        self.assertNotIn("watched", lib_before)
        self.assertEqual(ts.ytlib_query("/api/p/yt/pos", {"ids": vid_wl}), {})
        self.assertEqual(ts.ytlib_query("/api/p/yt/hist", {})["items"], [])

        # Mark unwatched video as watched
        code, r = ts.ytlib_post("/api/p/yt/watched", {
            "id": vid_wl,
            "watched": True,
            "meta": {"id": vid_wl, "title": "WL Vid", "author": "Author", "len": 600},
        })
        self.assertEqual(code, 200)
        self.assertTrue(r["watched"])
        self.assertEqual(r["pos"], [600, 600])
        self.assertNotIn("watched", ts.ytlib_get())
        self.assertEqual(ts.ytlib_query("/api/p/yt/pos", {"ids": vid_wl}), {vid_wl: [600, 600]})
        self.assertEqual([x["id"] for x in ts.ytlib_query("/api/p/yt/hist", {})["items"]], [vid_wl])
        self.assertEqual(self._snapshot_non_watch(), before)

        # Export reflects watched state for android-app ServerSync.pull()
        _, _, raw_exp = ts.ytlib_export("tubehaus")
        exp = json.loads(raw_exp.decode())
        self.assertEqual(exp["pos"][vid_wl][:2], [600, 600])
        self.assertEqual([x["id"] for x in exp["hist"]], [vid_wl])

        # Mark watched video as not watched
        code, r = ts.ytlib_post("/api/p/yt/watched", {"id": vid_wl, "watched": False})
        self.assertEqual(code, 200)
        self.assertFalse(r["watched"])
        self.assertIsNone(r["pos"])
        self.assertNotIn("watched", ts.ytlib_get())
        self.assertEqual(ts.ytlib_query("/api/p/yt/pos", {"ids": vid_wl}), {})
        self.assertEqual(ts.ytlib_query("/api/p/yt/hist", {})["items"], [])
        self.assertEqual(self._snapshot_non_watch(), before)

        # Export reflects unwatched state cleanly
        _, _, raw_exp2 = ts.ytlib_export("tubehaus")
        exp2 = json.loads(raw_exp2.decode())
        self.assertNotIn(vid_wl, exp2["pos"])
        self.assertEqual(exp2["hist"], [])

    def test_unknown_length_partial_near_end_and_history_only_and_hist_del(self):
        # 1) Unknown length (len=0) uses [1, 1] in pos without storing fake len=1 in hist
        vid_short = "sssssssssss"
        code, r = ts.ytlib_post("/api/p/yt/watched", {
            "id": vid_short, "watched": True, "meta": {"id": vid_short, "title": "Short", "len": 0},
        })
        self.assertEqual(code, 200)
        self.assertEqual(r["pos"], [1, 1])
        self.assertEqual(ts.ytlib_query("/api/p/yt/pos", {"ids": vid_short}), {vid_short: [1, 1]})
        self.assertEqual(ts.ytlib_query("/api/p/yt/hist", {})["items"][0]["len"], 0)
        ts.ytlib_post("/api/p/yt/watched", {"id": vid_short, "watched": False})
        self.assertEqual(ts.ytlib_query("/api/p/yt/pos", {"ids": vid_short}), {})
        self.assertEqual(ts.ytlib_query("/api/p/yt/hist", {})["items"], [])

        # 2) Partially watched (<= 93%) upgrades cleanly without losing stored metadata
        vid_part = "mmmmmmmmmmm"
        ts.ytlib_post("/api/p/yt/pos", {
            "id": vid_part, "t": 120, "len": 600, "meta": {"id": vid_part, "title": "Part Vid", "len": 600},
        })
        code, r = ts.ytlib_post("/api/p/yt/watched", {
            "id": vid_part, "watched": True, "meta": {"id": vid_part, "title": "", "len": 0},
        })
        self.assertEqual(code, 200)
        self.assertEqual(r["pos"], [600, 600])
        self.assertEqual(ts.ytlib_query("/api/p/yt/pos", {"ids": vid_part}), {vid_part: [600, 600]})
        hist_items = [x for x in ts.ytlib_query("/api/p/yt/hist", {})["items"] if x["id"] == vid_part]
        self.assertEqual(len(hist_items), 1)
        self.assertEqual(hist_items[0]["title"], "Part Vid")
        self.assertEqual(hist_items[0]["len"], 600)

        # 3) Near-end resume progress (> 93%) is cleared cleanly by mark unwatched
        vid_near = "nnnnnnnnnnn"
        ts.ytlib_post("/api/p/yt/pos", {
            "id": vid_near, "t": 580, "len": 600, "meta": {"id": vid_near, "title": "Near End", "len": 600},
        })
        self.assertEqual(ts.ytlib_query("/api/p/yt/pos", {"ids": vid_near}), {vid_near: [580, 600]})
        ts.ytlib_post("/api/p/yt/watched", {"id": vid_near, "watched": False})
        self.assertEqual(ts.ytlib_query("/api/p/yt/pos", {"ids": vid_near}), {})
        self.assertNotIn(vid_near, [x["id"] for x in ts.ytlib_query("/api/p/yt/hist", {})["items"]])

        # 4) History-only imported video (in hist without pos) clears cleanly
        vid_imp = "iiiiiiiiiii"
        d = ts._yt_load()
        d["hist"].insert(0, {"id": vid_imp, "title": "Imported", "author": "", "authorId": "", "len": 0, "published": 0, "views": 0, "at": 100})
        ts.jsave(ts._ytlib_file(), d)
        self.assertIn(vid_imp, [x["id"] for x in ts.ytlib_query("/api/p/yt/hist", {})["items"]])
        ts.ytlib_post("/api/p/yt/watched", {"id": vid_imp, "watched": False})
        self.assertNotIn(vid_imp, [x["id"] for x in ts.ytlib_query("/api/p/yt/hist", {})["items"]])

        # 5) Existing single-item /yt/hist/del shares _yt_del_hist semantics
        vid_hd = "hhhhhhhhhhh"
        ts.ytlib_post("/api/p/yt/watched", {"id": vid_hd, "watched": True, "meta": {"id": vid_hd, "title": "HD", "len": 90}})
        self.assertEqual(ts.ytlib_query("/api/p/yt/pos", {"ids": vid_hd}), {vid_hd: [90, 90]})
        self.assertEqual(ts.ytlib_post("/api/p/yt/hist/del", {"id": vid_hd})[0], 200)
        self.assertEqual(ts.ytlib_query("/api/p/yt/pos", {"ids": vid_hd}), {})
        self.assertNotIn(vid_hd, [x["id"] for x in ts.ytlib_query("/api/p/yt/hist", {})["items"]])

    def test_validation_and_public_mode(self):
        for bad_id in ("", "bad", "../escape", "too_long_video_id"):
            self.assertEqual(ts.ytlib_post("/api/p/yt/watched", {"id": bad_id, "watched": True})[0], 400)
        for bad_flag in (None, "true", 1, 0, []):
            self.assertEqual(ts.ytlib_post("/api/p/yt/watched", {"id": "aaaaaaaaaaa", "watched": bad_flag})[0], 400)
        ts.PUBLIC_MODE = True
        self.assertTrue(ts.public_blocked("POST", "/api/p/yt/watched"))

    def test_account_isolation(self):
        ts.ACCOUNTS = True
        os.makedirs(os.path.join(ts.STATE, "users", "alice"), exist_ok=True)
        os.makedirs(os.path.join(ts.STATE, "users", "bob"), exist_ok=True)
        vid = "aaaaaaaaaaa"
        ts._req.user = "alice"
        self.assertEqual(ts.ytlib_post("/api/p/yt/watched", {"id": vid, "watched": True, "meta": {"id": vid, "title": "A", "len": 100}})[0], 200)
        self.assertEqual(ts.ytlib_query("/api/p/yt/pos", {"ids": vid}), {vid: [100, 100]})
        self.assertEqual([x["id"] for x in ts.ytlib_query("/api/p/yt/hist", {})["items"]], [vid])
        ts._req.user = "bob"
        self.assertEqual(ts.ytlib_query("/api/p/yt/pos", {"ids": vid}), {})
        self.assertEqual(ts.ytlib_query("/api/p/yt/hist", {})["items"], [])
        ts._req.user = "alice"
        self.assertEqual(ts.ytlib_post("/api/p/yt/watched", {"id": vid, "watched": False})[0], 200)
        self.assertEqual(ts.ytlib_query("/api/p/yt/pos", {"ids": vid}), {})
        self.assertEqual(ts.ytlib_query("/api/p/yt/hist", {})["items"], [])

    def test_http_round_trip(self):
        import urllib.request
        vid_wl, vid_like, _, pid = self._seed_library_items()
        srv = ts.Server(("127.0.0.1", 0), ts.H)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        try:
            base = f"http://127.0.0.1:{srv.server_port}"
            def call(path, body=None):
                data = None if body is None else json.dumps(body).encode()
                hdrs = {"Content-Type": "application/json"} if body is not None else {}
                req = urllib.request.Request(base + path, data=data, headers=hdrs, method="POST" if body is not None else "GET")
                with urllib.request.urlopen(req, timeout=5) as resp:
                    return resp.status, json.loads(resp.read().decode())

            st, r = call("/api/p/yt/watched", {"id": vid_wl, "watched": True, "meta": {"id": vid_wl, "title": "WL Vid", "len": 600}})
            self.assertEqual((st, r["watched"], r["pos"]), (200, True, [600, 600]))
            _, lib_after_mark = call("/api/p/yt/lib")
            self.assertNotIn("watched", lib_after_mark)
            _, pos_after_mark = call(f"/api/p/yt/pos?ids={vid_wl}")
            self.assertEqual(pos_after_mark, {vid_wl: [600, 600]})

            st, r = call("/api/p/yt/watched", {"id": vid_wl, "watched": False})
            self.assertEqual((st, r["watched"], r["pos"]), (200, False, None))
            _, lib_after_unmark = call("/api/p/yt/lib")
            self.assertNotIn("watched", lib_after_unmark)
            self.assertEqual([x["id"] for x in lib_after_unmark["wl"]], [vid_wl])
            self.assertEqual([x["id"] for x in lib_after_unmark["likes"]], [vid_like])
            self.assertIn(pid, lib_after_unmark["playlists"])
            self.assertIn(self.CH, lib_after_unmark["subs"])
            _, pos_after_unmark = call(f"/api/p/yt/pos?ids={vid_wl}")
            self.assertEqual(pos_after_unmark, {})
            _, hist_after_unmark = call("/api/p/yt/hist")
            self.assertEqual(hist_after_unmark["items"], [])
        finally:
            srv.shutdown()
            srv.server_close()
            t.join(5)

class ShortsRecommender(unittest.TestCase):
    CAT, DOG = "UC" + "c" * 22, "UC" + "d" * 22

    def setUp(self):
        if os.path.exists(ts.SHORTS):
            os.remove(ts.SHORTS)

    def watch(self, vid, ch, watched, length=30, **kw):
        body = {"id": vid, "authorId": ch, "author": ch[-1], "title": kw.pop("title", ""), "watched": watched, "len": length}
        body.update(kw)
        return ts.shorts_signal(body)

    def test_engagement_order(self):
        e = ts._sh_engagement
        self.assertLess(e(1, 30), 0)                      # swiped away
        self.assertLess(e(10, 30), e(30, 30))             # partial < full
        self.assertLess(e(30, 30), e(90, 30))             # watched < looped
        self.assertLess(e(30, 30), e(30, 30, liked=True))
        self.assertLess(e(30, 30, disliked=True), e(1, 30))

    def test_tokens(self):
        t = ts._sh_tokens("Funny cat #CatsOfInstagram #shorts", ["Cat", "kitten", "viral"], "Pets & Animals")
        self.assertEqual(t, ["cat", "kitten", "catsofinstagram", "genre:pets & animals"])

    def test_signals_build_channel_and_keyword_taste(self):
        self.watch("aaaaaaaaaaa", self.CAT, 60, keywords=["cat"])
        self.watch("bbbbbbbbbbb", self.DOG, 1, keywords=["dog"])
        d = ts._sh_load()
        self.assertGreater(d["ch"][self.CAT], 0)
        self.assertLess(d["ch"][self.DOG], 0)
        self.assertGreater(d["kw"]["cat"], 0)
        self.assertIn("aaaaaaaaaaa", d["seen"])
        self.assertEqual(self.watch("../etc/pass", self.CAT, 1)[0], 400)

    def test_ranking_prefers_taste_skips_seen_and_diversifies(self):
        import random
        for i, vid in enumerate(("aaaaaaaaaaa", "aaaaaaaaaab")):
            self.watch(vid, self.CAT, 90, liked=True)
        for vid in ("ddddddddddd", "dddddddddde", "ddddddddddf"):
            self.watch(vid, self.DOG, 0.5, disliked=True)
        d = ts._sh_load()
        items = [{"id": "c%010d" % i, "title": "", "authorId": self.CAT, "views": 10, "src": "kw"} for i in range(5)]
        items += [{"id": "d%010d" % i, "title": "", "authorId": self.DOG, "views": 10**7, "src": "kw"} for i in range(5)]
        items += [{"id": "aaaaaaaaaaa", "title": "", "authorId": self.CAT, "views": 1, "src": "kw"}]
        out = ts.shorts_rank(d, items, 5, rnd=random.Random(1))
        ids = [v["id"] for v in out]
        self.assertNotIn("aaaaaaaaaaa", ids)                               # already seen
        self.assertTrue(all(v["authorId"] != self.DOG for v in out))       # swiped away + disliked
        self.assertLessEqual(sum(v["authorId"] == self.CAT for v in out), 2)  # at most 2 per channel

    def test_id_only_reel_cannot_bypass_another_pools_filters(self):
        # #576: the same Short can arrive with channel/tags in search and without either in a reel.
        import random
        d = {"seen": {}, "ch": {self.DOG: -3}, "kw": {"geology": -2}}
        reel = {"id": "aaaaaaaaaaa", "src": "reel"}
        other = {"id": "bbbbbbbbbbb", "src": "reel"}
        for info in ({"authorId": self.CAT}, {"authorId": self.DOG}, {"title": "#geology"}):
            known = dict(reel, src="pop", **info)
            for pair in ([known, reel], [reel, known]):
                with self.subTest(info=info, first=pair[0]["src"]):
                    out = ts.shorts_rank(d, pair + [other], 5, blocked=[self.CAT], rnd=random.Random(1))
                    self.assertEqual([v["id"] for v in out], [other["id"]])

    def test_next_shorts_are_judged_by_title_and_channel_name(self):
        # #576: YouTube's next Shorts come as ids; their names are looked up, then the same filters apply to them
        import random
        from tubehaus.web import link_preview
        names = {"aaaaaaaaaaa": ("Something", "Dog Shorts"), "bbbbbbbbbbb": ("Volcano erupts", "Earth"), "ccccccccccc": None}
        saved, link_preview.preview_info = link_preview.preview_info, \
            lambda vid: names[vid] and {"title": names[vid][0], "author": names[vid][1]}
        try:
            items = ts._sh_named([{"id": v, "src": "reel", "title": "", "authorId": ""} for v in names], {"Dog Shorts": self.DOG})
        finally:
            link_preview.preview_info = saved
        self.assertEqual([v.get("by") for v in items], [self.DOG, "name:Earth", None])
        d = {"seen": {}, "ch": {self.DOG: -3}, "kw": {}}
        self.assertEqual({v["id"] for v in ts.shorts_rank(d, items, 5, rnd=random.Random(1))}, {"bbbbbbbbbbb", "ccccccccccc"})
        self.assertEqual({v["id"] for v in ts.shorts_rank(d, items, 5, rnd=random.Random(1), blocked=["name:Earth"])}, {"ccccccccccc"})

    def test_a_copy_of_a_disliked_short_stays_away(self):
        import random
        ts.shorts_signal({"id": "aaaaaaaaaaa", "authorId": self.CAT, "author": "x", "title": "Cheap jacket market prices haul",
                          "watched": 1, "len": 30, "disliked": True})
        d = ts._sh_load()
        items = [{"id": "ddddddddddd", "title": "Cheap jacket market prices haul 2", "authorId": self.DOG, "src": "pop"},
                 {"id": "eeeeeeeeeee", "title": "Volcano market", "authorId": self.DOG, "src": "pop"}]
        self.assertEqual([v["id"] for v in ts.shorts_rank(d, items, 5, rnd=random.Random(1))], ["eeeeeeeeeee"])

    def test_one_channel_or_topic_doesnt_go_on_in_the_next_batch(self):
        import random
        d = {"seen": {}, "ch": {self.CAT: 5}, "kw": {}}
        cats = [{"id": "c%010d" % i, "title": "#homelander", "authorId": self.CAT, "src": "chan"} for i in range(4)]
        rest = [{"id": "o%010d" % i, "title": "", "authorId": "UC%022d" % i, "src": "kw"} for i in range(5)]
        before = [[self.CAT, ["homelander"]]] * 2
        out = ts.shorts_rank(d, cats + rest, 5, rnd=random.Random(1), before=before)
        self.assertEqual({v["id"] for v in out}, {v["id"] for v in rest})
        # nothing else to show: the same channel again rather than an empty page
        self.assertEqual(len(ts.shorts_rank(d, cats, 5, rnd=random.Random(1), before=before)), 2)

    def test_learned_filters_every_source_and_topics_vary(self):
        # #576: a swiped-away channel's popular Shorts don't come back in the "new" slots, YouTube's next Shorts are
        # half a batch at most, and one topic fills 3 places of a batch while there are others
        import random
        for vid in ("ddddddddddd", "dddddddddde", "ddddddddddf"):
            self.watch(vid, self.DOG, 0.5, disliked=True)
        d = ts._sh_load()
        items = [{"id": "p%010d" % i, "title": "", "authorId": self.DOG, "views": 10**7, "src": "pop"} for i in range(6)]
        items += [{"id": "r%010d" % i, "title": "", "authorId": "", "views": 0, "src": "reel"} for i in range(10)]
        items += [{"id": "k%010d" % i, "title": "#homelander", "authorId": "UC%022d" % i, "views": 10, "src": "kw"} for i in range(6)]
        items += [{"id": "m%010d" % i, "title": "#geology", "authorId": "UD%022d" % i, "views": 10, "src": "kw"} for i in range(6)]
        out = ts.shorts_rank(d, items, 10, rnd=random.Random(2))
        self.assertTrue(all(v["authorId"] != self.DOG for v in out))
        self.assertLessEqual(sum(v["src"] == "reel" for v in out), 5)
        self.assertLessEqual(sum("homelander" in v["title"] for v in out), 3)
        self.assertEqual(len(out), 10)

    def test_reset(self):
        self.watch("aaaaaaaaaaa", self.CAT, 60)
        ts.shorts_reset()
        self.assertEqual(ts._sh_load()["ch"], {})


class RecProfile(unittest.TestCase):
    """#267: one profile per account for Shorts and Home, with two switches; regular videos learn only from
    their own signal (POST /yt/rec/sig), never from resume points."""
    CAT, DOG = "UC" + "c" * 22, "UC" + "d" * 22

    def setUp(self):
        self.saved = (ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, getattr(ts._req, "user", None), ts._yt_import_fill)
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, ts._req.user = False, False, False, None
        ts._yt_import_fill = lambda *a: None          # no network in tests
        for f in (ts.SHORTS, ts.YTLIB):
            if os.path.exists(f):
                os.remove(f)

    def tearDown(self):
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, ts._req.user, ts._yt_import_fill = self.saved
        for f in (ts.SHORTS, ts.YTLIB):
            if os.path.exists(f):
                os.remove(f)

    def switch(self, **kw):
        self.assertEqual(ts.rec_set(kw)[0], 200)

    def long(self, vid="lllllllllll", watched=590, length=600, **kw):
        b = {"kind": "long", "id": vid, "authorId": self.CAT, "author": "Cat", "title": "Cooking pasta at home",
             "keywords": ["Pasta"], "watched": watched, "len": length}
        b.update(kw)
        return ts.rec_signal(b)

    def short(self, vid="sssssssssss", **kw):
        b = {"id": vid, "authorId": self.CAT, "author": "Cat", "title": "Cat #funny", "keywords": ["cat"],
             "genre": "Pets", "watched": 30, "len": 30}
        b.update(kw)
        return b

    def test_an_old_profile_loads_with_the_switches_at_their_defaults(self):
        ts.jsave(ts.SHORTS, {"ch": {self.CAT: 2.0}, "kw": {}, "seen": {}, "names": {}, "seeds": [], "decayed": time.time()})
        d = ts._sh_load()
        self.assertEqual((d["learn"], d["home"], d["resetAt"], d["ev"]), (True, False, 0, []))
        self.assertEqual(d["ch"], {self.CAT: 2.0})

    def test_regular_videos_learn_only_with_personal_recommendations_on(self):
        self.assertEqual(self.long(), (200, {"ok": True, "applied": 0, "dup": 0, "skipped": 1}))
        self.assertEqual(ts._sh_load()["ch"], {})
        self.switch(home=True)
        self.assertEqual(self.long()[1]["applied"], 1)
        d = ts._sh_load()
        self.assertEqual(d["ch"][self.CAT], 1.0)
        self.assertEqual(d["names"][self.CAT], "Cat")
        self.assertEqual(d["kw"]["pasta"], 0.5)                    # a tag: half, as for Shorts
        self.assertAlmostEqual(d["kw"]["cooking"], 0.2)            # a word of the title: less
        self.assertNotIn("at", d["kw"])
        self.assertEqual((d["seen"], d["seeds"]), ({}, []))        # what counts as watched is the library's

    def test_engagement_of_regular_videos(self):
        e = ts._rec_engagement
        self.assertEqual([e("long", w, 600) for w in (1, 60, 200, 400, 590)], [-0.8, -0.8, 0.2, 0.6, 1.0])
        self.assertEqual(e("long", 590, 600, liked=True), 3.0)
        self.assertAlmostEqual(e("long", 200, 600, disliked=True), -2.8)
        self.assertEqual([e("long", w, 0) for w in (1, 60, 600)], [-0.8, 0.2, 0.6])   # length unknown
        self.assertEqual(e("short", 30, 30, liked=True), ts._sh_engagement(30, 30, True))

    def test_shorts_learn_as_before_through_either_path(self):
        e = ts._sh_engagement
        self.assertEqual((e(1, 30), e(20, 30), e(30, 30), e(90, 30), e(30, 30, liked=True)), (-1.0, 0.3, 1.0, 2.0, 3.0))
        b = self.short(liked=True)
        self.assertEqual(ts.shorts_signal(b), (200, {"ok": True, "score": 3.0}))
        old = ts._sh_load()
        os.remove(ts.SHORTS)
        code, r = ts.rec_signal(dict(b, kind="short"))
        self.assertEqual((code, r["applied"], r["score"]), (200, 1, 3.0))
        new = ts._sh_load()
        for k in ("ch", "kw", "names", "seeds"):
            self.assertEqual(old[k], new[k], k)
        self.assertEqual(set(old["seen"]), {"sssssssssss"})
        self.assertEqual(set(new["seen"]), {"sssssssssss"})
        # the same limits as before: 300 channels, 500 words
        ts.jsave(ts.SHORTS, {"ch": {"UC%022d" % i: 5.0 for i in range(300)},
                             "kw": {"w%d" % i: 5.0 for i in range(500)}, "decayed": time.time()})
        ts.shorts_signal(self.short())
        d = ts._sh_load()
        self.assertEqual((len(d["ch"]), len(d["kw"])), (300, 500))

    def test_learn_off_stores_nothing(self):
        self.switch(learn=False, home=True)
        before = ts.jload(ts.SHORTS, {})
        self.assertEqual(ts.shorts_signal(self.short()), (200, {"ok": True, "off": True}))
        self.assertEqual(ts.rec_signal(dict(self.short(), kind="short")), (200, {"ok": True, "off": True}))
        self.assertEqual(self.long(), (200, {"ok": True, "off": True}))
        self.assertEqual(ts.jload(ts.SHORTS, {}), before)

    def test_an_event_counts_once(self):
        self.switch(home=True)
        ev = {"kind": "long", "id": "lllllllllll", "ev": "lllllllllll:1700000000000", "authorId": self.CAT,
              "watched": 590, "len": 600}
        self.assertEqual(ts.rec_signal({"events": [ev, ev]}), (200, {"ok": True, "applied": 1, "dup": 1, "skipped": 0}))
        self.assertEqual(ts.rec_signal(ev)[1]["dup"], 1)
        self.assertEqual(ts._sh_load()["ch"][self.CAT], 1.0)

    def test_only_the_last_200_event_ids_are_kept(self):
        self.switch(home=True)
        evs = [{"kind": "long", "id": "lllllllllll", "ev": "e%d" % i, "watched": 590, "len": 600} for i in range(205)]
        for i in range(0, 205, 50):
            self.assertEqual(ts.rec_signal({"events": evs[i:i + 50]})[0], 200)
        d = ts._sh_load()
        self.assertEqual(len(d["ev"]), 200)
        self.assertEqual((d["ev"][0], d["ev"][-1]), ("e5", "e204"))

    def test_when_an_event_happened(self):
        self.switch(home=True)
        ts.jsave(ts.SHORTS, dict(ts._sh_load(), homeAt=0))                       # (switched on long ago)
        now = int(time.time())
        self.assertEqual(self.long(at=now - 31 * 86400)[1]["skipped"], 1)            # too old
        self.assertEqual(self.long(at=now - 86400)[1]["applied"], 1)
        ts.rec_reset()
        self.assertEqual(self.long(at=now - 3600)[1]["skipped"], 1)                  # from before the reset
        d = ts._sh_load()
        d["resetAt"] = now + 1000
        ts.jsave(ts.SHORTS, d)
        self.assertEqual(self.long(at=now + 10 ** 6)[1]["skipped"], 1)               # from the future: now
        self.assertEqual(ts._sh_load()["ch"], {})

    def test_nothing_watched_before_switching_home_on_counts(self):
        self.switch(home=True)
        on = ts._sh_load()["homeAt"]
        self.assertGreater(on, 0)
        self.assertEqual(self.long(at=on - 3600)[1]["skipped"], 1)        # started before: none of it counts
        old = {"kind": "long", "id": "lllllllllll", "authorId": self.CAT, "watched": 590, "len": 600}
        self.assertEqual(ts.rec_signal({"events": [dict(old, at=on - 3600, ev="a:1"), dict(old, at=on, ev="a:2")]})[1],
                         {"ok": True, "applied": 1, "dup": 0, "skipped": 1})
        self.assertEqual(ts._sh_load()["ch"], {self.CAT: 1.0})
        self.assertEqual(ts.shorts_signal(self.short())[0], 200)          # Shorts learn as before
        # only switching it on moves the time; learn, a reset or switching it off don't
        d = ts._sh_load()
        ts.jsave(ts.SHORTS, dict(d, homeAt=5))
        self.switch(learn=False)
        self.switch(learn=True)
        ts.rec_reset()
        self.switch(home=True)
        self.assertEqual(ts._sh_load()["homeAt"], 5)
        self.switch(home=False)
        self.assertEqual(ts._sh_load()["homeAt"], 5)
        self.switch(home=True)
        self.assertGreaterEqual(ts._sh_load()["homeAt"], on)

    def test_what_is_sent_is_checked(self):
        self.switch(home=True)
        ev = {"kind": "long", "id": "lllllllllll", "watched": 590, "len": 600}
        self.assertEqual(ts.rec_signal({"events": [ev] * 51})[0], 400)
        self.assertEqual(ts.rec_signal({"events": "x"})[0], 400)
        self.assertEqual(ts.rec_signal(["x"])[0], 400)
        self.assertEqual(ts.rec_signal(dict(ev, id="../etc/pass")), (400, {"error": "bad id"}))
        self.assertEqual(ts.rec_signal(dict(ev, kind="music")), (400, {"error": "bad kind"}))
        self.assertEqual(ts.rec_signal({"events": [dict(ev, id="bad"), dict(ev, kind="x"), 5, ev]}),
                         (200, {"ok": True, "applied": 1, "dup": 0, "skipped": 3}))
        for w in ("abc", None, [1], float("nan"), 10 ** 400):
            self.assertEqual(ts.rec_signal(dict(ev, watched=w, len="x", at="soon", keywords="x", ev={}))[0], 200)
        self.assertEqual(ts.rec_signal(dict(ev, len=120))[1]["skipped"], 1)          # a Short opened as a video

    def test_only_text_counts_as_title_and_tags(self):
        self.switch(home=True)
        junk = [1, None, {"a": 1}, "cats"]
        self.assertEqual(ts.shorts_signal(self.short(title={"a": 1}, keywords=junk, genre=""))[0], 200)
        self.assertEqual(ts._sh_load()["kw"], {"cats": 0.5})
        self.assertEqual(self.long(title=["Cooking pasta"], keywords=junk)[1]["applied"], 1)
        self.assertEqual(ts._sh_load()["kw"], {"cats": 1.0})

    def test_reset_keeps_the_switches(self):
        self.switch(home=True)
        self.long()
        ts.shorts_signal(self.short(liked=True))
        ts.rec_signal({"kind": "long", "id": "lllllllllll", "ev": "x:1", "len": 600, "watched": 1})
        ts.sh_cand["kept"] = (time.time(), [])
        self.addCleanup(ts.sh_cand.pop, "kept", None)
        t = int(time.time())
        self.assertEqual(ts.rec_reset(), (200, {"ok": True}))
        d = ts._sh_load()
        self.assertEqual((d["learn"], d["home"]), (True, True))
        self.assertGreaterEqual(d["resetAt"], t)
        self.assertEqual([d[k] for k in ("ch", "kw", "names", "seen", "seeds", "ev")], [{}, {}, {}, {}, [], []])
        self.assertIn("kept", ts.sh_cand)                     # (the shared pools are no one's taste)
        self.switch(learn=False)
        self.long()
        self.assertEqual(ts.shorts_reset(), (200, {"ok": True}))
        self.assertEqual((ts._sh_load()["learn"], ts._sh_load()["home"]), (False, True))

    def test_switches(self):
        self.assertEqual(ts.rec_set({"home": "yes"}), (400, {"error": "bad value"}))
        self.assertEqual(ts.rec_set({"learn": 1}), (400, {"error": "bad value"}))
        self.assertEqual(ts.rec_set([True])[0], 400)
        self.assertEqual(ts.rec_set({"other": 1}), (200, {"learn": True, "home": False,
                                                         "learned": {"channels": 0, "keywords": 0}}))
        self.assertFalse(os.path.exists(ts.SHORTS))
        self.assertEqual(ts.rec_set({"home": True})[1]["home"], True)
        self.assertEqual(ts.rec_set({"learn": False})[1], {"learn": False, "home": True,
                                                           "learned": {"channels": 0, "keywords": 0}})
        self.assertEqual(ts.rec_get()[1]["learn"], False)

    def tired(self, **kw):
        m = {"day": (2026, 12, 6), "ch": {self.CAT: 5, self.DOG: 2}, "kw": {"pasta": 4, "cooking": 3, "other": 1}}
        m.update(kw)
        ts.home_tired[ts.SHORTS] = m
        self.addCleanup(ts.home_tired.pop, ts.SHORTS, None)
        return m

    def test_a_liked_video_is_no_longer_tired(self):
        self.switch(home=True)
        m = self.tired()
        self.long(watched=1)                                       # clicked away: still tired
        ts.shorts_signal(self.short(liked=True))                   # a Short doesn't count for Home
        self.assertEqual((m["ch"], len(m["kw"])), ({self.CAT: 5, self.DOG: 2}, 3))
        self.long()                                                # watched to the end: its channel and words go
        self.assertEqual((m["ch"], m["kw"]), ({self.DOG: 2}, {"other": 1}))

    def test_reset_and_switches_forget_what_home_showed(self):
        self.switch(home=True)
        self.tired()
        self.assertEqual(ts.rec_reset()[0], 200)
        self.assertNotIn(ts.SHORTS, ts.home_tired)
        self.tired()
        self.switch(home=True)                                     # no change: kept
        self.assertIn(ts.SHORTS, ts.home_tired)
        for kw in ({"home": False}, {"home": True}, {"learn": False}):
            self.tired()
            self.switch(**kw)
            self.assertNotIn(ts.SHORTS, ts.home_tired, kw)

    def test_learned_counts(self):
        ts.jsave(ts.SHORTS, {"ch": {self.CAT: 1.0, self.DOG: -1.0}, "kw": {"a": 1.0, "b": 2.0, "c": -1.0}})
        self.assertEqual(ts.rec_get(), (200, {"learn": True, "home": False, "learned": {"channels": 1, "keywords": 2}}))

    def test_never_for_guests_or_public_visitors(self):
        calls = (lambda: ts.rec_get(), lambda: ts.rec_set({"home": True}), lambda: ts.rec_reset(),
                 lambda: ts.rec_signal(dict(self.short(), kind="short")), lambda: ts.shorts_signal(self.short()),
                 lambda: ts.shorts_reset(), lambda: ts.home_next({}))
        for acc, guests, public in ((False, False, True), (True, True, False)):
            ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE = acc, guests, public
            for f in calls:
                self.assertEqual(f(), (403, {"error": "Not available here"}))
            self.assertNotIn("rec", ts.ytlib_get())
        self.assertFalse(os.path.exists(ts.SHORTS))

    def test_each_account_learns_for_itself(self):
        ts.ACCOUNTS = True
        for u in ("rp_alice", "rp_bob"):
            self.addCleanup(shutil.rmtree, os.path.join(ts.STATE, "users", u), True)
        ts._req.user = "rp_bob"
        self.switch(home=True)
        bob = ts.jload(ts._shorts_file(), {})
        ts._req.user = "rp_alice"
        self.switch(home=True)
        self.long()
        self.assertEqual(ts._sh_load()["ch"][self.CAT], 1.0)
        self.assertEqual(ts.jload(ts._shorts_file("rp_bob"), {}), bob)
        self.assertFalse(os.path.exists(ts.SHORTS))

    def test_the_library_tells_the_page_the_switches(self):
        self.assertEqual(ts.ytlib_get()["rec"], {"learn": True, "home": False})
        self.switch(home=True)
        self.assertEqual(ts.ytlib_get()["rec"], {"learn": True, "home": True})

    def test_backup_without_event_ids_and_import_keeps_the_switches(self):
        self.switch(home=True)
        ts.rec_signal({"kind": "long", "id": "lllllllllll", "ev": "x:1", "authorId": self.CAT, "len": 600, "watched": 590})
        _, _, data = ts.ytlib_export("tubehaus")
        sh = json.loads(data)["shorts"]
        self.assertNotIn("ev", sh)
        self.assertEqual((sh["home"], sh["ch"]), (True, {self.CAT: 1.0}))
        # into a profile that learned nothing yet: only what was learned, checked
        os.remove(ts.SHORTS)
        ts.rec_reset()
        self.switch(learn=False, home=True)
        target = ts._sh_load()
        backup = {"format": "tubehaus-backup", "subs": {self.DOG: {"name": "Dog"}}, "shorts": {
            "ch": {self.CAT: 99, "bad": 1, self.DOG: "x"}, "kw": {"ok": 1, "": 2, "x" * 61: 1, "t": True},
            "names": {self.CAT: "Cat" * 50, self.DOG: "Dog"}, "seen": {"aaaaaaaaaaa": 5, "bad": 1},
            "seeds": ["aaaaaaaaaaa", 5], "learn": True, "home": False, "resetAt": 1, "homeAt": 1, "ev": ["a"],
            "decayed": "x"}}
        self.assertEqual(ts.ytlib_import({"text": json.dumps(backup)})[0], 200)
        d = ts._sh_load()
        self.assertEqual((d["ch"], d["kw"], d["seen"], d["seeds"]), ({self.CAT: 10.0}, {"ok": 1.0}, {"aaaaaaaaaaa": 5},
                                                                       ["aaaaaaaaaaa"]))
        self.assertEqual(d["names"], {self.CAT: ("Cat" * 50)[:100]})
        self.assertEqual([d[k] for k in ("learn", "home", "resetAt", "homeAt", "ev")],
                         [False, True, target["resetAt"], target["homeAt"], []])
        self.assertIsInstance(d["decayed"], float)
        # a profile that has learned something stays
        backup["shorts"]["ch"] = {self.DOG: 5}
        self.assertEqual(ts.ytlib_import({"text": json.dumps(backup)})[0], 200)
        self.assertEqual(ts._sh_load()["ch"], {self.CAT: 10.0})


    def test_a_device_clock_a_little_behind_still_counts(self):
        self.switch(home=True)
        on = ts._sh_load()["homeAt"]
        # sent as it happens: a time up to 10 minutes before switching on, or in the future, is the server's now
        self.assertEqual(self.long(at=on - 590)[1]["applied"], 1)
        self.assertEqual(self.long(at=on - 610)[1]["skipped"], 1)
        self.assertEqual(self.long(at=int(time.time()) + 200)[1]["applied"], 1)
        ts.rec_reset()
        r = ts._sh_load()["resetAt"]
        self.assertEqual(self.long(at=r - 300)[1]["applied"], 1)
        self.assertEqual(ts.rec_signal(dict(self.short(), kind="short", at=r - 300))[1]["applied"], 1)
        self.assertEqual(ts.rec_signal(dict(self.short(), kind="short", at=r - 900))[1]["skipped"], 1)

    def test_queued_events_keep_their_time_with_less_leeway(self):
        self.switch(home=True)
        on = ts._sh_load()["homeAt"]
        old = {"kind": "long", "id": "lllllllllll", "authorId": self.CAT, "watched": 590, "len": 600}
        # from a page's queue: its own time counts, 2 minutes of leeway before switching on
        r = ts.rec_signal({"events": [dict(old, at=on - 100, ev="q:1"), dict(old, at=on - 300, ev="q:2"),
                                      dict(old, at=on + 5, ev="q:3")]})[1]
        self.assertEqual(r, {"ok": True, "applied": 2, "dup": 0, "skipped": 1})
        ts.rec_reset()
        reset = ts._sh_load()["resetAt"]
        short = dict(self.short(), kind="short")
        r = ts.rec_signal({"events": [dict(short, at=reset - 60, ev="q:4"), dict(short, at=reset - 200, ev="q:5")]})[1]
        self.assertEqual(r, {"ok": True, "applied": 1, "dup": 0, "skipped": 1})
        self.assertEqual(ts._sh_load()["ev"], ["q:4"])

    def test_the_same_event_twice_in_one_batch_counts_once(self):
        self.switch(home=True)
        short = dict(self.short(), kind="short", ev="s:1")
        long = {"kind": "long", "id": "lllllllllll", "ev": "l:1", "authorId": self.DOG, "watched": 590, "len": 600}
        self.assertEqual(ts.rec_signal({"events": [short, long, short, long]}),
                         (200, {"ok": True, "applied": 2, "dup": 2, "skipped": 0}))
        d = ts._sh_load()
        self.assertEqual((d["ch"][self.CAT], d["ch"][self.DOG], d["ev"]), (1.0, 1.0, ["s:1", "l:1"]))

    def test_a_broken_profile_file_loads(self):
        ts.jsave(ts.SHORTS, {"ch": ["x"], "kw": {"ok": 1.0, "bad": "x", "nan": None}, "seen": "x", "names": 5,
                             "seeds": {"a": 1}, "ev": "abc", "resetAt": "123", "homeAt": [1], "learn": "yes", "home": 1,
                             "decayed": "x"})
        d = ts._sh_load()
        self.assertEqual([d[k] for k in ("ch", "kw", "seen", "names", "seeds", "ev", "resetAt", "homeAt", "learn", "home")],
                         [{}, {"ok": 1.0}, {}, {}, [], [], 0, 0, True, False])
        self.assertIsInstance(d["decayed"], float)
        ts.jsave(ts.SHORTS, dict(d, ev=["a", 5, None], seeds=["aaaaaaaaaaa", {}], resetAt=7.5, homeAt=True))
        d = ts._sh_load()
        self.assertEqual([d[k] for k in ("ev", "seeds", "resetAt", "homeAt")], [["a"], ["aaaaaaaaaaa"], 7, 0])
        # and every request works on such a file
        ts.jsave(ts.SHORTS, {"ch": "x", "kw": 1, "seen": {"aaaaaaaaaaa": "x"}, "ev": {}, "resetAt": "x", "homeAt": "x"})
        self.assertEqual(ts.rec_get()[0], 200)
        self.switch(home=True)
        self.assertEqual(self.long()[1]["applied"], 1)
        self.assertEqual(ts.shorts_signal(self.short())[0], 200)
        self.assertEqual(ts.rec_reset()[0], 200)
        ts.jsave(ts.SHORTS, ["not", "a", "profile"])
        self.assertEqual(ts.rec_get(), (200, {"learn": True, "home": False, "learned": {"channels": 0, "keywords": 0}}))

    def test_the_library_never_teaches(self):
        """resume points, likes, dislikes and "watched" stay the library's: the profile is the same, byte for byte"""
        self.switch(home=True)
        self.long()
        with open(ts.SHORTS, "rb") as fh:
            before = fh.read()
        vid = "lllllllllll"
        meta = {"id": vid, "title": "Cooking pasta", "author": "Cat", "authorId": self.CAT, "len": 600}
        for path, b in (("/api/p/yt/pos", {"id": vid, "t": 590, "len": 600, "meta": meta}),
                        ("/api/p/yt/list", {"list": "likes", "on": True, "video": meta}),
                        ("/api/p/yt/list", {"list": "dislikes", "on": True, "video": meta}),
                        ("/api/p/yt/watched", {"id": vid, "watched": True, "meta": meta})):
            self.assertEqual(ts.ytlib_post(path, b)[0], 200, path)
        with open(ts.SHORTS, "rb") as fh:
            self.assertEqual(fh.read(), before)

    def test_without_accounts_one_profile_for_the_household(self):
        self.switch(home=True)
        for u in (None, "someone"):
            ts._req.user = u
            self.assertEqual(ts._shorts_file(), ts.SHORTS)
            self.assertEqual(ts.ytlib_get()["rec"], {"learn": True, "home": True})
            self.assertEqual(ts.rec_get()[1]["home"], True)
        self.switch(learn=False)
        ts._req.user = None
        self.assertEqual(ts.ytlib_get()["rec"], {"learn": False, "home": True})

    def test_the_first_account_takes_over_the_shared_profile(self):
        self.switch(home=True)
        ts.rec_reset()
        self.long()
        self.switch(learn=False)
        with open(ts.SHORTS, "rb") as fh:
            shared = fh.read()
        ts.ACCOUNTS = True
        self.addCleanup(shutil.rmtree, os.path.join(ts.STATE, "users", "rp_first"), True)
        ts._take_shared_library("rp_first")
        ts._req.user = "rp_first"
        d, src = ts._sh_load(), json.loads(shared)
        self.assertEqual([d[k] for k in ("learn", "home", "resetAt", "homeAt", "ch")],
                         [False, True, src["resetAt"], src["homeAt"], {self.CAT: 1.0}])
        self.assertGreater(d["resetAt"], 0)
        self.assertEqual(ts.ytlib_get()["rec"], {"learn": False, "home": True})
        with open(ts.SHORTS, "rb") as fh:
            self.assertEqual(fh.read(), shared)


class RecWords(unittest.TestCase):
    """A title's words as the apps cut them (Learn.words in rec/Recommend.kt on the android-app branch), so the
    same title gives the same keys on either side. The expected lists are what that Kotlin code returns (checked
    with a line-by-line Java copy on the JVM): lowercase, #hashtags out, runs of Char.isLetterOrDigit, a Korean
    particle cut off when 2 letters stay, GENERIC and STOP out, at least 2 chars, not all digits, distinct, 12."""

    def test_english(self):
        # Kotlin: [pasta, recipe] - best/2025/4k are GENERIC, official/video STOP, the hashtags are tokens already
        self.assertEqual(ts._rec_words("The BEST Pasta Recipe 2025 | Official 4K #cooking #food video"), ["pasta", "recipe"])
        # Kotlin: [ab, école, über] - "top", "1080p" GENERIC; "10", "123" and fullwidth "２０２４" all digits; a, b too short
        self.assertEqual(ts._rec_words("Top 10 ２０２４ 123 1080p a b ab ÉCOLE Über"), ["ab", "école", "über"])
        # Kotlin: the first 12 (one, two are GENERIC)
        t = "one two three four five six seven eight nine ten eleven twelve thirteen fourteen"
        self.assertEqual(ts._rec_words(t), t.split()[2:])
        self.assertEqual(ts._rec_words(""), [])
        self.assertEqual(ts._rec_words(None), [])

    def test_korean(self):
        # Kotlin: [아이유, 요리, 브이로그] - "의" cut off
        self.assertEqual(ts._rec_words("아이유의 요리 브이로그"), ["아이유", "요리", "브이로그"])
        # Kotlin: [고양이, 키우, 책을, 읽어요] - 를/는 cut off, "책을" keeps its 을 (1 letter would stay), ㅋㅋ 공식 영상 GENERIC
        self.assertEqual(ts._rec_words("고양이를 키우는 책을 읽어요 ㅋㅋ 공식 영상"), ["고양이", "키우", "책을", "읽어요"])
        # Kotlin: [서울, 부산, 여행] - two-letter particles first
        self.assertEqual(ts._rec_words("서울에서 부산까지 여행"), ["서울", "부산", "여행"])

    def test_japanese_and_chinese(self):
        # Kotlin: [猫の日常, vlog] - no spaces in Japanese: a run of letters is one word
        self.assertEqual(ts._rec_words("猫の日常 vlog #ねこ"), ["猫の日常", "vlog"])
        # Kotlin: [ラーメン, 食べ歩き, 東京] - ・ and 【】 are no letters; ー is one (Lm)
        self.assertEqual(ts._rec_words("ラーメン・食べ歩き【東京】"), ["ラーメン", "食べ歩き", "東京"])
        # Kotlin: [如何做红烧肉, 简单家常菜] - the fullwidth question mark ends a run
        self.assertEqual(ts._rec_words("如何做红烧肉？简单家常菜"), ["如何做红烧肉", "简单家常菜"])

    def test_where_python_and_kotlin_could_differ(self):
        # Kotlin: [after] - its \s is ASCII only, so a hashtag runs on over a no-break space
        self.assertEqual(ts._rec_words("#tag word after"), ["after"])
        # Kotlin: [math, bold] - a letter past U+FFFF is two Chars, neither a letter
        self.assertEqual(ts._rec_words("math\U0001d400bold"), ["math", "bold"])


class ShortsLibrary(unittest.TestCase):
    """Shorts come from the library of whoever asks: guests and public visitors never get the shared one
    (the first account took it over, the file stays), blocked channels and disliked Shorts never come."""
    SUB, BAD = "UC" + "s" * 22, "UC" + "x" * 22
    LIB = {"subs": {SUB: {"name": "Sub"}}, "dislikes": ["dislikedxx1"], "blocked": {BAD: "Bad"}, "hidden": ["notinterest"]}

    def setUp(self):
        self.saved = (ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, getattr(ts._req, "user", None), ts._sh_search, ts._sh_after)
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, ts._req.user = False, False, False, None
        pop = [{"videoId": v, "authorId": c, "lengthSeconds": 20, "title": ""} for v, c in
               (("badchan0001", self.BAD), ("dislikedxx1", "UC" + "p" * 22), ("popular0001", "UC" + "q" * 22),
                ("notinterest", "UC" + "r" * 22))]
        ts._sh_search = lambda q, region, src, tag=None: [ts._sh_item(v, src) for v in pop]   # no network here
        ts._sh_after = lambda seed: []
        ts.sh_cand.clear()
        ts.home_pub.clear()
        ts.home_pub_fail.clear()
        if os.path.exists(ts.SHORTS):
            os.remove(ts.SHORTS)
        ts.jsave(ts.YTLIB, self.LIB)
        ts.yt_feed["items"][self.SUB] = [{"id": "subshort001", "title": "", "authorId": self.SUB, "short": True}]

    def tearDown(self):
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, ts._req.user, ts._sh_search, ts._sh_after = self.saved
        ts.yt_feed["items"].pop(self.SUB, None)
        ts.sh_cand.clear()
        ts.home_pub.clear()
        ts.home_pub_fail.clear()
        os.remove(ts.YTLIB)

    def ids(self):
        return {v["id"] for v in ts.shorts_next({"n": "30"})["items"]}

    def test_without_accounts_the_owner_gets_subscription_shorts(self):
        self.assertIn("subshort001", self.ids())

    def test_guests_and_public_visitors_never_get_the_shared_library(self):
        ts.ACCOUNTS, ts.GUESTS = True, True
        self.assertEqual(self.ids(), {"badchan0001", "dislikedxx1", "popular0001", "notinterest"})
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE = False, False, True
        self.assertEqual(self.ids(), {"badchan0001", "dislikedxx1", "popular0001", "notinterest"})

    def test_blocked_channels_and_disliked_shorts_are_left_out(self):
        self.assertEqual(self.ids(), {"subshort001", "popular0001"})
        ts.ACCOUNTS, ts._req.user = True, "sl_anna"                 # an account's own library, too
        self.addCleanup(shutil.rmtree, os.path.join(ts.STATE, "users", "sl_anna"), True)
        ts.jsave(ts._ytlib_file(), self.LIB)
        self.assertEqual(self.ids(), {"subshort001", "popular0001"})


class HomeRank(unittest.TestCase):
    """#267: Home ordered by the account's scores. Subscriptions' uploads are never pushed out."""
    SUB, SUB2, GRUMPY, LIKED, MEH, BLOCK = ("UC" + c * 22 for c in "abcdef")
    NOW = 1_800_000_000

    def view(self, **kw):
        v = {"subs": {self.SUB, self.SUB2, self.GRUMPY}, "blocked": {self.BLOCK}, "skip": set(), "started": set(),
             "recent": []}
        v.update(kw)
        return v

    def item(self, vid, ch, src, days=1, **kw):
        v = {"id": vid, "title": "", "author": "", "authorId": ch, "len": 600, "views": 1000,
             "published": self.NOW - days * 86400, "src": src}
        v.update(kw)
        return v

    def rank(self, pools, n=50, ch=None, kw=None, libv=None):
        import random
        return ts.home_rank({"ch": ch or {}, "kw": kw or {}}, libv or self.view(), pools, n, now=self.NOW,
                            rnd=random.Random(1))

    def ids(self, out):
        return [v["id"] for v in out]

    def test_what_never_comes(self):
        hist = [{"id": "hist%07d" % i} for i in range(6)] + [{"id": "halfway0001"}, {"id": "abandoned01"}, {"id": "imported001"}]
        lib = {"subs": {self.SUB: {}}, "blocked": {self.BLOCK: "Blocked"}, "dislikes": ["disliked001"],
               "hidden": ["notinterest"], "pos": {"watched0001": [570, 600, 0], "halfway0001": [300, 600, 0],
                                                                           "abandoned01": [30, 600, 0], "bad": "x", "zero0000001": [5, 0, 0]},
               "hist": hist}
        libv = ts._home_view(lib)
        self.assertEqual(libv["recent"], ["hist0000000", "hist0000001"])
        self.assertEqual(libv["started"], {"halfway0001"})
        pool = [self.item(v, self.LIKED, "rel") for v in
                ("disliked001", "notinterest", "watched0001", "halfway0001") + tuple(h["id"] for h in hist)]
        pool.append(self.item("blocked0001", self.BLOCK, "rel"))
        self.assertEqual(set(self.ids(self.rank([pool], libv=libv))), {"halfway0001", "abandoned01"})      # (an imported one, without a place: watched, #464)
        # Shorts never; streams and premieres only from subscriptions
        it = ts._home_item
        self.assertIsNone(it({"videoId": "short000001", "short": True}, "sub"))
        self.assertIsNone(it({"videoId": "short000002", "lengthSeconds": 40}, "kw"))
        self.assertIsNone(it({"videoId": "channel0001", "type": "channel"}, "kw"))
        self.assertIsNone(it({"videoId": "../etc/pass"}, "rel"))
        for k in ("liveNow", "isUpcoming"):
            self.assertIsNone(it({"videoId": "stream00001", k: True}, "trend"))
        self.assertTrue(it({"id": "stream00001", "live": True}, "sub")["live"])
        self.assertEqual(it({"videoId": "long0000001", "lengthSeconds": "x", "published": None}, "rel")["len"], 0)

    def test_subscriptions_stay_even_when_disliked_and_new_ones_come_first(self):
        pool = [self.item("subnew00001", self.SUB, "sub"), self.item("grumpy00001", self.GRUMPY, "sub", views=10 ** 9),
                self.item("subnew00002", self.SUB2, "sub", days=2), self.item("subold00001", self.SUB2, "sub", days=10),
                self.item("other000001", self.MEH, "rel")]
        out = self.ids(self.rank([pool], ch={self.GRUMPY: -5, self.MEH: -5, self.SUB2: 10}))
        self.assertNotIn("other000001", out)                       # clicked away, not subscribed
        # the week's uploads in the subscriptions' lane; an older one is one of the rest (the 3rd place)
        self.assertEqual(out, ["subnew00002", "subnew00001", "subold00001", "grumpy00001"])

    def test_two_subscriptions_then_one_of_the_rest(self):
        subs = [self.item("sub%08d" % i, self.SUB, "sub", days=i + 1) for i in range(4)]
        rest = [self.item("rel%08d" % i, "UC%022d" % i, "rel") for i in range(2)]
        out = self.rank([subs, rest])
        self.assertEqual([v["authorId"] == self.SUB for v in out], [True, True, False, True, True, False])
        self.assertEqual([v["why"] for v in out], ["sub", "sub", "rel", "sub", "sub", "rel"])
        # a lane that runs out leaves the rest to the other
        self.assertEqual(len(self.rank([subs[:1], rest])), 3)
        self.assertEqual(len(self.rank([[], rest])), 2)

    def test_at_most_two_per_channel_and_every_4th_something_new(self):
        out = self.rank([[self.item("liked%06d" % i, self.LIKED, "chan") for i in range(5)]])
        self.assertEqual(len(out), 2)
        rel = [self.item("rel%08d" % i, "UC%022d" % i, "rel", views=10 ** 6) for i in range(6)]
        trend = [self.item("trend%06d" % i, "UC%022d" % (50 + i), "trend", views=0, days=30) for i in range(3)]
        out = self.rank([rel, trend])
        self.assertEqual([v["why"] for v in out[:4]], ["rel", "rel", "rel", "new"])
        self.assertEqual(out[3]["src"], "trend")

    def test_taste_lifts_a_video(self):
        a = self.item("liked000001", self.LIKED, "rel")
        b = self.item("neutral0001", self.MEH, "rel")
        self.assertEqual(self.ids(self.rank([[b, a]], ch={self.LIKED: 5})), ["liked000001", "neutral0001"])
        a = self.item("pasta000001", self.LIKED, "rel", title="Fresh pasta recipe")
        b = self.item("random00001", self.MEH, "rel", title="Random clip of the day")
        self.assertEqual(self.ids(self.rank([[b, a]], kw={"pasta": 5})), ["pasta000001", "random00001"])

    def test_once_and_no_more_than_asked(self):
        v = self.item("twice000001", self.LIKED, "rel")
        self.assertEqual(self.ids(self.rank([[v], [dict(v, src="kw")], [v]])), ["twice000001"])
        subs = [self.item("sub%08d" % i, self.SUB, "sub", days=10) for i in range(20)]
        rest = [self.item("rel%08d" % i, "UC%022d" % i, "rel") for i in range(20)]
        self.assertEqual(len(self.rank([subs, rest], n=5)), 5)

    def test_n_never_cuts_this_weeks_uploads(self):
        subs = [self.item("sub%08d" % i, "UC%022d" % i, "sub", days=3) for i in range(150)]
        trend = [self.item("trend%06d" % i, "UC%022d" % (500 + i), "trend") for i in range(50)]
        libv = self.view(subs={v["authorId"] for v in subs})
        out = self.rank([subs, trend], n=120, libv=libv)
        self.assertEqual(sum(v["src"] == "sub" for v in out), 150)
        self.assertEqual(sum(v["src"] == "trend" for v in out), 40)           # the rest stops at n
        self.assertEqual([v["src"] == "sub" for v in out[:6]], [True, True, False, True, True, False])

    def test_a_subscriptions_upload_keeps_its_lane_when_also_related(self):
        # the same video from related videos often has no date: the feed's copy says it is this week's
        new = self.item("subnew00001", self.SUB, "sub", days=5)
        rel = [dict(new, src="rel", published=0, views=10 ** 9)]
        rel += [self.item("rel%08d" % i, "UC%022d" % i, "rel") for i in range(40)]
        import random
        for seed in range(100):
            out = ts.home_rank({"ch": {}, "kw": {}}, self.view(), [[new], rel], 10, now=self.NOW,
                               rnd=random.Random(seed))
            self.assertEqual((out[0]["id"], out[0]["why"]), ("subnew00001", "sub"), seed)

    def test_only_this_weeks_uploads_in_the_subscriptions_lane(self):
        # as homeMix in pages.js: an upload younger than 7 days; an older one (or one without a date) is one of the rest
        subs = [self.item("old%08d" % i, self.SUB, "sub", days=7 + i, views=10 ** 9) for i in range(3)]
        subs += [self.item("new%08d" % i, self.SUB2, "sub", days=6.9) for i in range(2)]
        subs.append(self.item("nodate00001", self.GRUMPY, "sub", published=0))
        rel = [self.item("rel%08d" % i, "UC%022d" % i, "rel") for i in range(3)]
        out = self.rank([subs, rel])
        self.assertEqual(self.ids(out)[:2], ["new00000000", "new00000001"])
        self.assertTrue(all(not v["id"].startswith("new") for v in out[2:]))
        self.assertEqual(sum(v["id"].startswith("old") for v in out), 2)          # (at most two per channel there)
        self.assertIn("nodate00001", self.ids(out))
        # a new upload never falls out, an old one can
        many = [self.item("rel%08d" % i, "UC%022d" % i, "rel", views=10 ** 9) for i in range(30)]
        out = self.ids(self.rank([subs, many], n=12, ch={self.SUB: -9, self.GRUMPY: -9}))
        self.assertEqual(out[:2], ["new00000000", "new00000001"])
        self.assertFalse(any(v.startswith("old") for v in out))

    def test_streams_of_subscriptions_come_first_in_the_feeds_order(self):
        feed = [self.item("live0000001", self.SUB2, "sub", live=True, published=0),
                self.item("live0000002", self.SUB, "sub", live=True, days=30),
                self.item("new00000001", self.SUB, "sub", days=1, views=10 ** 9)]
        self.assertEqual(self.ids(self.rank([feed], ch={self.SUB: 9})), ["live0000001", "live0000002", "new00000001"])

    def test_at_most_three_of_a_channel_first_then_one_in_three(self):
        subs = [self.item("sub%08d" % i, self.SUB, "sub", days=1 + i / 10) for i in range(6)]
        rest = [self.item("rel%08d" % i, "UC%022d" % i, "rel") for i in range(8)]
        out = self.rank([subs, rest])
        # two of them, then one of the rest; past a channel's third upload one of them, then two of the rest
        self.assertEqual("".join("S" if v["src"] == "sub" else "r" for v in out), "SSrSSrSrrSrrrr")
        self.assertEqual(sum(v["src"] == "sub" for v in out), 6)                  # none falls out
        # with a second channel: three of the first and the other's in the first part, the rest after
        subs2 = [self.item("two%08d" % i, self.SUB2, "sub", days=2) for i in range(2)]
        out = self.rank([subs + subs2, rest])
        lane = [v["authorId"] for v in out if v["src"] == "sub"]
        self.assertEqual((lane[:5].count(self.SUB), lane[:5].count(self.SUB2), lane[5:]), (3, 2, [self.SUB] * 3))
        # n doesn't cut them either
        self.assertEqual(sum(v["src"] == "sub" for v in self.rank([subs, rest], n=4)), 6)

    def test_streams_come_first_and_dont_count_against_the_three(self):
        feed = [self.item("live%07d" % i, self.SUB, "sub", live=True, published=0) for i in range(2)]
        feed += [self.item("new%08d" % i, self.SUB, "sub", days=1 + i / 10) for i in range(4)]
        rest = [self.item("rel%08d" % i, "UC%022d" % i, "rel") for i in range(6)]
        out = self.rank([feed, rest])
        self.assertEqual(self.ids(out)[:2], ["live0000000", "live0000001"])
        # both streams and three uploads before the one-in-three part (counted, it would be "LLrUUrUrrUrr")
        self.assertEqual("".join("L" if v.get("live") else "U" if v["src"] == "sub" else "r" for v in out),
                         "LLrUUrUUrrrr")

    def test_tired_only_lowers_what_you_like(self):
        a = self.item("liked000001", self.LIKED, "rel")
        b = self.item("neutral0001", self.MEH, "rel")
        ch = {self.LIKED: 4, self.MEH: 1.5}
        self.assertEqual(self.ids(self.rank([[b, a]], ch=ch)), ["liked000001", "neutral0001"])
        tired = {"ch": {self.LIKED: 20}, "kw": {}}                     # 4 * 0.9 ** 20 = 0.49
        self.assertEqual(self.ids(self.rank([[b, a]], ch=ch, libv=self.view(tired=tired))), ["neutral0001", "liked000001"])
        p = self.item("pasta000001", self.MEH, "rel", tags=["pasta"])
        r = self.item("random00001", self.MEH, "rel", tags=["random"])
        kw = {"pasta": 5, "random": 2}
        self.assertEqual(self.ids(self.rank([[r, p]], kw=kw)), ["pasta000001", "random00001"])
        self.assertEqual(self.ids(self.rank([[r, p]], kw=kw, libv=self.view(tired={"ch": {}, "kw": {"pasta": 30}}))),
                         ["random00001", "pasta000001"])
        # what you don't like stays as it is, and a channel at -3 stays out however tired
        spam = self.item("spam0000001", self.GRUMPY + "x", "rel", title="Spam clip", views=10 ** 9)
        meh = self.item("meh00000001", "UC" + "m" * 22, "rel", views=0)
        gone = self.item("gone0000001", self.MEH, "rel", views=10 ** 9)
        pools, ch, kw = [[spam, meh, gone]], {self.MEH: -3, spam["authorId"]: -2.5}, {"spam": -8}
        tired = {"ch": {self.MEH: 99, spam["authorId"]: 99}, "kw": {"spam": 99}}
        self.assertEqual(self.ids(self.rank(pools, ch=ch, kw=kw, libv=self.view(tired=tired))),
                         self.ids(self.rank(pools, ch=ch, kw=kw)))
        self.assertEqual(self.ids(self.rank(pools, ch=ch, kw=kw)), ["meh00000001", "spam0000001"])

    def test_home_tires_once_a_day_of_what_it_showed(self):
        d = {"ch": {self.LIKED: 2, self.MEH: -1, "UC" + "x" * 22: 3}, "kw": {"pasta": 1, "boring": -1}}
        items = [self.item("a%010d" % i, self.LIKED, "rel", title="Pasta night") for i in range(2)]
        items += [self.item("b0000000001", self.MEH, "rel", title="Boring pasta")]
        items += [self.item("c%010d" % i, "UC%022d" % i, "trend", title="Other") for i in range(21)]
        items += [self.item("x0000000001", "UC" + "x" * 22, "rel", title="Pasta")]          # the 25th: not shown first
        m = {"day": None, "ch": {}, "kw": {}}
        ten = time.mktime((2026, 12, 6, 10, 0, 0, 0, 0, -1))                   # 10:00 here
        ts._home_tire(m, d, items, ten)
        self.assertEqual((m["ch"], m["kw"]), ({self.LIKED: 2}, {"pasta": 3}))      # only what you like, once per video
        ts._home_tire(m, d, items, ten + 3 * 3600)                                 # the same day: nothing more
        self.assertEqual((m["ch"], m["kw"]), ({self.LIKED: 2}, {"pasta": 3}))
        ts._home_tire(m, d, items, time.mktime((2026, 12, 7, 9, 0, 0, 0, 0, -1)))
        self.assertEqual((m["ch"], m["kw"]), ({self.LIKED: 4}, {"pasta": 6}))
        d["ch"][self.LIKED] = -0.5                                                 # no longer liked: forgotten
        ts._home_tire(m, d, items, time.mktime((2026, 12, 8, 9, 0, 0, 0, 0, -1)))
        self.assertEqual((m["ch"], m["kw"]), ({}, {"pasta": 9}))

    def test_items_keep_what_normvideo_reads(self):
        v = {"videoId": "full0000001", "title": "T", "author": "A", "authorId": self.SUB, "lengthSeconds": 600,
             "viewCount": 5, "published": 1, "publishedText": "1 day ago", "viewCountText": "5 views",
             "authorThumbnails": [{"url": "/ggpht/x"}], "authorVerified": True, "description": "d" * 500,
             "is4k": True, "hasCaptions": True, "isNew": True, "premiereTimestamp": 0, "index": 3, "other": 1}
        for src in ("sub", "rel", "chan", "kw", "trend"):
            x = ts._home_item(v, src)
            self.assertEqual(set(x), {"id", "title", "author", "authorId", "len", "views", "published", "src",
                                      "publishedText", "viewCountText", "authorThumbnails", "authorVerified",
                                      "description", "is4k", "hasCaptions", "isNew"}, src)
            self.assertEqual((x["description"], x["is4k"], x["hasCaptions"], x["isNew"]), ("d" * 300, True, True, True))
        # a subscription's premiere: when it starts
        p = ts._home_item({"videoId": "premiere001", "isUpcoming": True, "premiereTimestamp": self.NOW + 3600,
                           "published": self.NOW + 3600}, "sub")
        self.assertEqual((p["upcoming"], p["premiereTimestamp"]), (True, self.NOW + 3600))
        self.assertEqual(ts._home_item({"videoId": "premiere001", "upcoming": True}, "sub")["upcoming"], True)
        self.assertIsNone(ts._home_item({"videoId": "premiere001", "upcoming": True}, "rel"))
        self.assertEqual(self.ids(self.rank([[p]])), ["premiere001"])


class SearchWarm(unittest.TestCase):
    """A search a client asked for warms its first videos; Home's and the Shorts' own searches don't (their videos
    would be kept without ?hl=, which the web app's click never asks for)."""
    def setUp(self):
        self.saved = (ts.eng_api_now, ts.vid_bg, ts.ACCOUNTS, ts.PUBLIC_MODE, ts.VID_PREFETCH)
        self.warmed, self.done = [], threading.Event()
        ts.eng_api_now = lambda path, qs, *a: (200, [{"type": "video", "videoId": "found%06d" % i} for i in range(6)])
        ts.vid_bg = lambda key, d, hl="": self.warmed.append((hl, [v["videoId"] for v in d["recommendedVideos"]])) or self.done.set()
        ts.ACCOUNTS, ts.PUBLIC_MODE = False, False
        ts.VID_PREFETCH = 4                                        # not HT_VID_PREFETCH from here: 0 warms nothing
        ts.api_cache.clear()

    def tearDown(self):
        ts.eng_api_now, ts.vid_bg, ts.ACCOUNTS, ts.PUBLIC_MODE, ts.VID_PREFETCH = self.saved
        ts.api_cache.clear()

    def test_only_a_search_a_client_asked_for(self):
        import urllib.request
        ts._home_search("pasta", "de", "DE")
        ts._sh_search("pasta #shorts", "DE", "kw")
        self.assertFalse(self.done.wait(0.3))
        srv = ts.Server(("127.0.0.1", 0), ts.H)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        try:
            with urllib.request.urlopen("http://127.0.0.1:%d/api/v1/search?q=pasta&hl=de" % srv.server_port, timeout=5) as r:
                self.assertEqual(len(json.loads(r.read())), 6)
        finally:
            srv.shutdown()
            srv.server_close()
            t.join(5)
        self.assertTrue(self.done.wait(2))
        self.assertEqual(self.warmed, [("de", ["found%06d" % i for i in range(4)])])


class HomeEndpoint(unittest.TestCase):
    """#267: GET /yt/home, only with both switches on; a slow pool doesn't hold Home up."""
    SUB = "UC" + "s" * 22
    HELPERS = ("_home_rel", "_home_chan", "_home_search", "_home_trend")

    def setUp(self):
        self.saved = (ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, getattr(ts._req, "user", None), ts.yt_feed["updated"],
                      [getattr(ts, h) for h in self.HELPERS])
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, ts._req.user = False, False, False, None
        ts.yt_feed["updated"] = time.time()                        # no feed refresh from here
        self.calls = []
        found = {"videoId": "search00001", "title": "Pasta", "author": "P", "authorId": "UC" + "p" * 22,
                 "lengthSeconds": 600, "viewCount": 5, "published": 1, "publishedText": "1 day ago",
                 "viewCountText": "5 views", "authorThumbnails": [{"url": "/ggpht/x"}], "authorVerified": True}
        ts._home_rel = lambda vid, hl, region: self.calls.append(("rel", vid)) or []
        ts._home_chan = lambda cid: self.calls.append(("chan", cid)) or []
        ts._home_search = lambda q, hl, region: self.calls.append(("kw", q, region)) or [found]
        ts._home_trend = lambda hl, region: self.calls.append(("trend", region)) or []
        ts.sh_cand.clear()
        ts.home_pub.clear()
        ts.home_pub_fail.clear()
        for f in (ts.SHORTS, ts.YTLIB):
            if os.path.exists(f):
                os.remove(f)
        ts.jsave(ts.YTLIB, {"subs": {self.SUB: {"name": "Sub"}}, "hist": [{"id": "watched0001"}]})
        ts.yt_feed["items"][self.SUB] = [{"id": "sub%08d" % i, "title": "Upload", "author": "Sub", "authorId": self.SUB,
                                          "published": int(time.time()) - i * 1800, "views": 10, "len": 600,
                                          "short": False} for i in range(250)]           # (all of this week)
        ts.rec_set({"home": True})

    def tearDown(self):
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, ts._req.user, ts.yt_feed["updated"], helpers = self.saved
        for h, f in zip(self.HELPERS, helpers):
            setattr(ts, h, f)
        ts.yt_feed["items"].pop(self.SUB, None)
        ts.sh_cand.clear()
        ts.home_pub.clear()
        ts.home_pub_fail.clear()
        for f in (ts.SHORTS, ts.YTLIB):
            if os.path.exists(f):
                os.remove(f)

    def test_only_with_both_switches_on(self):
        ts.rec_set({"home": False})
        self.assertEqual(ts.home_next({}), (409, {"error": "off"}))
        ts.rec_set({"home": True, "learn": False})
        self.assertEqual(ts.home_next({}), (409, {"error": "off"}))
        ts.rec_set({"learn": True})
        code, r = ts.home_next({})
        self.assertEqual((code, r["personal"], r["learned"]), (200, False, {"channels": 0, "keywords": 0}))

    def test_a_slow_pool_doesnt_hold_home_up(self):
        slow = threading.Event()
        ts._home_trend = lambda hl, region: slow.wait(3) and []
        t0 = time.time()
        code, r = ts.home_next({"n": "10"})
        self.assertLess(time.time() - t0, 2.5)
        self.assertEqual(code, 200)
        self.assertTrue(any(v["authorId"] == self.SUB for v in r["items"]))
        slow.set()                                                  # it still fills its cache, for the next time
        for _ in range(100):
            if "htr:US:" in ts.sh_cand:
                break
            time.sleep(0.05)
        self.assertIn("htr:US:", ts.sh_cand)

    def test_device_settings_leave_pools_out(self):
        ts.jsave(ts.SHORTS, dict(ts._sh_load(), ch={"UC" + "l" * 22: 5.0}, kw={"pasta": 3.0}))
        code, r = ts.home_next({})
        self.assertEqual(code, 200)
        self.assertTrue(r["personal"])
        self.assertEqual({c[0] for c in self.calls}, {"rel", "chan", "kw", "trend"})
        self.assertIn(("rel", "watched0001"), self.calls)
        ts.sh_cand.clear()
        ts.home_pub.clear()
        ts.home_pub_fail.clear()
        self.calls.clear()
        ts.home_next({"rel": "0", "trend": "0"})
        self.assertEqual({c[0] for c in self.calls}, {"chan", "kw"})

    def test_parameters_are_checked(self):
        ts.jsave(ts.SHORTS, dict(ts._sh_load(), kw={"pasta": 3.0}))
        # n is for the rest (the week's uploads all come): five of them, and plenty that's popular
        ts.yt_feed["items"][self.SUB] = ts.yt_feed["items"][self.SUB][:5]
        trend = [{"videoId": "trend%06d" % i, "title": "T", "authorId": "UC%022d" % i, "lengthSeconds": 600}
                 for i in range(300)]
        ts._home_trend = lambda hl, region: self.calls.append(("trend", region)) or trend
        code, r = ts.home_next({"n": "1000", "region": "us; x", "hl": "../x"})
        self.assertEqual((code, len(r["items"])), (200, 200))
        self.assertIn(("kw", "pasta", "US"), self.calls)
        self.assertEqual([v["src"] for v in ts.home_next({"n": "0"})[1]["items"]], ["sub"] * 5)     # n=1
        self.assertEqual(len(ts.home_next({"n": "x"})[1]["items"]), 120)

    def test_home_tires_once_a_day_and_forgets_what_a_reset_drops(self):
        ts.jsave(ts.SHORTS, dict(ts._sh_load(), ch={self.SUB: 2.0}))
        self.assertEqual(ts.home_next({})[0], 200)
        m = ts.home_tired[ts.SHORTS]
        n = m["ch"][self.SUB]
        self.assertGreater(n, 0)
        ts.home_next({})                                    # again today: nothing more
        self.assertEqual(m["ch"][self.SUB], n)
        m["day"] = None                                     # (as if it were tomorrow)
        ts.home_next({})
        self.assertGreater(m["ch"][self.SUB], n)
        rank = ts.home_rank                                 # a reset while Home is put together: not counted after
        self.addCleanup(setattr, ts, "home_rank", rank)
        ts.home_rank = lambda *a, **kw: (ts.rec_reset(), rank(*a, **kw))[1]
        self.assertEqual(ts.home_next({})[0], 200)
        self.assertNotIn(ts.SHORTS, ts.home_tired)
        ts.home_rank = rank
        ts.rec_set({"home": False})                         # off: none kept
        self.assertEqual(ts.home_next({})[0], 409)
        self.assertNotIn(ts.SHORTS, ts.home_tired)

    def test_home_remembers_only_so_many_accounts(self):
        keep = ts.HOME_TIRED_KEEP
        self.addCleanup(setattr, ts, "HOME_TIRED_KEEP", keep)
        ts.HOME_TIRED_KEEP = 3
        for i in range(5):
            ts.home_tired["/other/%d" % i] = {"day": None, "ch": {}, "kw": {}}
        self.addCleanup(lambda: [ts.home_tired.pop(k, None) for k in list(ts.home_tired)])
        self.assertEqual(ts.home_next({})[0], 200)
        self.assertEqual(list(ts.home_tired), ["/other/3", "/other/4", ts.SHORTS])   # the oldest went

    def test_items_have_what_the_page_reads(self):
        ts.jsave(ts.SHORTS, dict(ts._sh_load(), kw={"pasta": 3.0}))
        items = ts.home_next({"n": "200"})[1]["items"]
        sub = next(v for v in items if v["src"] == "sub")
        self.assertEqual(set(sub), {"id", "title", "author", "authorId", "len", "views", "published", "src", "why"})
        self.assertEqual((sub["len"], sub["views"], sub["why"]), (600, 10, "sub"))
        found = next(v for v in items if v["src"] == "kw")
        self.assertEqual(found["tags"], ["pasta"])
        self.assertEqual(found["authorThumbnails"], [{"url": "/ggpht/x"}])
        self.assertTrue(found["authorVerified"])
        self.assertEqual((found["publishedText"], found["viewCountText"], found["published"]), ("1 day ago", "5 views", 1))
        self.assertIn(found["why"], ("kw", "new"))

    def wait_idle(self):
        for _ in range(100):
            if not ts.home_busy:
                return
            time.sleep(0.05)
        self.fail("home pools still busy")

    def test_cached_pools_dont_wait_behind_slow_feeds(self):
        liked = ["UC%022d" % i for i in range(4)]
        ts.jsave(ts.SHORTS, dict(ts._sh_load(), ch={c: 5.0 for c in liked}, kw={"pasta": 3.0}))
        slow = threading.Event()
        ts._home_chan = lambda cid: self.calls.append(("chan", cid)) or slow.wait(5) and []
        item = lambda vid, ch, src, tag=None: ts._home_item({"videoId": vid, "title": "x", "authorId": ch,
                                                             "lengthSeconds": 600}, src, tag)
        ts.sh_cand["hkw:US:pasta"] = (time.time(), [item("cachedkw001", "UC" + "k" * 22, "kw", "pasta")])
        ts.sh_cand["htr:US:"] = (time.time(), [item("cachedtr001", "UC" + "t" * 22, "trend")])
        ts.sh_cand["hch:" + liked[0]] = (time.time() - 7200, [item("oldchan0001", liked[0], "chan")])   # expired
        try:
            t0 = time.time()
            code, r = ts.home_next({})
            self.assertLess(time.time() - t0, 2.5)
            self.assertEqual(code, 200)
            ids = {v["id"] for v in r["items"]}
            self.assertLessEqual({"cachedkw001", "cachedtr001", "oldchan0001"}, ids)   # (the old one while it fetches)
            self.assertNotIn("kw", {c[0] for c in self.calls})
            ts.home_next({})                                # a second request doesn't fetch the same feeds again
            self.assertEqual(sorted(c[1] for c in self.calls if c[0] == "chan"), liked)
        finally:
            slow.set()
            self.wait_idle()

    def test_an_engine_error_keeps_what_the_pool_had(self):
        rel, chan, search, trend = self.saved[5]
        old_api = ts.eng_api
        self.addCleanup(setattr, ts, "eng_api", old_api)
        answer = [(502, {"error": "x"})]
        ts.eng_api = lambda path, qs, hl="", gl="": answer[0]
        old = [{"id": "kept0000001", "src": "rel"}]
        for key, f in (("hrel:aaaaaaaaaaa", lambda: rel("aaaaaaaaaaa", "", "US")),
                       ("hkw:US:pasta", lambda: search("pasta", "", "US")), ("htr:US:", lambda: trend("", "US"))):
            ts.sh_cand[key] = (time.time() - 7200, old)
            self.assertEqual(ts._sh_pool(key, 1800, f), old)
            self.assertEqual(ts.sh_cand.pop(key)[1], old)
        answer[0] = (200, [{"videoId": "found000001"}])
        self.assertEqual(search("pasta", "", "US"), [{"videoId": "found000001"}])
        answer[0] = (200, {"recommendedVideos": [{"videoId": "found000002"}]})
        self.assertEqual(rel("aaaaaaaaaaa", "", "US"), [{"videoId": "found000002"}])

    def test_undated_keyword_tracks_get_dates_once_when_on_home(self):
        ts.jsave(ts.SHORTS, dict(ts._sh_load(), kw={"code": 5.0}))
        # 6 undated keyword tracks + 1 dated + 1 skipped (already watched), with n=6 so not all candidates land on Home
        ts.yt_feed["items"][self.SUB] = ts.yt_feed["items"][self.SUB][:2]
        undated = [{"videoId": "undated%04d" % i, "title": "The Code %d" % i, "author": "A",
                    "authorId": "UC%022d" % i, "lengthSeconds": 240, "published": 0, "publishedText": ""}
                   for i in range(6)]
        skipped = {"videoId": "watched0001", "title": "Watched", "author": "A",
                   "authorId": "UC" + "w" * 22, "lengthSeconds": 240, "published": 0, "publishedText": ""}
        ts._home_search = lambda q, hl, region: [skipped] + undated
        lookups = []
        old_api = ts.eng_api
        self.addCleanup(setattr, ts, "eng_api", old_api)

        def fake_api(path, qs, hl="", gl=""):
            if path.startswith("/api/v1/videos/"):
                vid = path.rsplit("/", 1)[-1]
                lookups.append(vid)
                return 200, {"published": 1735226217, "publishedText": "2 years ago"}
            return 404, {}

        ts.eng_api = fake_api
        code, r = ts.home_next({"n": "10"})
        self.assertEqual(code, 200)
        # Never looks up skipped/off-Home videos, and caps at HOME_DATE_LOOKUPS (4) per Home load
        self.assertNotIn("watched0001", lookups)
        self.assertEqual(len(lookups), ts.HOME_DATE_LOOKUPS)
        got = {v["id"]: v for v in r["items"] if v["id"].startswith("undated")}
        self.assertGreaterEqual(len(got), ts.HOME_DATE_LOOKUPS)
        for vid in lookups:
            self.assertEqual(got[vid]["published"], 1735226217)
            self.assertEqual(got[vid]["publishedText"], "2 years ago")

        # Second Home load reuses remembered dates without re-querying those same videos
        remembered = {vid for (vid, _hl), entry in ts.home_pub.items() if entry[1]}
        self.assertEqual(len(remembered), ts.HOME_DATE_LOOKUPS)
        lookups.clear()
        code2, r2 = ts.home_next({"n": "10"})
        self.assertEqual(code2, 200)
        got2 = {v["id"]: v for v in r2["items"] if v["id"].startswith("undated")}
        for vid in remembered:
            self.assertNotIn(vid, lookups)
            if vid in got2:
                self.assertEqual(got2[vid]["published"], 1735226217)

    def test_home_date_cache_errors_language_late_finish_and_lru(self):
        old_api = ts.eng_api
        old_keep = ts.HOME_PUB_KEEP
        self.addCleanup(setattr, ts, "eng_api", old_api)
        self.addCleanup(setattr, ts, "HOME_PUB_KEEP", old_keep)

        # 1. Upstream 502 or empty-metadata 200 is not cached in home_pub; retried after cooldown
        responses = [(502, {}), (200, {"published": 0, "publishedText": "", "title": ""}),
                     (200, {"published": 1700000000, "publishedText": "3 years ago"})]
        calls = []
        ts.eng_api = lambda path, qs, hl="", gl="": (calls.append((path, hl)), responses.pop(0))[1]
        item = lambda vid="late0000001": {"id": vid, "src": "kw", "published": 0, "publishedText": ""}
        a = [item()]
        ts._home_fill_dates(a, "en", "US", timeout=1.0)
        self.assertEqual(a[0]["published"], 0)
        self.assertNotIn(("late0000001", "en"), ts.home_pub)
        ts.home_pub_fail[("late0000001", "en")] = time.time() - ts.HOME_PUB_FAIL_TTL - 1
        a2 = [item()]
        ts._home_fill_dates(a2, "en", "US", timeout=1.0)
        self.assertNotIn(("late0000001", "en"), ts.home_pub)
        ts.home_pub_fail[("late0000001", "en")] = time.time() - ts.HOME_PUB_FAIL_TTL - 1
        b = [item()]
        ts._home_fill_dates(b, "en", "US", timeout=1.0)
        self.assertEqual((b[0]["published"], b[0]["publishedText"]), (1700000000, "3 years ago"))

        # 2. Localized publishedText without timestamp is isolated by language (hl)
        ts.home_pub.clear()
        ts.home_pub_fail.clear()
        calls.clear()
        ts.eng_api = lambda path, qs, hl="", gl="": (calls.append(hl), (200, {
            "published": 0, "publishedText": "2 anni fa" if hl == "it" else "2 years ago"
        }))[1]
        en_item, it_item = [item("txt00000001")], [item("txt00000001")]
        ts._home_fill_dates(en_item, "en", "US", timeout=1.0)
        ts._home_fill_dates(it_item, "it", "US", timeout=1.0)
        self.assertEqual(en_item[0]["publishedText"], "2 years ago")
        self.assertEqual(it_item[0]["publishedText"], "2 anni fa")
        self.assertEqual(calls, ["en", "it"])

        # 3. Lookup finishing after the Home wait budget still populates home_pub
        ts.home_pub.clear()
        gate = threading.Event()
        ts.eng_api = lambda path, qs, hl="", gl="": (gate.wait(2), (200, {"published": 1711111111, "publishedText": "1 year ago"}))[1]
        slow_item = [item("slow0000001")]
        ts._home_fill_dates(slow_item, "en", "US", timeout=0.01)
        self.assertEqual(slow_item[0]["published"], 0)
        gate.set()
        for _ in range(100):
            if ("slow0000001", "en") in ts.home_pub:
                break
            time.sleep(0.02)
        self.assertIn(("slow0000001", "en"), ts.home_pub)
        cached_item = [item("slow0000001")]
        ts._home_fill_dates(cached_item, "en", "US", timeout=0.01)
        self.assertEqual(cached_item[0]["published"], 1711111111)

        # 4. Refreshing an expired entry moves it to the most-recent LRU slot
        ts.home_pub.clear()
        ts.HOME_PUB_KEEP = 2
        ts.home_pub[("lru00000001", "en")] = (0, 100, "old")
        ts.home_pub[("lru00000002", "en")] = (time.time(), 200, "keep")
        ts.eng_api = lambda path, qs, hl="", gl="": (200, {"published": 101, "publishedText": "refreshed"})
        ts._home_fill_dates([item("lru00000001")], "en", "US", timeout=1.0)
        ts._home_fill_dates([item("lru00000003")], "en", "US", timeout=1.0)
        self.assertIn(("lru00000001", "en"), ts.home_pub)
        self.assertNotIn(("lru00000002", "en"), ts.home_pub)
        self.assertIn(("lru00000003", "en"), ts.home_pub)

        # 5. Repeated 503s on first 4 tracks don't starve the 5th track on the next load
        ts.HOME_PUB_KEEP = old_keep
        ts.home_pub.clear()
        ts.home_pub_fail.clear()
        five = [item(f"five000000{i}") for i in range(5)]
        ts.eng_api = lambda path, qs, hl="", gl="": (503, {}) if not path.endswith("4") else (
            200, {"published": 1722222222, "publishedText": "5 months ago"}
        )
        ts._home_fill_dates(five, "en", "US", timeout=1.0)
        self.assertEqual(five[4]["published"], 0)
        self.assertEqual({k[0] for k in ts.home_pub_fail}, {f"five000000{i}" for i in range(4)})
        ts._home_fill_dates(five, "en", "US", timeout=1.0)
        self.assertEqual((five[4]["published"], five[4]["publishedText"]), (1722222222, "5 months ago"))


class RecHttp(unittest.TestCase):
    """#267 over real HTTP: each route reaches its own function (not ytlib_post), a page's sendBeacon too."""
    CAT = "UC" + "c" * 22

    def setUp(self):
        self.saved = (ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, getattr(ts._req, "user", None), ts.ytlib_post)
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, ts._req.user = False, False, False, None
        for f in (ts.SHORTS, ts.YTLIB):
            if os.path.exists(f):
                os.remove(f)
        self.posted, real = [], ts.ytlib_post
        ts.ytlib_post = lambda path, b: self.posted.append(path) or real(path, b)
        srv = ts.Server(("127.0.0.1", 0), ts.H)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        self.port = srv.server_port

        def stop():
            srv.shutdown()
            srv.server_close()
            t.join(5)
        self.addCleanup(stop)

    def tearDown(self):
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, ts._req.user, ts.ytlib_post = self.saved
        for f in (ts.SHORTS, ts.YTLIB):
            if os.path.exists(f):
                os.remove(f)

    def http(self, method, path, body=None, headers=None):
        import http.client
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        h = {"Content-Type": "application/json"} if body is not None else {}
        h.update(headers or {})
        conn.request(method, path, None if body is None else json.dumps(body), h)
        r = conn.getresponse()
        data = r.read()
        conn.close()
        return r.status, json.loads(data or b"{}")

    def test_the_routes(self):
        off = {"learn": True, "home": False, "learned": {"channels": 0, "keywords": 0}}
        self.assertEqual(self.http("GET", "/api/p/yt/rec"), (200, off))
        self.assertEqual(self.http("GET", "/api/p/yt/home"), (409, {"error": "off"}))
        self.assertEqual(self.http("POST", "/api/p/yt/rec", {"home": True}), (200, dict(off, home=True)))
        self.assertEqual(self.http("POST", "/api/p/yt/rec", {"home": "on"}), (400, {"error": "bad value"}))
        self.assertTrue(ts._sh_load()["home"])
        # what a page sends with navigator.sendBeacon: a JSON Blob from its own origin
        beacon = {"Origin": "http://127.0.0.1:%d" % self.port, "Sec-Fetch-Site": "same-origin",
                  "Sec-Fetch-Mode": "no-cors", "Sec-Fetch-Dest": "empty"}
        ev = {"kind": "long", "id": "lllllllllll", "ev": "b:1", "authorId": self.CAT, "author": "Cat",
              "title": "Cooking pasta", "watched": 590, "len": 600}
        self.assertEqual(self.http("POST", "/api/p/yt/rec/sig", ev, beacon),
                         (200, {"ok": True, "applied": 1, "dup": 0, "skipped": 0}))
        self.assertEqual(self.http("POST", "/api/p/yt/rec/sig", ev, beacon)[1]["dup"], 1)
        self.assertEqual(ts._sh_load()["ch"], {self.CAT: 1.0})
        # another site's page can't send one
        self.assertEqual(self.http("POST", "/api/p/yt/rec/sig", dict(ev, ev="b:2"),
                                   {"Origin": "https://evil.example", "Sec-Fetch-Site": "cross-site"})[0], 403)
        self.assertEqual(self.http("GET", "/api/p/yt/rec")[1]["learned"], {"channels": 1, "keywords": 2})
        self.assertEqual(self.http("POST", "/api/p/yt/rec/reset", {}), (200, {"ok": True}))
        d = ts._sh_load()
        self.assertEqual((d["ch"], d["home"]), ({}, True))
        self.assertEqual(self.posted, [])
        # (a library call still goes there)
        self.assertEqual(self.http("POST", "/api/p/yt/pos", {"id": "lllllllllll", "t": 5, "len": 600})[0], 200)
        self.assertEqual(self.posted, ["/api/p/yt/pos"])

    def test_merge(self):
        dog = "UC" + "d" * 22
        b = {"ch": {self.CAT: 4.0, dog: -2.0}, "kw": {"pasta": 3.0}, "names": {self.CAT: "Cat", dog: "Dog"}}
        self.assertEqual(self.http("POST", "/api/p/yt/rec/merge", b), (409, {"error": "off"}))
        self.assertEqual(self.http("POST", "/api/p/yt/rec", {"home": True})[0], 200)
        self.assertEqual(self.http("POST", "/api/p/yt/rec/merge", b),
                         (200, {"ok": True, "added": {"channels": 2, "keywords": 1}}))
        self.assertEqual(self.http("POST", "/api/p/yt/rec/merge", b),
                         (200, {"ok": True, "added": {"channels": 0, "keywords": 0}}))
        d = ts._sh_load()
        self.assertEqual((d["ch"], d["kw"], d["names"]), ({self.CAT: 2.0, dog: -1.0}, {"pasta": 1.5},
                                                           {self.CAT: "Cat", dog: "Dog"}))
        self.assertEqual(self.http("POST", "/api/p/yt/rec/merge", {"ch": {"nope": 1}}), (400, {"error": "bad ch"}))
        self.assertEqual(self.http("GET", "/api/p/yt/rec")[1]["learned"], {"channels": 1, "keywords": 1})
        self.assertEqual(self.posted, [])

    def test_hide(self):
        # #622: "Not interested" reaches the library (no route before it ends in /hide), "on" left out adds
        self.assertEqual(self.http("POST", "/api/p/yt/hide", {"id": "aaaaaaaaaaa"}), (200, {"ok": True, "hidden": 1}))
        self.assertEqual(self.http("POST", "/api/p/yt/hide", {"ids": "aaaaaaaaaaa", "on": False}), (200, {"ok": True, "hidden": 1}))
        self.assertEqual(self.http("POST", "/api/p/yt/hide", {"id": "nope"}), (400, {"error": "bad video"}))
        self.assertEqual(self.http("GET", "/api/p/yt/lib")[1]["hidden"], ["aaaaaaaaaaa"])
        self.assertEqual(self.posted, ["/api/p/yt/hide"] * 3)
        # a batch longer than the list keeps its first 5,000
        many = ["v%010d" % i for i in range(ts.HIDDEN_MAX + 10)]
        self.assertEqual(self.http("POST", "/api/p/yt/hide", {"ids": many})[1]["hidden"], ts.HIDDEN_MAX)
        self.assertNotIn("v0000005000", self.http("GET", "/api/p/yt/lib")[1]["hidden"])
        # a guest is asked to sign in, as for /block
        ts.ACCOUNTS, ts.GUESTS = True, True
        self.assertEqual(self.http("POST", "/api/p/yt/hide", {"id": "bbbbbbbbbbb"})[0], 401)
        self.assertEqual(self.http("POST", "/api/p/yt/block", {"id": self.CAT})[0], 401)
        self.assertEqual(len(self.posted), 4)


class RecMerge(unittest.TestCase):
    """#267: an app's own scores come into the account's profile once it syncs; the server's profile wins."""
    CAT, DOG, OWL = "UC" + "c" * 22, "UC" + "d" * 22, "UC" + "o" * 22

    def setUp(self):
        self.saved = (ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, getattr(ts._req, "user", None))
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, ts._req.user = False, False, False, None
        if os.path.exists(ts.SHORTS):
            os.remove(ts.SHORTS)

    def tearDown(self):
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, ts._req.user = self.saved
        if os.path.exists(ts.SHORTS):
            os.remove(ts.SHORTS)

    def profile(self, home=True, learn=True, **kw):
        d = {"ch": {}, "kw": {}, "names": {}, "seen": {}, "seeds": [], "decayed": time.time(), "learn": learn,
             "home": home}
        d.update(kw)
        ts.jsave(ts.SHORTS, d)

    def test_only_what_the_server_lacks_comes_in_at_half(self):
        self.profile(ch={self.CAT: 1.0}, kw={"pasta": -0.5}, names={self.CAT: "Cat"})
        code, r = ts.rec_merge({"ch": {self.CAT: 9.0, self.DOG: 3.0}, "kw": {"pasta": 8.0, "cake": -4.0},
                                "names": {self.CAT: "Other cat", self.DOG: "Dog", self.OWL: "Owl"}})
        self.assertEqual((code, r), (200, {"ok": True, "added": {"channels": 1, "keywords": 1}}))
        d = ts._sh_load()
        self.assertEqual(d["ch"], {self.CAT: 1.0, self.DOG: 1.5})          # the server's own score stays
        self.assertEqual(d["kw"], {"pasta": -0.5, "cake": -2.0})
        self.assertEqual(d["names"], {self.CAT: "Cat", self.DOG: "Dog"})    # no name for a channel it doesn't have
        self.assertEqual((d["learn"], d["home"]), (True, True))

    def test_into_an_empty_profile_and_clamped(self):
        self.profile()
        code, r = ts.rec_merge({"ch": {self.CAT: 1e9, self.DOG: -30}, "kw": {"x": 25.5}})
        self.assertEqual(r["added"], {"channels": 2, "keywords": 1})
        d = ts._sh_load()
        self.assertEqual(d["ch"], {self.CAT: ts.SH_CAP, self.DOG: -ts.SH_CAP})
        self.assertEqual(d["kw"], {"x": ts.SH_CAP})
        self.assertEqual(ts.rec_merge({}), (200, {"ok": True, "added": {"channels": 0, "keywords": 0}}))

    def test_the_same_again_adds_nothing(self):
        self.profile(ch={self.CAT: 2.0})
        b = {"ch": {self.DOG: 2.0}, "kw": {"cake": 1.0}, "names": {self.DOG: "Dog"}}
        self.assertEqual(ts.rec_merge(b)[1]["added"], {"channels": 1, "keywords": 1})
        before = ts.jload(ts.SHORTS, {})
        self.assertEqual(ts.rec_merge(b)[1]["added"], {"channels": 0, "keywords": 0})
        self.assertEqual(ts.jload(ts.SHORTS, {}), before)

    def test_the_profiles_limits_keep_the_strongest(self):
        chans = ["UC" + "%022d" % i for i in range(300)]
        self.profile(ch={c: 1.0 + i / 1000 for i, c in enumerate(chans)}, kw={"w%d" % i: 1.0 for i in range(500)},
                     names={chans[0]: "First"})
        strong, weak = "UC" + "s" * 22, "UC" + "w" * 22
        b = {"ch": {strong: 8.0, weak: 0.4}, "kw": {"big": -6.0, "small": 0.2}, "names": {strong: "Strong", weak: "Weak"}}
        self.assertEqual(ts.rec_merge(b)[1]["added"], {"channels": 1, "keywords": 1})
        d = ts._sh_load()
        self.assertEqual((len(d["ch"]), len(d["kw"])), (300, 500))
        self.assertEqual(d["ch"][strong], 4.0)
        self.assertNotIn(weak, d["ch"])
        self.assertNotIn(chans[0], d["ch"])                                 # the server's weakest made room
        self.assertEqual(d["names"], {strong: "Strong"})
        self.assertEqual(d["kw"]["big"], -3.0)
        self.assertNotIn("small", d["kw"])
        before = ts.jload(ts.SHORTS, {})                                    # what was cut doesn't come back either
        self.assertEqual(ts.rec_merge(b)[1]["added"], {"channels": 0, "keywords": 0})
        self.assertEqual(ts.jload(ts.SHORTS, {}), before)

    def test_a_full_table_keeps_the_servers_key_the_device_sent_too(self):
        kws = dict({"w%d" % i: 3.0 for i in range(498)}, k=0.1, j=0.2)
        self.profile(kw=kws)
        b = {"kw": {"m": 8.0, "k": 4.0}}
        self.assertEqual(ts.rec_merge(b)[1]["added"], {"channels": 0, "keywords": 1})
        d = ts._sh_load()
        self.assertEqual((len(d["kw"]), d["kw"]["m"], d["kw"]["k"]), (500, 4.0, 0.1))   # the server's k stays
        self.assertNotIn("j", d["kw"])
        before = ts.jload(ts.SHORTS, {})
        self.assertEqual(ts.rec_merge(b)[1]["added"], {"channels": 0, "keywords": 0})
        self.assertEqual(ts.jload(ts.SHORTS, {}), before)

    def test_bad_input(self):
        self.profile()
        many = {"UC" + "%022d" % i: 1.0 for i in range(301)}
        for b, err in (([], "bad body"), ({"ch": many}, "bad ch"), ({"kw": {"w%d" % i: 1 for i in range(501)}}, "bad kw"),
                       ({"names": {k: "x" for k in many}}, "bad names"), ({"ch": {self.CAT: "1"}}, "bad ch"),
                       ({"ch": {self.CAT: True}}, "bad ch"), ({"ch": {self.CAT: float("nan")}}, "bad ch"),
                       ({"kw": {"x": float("inf")}}, "bad kw"), ({"ch": {self.CAT: 10 ** 400}}, "bad ch"),
                       ({"kw": {"x": -10 ** 400}}, "bad kw"), ({"ch": {"UCshort": 1}}, "bad ch"),
                       ({"kw": {"": 1}}, "bad kw"), ({"kw": {"x" * 61: 1}}, "bad kw"), ({"ch": [self.CAT]}, "bad ch"),
                       ({"names": {self.CAT: 5}}, "bad names"), ({"names": {"cat": "Cat"}}, "bad names")):
            self.assertEqual(ts.rec_merge(b), (400, {"error": err}), b if len(str(b)) < 200 else err)
        self.assertEqual(ts._sh_load()["ch"], {})
        self.assertEqual(ts.rec_merge({"names": {self.CAT: "x" * 300}, "ch": {self.CAT: 1}})[0], 200)
        self.assertEqual(ts._sh_load()["names"][self.CAT], "x" * 100)

    def test_off_and_not_here(self):
        b = {"ch": {self.CAT: 2.0}}
        for learn, home in ((True, False), (False, True), (False, False)):
            self.profile(learn=learn, home=home)
            self.assertEqual(ts.rec_merge(b), (409, {"error": "off"}))
            self.assertEqual(ts._sh_load()["ch"], {})
        self.profile()
        ts.PUBLIC_MODE = True
        self.assertEqual(ts.rec_merge(b), (403, {"error": "Not available here"}))
        ts.PUBLIC_MODE, ts.ACCOUNTS, ts.GUESTS = False, True, True           # a guest on a server with accounts
        self.assertEqual(ts.rec_merge(b), (403, {"error": "Not available here"}))
        ts.ACCOUNTS, ts.GUESTS = False, False
        self.assertEqual(ts._sh_load()["ch"], {})


class ImportExport(unittest.TestCase):
    A, B = "UC" + "a" * 22, "UC" + "b" * 22

    def setUp(self):
        for f in (ts.YTLIB, ts.SHORTS):
            if os.path.exists(f):
                os.remove(f)
        self.addCleanup(setattr, ts, "_yt_import_fill", ts._yt_import_fill)
        ts._yt_import_fill = lambda *a: None          # no network in tests

    def parse(self, text, name=""):
        return ts.ytlib_parse_import(text, name)

    def test_takeout_csv(self):
        p = self.parse("﻿Channel Id,Channel Url,Channel Title\n"
                       f"{self.A},http://www.youtube.com/channel/{self.A},Cat Channel\n"
                       f"{self.B},http://www.youtube.com/channel/{self.B},\"Dogs, Inc\"\n")
        self.assertEqual(p["format"], "csv")
        self.assertEqual(p["subs"][self.A]["name"], "Cat Channel")
        self.assertEqual(p["subs"][self.B]["name"], "Dogs, Inc")

    def test_invidious_export(self):
        import json
        p = self.parse(json.dumps({"subscriptions": [self.A, self.B], "watch_history": ["jNQXAC9IVRw"],
                                   "playlists": [{"title": "Mix", "videos": ["jNQXAC9IVRw", "bad"]}]}))
        self.assertEqual(p["format"], "invidious")
        self.assertEqual(set(p["subs"]), {self.A, self.B})
        self.assertEqual([h["id"] for h in p["hist"]], ["jNQXAC9IVRw"])
        self.assertEqual([x["id"] for x in p["playlists"][0]["items"]], ["jNQXAC9IVRw"])

    def test_newpipe(self):
        import json
        p = self.parse(json.dumps({"app_version": "0.27", "subscriptions": [
            {"service_id": 0, "url": f"https://www.youtube.com/channel/{self.A}", "name": "Cat Channel"},
            {"service_id": 1, "url": "https://soundcloud.com/x", "name": "Not YouTube"}]}))
        self.assertEqual(p["format"], "newpipe")
        self.assertEqual(p["subs"], {self.A: {"name": "Cat Channel", "thumb": ""}})

    def test_freetube_profiles(self):
        import json
        lines = [json.dumps({"name": "All Channels", "subscriptions": [{"id": self.A, "name": "Cat", "thumbnail": "t"}]}),
                 json.dumps({"name": "Music", "subscriptions": [{"id": self.B, "name": "Dog", "thumbnail": ""}]})]
        p = self.parse("\n".join(lines))
        self.assertEqual(p["format"], "freetube")
        self.assertEqual(set(p["subs"]), {self.A, self.B})

    def test_freetube_playlists(self):
        import json
        v = {"videoId": "dQw4w9WgXcQ", "title": "Never", "author": "Rick", "authorId": self.A,
             "lengthSeconds": 213, "timeAdded": 1700000000000, "published": 1256000000000}
        lines = [json.dumps({"playlistName": "Favorites", "videos": [v], "_id": "f"}),
                 json.dumps({"playlistName": "Empty", "videos": [], "_id": "e"}),
                 json.dumps({"$deleted": True, "_id": "x"})]
        p = self.parse("\n".join(lines) + "\n")
        self.assertEqual(p["format"], "freetube")
        self.assertEqual([pl["title"] for pl in p["playlists"]], ["Favorites", "Empty"])
        it = p["playlists"][0]["items"][0]
        self.assertEqual((it["id"], it["at"], it["published"], it["authorId"]), ("dQw4w9WgXcQ", 1700000000, 1256000000, self.A))
        # one playlist alone is one line without a newline; before 0.20 the file was a JSON array
        self.assertEqual(self.parse(lines[0])["playlists"][0]["title"], "Favorites")
        self.assertEqual(self.parse("[" + lines[0] + "]")["playlists"][0]["title"], "Favorites")

    def test_freetube_history(self):
        import json
        lines = [json.dumps({"videoId": "dQw4w9WgXcQ", "title": "Never", "timeWatched": 1700000000000, "_id": "a"}),
                 json.dumps({"videoId": "9bZkp7q19f0", "title": "Gangnam", "timeWatched": 1700000500000, "_id": "b"})]
        p = self.parse("\n".join(lines))
        self.assertEqual(p["format"], "freetube")
        self.assertEqual([h["id"] for h in p["hist"]], ["9bZkp7q19f0", "dQw4w9WgXcQ"])
        self.assertEqual(p["hist"][0]["at"], 1700000500)

    def test_takeout_history_html(self):
        cell = ('<div class="content-cell mdl-cell mdl-cell--6-col mdl-typography--body-1">Watched'
                '<a href="https://www.youtube.com/watch?v={v}">{t}</a><br>{c}2024. 1. 2.<br></div>')
        ch = f'<a href="https://www.youtube.com/channel/{self.A}">Rick &amp; Co</a><br>'
        p = self.parse("<html><body>" + cell.format(v="dQw4w9WgXcQ", t="Never &amp; Gonna", c=ch)
                       + cell.format(v="9bZkp7q19f0", t="Gangnam", c="") + "</body></html>")
        self.assertEqual(p["format"], "takeout-history")
        self.assertEqual([(h["id"], h["title"], h["author"]) for h in p["hist"]],
                         [("dQw4w9WgXcQ", "Never & Gonna", "Rick & Co"), ("9bZkp7q19f0", "Gangnam", "")])
        self.assertGreater(p["hist"][0]["at"], p["hist"][1]["at"])

    def test_takeout_playlists(self):
        new = "Video ID,Playlist Video Creation Timestamp\ndQw4w9WgXcQ,2024-01-02T03:04:05+00:00\n"
        p = self.parse(new, "Cats-videos.csv")
        self.assertEqual(p["format"], "takeout-playlist")
        self.assertEqual(p["playlists"][0]["title"], "Cats")
        self.assertEqual(p["playlists"][0]["items"][0]["at"], 1704164645)
        self.assertEqual(len(self.parse(new, "좋아요 표시한 동영상-동영상.csv")["likes"]), 1)
        self.assertEqual(len(self.parse(new, "Watch later-videos.csv")["wl"]), 1)
        # an Italian account's Takeout: Italian columns, " - video" in the file name, "Watch later" left in English
        it = "ID video,Timestamp della creazione del video della playlist\ndQw4w9WgXcQ,2024-01-02T03:04:05+00:00\n"
        self.assertEqual(len(self.parse(it, "Watch later - video.csv")["wl"]), 1)
        # an Arabic account's Takeout: "videos" comes before the name
        self.assertEqual(len(self.parse(new, "فيديوهات Watch later.csv")["wl"]), 1)
        self.assertEqual(self.parse(new, "فيديوهات Cats.csv")["playlists"][0]["title"], "Cats")
        self.assertEqual(self.parse(new, "فيديوهات Cats-videos.csv")["playlists"][0]["title"], "فيديوهات Cats")
        self.assertEqual(len(self.parse(new, "فيديوهات Watch later-videos.csv")["wl"]), 0)
        self.assertEqual(self.parse(it, "Big nomi - video.csv")["playlists"][0]["title"], "Big nomi")
        self.assertEqual(self.parse(it, "Live - Roma.csv")["playlists"][0]["title"], "Live - Roma")
        old = ("Playlist Id,Channel Id,Time Created,Time Updated,Title,Description,Visibility\n"
               f"PLabc,{self.A},2020-01-01 00:00:00 UTC,2020-01-01 00:00:00 UTC,Road trip,,Private\n\n"
               "Video Id,Time Added\ndQw4w9WgXcQ,2020-07-15 12:34:56 UTC\n")
        p = self.parse(old, "whatever.csv")
        self.assertEqual(p["format"], "takeout-playlist")
        self.assertEqual(p["playlists"][0]["title"], "Road trip")
        self.assertEqual(p["playlists"][0]["items"][0]["at"], 1594816496)

    def test_video_link_list(self):
        # #482: a .txt of links, one per line, is a playlist named after the file, in the file's order
        links = ["https://www.youtube.com/watch?v=dQw4w9WgXcQ", "youtube.com/watch?v=9bZkp7q19f0&t=42s",
                 "http://m.youtube.com/watch?feature=share&v=jNQXAC9IVRw#x", "https://music.youtube.com/watch?v=kJQP7kiw5Fk&list=RDx",
                 "https://youtu.be/OPf0YbXqDm0?si=abc", "www.youtube.com/shorts/aqz-KE-bpKQ", "https://youtube.com/live/YbJOTdZBX1g?feature=share",
                 "https://www.youtube.com/embed/fJ9rUzIMcZQ", "https://www.youtube.com/watch?v=dQw4w9WgXcQ"]
        ids = ["dQw4w9WgXcQ", "9bZkp7q19f0", "jNQXAC9IVRw", "kJQP7kiw5Fk", "OPf0YbXqDm0", "aqz-KE-bpKQ", "YbJOTdZBX1g",
               "fJ9rUzIMcZQ"]
        p = self.parse("\n".join(links) + "\n", "My Mix.txt")
        self.assertEqual(p["format"], "video-list")
        self.assertEqual([pl["title"] for pl in p["playlists"]], ["My Mix"])
        self.assertEqual([x["id"] for x in p["playlists"][0]["items"]], ids)     # a video twice is there once, first place
        self.assertEqual(p["playlists"][0]["items"][0]["title"], "")              # titles come after the import
        self.assertEqual((p["subs"], p["hist"], p["wl"], p["likes"]), ({}, [], [], []))
        # Windows line ends, a BOM, empty lines and yt-dlp's comment lines
        p = self.parse("﻿# from yt-dlp\r\n; old\r\n] skip\r\n\r\n  https://youtu.be/dQw4w9WgXcQ  \r\nhttps://youtu.be/9bZkp7q19f0\r\n",
                       "C:\\Users\\me\\Road trip.list.txt")
        self.assertEqual(p["playlists"][0]["title"], "Road trip.list")
        self.assertEqual([x["id"] for x in p["playlists"][0]["items"]], ["dQw4w9WgXcQ", "9bZkp7q19f0"])
        p = self.parse("https://youtu.be/dQw4w9WgXcQ\rhttps://youtu.be/9bZkp7q19f0\r", "Old Mac.txt")    # old Mac line ends
        self.assertEqual([x["id"] for x in p["playlists"][0]["items"]], ["dQw4w9WgXcQ", "9bZkp7q19f0"])
        one = "https://youtu.be/dQw4w9WgXcQ"
        self.assertEqual(self.parse(one)["playlists"][0]["title"], "Imported")
        # the file's name says liked videos or Watch later, as in the apps
        # the whole name before a Takeout suffix comes off, "-" and "_" as spaces on both sides: German
        # liked videos are "Mag ich-Videos", which isn't "Mag ich" with the "-videos" suffix
        for name in ("Liked videos.txt", "my_likes.txt", "liked.txt", "좋아요 표시한 동영상.txt", "Mag ich-Videos.txt",
                     "Mag ich-Videos-videos.txt", "mag_ich_videos.txt", "Liked videos-videos.txt", "高く評価した動画-動画.txt"):
            p = self.parse(one, name)
            self.assertEqual((len(p["likes"]), p["wl"], p["playlists"]), (1, [], []), name)
        for name in ("Watch later.txt", "watch-later.txt", "Watch later-videos.txt", "Später ansehen.txt",
                     "Später ansehen-videos.txt", "später_ansehen.txt", "나중에 볼 동영상-동영상.txt"):
            p = self.parse(one, name)
            self.assertEqual((len(p["wl"]), p["likes"], p["playlists"]), (1, [], []), name)
        for name, title in (("Cats-videos.txt", "Cats"), ("Unlikely.txt", "Unlikely"), ("Mag ich.txt", "Mag ich"),
                            ("Katzen-Videos.txt", "Katzen"), ("Later.txt", "Later")):
            p = self.parse(one, name)
            self.assertEqual(([pl["title"] for pl in p["playlists"]], p["likes"], p["wl"]), ([title], [], []), name)
        # a channel ID in a link's extras doesn't make it a subscription
        p = self.parse(f"https://www.youtube.com/watch?v=dQw4w9WgXcQ&ch={self.A}\nhttps://youtu.be/9bZkp7q19f0\n")
        self.assertEqual((p["format"], p["subs"], len(p["playlists"][0]["items"])), ("video-list", {}, 2))
        # a comment line is left out, even one holding a Takeout watch-history cell
        cell = ('# <div class="content-cell mdl-cell body-1">Watched <a href="https://www.youtube.com/watch?v=9bZkp7q19f0">x</a></div>')
        p = self.parse(f"{cell}\n{one}\n", "Mix.txt")
        self.assertEqual((p["format"], p["hist"], [x["id"] for x in p["playlists"][0]["items"]]), ("video-list", [], ["dQw4w9WgXcQ"]))
        p = self.parse(f'# <outline text="x" xmlUrl="https://www.youtube.com/feeds/videos.xml?channel_id={self.A}"/>\n{one}\n', "Mix.txt")
        self.assertEqual((p["format"], p["subs"]), ("video-list", {}))
        many = [f"https://youtu.be/{i:011d}" for i in range(5001)]
        self.assertEqual(len(self.parse("\n".join([one] * 3000 + many))["playlists"][0]["items"]), 5000)   # 5,000 videos, not lines

    def test_not_a_video_link_list(self):
        one = "https://youtu.be/dQw4w9WgXcQ"
        # any line that isn't a link (a header, a title, another site, a too-long ID) leaves the file as before
        for text in (f"url\n{one}", f"{one}\nNever gonna give you up", f"{one} Never gonna", f"{one}\nhttps://vimeo.com/76979871",
                     "https://youtu.be/dQw4w9WgXcQx", "https://www.youtube.com/watch?x=dQw4w9WgXcQ", "# only a comment\n",
                     # what the apps don't take either: "?" after a watch link's ID, "&" after the others', a "v=" in the
                     # fragment, a non-ASCII ID, and line breaks other than \n and \r
                     "https://www.youtube.com/watch?v=dQw4w9WgXcQ?t=1", "https://youtu.be/dQw4w9WgXcQ&t=30",
                     "https://www.youtube.com/shorts/dQw4w9WgXcQ&feature=share", "https://www.youtube.com/watch?a#b&v=dQw4w9WgXcQ",
                     "https://youtu.be/ääääääääääá", f"{one}\u2028{one}", f"{one}\v{one}",
                     "https://www.youtube.com/embed/videoseries?list=PLabc"):      # a playlist's embed, not a video
            self.assertIsNone(self.parse(text, "My Mix.txt")["format"], text)
            self.assertEqual(ts.ytlib_import({"text": text, "name": "My Mix.txt"})[0], 400)
        # channel links stay subscriptions
        p = self.parse(f"https://www.youtube.com/channel/{self.A}\nhttps://www.youtube.com/channel/{self.B}\n", "subs.txt")
        self.assertEqual((p["format"], set(p["subs"]), p["playlists"]), ("csv", {self.A, self.B}, []))
        # a Takeout playlist (video ID and date) stays one
        p = self.parse("Video ID,Playlist Video Creation Timestamp\ndQw4w9WgXcQ,2024-01-02T03:04:05+00:00\n", "Cats-videos.csv")
        self.assertEqual(p["format"], "takeout-playlist")

    def test_the_same_backup_twice_adds_no_playlist(self):
        # compared as kept: no title is "Imported", more than 5,000 videos are cut; the same one twice in a file is one
        big = [{"id": f"{i:011d}"} for i in range(5001)]
        backup = {"format": "tubehaus-backup", "playlists": {
            "HP" + "0" * 16: {"title": "", "items": [{"id": "dQw4w9WgXcQ"}]},
            "HP" + "1" * 16: {"title": "Big", "items": big},
            "HP" + "2" * 16: {"title": "Twice", "items": [{"id": "9bZkp7q19f0"}]},
            "HP" + "3" * 16: {"title": "Twice", "items": [{"id": "9bZkp7q19f0"}]}}}
        self.assertEqual(ts.ytlib_import({"text": json.dumps(backup)})[1]["playlists"], 3)
        self.assertEqual(ts.ytlib_import({"text": json.dumps(backup)})[1]["playlists"], 0)
        pls = ts._yt_load()["playlists"].values()
        self.assertEqual(sorted((pl["title"], len(pl["items"])) for pl in pls), [("Big", 5000), ("Imported", 1), ("Twice", 1)])

    def test_import_merges_same_name_and_drops_repeats(self):
        # #499: the same link twice is one video; #497: the next export of "Mix" adds to "Mix" instead of a second one
        one = {"format": "tubehaus-backup", "playlists": {"HP" + "4" * 16: {"title": "Mix", "items": [
            {"id": "dQw4w9WgXcQ"}, {"id": "9bZkp7q19f0"}, {"id": "dQw4w9WgXcQ"}]}}}
        self.assertEqual(ts.ytlib_import({"text": json.dumps(one)})[1]["playlists"], 1)
        two = {"format": "tubehaus-backup", "playlists": {"HP" + "5" * 16: {"title": "Mix", "items": [
            {"id": "9bZkp7q19f0"}, {"id": "kJQP7kiw5Fk"}]}}}
        r = ts.ytlib_import({"text": json.dumps(two)})[1]
        self.assertEqual((r["playlists"], r.get("merged")), (0, 1))
        pls = list(ts._yt_load()["playlists"].values())
        self.assertEqual([[x["id"] for x in pl["items"]] for pl in pls], [["dQw4w9WgXcQ", "9bZkp7q19f0", "kJQP7kiw5Fk"]])

    def test_import_video_link_list(self):
        text = "https://youtu.be/dQw4w9WgXcQ\nhttps://youtu.be/9bZkp7q19f0\n"
        code, n = ts.ytlib_import({"text": text, "name": "My Mix.txt"})
        self.assertEqual((code, n["format"], n["playlists"], n["hist"], n["subs"], n["videos"]), (200, "video-list", 1, 0, 0, 2))
        pls = list(ts._yt_load()["playlists"].values())
        self.assertEqual([(pl["title"], [x["id"] for x in pl["items"]]) for pl in pls], [("My Mix", ["dQw4w9WgXcQ", "9bZkp7q19f0"])])
        self.assertEqual((n["wl"], n["likes"]), (0, 0))
        code, n = ts.ytlib_import({"text": text, "name": "Watch later.txt"})
        self.assertEqual((code, n["wl"], n["likes"], n["playlists"]), (200, 2, 0, 0))
        self.assertEqual([x["id"] for x in ts.ytlib_get()["wl"]], ["dQw4w9WgXcQ", "9bZkp7q19f0"])
        # only the videos that are new count: the same file again adds none, one more link adds one
        self.assertEqual(ts.ytlib_import({"text": text, "name": "Watch later.txt"})[1]["wl"], 0)
        self.assertEqual(ts.ytlib_import({"text": text + "https://youtu.be/jNQXAC9IVRw\n", "name": "Watch later.txt"})[1]["wl"], 1)
        code, n = ts.ytlib_import({"text": text, "name": "Mag ich-Videos.txt"})
        self.assertEqual((code, n["likes"], n["wl"], n["playlists"]), (200, 2, 0, 0))
        self.assertEqual([x["id"] for x in ts.ytlib_get()["likes"]], ["dQw4w9WgXcQ", "9bZkp7q19f0"])
        self.assertEqual(ts.ytlib_import({"text": text, "name": "Mag ich-Videos.txt"})[1]["likes"], 0)

    def test_import_counts_only_the_wl_and_likes_that_fit(self):
        d = ts._yt_load()
        d["wl"] = [ts._yt_meta({"id": f"w{i:010d}"}) for i in range(4999)]
        ts.jsave(ts._ytlib_file(), d)
        text = "https://youtu.be/dQw4w9WgXcQ\nhttps://youtu.be/9bZkp7q19f0\n"
        code, n = ts.ytlib_import({"text": text, "name": "Watch later.txt"})
        self.assertEqual((code, n["wl"], len(ts._yt_load()["wl"])), (200, 1, 5000))     # Watch later keeps 5,000

    def test_import_fills_titles_in_the_files_order(self):
        import threading
        asked, done = [], threading.Event()
        ts._yt_import_fill = lambda new_subs, ids, owner=None, key=None: (asked.append(ids), done.set())
        ids = [f"v{i:010d}" for i in range(600)]
        code, n = ts.ytlib_import({"text": "\n".join(f"https://youtu.be/{v}" for v in ids), "name": "Long.txt"})
        self.assertTrue(done.wait(5))
        self.assertEqual((code, n["videos"], asked), (200, 600, [ids[:500]]))    # the first 500 get titles

    def test_import_deduplicates_rewatched_history_keeping_newest(self):
        import json
        takeout = json.dumps([
            {"header": "YouTube", "title": "Watched Me at the zoo",
             "titleUrl": "https://www.youtube.com/watch?v=jNQXAC9IVRw",
             "time": "2025-06-01T12:00:00.000Z"},
            {"header": "YouTube", "title": "Watched Other video",
             "titleUrl": "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
             "time": "2024-06-01T12:00:00.000Z"},
            {"header": "YouTube", "title": "Watched Me at the zoo",
             "titleUrl": "https://www.youtube.com/watch?v=jNQXAC9IVRw",
             "time": "2023-01-01T00:00:00.000Z"},
        ])
        code, n = ts.ytlib_import({"text": takeout})
        self.assertEqual(code, 200)
        self.assertEqual(n["hist"], 2)
        lib = ts._yt_load()
        self.assertEqual([h["id"] for h in lib["hist"]], ["jNQXAC9IVRw", "dQw4w9WgXcQ"])
        self.assertEqual(lib["hist"][0]["at"], ts._yt_parse_ts("2025-06-01T12:00:00.000Z"))

    def test_import_deduplicates_wl_and_likes_within_file(self):
        csv_text = ("Video ID,Playlist Video Creation Timestamp\n"
                    "dQw4w9WgXcQ,2024-01-02T03:04:05+00:00\n"
                    "dQw4w9WgXcQ,2024-01-03T03:04:05+00:00\n")
        code, _ = ts.ytlib_import({"text": csv_text, "name": "Watch later-videos.csv"})
        self.assertEqual(code, 200)
        self.assertEqual(len(ts.ytlib_get()["wl"]), 1)

    def test_opml(self):
        p = self.parse('<?xml version="1.0"?><opml version="1.1"><body><outline text="YouTube">'
                       f'<outline text="Cats &amp; Co" title="Cats &amp; Co" type="rss" '
                       f'xmlUrl="https://www.youtube.com/feeds/videos.xml?channel_id={self.A}"/></outline></body></opml>')
        self.assertEqual(p["format"], "opml")
        self.assertEqual(p["subs"][self.A]["name"], "Cats & Co")

    def test_takeout_watch_history(self):
        import json
        p = self.parse(json.dumps([{"header": "YouTube", "title": "Watched Me at the zoo",
                                    "titleUrl": "https://www.youtube.com/watch?v=jNQXAC9IVRw",
                                    "subtitles": [{"name": "jawed", "url": f"https://www.youtube.com/channel/{self.A}"}],
                                    "time": "2024-05-01T10:00:00.000Z"}]))
        self.assertEqual(p["format"], "takeout-history")
        h = p["hist"][0]
        self.assertEqual((h["id"], h["title"], h["author"], h["authorId"]), ("jNQXAC9IVRw", "Me at the zoo", "jawed", self.A))
        self.assertGreater(h["at"], 1700000000)
        p = self.parse(json.dumps([{"header": "YouTube", "title": "Hai guardato Me at the zoo",
                                    "titleUrl": "https://www.youtube.com/watch?v=jNQXAC9IVRw", "time": "2024-05-01T10:00:00.000Z"}]))
        self.assertEqual(p["hist"][0]["title"], "Me at the zoo")

    def test_garbage_is_rejected(self):
        self.assertEqual(ts.ytlib_import({"text": "hello world"})[0], 400)
        self.assertEqual(ts.ytlib_import({"text": "{\"a\": 1}"})[0], 400)

    def test_backup_round_trip(self):
        ts.ytlib_post("/api/p/yt/sub", {"id": self.A, "name": "Cat Channel", "on": True})
        ts.ytlib_post("/api/p/yt/pos", {"id": "jNQXAC9IVRw", "t": 7, "len": 19,
                                         "meta": {"id": "jNQXAC9IVRw", "title": "Me at the zoo"}})
        ts.ytlib_post("/api/p/yt/pl/new", {"title": "Mix", "video": {"id": "jNQXAC9IVRw", "title": "Me at the zoo"}})
        name, ctype, data = ts.ytlib_export("tubehaus")
        self.assertTrue(name.startswith("tubehaus-backup-"))
        os.remove(ts.YTLIB)
        code, n = ts.ytlib_import({"text": data.decode()})
        self.assertEqual((code, n["format"], n["subs"], n["hist"], n["playlists"]), (200, "tubehaus", 1, 1, 1))
        lib = ts.ytlib_get()
        self.assertEqual(lib["subs"][self.A]["name"], "Cat Channel")
        self.assertEqual(ts.ytlib_query("/api/p/yt/pos", {"ids": "jNQXAC9IVRw"}), {"jNQXAC9IVRw": [7, 19]})
        # importing the same file again adds nothing
        self.assertEqual(ts.ytlib_import({"text": data.decode()})[1]["playlists"], 0)

    def test_other_export_formats(self):
        ts.ytlib_post("/api/p/yt/sub", {"id": self.A, "name": "Cats & \"Co\"", "on": True})
        for fmt in ("invidious", "csv", "opml"):
            _, _, data = ts.ytlib_export(fmt)
            p = self.parse(data.decode())
            self.assertIn(self.A, p["subs"], fmt)
            if fmt != "invidious":
                self.assertEqual(p["subs"][self.A]["name"], "Cats & \"Co\"", fmt)


class PublicMode(unittest.TestCase):
    def setUp(self):
        ts.PUBLIC_MODE = True
        for f in (ts.YTLIB, ts.SHORTS):
            if os.path.exists(f):
                os.remove(f)

    def tearDown(self):
        ts.PUBLIC_MODE = False

    def test_only_stateless_endpoints_are_open(self):
        b = ts.public_blocked
        for m, p in (("GET", "/api/p/yt/lib"), ("POST", "/api/p/yt/sub"), ("POST", "/api/p/yt/pos"),
                     ("GET", "/api/p/yt/hist"), ("GET", "/api/p/yt/cast/devices"), ("POST", "/api/p/yt/cast/send"),
                     ("POST", "/api/p/yt/dl"), ("GET", "/api/p/yt/export"), ("POST", "/api/p/yt/shorts/sig"),
                     ("GET", "/latest_version"), ("GET", "/api/p/yt/home"), ("GET", "/api/p/yt/rec"),
                     ("POST", "/api/p/yt/rec"), ("POST", "/api/p/yt/rec/sig"), ("POST", "/api/p/yt/rec/reset"),
                     ("POST", "/api/p/yt/rec/merge")):
            self.assertTrue(b(m, p), (m, p))
        for m, p in (("GET", "/api/p/yt/feed"), ("GET", "/api/p/yt/shorts/next"), ("POST", "/api/p/yt/import"),
                     ("POST", "/api/p/yt/export"), ("GET", "/api/v1/videos/jNQXAC9IVRw"), ("GET", "/api/p/health"),
                     ("GET", "/api/p/live/abc/cc.json")):
            self.assertFalse(b(m, p), (m, p))
        # the music pages only look things up; what was played (mstate) and a second part behind them stay closed
        for w in ("search", "album", "artist", "mix", "lyrics", "song", "img"):
            self.assertFalse(b("GET", "/api/p/yt/music/" + w), w)
        for m, p in (("GET", "/api/p/yt/mstate"), ("POST", "/api/p/yt/mstate"), ("GET", "/api/p/yt/music/x/yt/saved"),
                     ("GET", "/api/p/yt/music/search/x/yt/lib"), ("POST", "/api/p/yt/music/search"),
                     ("GET", "/api/p/yt/music/x/yt/music/search"), ("GET", "/x/api/p/yt/music/search")):
            self.assertTrue(b(m, p), (m, p))
        # the handlers go by how a path ends: another part in front of /yt/ or none at all is still closed
        for m, p in (("GET", "/api/p/x/yt/lib"), ("GET", "/api/p/x/yt/hist"), ("GET", "/x/yt/export"),
                     ("GET", "/api/v1/yt/export"), ("POST", "/api/p/x/yt/shorts/sig"), ("POST", "/api/p/x/yt/shorts/reset"),
                     ("GET", "/yt/saved"), ("GET", "/yt/dl"), ("POST", "/yt/dl"), ("POST", "/api/p/auth/x/yt/dl"),
                     ("GET", "/api/p/auth/x/yt/saved"), ("POST", "/api/p/x/yt/saved/del"), ("POST", "/api/p/x/yt/tr"),
                     ("GET", "/api/p/x/yt/feed"), ("POST", "/api/p/x/yt/import"), ("GET", "/api/p/x/yt/music/latest_version"),
                     ("GET", "/api/p/x/yt/music/search")):
            self.assertTrue(b(m, p), (m, p))
        ts.PUBLIC_MODE = False
        self.assertFalse(b("GET", "/api/p/yt/lib"))

    def test_only_the_sign_in_api_answers_under_auth(self):
        """the reverse proxy asks for no account under /api/p/auth/, compared decoded, tidied and in small letters"""
        v = "jNQXAC9IVRw"
        for p in ("/api/p/auth/hls/%s.m3u8" % v, "/api/p/auth/app/dash/%s.mpd" % v, "/API/P/AUTH/hls/%s.m3u8" % v,
                  "/api/p//auth/hls/%s.m3u8" % v, "/api/p/%%61uth/sub/%s.vtt" % v, "/api/p%%2Fauth/hls/%s.m3u8" % v,
                  "/api/p/auth/x/latest_version", "/api/p/hls/%s.m3u8/../../auth/me" % v, "/api/p/hls/%2e%2e/health"):
            self.assertTrue(ts.odd_path(p), p)
        for p in tuple(ts._AUTH) + ("/api/p/hls/%s.m3u8" % v, "/watch", "/api/v1/search", "/@caf%C3%A9", "/companion/a//b", "/"):
            self.assertFalse(ts.odd_path(p), p)

    def test_import_is_only_parsed_never_stored(self):
        code, p = ts.ytlib_import({"text": "Channel Id,Channel Url,Channel Title\nUC" + "a" * 22 + ",x,Cats\n"})
        self.assertEqual((code, p["dry"], p["format"]), (200, True, "csv"))
        self.assertIn("UC" + "a" * 22, p["subs"])
        self.assertFalse(os.path.exists(ts.YTLIB))

    def test_export_converts_the_visitors_library(self):
        lib = {"subs": {"UC" + "a" * 22: {"name": "Cats"}}, "hist": [], "playlists": {}}
        name, _, data = ts.ytlib_export("csv", lib)
        self.assertIn(b"Cats", data)
        _, _, data = ts.ytlib_export("tubehaus", lib)
        import json
        self.assertEqual(json.loads(data)["shorts"], {})

    def test_health_says_public(self):
        self.assertTrue(ts.health()["public"])


class LoadLimits(unittest.TestCase):
    def setUp(self):
        self.saved = (ts.MAX_VIEWERS, ts.RATE_PER_MIN, ts.vid_fetch)
        ts.viewers.clear()
        ts.rate.clear()

    def tearDown(self):
        ts.MAX_VIEWERS, ts.RATE_PER_MIN, ts.vid_fetch = self.saved
        ts.viewers.clear()
        ts.rate.clear()

    def test_empty_env_means_default(self):
        for v, want in (("", 7), ("  ", 7), ("abc", 7), ("12", 12)):
            os.environ["HT_TEST_INT"] = v
            self.assertEqual(ts.env_int("HT_TEST_INT", 7), want)
        del os.environ["HT_TEST_INT"]
        self.assertEqual(ts.env_int("HT_TEST_INT", 7), 7)

    def test_viewer_cap_lets_current_viewers_stay(self):
        ts.MAX_VIEWERS = 2
        self.assertTrue(ts.viewer_admit("1.1.1.1"))
        self.assertTrue(ts.viewer_admit("2.2.2.2"))
        self.assertFalse(ts.viewer_admit("3.3.3.3"))      # full
        self.assertTrue(ts.viewer_admit("1.1.1.1"))       # already watching
        ts.viewers["1.1.1.1"] -= 600                      # left a while ago
        self.assertTrue(ts.viewer_admit("3.3.3.3"))

    def test_rate_limit_per_ip(self):
        ts.RATE_PER_MIN = 5
        self.assertEqual([ts.rate_ok("9.9.9.9") for _ in range(7)], [True] * 5 + [False] * 2)
        self.assertTrue(ts.rate_ok("8.8.8.8"))            # someone else is unaffected

    def test_same_cold_video_is_fetched_once(self):
        import threading
        calls = []

        def slow_fetch(key):
            calls.append(key)
            time.sleep(0.3)
            body = b'{"videoId": "jNQXAC9IVRw"}'
            ts.vid_store(key, 200, body)
            return 200, body
        ts.vid_fetch = slow_fetch
        key = "/api/v1/videos/jNQXAC9IVRw?test=once"
        out = []
        threads = [threading.Thread(target=lambda: out.append(ts.vid_fetch_once(key))) for _ in range(8)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        self.assertEqual(len(calls), 1)
        self.assertEqual(len(out), 8)
        self.assertTrue(all(code == 200 for code, _ in out))

    def test_burst_of_new_connections_waits_in_the_listen_queue(self):
        import socket
        self.assertGreaterEqual(ts.Server.request_queue_size, 128)
        try:
            cap = int(pathlib.Path("/proc/sys/net/core/somaxconn").read_text())
        except (OSError, ValueError):
            cap = None
        if cap is not None and cap < 20:
            self.skipTest("the kernel caps the listen queue at %d (net.core.somaxconn)" % cap)
        srv = ts.Server(("127.0.0.1", 0), ts.H)   # not accepting yet, like a busy accept loop
        socks, ok = [], 0
        try:
            for _ in range(20):                   # with listen(5) Linux drops the 7th SYN
                s = socket.socket()
                socks.append(s)
                s.settimeout(0.5)
                try:
                    s.connect(("127.0.0.1", srv.server_port))
                    ok += 1
                except OSError:
                    break
            self.assertEqual(ok, 20)
        finally:
            for s in socks:
                s.close()
            srv.server_close()


class Accounts(unittest.TestCase):
    def setUp(self):
        for f in (ts.USERS, ts.SESSION_KEY):
            if os.path.exists(f):
                os.remove(f)
        ts.auth_tries.clear()

    def test_signup_then_session(self):
        code, d = ts.auth_signup({"username": "Alice_1", "password": "correct horse"}, "1.1.1.1")
        self.assertEqual((code, d["user"]), (200, "alice_1"))
        self.assertEqual(ts.session_user(d["cookie"]), "alice_1")
        self.assertNotIn("correct horse", open(ts.USERS).read())          # only a hash is stored

    def test_bad_input_and_duplicates(self):
        sign = lambda u, p, **kw: ts.auth_signup(dict(username=u, password=p, **kw), "2.2.2.2")[0]
        self.assertEqual(sign("ab", "password123"), 400)                    # too short a name
        self.assertEqual(sign("bad name!", "password123"), 400)
        self.assertEqual(sign("bob", "short"), 400)
        self.assertEqual(sign("bob", "12345678"), 400)                      # too guessable
        self.assertEqual(sign("bob", "a fine password", website="spam"), 400)   # honeypot
        self.assertEqual(sign("bob", "a fine password"), 200)
        ts.auth_tries.clear()
        self.assertEqual(sign("bob", "another password"), 409)

    def test_login_and_wrong_password(self):
        ts.auth_signup({"username": "carol", "password": "carol's secret"}, "3.3.3.3")
        self.assertEqual(ts.auth_login({"username": "carol", "password": "nope nope"}, "3.3.3.3")[0], 401)
        self.assertEqual(ts.auth_login({"username": "nobody", "password": "nope nope"}, "3.3.3.3")[0], 401)
        code, d = ts.auth_login({"username": "Carol", "password": "carol's secret"}, "3.3.3.3")
        self.assertEqual((code, ts.session_user(d["cookie"])), (200, "carol"))

    def test_signup_rate_limit_per_network(self):
        codes = [ts.auth_signup({"username": f"user{i}", "password": "a fine password"}, "4.4.4.4")[0] for i in range(4)]
        self.assertEqual(codes, [200, 200, 200, 429])
        self.assertEqual(ts.auth_signup({"username": "user9", "password": "a fine password"}, "5.5.5.5")[0], 200)

    def test_tampered_or_expired_sessions_are_rejected(self):
        _, d = ts.auth_signup({"username": "dave", "password": "dave's secret"}, "6.6.6.6")
        user, exp, gen, sig = d["cookie"].split(".")
        self.assertIsNone(ts.session_user(f"mallory.{exp}.{gen}.{sig}"))      # other user, same signature
        self.assertIsNone(ts.session_user(f"{user}.{int(exp) + 999}.{gen}.{sig}"))
        self.assertIsNone(ts.session_user(f"{user}.1.{gen}.{sig}"))
        self.assertIsNone(ts.session_user("garbage"))
        old = ts.session_make("dave", 1)
        import json
        users = json.load(open(ts.USERS))
        users["dave"]["gen"] = 2                                            # password changed / sessions revoked
        json.dump(users, open(ts.USERS, "w"))
        self.assertIsNone(ts.session_user(old))


class PeopleAndSecurity(unittest.TestCase):
    """the owner's list of accounts and security log, an app's old password, single sign-on on two addresses, link previews"""

    def setUp(self):
        keep = {k: getattr(ts, k) for k in ("ACCOUNTS", "USERS", "SIGNINS", "SECURITY", "STATE", "GUESTS", "PUBLIC_MODE", "OIDC", "PUBLICS", "PUBLIC")}

        def restore():
            for k, v in keep.items():
                setattr(ts, k, v)
            for x in (ts.auth_tries, ts.basic_ok, ts.basic_no, ts.oidc_pending, ts.preview_mem):
                x.clear()
        self.addCleanup(restore)
        d = tempfile.mkdtemp(prefix="th-people-")
        self.addCleanup(shutil.rmtree, d, True)
        ts.STATE = d
        ts.USERS, ts.SIGNINS, ts.SECURITY = (os.path.join(d, x) for x in ("users.json", "signins.json", "security.json"))
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, ts.OIDC = True, False, False, False
        for x in (ts.auth_tries, ts.basic_ok, ts.basic_no):
            x.clear()
        self.assertEqual(ts.auth_signup({"username": "boss", "password": "boss password"}, "1.1.1.1")[0], 200)
        self.assertEqual(ts.auth_signup({"username": "kid", "password": "kid password"}, "1.1.1.1")[0], 200)
        users = ts.jload(ts.USERS, {})
        users["kid"]["created"] += 5
        ts.jsave(ts.USERS, users)

    def serve(self):
        srv = ts.Server(("127.0.0.1", 0), ts.H)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        self.addCleanup(srv.server_close)
        self.addCleanup(srv.shutdown)

        def ask(method, path, body=None, **head):
            import http.client
            c = http.client.HTTPConnection("127.0.0.1", srv.server_address[1], timeout=10)
            c.request(method, path, json.dumps(body) if body is not None else None, {k.replace("_", "-"): v for k, v in head.items()})
            r = c.getresponse()
            out = r.status, r.read().decode()
            c.close()
            return out
        return ask

    def test_an_old_password_in_one_app_does_not_hold_off_the_right_one(self):
        for _ in range(40):
            self.assertIsNone(ts.basic_account("kid", "old password", "9.9.9.9"))
        self.assertEqual(ts.basic_account("kid", "kid password", "9.9.9.9"), "kid")
        # different guesses still count
        got = [ts.basic_account("kid", "guess %d" % i, "9.9.9.8") for i in range(12)]
        self.assertEqual((got[0], got[-1]), (None, ""))

    def test_too_many_tries_say_so_instead_of_a_wrong_password(self):
        ask = self.serve()
        auth = lambda pw: "Basic " + base64.b64encode(("kid:" + pw).encode()).decode()
        codes = [ask("GET", "/api/p/auth/check", Authorization=auth("guess %d" % i))[0] for i in range(12)]
        self.assertEqual((codes[0], codes[-1]), (401, 429))
        self.assertEqual(ask("GET", "/api/p/yt/lib", Authorization=auth("one more"))[0], 429)
        self.assertEqual(ask("GET", "/api/p/auth/check")[0], 401)

    def test_only_the_owner_sees_and_changes_accounts(self):
        ask = self.serve()
        cookie = lambda u: ts.COOKIE + "=" + ts.session_make(u, 1)
        for c in (None, cookie("kid")):
            head = {"Cookie": c} if c else {}
            self.assertIn(ask("GET", "/api/p/server/users", **head)[0], (401, 403))
            self.assertIn(ask("POST", "/api/p/server/users", {"user": "boss", "act": "delete"}, **head)[0], (401, 403))
        st, d = ask("GET", "/api/p/server/users", Cookie=cookie("boss"))
        self.assertEqual(st, 200)
        self.assertNotIn("hash", d)
        self.assertEqual([(u["name"], u["owner"]) for u in json.loads(d)["users"]], [("boss", True), ("kid", False)])
        self.assertEqual(ask("POST", "/api/p/server/users", {"user": "boss", "act": "delete"}, Cookie=cookie("boss"))[0], 400)

    def test_owner_actions(self):
        tok = ts.session_make("kid", 1)
        self.assertEqual(ts.users_act({"user": "kid", "act": "signout"})[0], 200)
        self.assertIsNone(ts.session_user(tok))
        code, d = ts.users_act({"user": "kid", "act": "password"})
        self.assertEqual(ts.auth_login({"username": "kid", "password": "kid password"}, "2.2.2.2")[0], 401)
        self.assertEqual(ts.auth_login({"username": "kid", "password": d["password"]}, "2.2.2.2")[0], 200)
        self.assertNotIn(d["password"], open(ts.SECURITY, encoding="utf-8").read())
        os.makedirs(os.path.join(ts.STATE, "users", "kid"))
        self.assertEqual(ts.users_act({"user": "kid", "act": "delete"})[0], 200)
        self.assertEqual(list(ts.jload(ts.USERS, {})), ["boss"])
        self.assertFalse(os.path.exists(os.path.join(ts.STATE, "users", "kid")))
        self.assertEqual(ts.users_act({"user": "kid", "act": "delete"})[0], 404)

    def test_security_log_keeps_no_typed_names_and_groups_repeats(self):
        for i in range(5):
            ts.auth_login({"username": "my_secret_typed", "password": "x%d" % i}, "2.2.2.3")
        ts.auth_login({"username": "kid", "password": "x"}, "2.2.2.3")
        log = ts.security_list()
        self.assertEqual([(x["what"], x["user"], x["n"]) for x in log[:2]], [("wrong-password", "kid", 1), ("wrong-password", None, 5)])
        raw = open(ts.SECURITY, encoding="utf-8").read()
        self.assertNotIn("my_secret_typed", raw)
        self.assertNotIn("2.2.2.3", raw)

    def test_sso_goes_back_to_the_address_it_set_out_from(self):
        from unittest import mock
        ts.PUBLICS = ["https://tube.example.com", "https://tube.home.example"]
        ts.PUBLIC = ts.PUBLICS[0]
        conf = {"authorization_endpoint": "https://idp.example/auth"}
        with mock.patch.object(ts, "_oidc_conf", lambda: conf):
            for host, want in (("tube.home.example", "https://tube.home.example"), ("tube.example.com", "https://tube.example.com"),
                               ("evil.example", "https://tube.example.com"), ("", "https://tube.example.com")):
                to, state = ts.oidc_start("/", host=host)
                q = ts.urllib.parse.parse_qs(ts.urllib.parse.urlsplit(to).query)
                self.assertEqual(q["redirect_uri"], [want + "/api/p/auth/oidc/callback"])
                self.assertEqual(ts.oidc_pending[state][5], want + "/api/p/auth/oidc/callback")

    def test_several_public_addresses(self):
        from unittest import mock
        vals = {"HT_PUBLIC_URL": "https://a.example/, https://b.example", "HT_SITE": "a.example, :8080, c.example"}
        with mock.patch.object(ts, "env", lambda k, d="": vals.get(k, d)):
            self.assertEqual(ts._public_urls(), ["https://a.example", "https://b.example", "https://c.example"])
        with mock.patch.object(ts, "env", lambda k, d="": d):
            self.assertEqual(ts._public_urls(), ["http://localhost:8080"])

    def test_link_preview(self):
        from unittest import mock
        ask = self.serve()
        ts.preview_mem["dQw4w9WgXcQ"] = (time.time() + 60, {"title": 'A "title" <script>', "author": "Someone"})
        for path in ("/watch?v=dQw4w9WgXcQ", "/shorts/dQw4w9WgXcQ"):
            st, page = ask("GET", path)
            self.assertEqual(st, 200)
            self.assertIn('content="A &quot;title&quot; &lt;script&gt;"', page)
            self.assertIn("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg", page)
            self.assertNotIn("<script>", page)
        with mock.patch.object(ts, "preview_info", side_effect=AssertionError("asked YouTube")):
            st, page = ask("GET", "/watch?v=%22%3E%3Cb%3E")
        self.assertEqual(st, 200)
        self.assertNotIn("og:image", page)


class SessionCheck(unittest.TestCase):
    """The reverse proxy asks /api/p/auth/check before nearly every request: the session is checked once a request,
    and who gets in is decided as before"""

    def setUp(self):
        saved = {k: getattr(ts, k) for k in ("ACCOUNTS", "USERS", "SIGNINS", "GUESTS", "PUBLIC_MODE", "OIDC")}

        def restore():
            for k, v in saved.items():
                setattr(ts, k, v)
            ts.auth_tries.clear()
        self.addCleanup(restore)
        d = tempfile.mkdtemp(prefix="th-check-")
        self.addCleanup(shutil.rmtree, d, True)
        ts.USERS = os.path.join(d, "users.json")
        ts.SIGNINS = os.path.join(d, "signins.json")
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, ts.OIDC = True, False, False, False
        ts.jsave(ts.USERS, {"alice": {"salt": "00", "hash": "x", "gen": 1, "created": 1}})
        ts.auth_tries.clear()
        srv = ts.Server(("127.0.0.1", 0), ts.H)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        self.port = srv.server_port

        def stop():
            srv.shutdown()
            srv.server_close()
            t.join(5)
        self.addCleanup(stop)

    def get(self, path, headers=None):
        """(status, Location, JSON answer or None)"""
        import http.client
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        conn.request("GET", path, headers=headers or {})
        r = conn.getresponse()
        data = r.read()
        conn.close()
        try:
            data = json.loads(data) if data else None
        except ValueError:
            data = None
        return r.status, r.getheader("Location"), data

    def test_one_session_check_a_request(self):
        from unittest import mock
        token = ts.session_make("alice", 1)
        cookie, bearer = {"Cookie": "%s=%s" % (ts.COOKIE, token)}, {"Authorization": "Bearer " + token}
        bad = {"Cookie": "%s=%s" % (ts.COOKIE, token[:-1] + ("0" if token[-1] != "0" else "1"))}
        check = lambda h=None: self.get("/api/p/auth/check", h)[0]
        # who gets in: as before
        self.assertEqual((check(), check(bad), check(cookie), check(bearer)), (401, 401, 204, 204))
        self.assertEqual(self.get("/api/p/auth/me")[2]["user"], None)
        self.assertEqual(self.get("/api/p/auth/signins")[0], 401)
        self.assertTrue(self.get("/api/p/auth/app?c=AB12")[1].startswith("/login?"))
        ts.GUESTS = True
        self.assertEqual((check(), check(cookie)), (204, 204))
        ts.GUESTS, ts.PUBLIC_MODE = False, True
        self.assertEqual((check(), check(cookie)), (401, 204))
        ts.PUBLIC_MODE, ts.ACCOUNTS = False, False
        self.assertEqual((check(), check(cookie)), (204, 204))
        self.assertEqual(self.get("/api/p/auth/me", cookie)[2]["user"], None)
        ts.ACCOUNTS = True
        # each of these asks for the session once, not again after the top of the request
        ts.OIDC = True
        with mock.patch.object(ts, "oidc_start", return_value=("https://sso.example/auth", "st")) as start:
            for path, h, want in (("/api/p/auth/check", cookie, (204, None)),
                                  ("/api/p/auth/check", bearer, (204, None)),
                                  ("/api/p/auth/me", cookie, (200, None)),
                                  ("/api/p/auth/signins", cookie, (200, None)),
                                  ("/api/p/auth/app?c=AB12", cookie, (302, "/activate?c=AB12")),
                                  ("/api/p/auth/oidc?link=1", cookie, (302, "https://sso.example/auth"))):
                with mock.patch.object(ts, "session_open", wraps=ts.session_open) as su:
                    st, to, d = self.get(path, h)
                self.assertEqual((st, to), want, path)
                self.assertEqual(su.call_count, 1, path)
                if d:
                    self.assertEqual(d["user"], "alice", path)
        self.assertEqual(start.call_args[0][1], "alice")
        # signed out everywhere: the same cookie is turned away at once
        self.assertEqual(ts.auth_end_all("alice")[0], 200)
        self.assertEqual((check(cookie), check(bearer)), (401, 401))
        self.assertEqual(self.get("/api/p/auth/me", cookie)[2]["user"], None)
        self.assertEqual(self.get("/api/p/auth/signins", cookie)[0], 401)


class Guests(unittest.TestCase):
    """#132: HT_GUESTS=1 lets people watch without an account; their library stays in the browser."""

    class Fake:
        def __init__(self, command="GET"):
            self.command, self.sent = command, None

        def send(self, code, obj):
            self.sent = code

    def setUp(self):
        self.saved = (ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE)
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE = True, True, False
        ts._req.user = None
        if os.path.exists(ts.YTLIB):
            os.remove(ts.YTLIB)

    def tearDown(self):
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE = self.saved
        ts._req.user = None

    def needs(self, path, command="GET"):
        f = self.Fake(command)
        return ts.H.needs_sign_in(f, path), f.sent

    def test_guests_get_what_public_visitors_get(self):
        self.assertTrue(ts.guest())
        for m, p in (("GET", "/api/p/yt/feed"), ("GET", "/api/p/yt/shorts/next"), ("POST", "/api/p/yt/import"),
                     ("POST", "/api/p/yt/export"), ("GET", "/api/p/yt/topic"), ("GET", "/api/p/yt/music/search"),
                     ("GET", "/api/p/yt/music/album"), ("GET", "/api/p/yt/music/artist"), ("GET", "/api/p/yt/music/mix"),
                     ("GET", "/api/p/yt/music/lyrics"), ("GET", "/api/p/yt/music/song"), ("GET", "/api/p/yt/music/img")):
            self.assertEqual(self.needs(p, m), (False, None), (m, p))
        # the server's own library, downloads and casting still need an account
        for m, p in (("GET", "/api/p/yt/lib"), ("POST", "/api/p/yt/sub"), ("POST", "/api/p/yt/dl"),
                     ("GET", "/api/p/yt/cast/devices"), ("GET", "/api/p/yt/home"), ("GET", "/api/p/yt/rec"),
                     ("POST", "/api/p/yt/rec"), ("POST", "/api/p/yt/rec/sig"), ("POST", "/api/p/yt/rec/reset"),
                     ("POST", "/api/p/yt/rec/merge"), ("GET", "/api/p/yt/mstate"), ("POST", "/api/p/yt/mstate"),
                     ("GET", "/api/p/yt/music/x/yt/saved")):
            self.assertEqual(self.needs(p, m), (True, 401), (m, p))
            self.assertTrue(ts.public_blocked(m, p), (m, p))

    def test_import_is_only_parsed_for_guests(self):
        code, p = ts.ytlib_import({"text": "Channel Id,Channel Url,Channel Title\nUC" + "b" * 22 + ",x,Dogs\n"})
        self.assertEqual((code, p["dry"]), (200, True))
        self.assertFalse(os.path.exists(ts.YTLIB))

    def test_signed_in_people_keep_their_library(self):
        ts._req.user = "alice"
        self.assertFalse(ts.guest())
        self.assertFalse(ts.public_blocked("GET", "/api/p/yt/lib"))
        self.assertEqual(self.needs("/api/p/yt/lib"), (False, None))

    def test_without_the_setting_everyone_signs_in(self):
        ts.GUESTS = False
        self.assertFalse(ts.guest())
        self.assertEqual(self.needs("/api/p/yt/feed"), (True, 401))
        self.assertFalse(ts.health()["guests"])


class ServerSettings(unittest.TestCase):
    """The first-start page and the settings page: config.json under the environment, applied at once."""

    def setUp(self):
        self.saved = (ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, ts.MAX_ACCOUNTS, ts.NAME, ts.MAX_HEIGHT, dict(ts._CFG))
        self.env = {k: os.environ.get(k) for k in ts.SETTING_KEYS + ("TUBEHAUS_AUTH",)}
        for k in self.env:
            os.environ.pop(k, None)
        # HT_ADMIN_TOKEN would open a public server without a password: not set here, whatever the shell has
        self.addCleanup(setattr, ts, "ADMIN_TOKEN", ts.ADMIN_TOKEN)
        ts.ADMIN_TOKEN = ""
        for p in (ts.CONFIG, ts.USERS, ts.YTLIB, ts.SHORTS, ts.SETUP_CODE_FILE):
            if os.path.exists(p):
                os.remove(p)
        ts.apply_settings()
        ts.auth_tries.clear()

    def tearDown(self):
        for k, v in self.env.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v
        for p in (ts.CONFIG, ts.USERS, ts.SETUP_CODE_FILE):
            if os.path.exists(p):
                os.remove(p)
        ts.setup.update(needed=False, code="")
        ts.owner_code.update(armed=False, code="")
        ts._CFG = self.saved[6]
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, ts.MAX_ACCOUNTS, ts.NAME, ts.MAX_HEIGHT = self.saved[:6]
        ts._read_oidc()
        ts.auth_tries.clear()

    def test_a_new_server_asks_for_its_code_first(self):
        ts.setup_init()
        self.assertTrue(ts.setup["needed"])
        self.assertTrue(ts.health()["setup"])
        code = ts.setup["code"]
        with open(ts.SETUP_CODE_FILE) as fh:
            self.assertEqual(fh.read().strip(), code)
        wrong = "000000" if code != "000000" else "111111"
        self.assertEqual(ts.setup_finish({"code": wrong, "mode": "open"}, "1.2.3.4")[0], 403)
        st, d = ts.setup_finish({"code": code, "mode": "family", "username": "mom", "password": "a long secret",
                                 "max_accounts": "4", "guests": True, "name": "Our tube"}, "1.2.3.4")
        self.assertEqual(st, 200, d)
        self.assertIn("cookie", d)
        self.assertFalse(ts.setup["needed"])
        self.assertFalse(os.path.exists(ts.SETUP_CODE_FILE))
        # applied at once
        self.assertTrue(ts.ACCOUNTS)
        self.assertTrue(ts.GUESTS)
        self.assertEqual(ts.MAX_ACCOUNTS, 4)
        self.assertEqual(ts.NAME, "Our tube")
        self.assertEqual(ts.settings_owner(), "mom")
        self.assertEqual(ts.setup_finish({"code": code, "mode": "open"}, "1.2.3.4")[0], 409)
        # a restart reads the same
        ts.setup_init()
        self.assertFalse(ts.setup["needed"])

    def test_an_existing_server_is_not_asked(self):
        os.environ["TUBEHAUS_AUTH"] = "none"
        ts.setup_init()
        self.assertFalse(ts.setup["needed"])

    def test_the_first_account_needs_the_code_in_the_log(self):
        """accounts turned on in the environment: no first-start page, and whoever signs up first runs the server"""
        os.environ["HT_ACCOUNTS"] = "1"
        ts.apply_settings()
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            ts.setup_init()
        self.assertFalse(ts.setup["needed"])
        code = ts.owner_code["code"]
        self.assertIn(ts._invite_show(code), out.getvalue())
        me = {"username": "stranger", "password": "a long secret"}
        for i, bad in enumerate((None, "", "AAAA-BBBB-CCCC-DDDD")):
            self.assertEqual(ts.auth_signup(dict(me, invite=bad), "1.2.3.%d" % i)[0], 403, bad)
        self.assertFalse(os.path.exists(ts.USERS))
        self.assertEqual(ts.invite_check("AAAA-BBBB-CCCC-DDDD"), {"state": "unknown"})
        self.assertEqual(ts.invite_check(code), {"state": "ok", "uses_left": 1})
        st, d = ts.auth_signup({"username": "mom", "password": "a long secret", "invite": ts._invite_show(code).lower()}, "1.2.3.9")
        self.assertEqual(st, 200, d)
        self.assertEqual(ts.settings_owner(), "mom")
        # everybody after that signs up as before
        self.assertEqual(ts.first_code(ts._users_strict()), "")
        self.assertEqual(ts.invite_check(""), {"state": "off"})
        self.assertEqual(ts.auth_signup(me, "1.2.3.10")[0], 200)
        self.assertEqual(ts.settings_owner(), "mom")

    def test_the_environment_wins_and_is_fixed(self):
        ts._cfg_save({"HT_MAX_HEIGHT": "720"})
        ts.apply_settings()
        self.assertEqual(ts.MAX_HEIGHT, 720)
        os.environ["HT_MAX_HEIGHT"] = "1080"
        ts.apply_settings()
        self.assertEqual(ts.MAX_HEIGHT, 1080)
        st, d = ts.settings_save({"values": {"HT_MAX_HEIGHT": "480", "HT_SAVED_MAX_GB": "7"}})
        self.assertEqual(st, 200)
        self.assertIn("HT_MAX_HEIGHT", d["fixed"])
        self.assertEqual((ts.MAX_HEIGHT, ts.SAVED_MAX_GB), (1080, 7))
        # docker compose passes an unset variable as "": that's the page's value, not a fixed one
        os.environ["HT_MAX_HEIGHT"] = ""
        ts.apply_settings()
        self.assertEqual(ts.MAX_HEIGHT, 720)

    def test_bad_values_are_refused(self):
        self.assertEqual(ts.settings_save({"values": {"HT_MAX_HEIGHT": "9999"}})[0], 400)
        self.assertEqual(ts.settings_save({"values": {"HT_OIDC_ISSUER": "javascript:x"}})[0], 400)
        self.assertEqual(ts.settings_save({"values": {"HT_SUB_LANG": "<b>"}})[0], 400)
        self.assertFalse(os.path.exists(ts.CONFIG))

    def test_turning_accounts_on_makes_the_owner_first(self):
        self.assertEqual(ts.settings_save({"values": {"HT_ACCOUNTS": True}})[0], 400)
        self.assertFalse(ts.ACCOUNTS)
        st, d = ts.settings_save({"values": {"HT_ACCOUNTS": True}, "owner": {"username": "dad", "password": "another secret"}})
        self.assertEqual(st, 200, d)
        self.assertTrue(ts.ACCOUNTS)
        self.assertEqual(ts.settings_owner(), "dad")
        self.assertEqual(ts.settings_access("dad", None, "1.1.1.1"), "ok")
        self.assertEqual(ts.settings_access("kid", None, "1.1.1.1"), "owner")
        self.assertEqual(ts.settings_access(None, None, "1.1.1.1"), "sign-in")

    def test_settings_password_without_accounts(self):
        self.assertEqual(ts.settings_access(None, None, "1.1.1.1"), "ok")     # no sign-in at all: as before
        ts.settings_save({"admin_password": "settings pass"})
        self.assertEqual(ts.settings_access(None, None, "1.1.1.1"), "password")
        self.assertEqual(ts.settings_access(None, "nope", "1.1.1.1"), "wrong")
        self.assertEqual(ts.settings_access(None, "settings pass", "1.1.1.1"), "ok")
        # a public server never opens its settings without one
        ts.settings_save({"values": {"HT_PUBLIC_MODE": True}})
        self.assertTrue(ts.PUBLIC_MODE)
        self.assertEqual(ts.settings_access(None, None, "1.1.1.1"), "password")

    def public(self, b):
        """settings_save, and whether it was refused for the missing settings password"""
        st, d = ts.settings_save(b)
        if st == 400:
            self.assertEqual(d["error"], "A public server needs a settings password")
        return st

    def test_a_public_server_without_accounts_needs_a_settings_password(self):
        # #551: saved public without one, the page asks for a password that never existed
        ts.settings_save({"values": {"HT_MAX_HEIGHT": "720"}})
        with open(ts.CONFIG, encoding="utf-8") as fh:
            before = fh.read()
        self.assertEqual(self.public({"values": {"HT_PUBLIC_MODE": True}}), 400)
        self.assertEqual(ts.settings_save({"admin_password": "short", "values": {"HT_PUBLIC_MODE": True}})[0], 400)
        with open(ts.CONFIG, encoding="utf-8") as fh:
            self.assertEqual(fh.read(), before)                 # the old settings stay
        self.assertFalse(ts.PUBLIC_MODE)
        self.assertEqual(ts.settings_access(None, None, "1.1.1.1"), "ok")
        # with one it's public, and the password opens the settings
        self.assertEqual(self.public({"admin_password": "settings pass", "values": {"HT_PUBLIC_MODE": True}}), 200)
        self.assertTrue(ts.PUBLIC_MODE)
        self.assertEqual(ts.settings_access(None, None, "1.1.1.1"), "password")
        self.assertEqual(ts.settings_access(None, "settings pass", "1.1.1.1"), "ok")
        self.assertEqual(self.public({"values": {"HT_MAX_HEIGHT": "480"}}), 200)       # kept when not sent
        # and it can't be taken away while the server is public
        self.assertEqual(self.public({"admin_password": "", "values": {"HT_PUBLIC_MODE": True}}), 400)
        self.assertEqual(ts.settings_access(None, "settings pass", "1.1.1.1"), "ok")
        self.assertEqual(self.public({"admin_password": "", "values": {"HT_PUBLIC_MODE": False}}), 200)
        self.assertFalse(ts.PUBLIC_MODE)
        self.assertEqual(ts.settings_access(None, None, "1.1.1.1"), "ok")

    def test_the_environment_decides_whether_the_server_is_public(self):
        os.environ["HT_PUBLIC_MODE"] = "1"
        ts.apply_settings()
        self.assertEqual(self.public({"values": {"HT_PUBLIC_MODE": False, "HT_MAX_HEIGHT": "480"}}), 400)
        self.assertFalse(os.path.exists(ts.CONFIG))
        # the way back in from #551: public in config.json, HT_PUBLIC_MODE=0 in the environment
        ts._cfg_save({"HT_PUBLIC_MODE": "1"})
        os.environ["HT_PUBLIC_MODE"] = "0"
        ts.apply_settings()
        self.assertEqual(self.public({"values": {"HT_MAX_HEIGHT": "480"}}), 200)
        # TUBEHAUS_AUTH=none keeps accounts off, whatever config.json says
        os.environ["HT_PUBLIC_MODE"] = "1"
        os.environ["TUBEHAUS_AUTH"] = "none"
        ts._cfg_save({"HT_ACCOUNTS": "1"})
        ts.apply_settings()
        self.assertEqual(self.public({"values": {"HT_MAX_HEIGHT": "720"}}), 400)

    def test_with_accounts_a_public_server_needs_no_settings_password(self):
        self.assertEqual(self.public({"values": {"HT_PUBLIC_MODE": True}}), 400)
        self.assertEqual(self.public({"values": {"HT_ACCOUNTS": True, "HT_PUBLIC_MODE": True},
                                      "owner": {"username": "dad", "password": "another secret"}}), 200)
        self.assertTrue(ts.ACCOUNTS and ts.PUBLIC_MODE)
        self.assertEqual(ts.settings_access("dad", None, "1.1.1.1"), "ok")
        os.environ["TUBEHAUS_AUTH"] = "accounts"
        ts.apply_settings()
        self.assertEqual(self.public({"values": {"HT_ACCOUNTS": False, "HT_MAX_HEIGHT": "480"}}), 200)

    def test_the_admin_token_opens_a_public_server_without_a_password(self):
        self.assertEqual(self.public({"values": {"HT_PUBLIC_MODE": True}}), 400)
        self.assertFalse(ts.settings_view()["admin_token"])
        ts.ADMIN_TOKEN = "a long admin token"
        self.assertTrue(ts.settings_view()["admin_token"])     # the page says the token opens it, not that it needs one
        self.assertEqual(self.public({"values": {"HT_PUBLIC_MODE": True}}), 200)
        self.assertTrue(ts.PUBLIC_MODE)
        self.assertEqual(ts.settings_access(None, None, "1.1.1.1"), "password")
        self.assertEqual(ts.settings_access(None, "a long admin token", "1.1.1.1"), "ok")


    def test_only_a_token_that_can_open_the_settings_counts(self):
        # the page sends at most 200 characters: a longer token never opens them, so it doesn't count
        self.addCleanup(setattr, ts, "ADMIN_TOKEN", ts.ADMIN_TOKEN)
        ts.ADMIN_TOKEN = "t" * 201
        self.assertEqual(self.public({"values": {"HT_PUBLIC_MODE": True}}), 400)
        self.assertFalse(ts.settings_view()["admin_token"])
        # one with letters beyond ASCII opens them
        ts.ADMIN_TOKEN = "schlüssel-für-alles"
        self.assertEqual(self.public({"values": {"HT_PUBLIC_MODE": True}}), 200)
        self.assertEqual(ts.settings_access(None, "schlüssel-für-alles", "1.1.1.2"), "ok")
        self.assertEqual(ts.settings_access(None, "schlüssel", "1.1.1.2"), "password")
    def test_tubehaus_auth_shows_as_the_accounts_setting(self):
        # Docker sets TUBEHAUS_AUTH, not HT_ACCOUNTS: the page has to show accounts as on (and fixed),
        # or it hides everything that belongs to them
        os.environ["TUBEHAUS_AUTH"] = "accounts"
        ts.apply_settings()
        v = ts.settings_view()
        self.assertEqual(v["values"]["HT_ACCOUNTS"], "1")
        self.assertIn("HT_ACCOUNTS", v["fixed"])
        os.environ["TUBEHAUS_AUTH"] = "basic"
        ts.apply_settings()
        self.assertEqual(ts.settings_view()["values"]["HT_ACCOUNTS"], "0")

    def test_secrets_are_never_sent_back(self):
        ts.settings_save({"values": {"HT_OIDC_CLIENT_SECRET": "s3cret"}})
        v = ts.settings_view()
        self.assertEqual(v["values"]["HT_OIDC_CLIENT_SECRET"], "")
        self.assertTrue(v["secrets"]["HT_OIDC_CLIENT_SECRET"])
        ts.settings_save({"values": {"HT_OIDC_CLIENT_SECRET": ""}})      # left empty: kept
        self.assertEqual(ts._CFG["HT_OIDC_CLIENT_SECRET"], "s3cret")


class Invites(unittest.TestCase):
    """#265: HT_INVITE_ONLY=1, new accounts only with an invite from the owner (by password or single sign-on)."""

    def setUp(self):
        import hashlib
        saved = {k: getattr(ts, k) for k in ("ACCOUNTS", "INVITE_ONLY", "MAX_ACCOUNTS", "GUESTS", "PUBLIC_MODE", "USERS",
                                             "INVITES", "OIDC", "OIDC_ONLY", "OIDC_ISSUER", "OIDC_ID", "OIDC_SECRET", "_pw_hash")}
        saved_cfg, saved_user = dict(ts._CFG), getattr(ts._req, "user", None)

        def restore():
            for k, v in saved.items():
                setattr(ts, k, v)
            ts._CFG = saved_cfg
            ts._req.user = saved_user
            ts.auth_tries.clear()
            ts.oidc_pending.clear()
        self.addCleanup(restore)      # also when a test fails half way: no other class may see INVITE_ONLY on
        d = tempfile.mkdtemp(prefix="th-invites-")
        self.addCleanup(shutil.rmtree, d, True)
        ts.USERS, ts.INVITES = os.path.join(d, "users.json"), os.path.join(d, "invites.json")
        ts.ACCOUNTS, ts.INVITE_ONLY, ts.MAX_ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE = True, True, 1000, False, False
        ts._pw_hash = lambda pw, salt: hashlib.sha256(salt + pw.encode()).hexdigest()   # the real one takes 0.3 s
        ts._CFG = {}
        ts.auth_tries.clear()
        ts.invites_at.update(rev=0, read=0)      # a new invites.json: no revision seen yet
        self.ip = 0

    def sign(self, user, invite=None):
        self.ip += 1                  # a new address each time: the 3 sign-ups per hour aren't what's tested here
        b = {"username": user, "password": "a fine password"}
        if invite is not None:
            b["invite"] = invite
        return ts.auth_signup(b, "10.9.%d.%d" % (self.ip // 250, self.ip % 250))

    def make(self, **kw):
        st, d = ts.invite_create(kw)
        self.assertEqual(st, 200, d)
        return d["code"]

    def listed(self):
        return {r["id"]: r for r in ts.invites_list()}

    def states(self):
        """the list as (state, used, max), in its order"""
        return [(r["state"], r["used"], r["max"]) for r in ts.invites_list()]

    def stored(self):
        """invites.json as written, its revision left out"""
        d = ts.jload(ts.INVITES, {})
        d.pop("rev", None)
        return d

    def put(self, raw):
        """invites.json changed by hand (opened for writing, so it keeps its mode)"""
        with open(ts.INVITES, "w", encoding="utf-8") as fh:
            json.dump(raw, fh)

    NEED = "You need an invite to make an account here"
    BAD = "That invite doesn't work. It may have expired or been used up"

    def test_off_changes_nothing(self):
        ts.INVITE_ONLY = False
        self.assertEqual(self.sign("boss")[0], 200)
        self.assertEqual(self.sign("kid_one")[0], 200)
        self.assertEqual(self.sign("kid_two", "WRONG-CODE")[0], 200)
        self.assertFalse(os.path.exists(ts.INVITES))

    def test_the_first_account_needs_no_invite(self):
        st, d = self.sign("boss")
        self.assertEqual(st, 200, d)
        self.assertEqual(self.sign("kid_one"), (403, {"error": self.NEED}))

    def test_missing_unknown_expired_and_used_up_codes(self):
        self.sign("boss")
        self.assertEqual(self.sign("kid_one"), (403, {"error": self.NEED}))
        self.assertEqual(self.sign("kid_one", "  "), (403, {"error": self.NEED}))
        self.assertEqual(self.sign("kid_one", "AAAA-BBBB-CCCC-DDDD"), (403, {"error": self.BAD}))
        old = self.make(hours=24)
        raw = self.stored()
        for v in raw.values():
            v["expires"] = int(time.time()) - 1
        self.put(raw)
        self.assertEqual(self.sign("kid_one", old), (403, {"error": self.BAD}))
        self.assertEqual(self.states(), [("expired", 0, 1)])               # expired ones stay listed, marked so
        code = self.make(uses=1)
        self.assertEqual(self.sign("kid_one", code)[0], 200)
        self.assertEqual(self.sign("kid_two", code), (403, {"error": self.BAD}))
        self.assertEqual(self.states(), [("used", 1, 1), ("expired", 0, 1)])
        self.assertEqual(sorted(ts.jload(ts.USERS, {})), ["boss", "kid_one"])

    def test_a_code_as_typed(self):
        self.sign("boss")
        code = self.make()
        self.assertRegex(code, r"^[A-Z0-9]{4}(-[A-Z0-9]{4}){3}$")
        self.assertTrue(set(code.replace("-", "")) <= set(ts.APP_CODE_CHARS))
        self.assertEqual(self.sign("kid_one", " " + code.lower().replace("-", " ") + " ")[0], 200)
        self.assertEqual(self.states(), [("used", 1, 1)])                  # single use: used up

    def test_more_uses_are_counted(self):
        self.sign("boss")
        code = self.make(uses=3, label="Cousins")
        for i in range(3):
            self.assertEqual(self.sign("cousin_%d" % i, code)[0], 200)
            if i < 2:
                (row,) = self.listed().values()
                self.assertEqual((row["used"], row["max"], row["label"], row["state"]), (i + 1, 3, "Cousins", "ok"))
        self.assertEqual(self.sign("cousin_9", code), (403, {"error": self.BAD}))
        (row,) = self.listed().values()
        self.assertEqual((row["state"], row["used"]), ("used", 3))
        self.assertAlmostEqual(row["ended"], time.time(), delta=5)

    def test_revoke(self):
        self.sign("boss")
        code = self.make()
        other = self.make()
        (iid,) = [i for i, r in self.listed().items() if r["hint"] == code[-4:]]
        st, d = ts.invite_revoke({"id": iid})
        self.assertEqual(st, 200)
        self.assertEqual([r["hint"] for r in d["invites"]], [other[-4:]])
        self.assertEqual(self.sign("kid_one", code), (403, {"error": self.BAD}))
        self.assertEqual(ts.invite_revoke({"id": iid})[0], 200)             # again: nothing to do
        self.assertEqual(ts.invite_revoke({"id": "nope"})[0], 200)
        self.assertEqual(self.sign("kid_one", other)[0], 200)

    def test_taken_names_and_a_full_server_stay_hidden_without_an_invite(self):
        self.sign("boss")
        self.assertEqual(self.sign("boss"), (403, {"error": self.NEED}))     # not 409: nobody learns the name
        self.assertEqual(self.sign("boss", "AAAA-BBBB-CCCC-DDDD"), (403, {"error": self.BAD}))
        code = self.make()
        self.assertEqual(self.sign("boss", code)[0], 409)
        ts.MAX_ACCOUNTS = 1
        self.assertEqual(self.sign("kid_one"), (403, {"error": self.NEED}))
        self.assertEqual(self.sign("kid_one", code), (403, {"error": "This server is not taking new accounts right now"}))
        (row,) = self.listed().values()
        self.assertEqual(row["used"], 0)                                    # neither one used the invite up
        ts.MAX_ACCOUNTS = 2
        self.assertEqual(self.sign("kid_one", code)[0], 200)

    def test_a_single_use_code_makes_one_account_however_many_try_at_once(self):
        self.sign("boss")
        code = self.make(uses=1)
        go, out = threading.Barrier(8), []

        def racer(i):
            go.wait()
            out.append(ts.auth_signup({"username": "racer_%d" % i, "password": "a fine password", "invite": code},
                                      "10.8.0.%d" % i)[0])
        threads = [threading.Thread(target=racer, args=(i,)) for i in range(8)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(10)
        self.assertEqual(sorted(out), [200] + [403] * 7)
        self.assertEqual(len(ts.jload(ts.USERS, {})), 2)
        self.assertEqual(self.states(), [("used", 1, 1)])

    def test_invites_made_while_others_are_used_lose_nothing(self):
        self.sign("boss")
        code = self.make(uses=6)
        go, out = threading.Barrier(12), []

        def use(i):
            go.wait()
            out.append(ts.auth_signup({"username": "guest_%d" % i, "password": "a fine password", "invite": code},
                                      "10.7.0.%d" % i)[0])

        def make(i):
            go.wait()
            out.append(ts.invite_create({"hours": 24, "uses": 2, "label": "n%d" % i})[0])
        threads = [threading.Thread(target=use if i % 2 else make, args=(i,)) for i in range(12)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(10)
        self.assertEqual(out, [200] * 12)
        rows = [r for r in ts.invites_list() if r["state"] == "ok"]
        self.assertEqual(sorted(r["label"] for r in rows), sorted("n%d" % i for i in range(0, 12, 2)))
        self.assertEqual(len(ts.jload(ts.USERS, {})), 7)

    def test_the_store_keeps_the_code_for_the_owner_and_is_private(self):
        import hashlib
        self.sign("boss")
        code = self.make(label="Mum")
        with open(ts.INVITES, encoding="utf-8") as fh:
            stored = json.load(fh)
        self.assertIsInstance(stored.pop("rev"), int)
        plain = code.replace("-", "")
        (key,) = stored
        self.assertEqual(key, hashlib.sha256(plain.encode()).hexdigest())  # still looked up by its hash
        self.assertEqual(stored[key]["code"], plain)                       # kept, so it can be shown again
        if os.name == "posix":
            self.assertEqual(os.stat(ts.INVITES).st_mode & 0o777, 0o600)
        (row,) = ts.invites_list()
        self.assertEqual(set(row), {"id", "label", "hint", "created", "expires", "max", "used", "state", "ended", "code"})
        self.assertEqual((row["code"], row["state"], row["ended"]), (code, "ok", None))
        self.assertNotIn(key, json.dumps(ts.invites_list()))               # the hash is never shown
        self.assertEqual(ts.settings_view()["invites"][0]["code"], code)

    def test_invites_from_the_first_build_have_no_code_but_still_work(self):
        import hashlib
        self.sign("boss")
        plain = "ABCDEFGHJKMNPQRS"
        old = {"id": "0ld1", "label": "Old", "hint": plain[-4:], "created": int(time.time()) - 60, "expires": 0, "max": 2, "used": 0}
        self.put({hashlib.sha256(plain.encode()).hexdigest(): old})
        (row,) = ts.invites_list()
        self.assertEqual((row["code"], row["state"], row["hint"]), (None, "ok", "PQRS"))
        self.assertEqual(self.sign("kid_one", plain)[0], 200)
        self.assertEqual(self.states(), [("ok", 1, 2)])
        st, d = ts.invite_revoke({"id": "0ld1"})
        self.assertEqual((st, d["invites"]), (200, []))
        self.assertEqual(self.sign("kid_two", plain), (403, {"error": self.BAD}))

    def test_ended_invites_stay_listed_until_removed(self):
        self.sign("boss")
        used = self.make(uses=1, label="used")
        gone = self.make(hours=24, label="expired")
        live = self.make(uses=2, label="open")
        self.assertEqual(self.sign("kid_one", used)[0], 200)
        raw = self.stored()
        for v in raw.values():
            if v["label"] == "expired":
                v["expires"] = int(time.time()) - 60
        self.put(raw)
        rows = ts.invites_list()
        self.assertEqual([(r["label"], r["state"]) for r in rows], [("open", "ok"), ("used", "used"), ("expired", "expired")])
        self.assertEqual(rows[2]["ended"], raw[next(k for k, v in raw.items() if v["label"] == "expired")]["expires"])
        self.assertEqual(self.sign("kid_two", gone), (403, {"error": self.BAD}))
        # removing an ended one (the same call as revoking an open one)
        for r in rows[1:]:
            st, d = ts.invite_revoke({"id": r["id"]})
            self.assertEqual(st, 200)
        self.assertEqual([(r["label"], r["code"]) for r in ts.invites_list()], [("open", live)])
        self.assertEqual(len(self.stored()), 1)
        self.assertEqual(self.sign("kid_two", live)[0], 200)

    def test_ended_invites_are_pruned_and_the_store_stays_bounded(self):
        self.sign("boss")
        now = int(time.time())
        day = 86400

        def ended(i, t, how):
            if how == "used":
                return {"id": "u%d" % i, "label": "", "hint": "AAAA", "code": None, "created": t - 10, "expires": 0, "max": 1, "used": 1, "done": t}
            return {"id": "e%d" % i, "label": "", "hint": "AAAA", "created": t - day, "expires": t, "max": 1, "used": 0}
        raw = {"old-used": ended(0, now - 31 * day, "used"), "old-expired": ended(0, now - 31 * day, "expired"),
               "new-used": ended(1, now - 29 * day, "used"), "new-expired": ended(1, now - 29 * day, "expired"),
               "broken": {"id": "x"}, "junk": "text"}
        self.put(raw)
        self.assertEqual(sorted(r["id"] for r in ts.invites_list()), ["e1", "u1"])   # 30 days after they ended: gone
        self.assertEqual(sorted(self.stored()), ["new-expired", "new-used"])
        # at most 500 kept: the oldest ended ones go first, open ones never
        raw = {"end%d" % i: ended(i, now - 600 + i, "used") for i in range(600)}
        raw.update({"open%d" % i: {"id": "o%d" % i, "label": "", "hint": "AAAA", "created": now - 5, "expires": 0, "max": 1, "used": 0}
                    for i in range(150)})
        self.put(raw)
        rows = ts.invites_list()
        self.assertEqual(len(rows), ts.INVITE_MAX_KEPT)
        self.assertEqual(sum(r["state"] == "ok" for r in rows), 150)
        self.assertEqual(min(int(r["id"][1:]) for r in rows if r["state"] != "ok"), 250)   # the newest 350 ended ones
        self.assertEqual(len(self.stored()), ts.INVITE_MAX_KEPT)
        # ended ones don't count towards the open limit
        code = self.make()
        self.assertEqual(len(ts.invites_list()), ts.INVITE_MAX_KEPT)
        self.assertIn(code, [r["code"] for r in ts.invites_list()])

    def test_what_a_new_invite_may_be(self):
        bad = lambda **kw: ts.invite_create(kw)
        self.assertEqual(bad(hours="soon"), (400, {"error": "Bad request"}))
        self.assertEqual(bad(hours=5), (400, {"error": "Bad request"}))
        self.assertEqual(bad(uses=0), (400, {"error": "That number is out of range: 1-100"}))
        self.assertEqual(bad(uses=101), (400, {"error": "That number is out of range: 1-100"}))
        self.assertEqual(bad(uses=None), (400, {"error": "Bad request"}))
        # json.loads reads Infinity and 1e999 as float("inf"), which int() can't take
        for big in json.loads('[Infinity, -Infinity, 1e999, NaN]'):
            self.assertEqual(bad(hours=big), (400, {"error": "Bad request"}))
            self.assertEqual(bad(uses=big), (400, {"error": "Bad request"}))
        now = time.time()
        self.make(hours="168", uses="2", label="  a\x00b\u202ec\u2066" + "x" * 100)  # a <select> sends strings
        self.make(hours=0)
        rows = sorted(ts.invites_list(), key=lambda r: r["expires"])
        self.assertEqual(rows[0]["expires"], 0)
        self.assertAlmostEqual(rows[1]["expires"], now + 168 * 3600, delta=5)
        self.assertEqual(rows[1]["max"], 2)
        self.assertEqual(rows[1]["label"], ("abc" + "x" * 100)[:60])
        # at most 200 open ones
        raw = {"k%d" % i: {"id": "i%d" % i, "label": "", "hint": "AAAA", "created": 1, "expires": 0, "max": 1, "used": 0}
               for i in range(198)}
        raw.update(self.stored())
        raw.update({"d%d" % i: {"id": "d%d" % i, "label": "", "hint": "AAAA", "created": 1, "expires": 0, "max": 1, "used": 1,
                                "done": int(now)} for i in range(5)})                # used up: not open
        self.put(raw)
        self.assertEqual(bad(), (400, {"error": "There are too many open invites. Revoke some first"}))

    def test_the_code_says_what_it_filters(self):
        # the label filter names the invisible and direction characters by escape: the source holds none itself
        # (a review can see what's filtered, and no "hidden or bidirectional Unicode text" warning on the file)
        hidden = re.compile("[\u200b-\u200f\u202a-\u202e\u2066-\u2069]")
        for f in sorted((pathlib.Path(__file__).resolve().parent.parent / "server").glob("**/*.py")):
            self.assertIsNone(hidden.search(f.read_text(encoding="utf-8")), f)

    def test_settings_page_and_health(self):
        self.sign("boss")
        self.make()
        self.assertEqual(len(ts.settings_view()["invites"]), 1)
        self.assertTrue(ts.health()["invite_only"])
        ts.ACCOUNTS = ts.INVITE_ONLY = False
        self.assertIsNone(ts.settings_view()["invites"])
        self.assertFalse(ts.health()["invite_only"])

    def test_the_setting_from_the_page_and_from_the_environment(self):
        keys = ts.SETTING_KEYS + ("TUBEHAUS_AUTH",)
        env = {k: os.environ.pop(k, None) for k in keys}
        cfg = None
        if os.path.exists(ts.CONFIG):
            with open(ts.CONFIG, encoding="utf-8") as fh:
                cfg = fh.read()

        def back():
            for k, v in env.items():
                if v is None:
                    os.environ.pop(k, None)
                else:
                    os.environ[k] = v
            if cfg is None:
                if os.path.exists(ts.CONFIG):
                    os.remove(ts.CONFIG)
            else:
                with open(ts.CONFIG, "w", encoding="utf-8") as fh:
                    fh.write(cfg)
            ts._CFG = ts._cfg_read()
            ts._read_settings()
            ts._read_oidc()
        self.addCleanup(back)
        self.sign("boss")
        ts._CFG = {}
        st, d = ts.settings_save({"values": {"HT_ACCOUNTS": True, "HT_INVITE_ONLY": True}})
        self.assertEqual(st, 200, d)
        self.assertTrue(ts.INVITE_ONLY)
        self.assertEqual(ts._CFG["HT_INVITE_ONLY"], "1")
        ts.settings_save({"values": {"HT_ACCOUNTS": False, "HT_INVITE_ONLY": True}})
        self.assertFalse(ts.INVITE_ONLY)                                    # only with accounts
        os.environ.update(HT_ACCOUNTS="1", HT_INVITE_ONLY="1")
        ts.apply_settings()
        self.assertTrue(ts.INVITE_ONLY)
        st, d = ts.settings_save({"values": {"HT_INVITE_ONLY": False}})
        self.assertIn("HT_INVITE_ONLY", d["fixed"])
        self.assertTrue(ts.INVITE_ONLY)                                     # the environment wins

    # ---- single sign-on: the invite travels through the provider and counts only for a new account
    def provider(self, sub):
        """a made-up OpenID provider that signs anyone in as `sub`, while the returned context is entered"""
        import contextlib
        from unittest import mock

        class Answer:
            def __init__(self, d):
                self.d = json.dumps(d).encode()

            def read(self):
                return self.d

            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

        def urlopen(req, timeout=None):
            if req.full_url.endswith("/token"):
                return Answer({"access_token": "at"})
            return Answer({"sub": sub, "preferred_username": "sso " + sub})
        conf = {"authorization_endpoint": "https://idp.example/auth", "token_endpoint": "https://idp.example/token",
                "userinfo_endpoint": "https://idp.example/userinfo"}
        ts.OIDC, ts.OIDC_ISSUER, ts.OIDC_ID, ts.OIDC_SECRET = True, "https://idp.example", "tubehaus", ""
        stack = contextlib.ExitStack()
        stack.enter_context(mock.patch.object(ts, "_oidc_conf", lambda: conf))
        stack.enter_context(mock.patch.object(ts.urllib.request, "urlopen", urlopen))
        return stack

    def sso(self, sub, invite="", link=None, back="/y/x"):
        """one round trip to the made-up provider; returns oidc_finish's (user, gen, back) or raises"""
        with self.provider(sub):
            _, state = ts.oidc_start(back, link, invite)
            return ts.oidc_finish({"state": [state], "code": ["c"]}, state)

    def test_sso_new_accounts_need_an_invite(self):
        self.assertEqual(self.sso("first")[0], "sso_first")                 # the first account: no invite
        with self.assertRaises(ts.InviteError) as e:
            self.sso("second", back="/api/p/auth/app?c=ABCD2345")
        self.assertEqual(e.exception.back, "/api/p/auth/app?c=ABCD2345")
        with self.assertRaises(ts.InviteError):
            self.sso("second", invite="AAAA-BBBB-CCCC-DDDD")
        self.assertEqual(sorted(ts.jload(ts.USERS, {})), ["sso_first"])
        code = self.make()
        self.assertEqual(self.sso("second", invite=code.lower())[0], "sso_second")
        self.assertEqual(self.states(), [("used", 1, 1)])
        self.assertEqual(self.sso("second")[0], "sso_second")              # coming back: no invite needed

    def test_sso_linking_needs_no_invite_and_uses_none(self):
        self.sign("boss")
        code = self.make()
        self.assertEqual(self.sso("boss-at-idp", invite=code, link="boss")[0], "boss")
        self.assertEqual(len(self.listed()), 1)
        self.assertEqual(self.sso("boss-at-idp")[0], "boss")

    # ---- a write that fails half way (a full disk): a use of the invite is reserved before the account is written
    def faults(self, invites=(), users=False):
        """while the returned context is entered: the invites.json writes numbered in `invites` (from 1) fail, and with
        users=True every users.json write; what is logged is kept"""
        import contextlib
        from unittest import mock
        real_save, real_jsave, n = ts._invites_save_locked, ts.jsave, [0]

        def save(d):
            n[0] += 1
            if n[0] in invites:
                raise OSError("No space left on device")
            real_save(d)

        def jsave(p, v):
            if users and p == ts.USERS:
                raise OSError("No space left on device")
            real_jsave(p, v)
        stack = contextlib.ExitStack()
        stack.enter_context(mock.patch.object(ts, "_invites_save_locked", save))
        stack.enter_context(mock.patch.object(ts, "jsave", jsave))
        stack.enter_context(mock.patch.object(ts, "log", lambda tag, msg, *a, **k: self.logged.append(msg)))
        return stack

    def new(self, mode, name, code):
        """a new account by password or single sign-on: "ok", "failed" or "invite" (the invite was refused)"""
        if mode == "password":
            r = self.sign(name, code)
            if r[0] == 200:
                return "ok"
            if r == (403, {"error": self.BAD}):
                return "invite"
            self.assertEqual(r, (500, {"error": "Could not create the account"}))
            return "failed"
        try:
            self.assertEqual(self.sso(name, invite=code)[0], "sso_" + name)
            return "ok"
        except ts.InviteError:
            return "invite"
        except ValueError as ex:
            self.logged.append(str(ex))                               # it goes to the log
            return "failed"

    def accounts(self, mode, *names):
        return sorted(["boss"] + [n if mode == "password" else "sso_" + n for n in names])

    MODES = ("password", "sso")

    def fresh(self, uses=1):
        """a fresh start for each kind of sign-up: the owner's account and one invite (its code returned)"""
        for f in (ts.USERS, ts.INVITES):
            if os.path.exists(f):
                os.remove(f)
        ts.auth_tries.clear()
        ts.oidc_pending.clear()
        self.logged = []
        self.sign("boss")
        return self.make(uses=uses)

    def restart(self):
        """the server started again: nothing kept in memory, all from the files"""
        ts.auth_tries.clear()
        ts.oidc_pending.clear()
        ts.invites_at.update(rev=0, read=0)

    def restart_after(self, rev):
        """restart() once the clock has passed rev: quick writes in one millisecond run the revision ahead of the
        clock, and a real restart takes far longer than that (without the wait, a fast machine saw it go back)"""
        while int(time.time() * 1000) <= rev:
            time.sleep(0.001)
        self.restart()

    def pending(self):
        return [p["user"] for v in self.stored().values() for p in v.get("pending", [])]

    def no_secrets_logged(self, code, *names):
        self.assertTrue(self.logged)
        self.assertFalse([m for m in self.logged if code[-4:] in m or code.replace("-", "") in m
                          or any(n in m for n in names)])

    def test_an_invite_that_cant_be_reserved_makes_no_account(self):
        for mode in self.MODES:
            with self.subTest(mode=mode):
                code = self.fresh()
                with self.faults(invites={1}):
                    self.assertEqual(self.new(mode, "kid_one", code), "failed")
                self.assertEqual(sorted(ts.jload(ts.USERS, {})), self.accounts(mode))
                self.assertEqual(self.states(), [("ok", 0, 1)])
                self.no_secrets_logged(code, "kid_one")
                self.assertEqual(self.new(mode, "kid_two", code), "ok")
                self.assertEqual(self.states(), [("used", 1, 1)])
                self.assertEqual(self.new(mode, "kid_three", code), "invite")
                self.assertEqual(sorted(ts.jload(ts.USERS, {})), self.accounts(mode, "kid_two"))

    def test_an_account_that_cant_be_written_gives_its_reservation_back(self):
        for mode in self.MODES:
            with self.subTest(mode=mode):
                code = self.fresh()
                with self.faults(users=True):
                    self.assertEqual(self.new(mode, "kid_one", code), "failed")
                self.assertEqual(sorted(ts.jload(ts.USERS, {})), self.accounts(mode))
                self.assertEqual(self.pending(), [])
                self.assertEqual(self.states(), [("ok", 0, 1)])
                if os.name == "posix":
                    self.assertEqual(os.stat(ts.INVITES).st_mode & 0o777, 0o600)
                self.no_secrets_logged(code, "kid_one")
                self.assertEqual(self.new(mode, "kid_two", code), "ok")
                self.assertEqual(self.new(mode, "kid_three", code), "invite")
                self.assertEqual(sorted(ts.jload(ts.USERS, {})), self.accounts(mode, "kid_two"))
                self.assertEqual(self.states(), [("used", 1, 1)])

    def test_an_account_whose_use_cant_be_saved_stands_and_its_reservation_counts(self):
        for mode in self.MODES:
            with self.subTest(mode=mode):
                code = self.fresh()
                with self.faults(invites={2}):
                    self.assertEqual(self.new(mode, "kid_one", code), "ok") # the account is there: a success
                self.assertEqual(sorted(ts.jload(ts.USERS, {})), self.accounts(mode, "kid_one"))
                self.assertEqual(self.pending(), ["kid_one" if mode == "password" else "sso_kid_one"])
                self.no_secrets_logged(code, "kid_one")
                # after a restart the first read turns the reservation into a use
                self.restart()
                self.assertEqual(self.states(), [("used", 1, 1)])
                self.assertEqual(self.pending(), [])
                self.assertEqual([v["used"] for v in self.stored().values()], [1])
                self.assertEqual(ts.invite_check(code), {"state": "used"})
                self.assertEqual(self.new(mode, "kid_two", code), "invite")  # still one account only
                self.assertEqual(sorted(ts.jload(ts.USERS, {})), self.accounts(mode, "kid_one"))

    def test_a_reservation_left_without_an_account_counts_until_it_is_dropped(self):
        from unittest import mock
        for mode in self.MODES:
            with self.subTest(mode=mode):
                code = self.fresh()
                with self.faults(invites={2}, users=True):                   # nor can the reservation be dropped
                    self.assertEqual(self.new(mode, "kid_one", code), "failed")
                self.assertEqual(sorted(ts.jload(ts.USERS, {})), self.accounts(mode))
                self.assertEqual(len(self.pending()), 1)
                self.no_secrets_logged(code, "kid_one")
                self.restart()
                # it counts as a use: in the owner's list, for the sign-up page and for a sign-up with another name
                self.assertEqual(self.states(), [("used", 1, 1)])
                self.assertEqual(ts.invite_check(code), {"state": "used"})
                self.assertEqual(self.new(mode, "kid_two", code), "invite")
                self.assertEqual(len(self.pending()), 1)
                later = time.time() + ts.INVITE_PENDING_SECS + 1
                with mock.patch.object(ts.time, "time", lambda: later):
                    # dropped after 10 minutes; a read never fails over it, even when it can't be saved
                    with self.faults(invites=range(1, 100)):
                        self.assertEqual(self.states(), [("ok", 0, 1)])
                        self.assertEqual(ts.invite_check(code), {"state": "ok", "uses_left": 1})
                    self.assertEqual(len(self.pending()), 1)
                    self.assertEqual(self.states(), [("ok", 0, 1)])             # now saved
                    self.assertEqual(self.pending(), [])
                    self.assertEqual(self.new(mode, "kid_two", code), "ok")
                    self.assertEqual(self.new(mode, "kid_three", code), "invite")
                self.assertEqual(sorted(ts.jload(ts.USERS, {})), self.accounts(mode, "kid_two"))
                self.assertEqual(self.states(), [("used", 1, 1)])

    def test_reservations_count_against_an_invite_for_several(self):
        from unittest import mock
        for mode in self.MODES:
            with self.subTest(mode=mode):
                code = self.fresh(uses=2)
                with self.faults(invites={2}, users=True):
                    self.assertEqual(self.new(mode, "kid_one", code), "failed")
                self.assertEqual(self.states(), [("ok", 1, 2)])
                self.assertEqual(ts.invite_check(code), {"state": "ok", "uses_left": 1})
                with self.faults(invites={2}):
                    self.assertEqual(self.new(mode, "kid_two", code), "ok")
                self.assertEqual(len(self.pending()), 2)
                self.assertEqual(self.new(mode, "kid_three", code), "invite")
                self.assertEqual(sorted(ts.jload(ts.USERS, {})), self.accounts(mode, "kid_two"))
                self.assertEqual(self.states(), [("used", 2, 2)])
                self.assertEqual(self.pending(), ["kid_one" if mode == "password" else "sso_kid_one"])
                later = time.time() + ts.INVITE_PENDING_SECS + 1
                with mock.patch.object(ts.time, "time", lambda: later):
                    self.restart()
                    self.assertEqual(self.states(), [("ok", 1, 2)])
                    self.assertEqual(self.new(mode, "kid_three", code), "ok")
                    self.assertEqual(self.new(mode, "kid_four", code), "invite")
                self.assertEqual(sorted(ts.jload(ts.USERS, {})), self.accounts(mode, "kid_two", "kid_three"))
                self.assertEqual(self.states(), [("used", 2, 2)])
                self.no_secrets_logged(code, "kid_one", "kid_two")

    class Crash(BaseException):
        """the server stopped right there (killed, power gone)"""

    def test_a_crash_between_two_writes_neither_loses_nor_frees_a_use(self):
        from unittest import mock
        for mode in self.MODES:
            for at in ("account", "use"):
                with self.subTest(mode=mode, at=at):
                    code = self.fresh()
                    real_save, real_jsave = ts._invites_save_locked, ts.jsave

                    def save(d, n=[0]):
                        n[0] += 1
                        if at == "use" and n[0] == 2:
                            raise self.Crash()
                        real_save(d)

                    def jsave(p, v):
                        if at == "account" and p == ts.USERS:
                            raise self.Crash()
                        real_jsave(p, v)
                    with mock.patch.object(ts, "_invites_save_locked", save), mock.patch.object(ts, "jsave", jsave):
                        with self.assertRaises(self.Crash):
                            self.new(mode, "kid_one", code)
                    self.restart()
                    made = ["kid_one"] if at == "use" else []
                    self.assertEqual(sorted(ts.jload(ts.USERS, {})), self.accounts(mode, *made))
                    self.assertEqual(self.states(), [("used", 1, 1)])
                    self.assertEqual(self.new(mode, "kid_two", code), "invite")
                    later = time.time() + ts.INVITE_PENDING_SECS + 1
                    with mock.patch.object(ts.time, "time", lambda: later):
                        # a reservation without its account is dropped, one with it stays a use
                        self.assertEqual(self.states(), [("used", 1, 1)] if made else [("ok", 0, 1)])
                        self.assertEqual(self.pending(), [])
                        self.assertEqual(self.new(mode, "kid_two", code), "invite" if made else "ok")
                    self.assertEqual(len(ts.jload(ts.USERS, {})), 2)

    def break_users(self, how='{"boss": {"salt": "'):
        """users.json made unreadable (cut short, by default); returns what it held"""
        with open(ts.USERS, "rb") as fh:
            good = fh.read()
        with open(ts.USERS, "wb") as fh:
            fh.write(how if isinstance(how, bytes) else how.encode())
        return good

    def test_unreadable_users_drop_no_reservation(self):
        from unittest import mock
        code = self.fresh()
        with self.faults(invites={2}):
            self.assertEqual(self.new("password", "kid_one", code), "ok")
        self.assertEqual(self.pending(), ["kid_one"])
        later = time.time() + ts.INVITE_PENDING_SECS + 1
        with mock.patch.object(ts.time, "time", lambda: later):
            good = self.break_users()                            # users.json can't be read just now
            self.assertEqual(self.states(), [("used", 1, 1)])
            self.assertEqual(ts.invite_check(code), {"state": "used"})   # not "off", as with no accounts at all
            self.assertEqual(self.pending(), ["kid_one"])         # still there, so still a use
            with open(ts.USERS, "wb") as fh:
                fh.write(good)
            self.assertEqual(self.states(), [("used", 1, 1)])     # and with users.json back, a use for good
            self.assertEqual(self.pending(), [])
            self.assertEqual(self.new("password", "kid_two", code), "invite")

    def test_a_missing_users_json_is_no_accounts(self):
        from unittest import mock
        code = self.fresh()
        with self.faults(invites={2}, users=True):
            self.assertEqual(self.new("password", "kid_one", code), "failed")
        os.remove(ts.USERS)
        # no accounts at all: the reservation has none, and is dropped in time like any other
        later = time.time() + ts.INVITE_PENDING_SECS + 1
        with mock.patch.object(ts.time, "time", lambda: later):
            self.assertEqual(self.states(), [("ok", 0, 1)])
        self.assertEqual(self.pending(), [])

    def test_an_unreadable_users_json_stops_a_sign_up_and_writes_nothing(self):
        for mode in self.MODES:
            for how in ('{"boss": {"salt": "', "[]", '[{}]', b"\xff\xfe{}"):
                with self.subTest(mode=mode, how=how):
                    code = self.fresh()
                    good = self.break_users(how)
                    files = {}
                    for f in (ts.USERS, ts.INVITES):
                        with open(f, "rb") as fh:
                            files[f] = fh.read()
                    # not taken for "no accounts yet": no first account without an invite, none over the others
                    self.assertEqual(self.new(mode, "kid_one", ""), "failed")
                    self.assertEqual(self.new(mode, "kid_one", code), "failed")
                    for f, was in files.items():
                        with open(f, "rb") as fh:
                            self.assertEqual(fh.read(), was, f)
                    with self.assertRaises(ValueError):
                        ts._make_account("kid_two", "a fine password")      # the owner's way, from settings
                    with open(ts.USERS, "rb") as fh:
                        self.assertEqual(fh.read(), files[ts.USERS])
                    with open(ts.USERS, "wb") as fh:
                        fh.write(good)
                    self.assertEqual(self.states(), [("ok", 0, 1)])
                    self.assertEqual(self.new(mode, "kid_one", code), "ok")
                    self.assertEqual(sorted(ts.jload(ts.USERS, {})), self.accounts(mode, "kid_one"))

    def test_reservations_from_an_edited_or_older_file(self):
        from unittest import mock
        code, now = self.fresh(uses=5), int(time.time())
        raw = self.stored()
        (k, v), = raw.items()
        v["pending"] = ["kid", None, {"user": 7}, {"t": now}, {"user": "boss", "t": "soon"},
                        {"user": "ghost", "t": now + 10 * ts.INVITE_PENDING_SECS},       # a clock set back since
                        {"user": "fresh", "t": now - 5}, {"user": "odd", "t": 1e999}]
        old = {"id": "z", "label": "", "hint": "ABCD", "created": now, "expires": 0, "max": 1, "used": 0}
        raw.update(old=dict(old), junk={"used": 1e999, "max": 1e999, "pending": "x"},
                   junk2={"id": "x", "used": 0, "max": 1, "expires": 0, "pending": {"user": "boss"}},
                   junk3={"id": "y", "used": 1, "max": 1, "done": 1e999, "created": 1})
        self.put(raw)
        # only boss (an account) becomes a use, only the fresh one stays reserved; nothing raises
        self.assertEqual(ts.invite_check(code), {"state": "ok", "uses_left": 3})
        rows = self.listed()
        self.assertEqual(rows[v["id"]]["used"], 2)
        self.assertEqual(rows["x"]["used"], 0)                          # a "pending" that isn't a list: ignored
        self.assertNotIn("y", rows)                                     # ended at no readable time: gone
        d = self.stored()
        self.assertEqual((d[k]["used"], d[k]["pending"]), (1, [{"user": "fresh", "t": now - 5}]))
        self.assertNotIn("pending", d["junk2"])
        self.assertNotIn("junk", d)
        self.assertEqual(d["old"], old)                                 # one from the build before: as it was
        self.assertEqual(self.new("password", "kid_one", code), "ok")
        with mock.patch.object(ts.time, "time", lambda: now + ts.INVITE_PENDING_SECS + 1):
            self.assertEqual(ts.invite_check(code), {"state": "ok", "uses_left": 3})
        self.assertNotIn("pending", self.stored()[k])

    def test_a_name_taken_after_a_failed_sign_up_charges_only_its_own_invite(self):
        from unittest import mock
        for mode in self.MODES:
            with self.subTest(mode=mode):
                a = self.fresh()
                b = self.make()
                by_hint = lambda: {r["hint"]: (r["state"], r["used"]) for r in ts.invites_list()}
                with self.faults(invites={2}, users=True):
                    self.assertEqual(self.new(mode, "kid_one", a), "failed")
                self.assertEqual(self.new(mode, "kid_one", b), "ok")     # the same name, through another invite
                # the leftover on a isn't this account's (another sign-up): it counts until it's dropped, b is used
                self.assertEqual(by_hint(), {a[-4:]: ("used", 1), b[-4:]: ("used", 1)})
                self.assertEqual(len(self.pending()), 1)
                later = time.time() + ts.INVITE_PENDING_SECS + 1
                with mock.patch.object(ts.time, "time", lambda: later):
                    self.assertEqual(by_hint(), {a[-4:]: ("ok", 0), b[-4:]: ("used", 1)})
                    self.assertEqual(self.pending(), [])
                    self.assertEqual(self.new(mode, "kid_two", a), "ok")
                self.assertEqual(sorted(ts.jload(ts.USERS, {})), self.accounts(mode, "kid_one", "kid_two"))
                # a reservation from the build before (no id) doesn't take an account that has one either
                name = "kid_one" if mode == "password" else "sso_kid_one"
                c = self.make()
                raw = self.stored()
                (k,) = [k for k, v in raw.items() if v["hint"] == c[-4:]]
                raw[k]["pending"] = [{"user": name, "t": int(time.time())}]
                self.put(raw)
                self.assertEqual(by_hint()[c[-4:]], ("used", 1))
                with mock.patch.object(ts.time, "time", lambda: later):
                    self.assertEqual(by_hint()[c[-4:]], ("ok", 0))

    def test_a_reservation_never_gets_an_invite_pruned(self):
        import hashlib
        self.sign("boss")
        plain, old = "ABCDEFGHJKMNPQRS", int(time.time()) - 31 * 86400
        # a sign-up a month ago whose account and cleanup both failed: the invite reads used up since then
        held = {"id": "h1", "label": "", "hint": plain[-4:], "code": plain, "created": old - 60, "expires": 0, "max": 1,
                "used": 0, "pending": [{"user": "ghost", "t": old, "signup": "s1"}], "done": old}
        self.put({hashlib.sha256(plain.encode()).hexdigest(): held})
        good = self.break_users()          # nothing can be settled just now: it stays, and still counts
        self.assertEqual(self.states(), [("used", 1, 1)])
        self.assertEqual(len(self.stored()), 1)
        with open(ts.USERS, "wb") as fh:
            fh.write(good)
        self.assertEqual(self.states(), [("ok", 0, 1)])              # the reservation dropped first, then pruned
        self.assertEqual(self.sign("kid_one", plain)[0], 200)

    def test_invites_json_is_synced_before_and_after_its_rename(self):
        import errno
        import stat
        from unittest import mock
        if os.name != "posix":
            self.skipTest("folders are synced on POSIX only")
        self.sign("boss")
        seen, real_fsync, real_replace = [], os.fsync, os.replace

        def fsync(fd):
            seen.append("folder" if stat.S_ISDIR(os.fstat(fd).st_mode) else "file")
            real_fsync(fd)

        def replace(a, b):
            if b != ts.SECURITY:                       # (the security log: a line after it all, nothing depends on it)
                seen.append({ts.INVITES: "invites", ts.USERS: "account"}.get(b, b))
            real_replace(a, b)
        with mock.patch.object(ts.os, "fsync", fsync), mock.patch.object(ts.os, "replace", replace):
            code = self.make()
            self.assertEqual(seen, ["file", "invites", "folder"])
            del seen[:]
            self.assertEqual(self.sign("kid_one", code)[0], 200)
        # the reservation is on the disk before the account is written, the account before its use
        self.assertEqual(seen, ["file", "invites", "folder", "account", "file", "folder", "file", "invites", "folder"])

        def refused(fd, err):
            if stat.S_ISDIR(os.fstat(fd).st_mode):
                raise OSError(err, os.strerror(err))
            real_fsync(fd)
        with mock.patch.object(ts.os, "fsync", lambda fd: refused(fd, errno.EINVAL)):
            self.make()                    # a file system that can't sync a folder: left to it
        with mock.patch.object(ts.os, "fsync", lambda fd: refused(fd, errno.EIO)):
            # the owner's change is in place once invites.json is replaced: answered as done, with the list
            st, made = ts.invite_create({"uses": 1})
            self.assertEqual(st, 200, made)
            self.assertIn(made["id"], self.listed())
            self.assertEqual(made["invites_rev"], ts.invites_view()["invites_rev"])
            st, gone = ts.invite_revoke({"id": made["id"]})
            self.assertEqual(st, 200, gone)
            self.assertNotIn(made["id"], self.listed())
            self.assertNotEqual(self.sign("kid_two", self.make())[0], 200)     # a reservation must be synced
        before = self.listed()

        def full(a, b):
            raise OSError(errno.ENOSPC, os.strerror(errno.ENOSPC))
        with mock.patch.object(ts.os, "replace", full):
            self.assertEqual(ts.invite_create({"uses": 1}), (500, {"error": "The invite couldn't be saved"}))
            self.assertEqual(ts.invite_revoke({"id": next(iter(before))}),
                             (500, {"error": "The invite couldn't be removed"}))
        self.assertEqual(self.listed(), before)
        # the account can't be synced: it stands, and its reservation counts until a read settles it
        before = set(self.listed())
        code = self.make()

        def unsynced(path):
            raise OSError(errno.EIO, os.strerror(errno.EIO))
        with mock.patch.object(ts, "_fsync_file", unsynced):
            self.assertEqual(self.sign("kid_three", code)[0], 200)
        self.assertIn("kid_three", ts.jload(ts.USERS, {}))
        self.assertIn("kid_three", self.pending())
        self.assertEqual([(r["state"], r["used"]) for i, r in self.listed().items() if i not in before], [("used", 1)])
        self.assertNotIn("kid_three", self.pending())

    def test_invites_used_up_only_by_a_reservation_still_count_as_open(self):
        from unittest import mock
        self.sign("boss")
        now = int(time.time())
        raw = {"k%d" % i: {"id": "i%d" % i, "label": "", "hint": "AAAA", "created": 1, "expires": 0, "max": 1,
                           "used": 0} for i in range(ts.INVITE_MAX_OPEN - 1)}
        raw["held"] = {"id": "h", "label": "", "hint": "AAAA", "created": 1, "expires": 0, "max": 1, "used": 0,
                       "pending": [{"user": "ghost", "t": now, "signup": "s1"}]}
        self.put(raw)
        full = (400, {"error": "There are too many open invites. Revoke some first"})
        self.assertEqual(ts.invite_create({}), full)           # it works again once its reservation is dropped
        self.assertEqual(ts.invite_revoke({"id": "i0"})[0], 200)
        self.make()
        self.assertEqual(ts.invite_create({}), full)
        with mock.patch.object(ts.time, "time", lambda: now + ts.INVITE_PENDING_SECS + 1):
            self.assertEqual(sum(r["state"] == "ok" for r in ts.invites_list()), ts.INVITE_MAX_OPEN)

    def test_every_change_of_the_invites_gets_a_new_revision(self):
        from unittest import mock
        self.sign("boss")
        rev = lambda: ts.invites_view()["invites_rev"]
        r0 = rev()
        st, made = ts.invite_create({"uses": 1})
        self.assertGreater(made["invites_rev"], r0)
        self.assertEqual(rev(), made["invites_rev"])               # a read alone changes nothing
        self.assertEqual(ts.settings_view()["invites_rev"], made["invites_rev"])
        # a revoke sent first but done after a create answers with the newer list: the page draws by revision,
        # not by the order the answers come back or the requests were sent in
        st, other = ts.invite_create({"uses": 1})
        self.assertIn(made["id"], [r["id"] for r in other["invites"]])
        st, gone = ts.invite_revoke({"id": made["id"]})
        self.assertGreater(gone["invites_rev"], other["invites_rev"])
        self.assertNotIn(made["id"], [r["id"] for r in gone["invites"]])
        self.assertEqual(ts.jload(ts.INVITES, {})["rev"], gone["invites_rev"])
        self.restart()
        self.assertEqual(rev(), gone["invites_rev"])                 # kept in the file
        # a sign-up, and a read that settles a reservation, change it too
        r1, self.logged = rev(), []
        with self.faults(invites={2}):
            self.assertEqual(self.sign("kid_one", other["code"])[0], 200)
        r2 = ts.jload(ts.INVITES, {})["rev"]                          # its reservation, not yet settled
        self.assertGreater(r2, r1)
        self.assertGreater(rev(), r2)                                 # settled by this read
        self.assertEqual(self.pending(), [])
        # a file without one (an older build), or with nonsense in it, or none at all: never back
        for bad in (None, "x", -5, True):
            raw = self.stored() if bad is None else dict(self.stored(), rev=bad)
            before = rev()
            self.put(raw)
            self.restart_after(before)
            self.assertEqual(ts.invite_create({"uses": 1})[0], 200)
            self.assertGreater(rev(), before)
        before = rev()
        os.remove(ts.INVITES)
        self.restart_after(before)
        self.assertEqual(ts.invite_create({"uses": 1})[0], 200)
        self.assertEqual(len(self.stored()), 1)
        self.assertGreater(rev(), before)
        # removed or put back by hand while the server runs, or the clock set back: the list's revision never goes back
        before, old = rev(), self.stored()
        os.remove(ts.INVITES)
        self.assertGreater(rev(), before)
        st, made = ts.invite_create({"uses": 1})
        self.put(dict(old, rev=1))
        self.assertGreater(rev(), made["invites_rev"])
        before = rev()
        os.remove(ts.INVITES)
        back = time.time() - 3600
        with mock.patch.object(ts.time, "time", lambda: back):
            self.assertGreater(ts.invite_create({"uses": 1})[1]["invites_rev"], before)

    def test_a_list_carries_the_revision_it_was_read_at(self):
        """an unreadable invites.json, or an older one that can't be written back, gives a list below the one on the
        owner's page (which drops it), never one at the newest revision; a written one gives its new revision"""
        self.sign("boss")
        self.make()
        shown = ts.invites_view()
        self.assertGreater(shown["invites_rev"], 0)
        with open(ts.INVITES, "rb") as fh:
            good = fh.read()
        for how in (b"{", b"[]", b"null"):
            with self.subTest(how=how):
                with open(ts.INVITES, "wb") as fh:
                    fh.write(how)
                v = ts.invites_view()
                self.assertEqual(v["invites"], [])
                self.assertLess(v["invites_rev"], shown["invites_rev"])
        # put back by hand at an older revision, and the write back fails: labelled with that older one
        old = json.loads(good)
        self.put(dict(old, rev=1))
        self.logged = []
        with self.faults(invites={1}):
            v = ts.invites_view()
        self.assertEqual(len(v["invites"]), 1)
        self.assertEqual(v["invites_rev"], 1)
        self.assertLess(v["invites_rev"], shown["invites_rev"])
        # written back: the new revision, above every one shown before
        v = ts.invites_view()
        self.assertGreater(v["invites_rev"], shown["invites_rev"])
        self.assertEqual(ts.jload(ts.INVITES, {})["rev"], v["invites_rev"])
        self.assertEqual(ts.invites_view()["invites_rev"], v["invites_rev"])   # a read alone changes nothing

    def test_a_read_never_writes_over_an_unreadable_invites_json(self):
        self.sign("boss")
        code = self.make()
        with open(ts.INVITES, "rb") as fh:
            good = fh.read()
        for how in (good[:-5], b"[]", b"null", b"\xff\xfe{}"):
            with self.subTest(how=how):
                with open(ts.INVITES, "wb") as fh:
                    fh.write(how)
                # the owner's list, the sign-up page's check and a sign-up with the code all read it
                self.assertEqual(ts.invites_list(), [])
                self.assertEqual(ts.invite_check(code), {"state": "unknown"})
                self.assertEqual(self.sign("kid_one", code)[0], 403)
                with open(ts.INVITES, "rb") as fh:
                    self.assertEqual(fh.read(), how)
        # fixed by hand: the invite is all there and works
        with open(ts.INVITES, "wb") as fh:
            fh.write(good)
        self.assertEqual(self.sign("kid_one", code)[0], 200)

    def http(self, method, path, body=None, user=None, headers=None):
        import http.client
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        h = dict(headers or {})
        if user:
            h["Cookie"] = "%s=%s" % (ts.COOKIE, ts.session_make(user, 1))
        if body is not None:
            h["Content-Type"] = "application/json"
        conn.request(method, path, None if body is None else json.dumps(body), h)
        r = conn.getresponse()
        data = r.read()
        conn.close()
        try:
            data = json.loads(data or b"{}")
        except ValueError:
            pass
        return r.status, data, r

    def serve(self):
        srv = ts.Server(("127.0.0.1", 0), ts.H)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        self.port = srv.server_port

        def stop():
            srv.shutdown()
            srv.server_close()
            t.join(5)
        self.addCleanup(stop)

    def test_only_the_owner_makes_and_revokes_invites(self):
        self.sign("boss")
        ts.INVITE_ONLY = False
        self.sign("kid_one")
        ts.INVITE_ONLY = True
        self.serve()
        self.assertEqual(self.http("POST", "/api/p/server/invites", {"uses": 1})[0], 401)
        st, d, _ = self.http("POST", "/api/p/server/invites", {"uses": 1}, user="kid_one")
        self.assertEqual((st, d.get("need")), (403, "owner"))
        self.assertEqual(self.http("POST", "/api/p/server/invites/revoke", {"id": "x"}, user="kid_one")[0], 403)
        st, d, _ = self.http("POST", "/api/p/server/invites", {"uses": 1}, user="boss", headers={"Sec-Fetch-Site": "cross-site"})
        self.assertEqual(st, 403)
        self.assertEqual(self.listed(), {})
        st, d, _ = self.http("POST", "/api/p/server/invites", {"uses": 2, "hours": 24, "label": "Gran"}, user="boss")
        self.assertEqual(st, 200, d)
        self.assertEqual([r["label"] for r in d["invites"]], ["Gran"])
        made = d["invites_rev"]
        st, d, _ = self.http("POST", "/api/p/server/invites/revoke", {"id": d["id"]}, user="boss")
        self.assertEqual((st, d["invites"]), (200, []))
        self.assertGreater(d["invites_rev"], made)
        st, d, _ = self.http("GET", "/api/p/auth/me")
        self.assertTrue(d["invite_only"])
        ts.ACCOUNTS = ts.INVITE_ONLY = False               # a server without sign-in has no accounts to invite to
        self.assertEqual(self.http("POST", "/api/p/server/invites", {"uses": 1})[:2], (400, {"error": "Accounts are off on this server"}))

    def test_the_sign_up_page_asks_about_an_invite_before_the_form_is_sent(self):
        self.sign("boss")
        ok = self.make(uses=3, label="Secret note")
        used = self.make(uses=1, label="Secret note")
        gone = self.make(hours=24, label="Secret note")
        self.assertEqual(self.sign("kid_one", used)[0], 200)
        raw = self.stored()
        for v in raw.values():
            if v["hint"] == gone[-4:]:
                v["expires"] = int(time.time()) - 1
        self.put(raw)
        self.serve()
        ask = lambda code, **kw: self.http("POST", "/api/p/auth/invite", {"invite": code}, **kw)[:2]
        self.assertEqual(ask(ok), (200, {"state": "ok", "uses_left": 3}))
        self.assertEqual(ask(" " + ok.lower().replace("-", " ")), (200, {"state": "ok", "uses_left": 3}))
        self.assertEqual(ask(used), (200, {"state": "used"}))
        self.assertEqual(ask(gone), (200, {"state": "expired"}))
        self.assertEqual(ask("AAAA-BBBB-CCCC-DDDD"), (200, {"state": "unknown"}))
        self.assertEqual(ask(""), (200, {"state": "unknown"}))
        self.assertEqual(self.http("POST", "/api/p/auth/invite", [1, 2])[:2], (200, {"state": "unknown"}))
        # nothing about the invite but its state: no note, no code, no counts beyond what's left
        for code in (ok, used, gone):
            st, d, _ = self.http("POST", "/api/p/auth/invite", {"invite": code})
            self.assertLessEqual(set(d), {"state", "uses_left"})
            self.assertNotIn("Secret", json.dumps(d))
        # only from this site's own pages, like the sign-up itself
        self.assertEqual(ask(ok, headers={"Sec-Fetch-Site": "cross-site"})[0], 403)
        self.assertEqual(ask(ok, headers={"Origin": "https://evil.example"})[0], 403)
        # asking counts for nothing: the sign-up checks again (and uses the invite up)
        self.assertEqual(self.states()[0], ("ok", 0, 3))
        # nothing to ask when no invite is needed
        ts.INVITE_ONLY = False
        self.assertEqual(ask(ok), (200, {"state": "off"}))
        ts.INVITE_ONLY = True
        users = ts.jload(ts.USERS, {})
        os.remove(ts.USERS)                                 # no account yet: the first one needs no invite
        self.assertEqual(ask("AAAA-BBBB-CCCC-DDDD"), (200, {"state": "off"}))
        ts.jsave(ts.USERS, users)
        self.assertEqual(ask(ok), (200, {"state": "ok", "uses_left": 3}))

    def test_the_invite_question_is_rate_limited(self):
        self.sign("boss")
        code = self.make()
        self.serve()
        answers = [self.http("POST", "/api/p/auth/invite", {"invite": "AAAA-BBBB-CCCC-%04d" % i})[0] for i in range(30)]
        self.assertEqual(answers, [200] * 30)
        st, d, _ = self.http("POST", "/api/p/auth/invite", {"invite": code})
        self.assertEqual((st, d), (429, {"error": "Too many attempts. Please wait a few minutes"}))
        ts.auth_tries.clear()
        self.assertEqual(self.http("POST", "/api/p/auth/invite", {"invite": code})[:2], (200, {"state": "ok", "uses_left": 1}))

    def test_codes_are_shown_only_to_the_owner(self):
        self.sign("boss")
        ts.INVITE_ONLY = False
        self.sign("kid_one")
        ts.INVITE_ONLY = True
        code = self.make(label="Gran")
        self.serve()
        st, d, _ = self.http("GET", "/api/p/server/settings", user="boss")
        self.assertEqual(st, 200)
        self.assertEqual([(r["label"], r["code"]) for r in d["invites"]], [("Gran", code)])
        for user in (None, "kid_one"):
            st, d, _ = self.http("GET", "/api/p/server/settings", user=user)
            self.assertIn(st, (401, 403))
            self.assertNotIn(code, json.dumps(d))
            self.assertNotIn(code, json.dumps(self.http("GET", "/api/p/auth/me", user=user)[1]))
            self.assertNotIn(code.replace("-", ""), json.dumps(self.http("GET", "/api/p/health", user=user)[1]))
        st, d, _ = self.http("POST", "/api/p/server/invites", {"uses": 1}, user="boss")
        self.assertEqual(d["code"], next(r["code"] for r in d["invites"] if r["id"] == d["id"]))

    def test_sso_without_an_invite_goes_back_to_sign_up(self):
        self.sign("boss")
        self.serve()
        back = "/api/p/auth/app?c=ABCD2345"
        with self.provider("new"):
            st, _, r = self.http("GET", "/api/p/auth/oidc?r=" + ts.urllib.parse.quote(back, safe="") + "&invite=abcd-efgh-jkmn-pqrs")
            self.assertEqual(st, 302)
            state = ts.urllib.parse.parse_qs(ts.urllib.parse.urlsplit(r.getheader("Location")).query)["state"][0]
            self.assertEqual(ts.oidc_pending[state][4], "ABCDEFGHJKMNPQRS")
            st, _, r = self.http("GET", "/api/p/auth/oidc/callback?state=%s&code=c" % state,
                                 headers={"Cookie": "%s=%s" % (ts.OIDC_COOKIE, state)})
        self.assertEqual(st, 302)
        self.assertEqual(r.getheader("Location"), "/signup?sso=invite&r=" + ts.urllib.parse.quote(back, safe=""))
        self.assertEqual(sorted(ts.jload(ts.USERS, {})), ["boss"])


class KeptOnServer(unittest.TestCase):
    """#126: a downloaded video kept on the server plays from there next time."""

    def setUp(self):
        import shutil
        shutil.rmtree(ts._saved_dir(), ignore_errors=True)
        self.tmp = tempfile.mkdtemp()
        self.saved_jobs = dict(ts.ytdl_jobs)
        ts.ytdl_jobs.clear()

    def tearDown(self):
        ts.ytdl_jobs.clear()
        ts.ytdl_jobs.update(self.saved_jobs)

    def file(self, data=b"0123456789"):
        p = os.path.join(self.tmp, "out.mp4")
        with open(p, "wb") as f:
            f.write(data)
        return p

    def test_keep_list_play_delete(self):
        ts.saved_add("aaaaaaaaaaa", self.file(), "mp4", {"title": "Concert", "author": "Band", "len": 300, "height": 1080, "by": "me"})
        lst = ts.saved_list()
        self.assertEqual([v["id"] for v in lst["items"]], ["aaaaaaaaaaa"])
        self.assertEqual((lst["items"][0]["title"], lst["used"]), ("Concert", 10))
        path, ctype = ts.saved_file("aaaaaaaaaaa")
        self.assertEqual((open(path, "rb").read(), ctype), (b"0123456789", "video/mp4"))
        self.assertIsNone(ts.saved_file("bbbbbbbbbbb"))
        self.assertIsNone(ts.saved_file("../../etc/pa"))
        self.assertEqual(ts.saved_del({"id": "aaaaaaaaaaa"})[0], 200)
        self.assertFalse(os.path.exists(path))
        self.assertEqual(ts.saved_del({"id": "aaaaaaaaaaa"})[0], 404)
        self.assertEqual(ts.saved_del({"id": "../x"})[0], 400)

    def test_keeping_a_download_that_is_already_done(self):
        p = self.file(b"x" * 100)
        ts.ytdl_jobs["j1"] = {"key": ("ccccccccccc", "137", "140", "", ""), "status": "done", "prog": {}, "name": "c.mp4",
                              "t": time.time(), "path": p, "size": 100}
        code, d = ts.ytdl_start({"id": "ccccccccccc", "v": "137", "a": "140", "keep": True,
                                 "meta": {"title": "Skit", "authorId": "UC" + "a" * 22, "len": "61"}})
        self.assertEqual((code, d["job"]), (200, "j1"))
        v = ts._saved_index()["ccccccccccc"]
        self.assertEqual((v["title"], v["authorId"], v["len"], v["size"]), ("Skit", "UC" + "a" * 22, 61, 100))

    def test_auto_save_waits_for_a_stream_to_become_a_video(self):
        # #700: looked at while it was on, a stream counted as tried and was never saved
        cid, now = "UC" + "l" * 22, time.time()
        saved = {k: getattr(ts, k) for k in ("_lib_owners", "_yt_load", "_video_json", "ytdl_start")}
        state, started = {"liveNow": True}, []
        fmts = [{"type": 'video/mp4; codecs="avc1"', "resolution": "720p", "itag": "136"}, {"type": 'audio/mp4; codecs="mp4a"', "itag": "140"}]
        ts._lib_owners, ts._yt_load = lambda: [None], lambda u=None: {"subs": {cid: {}}}
        ts._video_json = lambda vid: dict(state, adaptiveFormats=fmts, lengthSeconds=600)
        ts.ytdl_start = lambda b: (started.append(b["id"]), (200, {"job": "x"}))[1]
        ts.yt_feed["items"][cid] = [{"id": "livestream1", "published": now - 3600, "title": "Live"}]
        ts.autosave_waiting.clear()
        try:
            self.assertTrue(ts.autosave_once())                          # on: later
            self.assertFalse(ts.autosave_once())                         # not again at once
            due = lambda: ts.autosave_waiting.update(livestream1=(0, now))
            state.clear(); state["isPostLiveDvr"] = True; due()
            ts.yt_feed["items"][cid][0]["published"] = now - 3 * 86400   # set up days before it ended
            ts.autosave_once()
            self.assertEqual(started, [])
            state.clear(); due()
            ts.autosave_once()
            self.assertEqual(started, ["livestream1"])
            self.assertFalse(ts.autosave_once())                         # tried, once
        finally:
            for k, v in saved.items():
                setattr(ts, k, v)
            ts.yt_feed["items"].pop(cid, None)
            ts.autosave_waiting.clear()

    def test_ranges(self):
        ts.saved_add("ddddddddddd", self.file(), "webm", {})
        path, ctype = ts.saved_file("ddddddddddd")
        self.assertEqual(ctype, "video/webm")

        class Fake:
            command = "GET"

            def __init__(s, rng):
                import io
                s.headers, s.wfile, s.out = {"Range": rng} if rng else {}, io.BytesIO(), {}
                s.code = None

            def send_response(s, c):
                s.code = c

            def send_header(s, k, v):
                s.out[k] = v

            def end_headers(s):
                pass
        for rng, code, body, cr in ((None, 200, b"0123456789", None), ("bytes=2-4", 206, b"234", "bytes 2-4/10"),
                                    ("bytes=7-", 206, b"789", "bytes 7-9/10"), ("bytes=-2", 206, b"89", "bytes 8-9/10"),
                                    ("bytes=20-", 416, b"", "bytes */10")):
            f = Fake(rng)
            ts.H.send_file_range(f, path, ctype)
            self.assertEqual((f.code, f.wfile.getvalue(), f.out.get("Content-Range")), (code, body, cr), rng)

    def test_public_instances_keep_nothing(self):
        ts.PUBLIC_MODE = True
        try:
            self.assertTrue(ts.public_blocked("GET", "/api/p/yt/saved"))
            self.assertTrue(ts.public_blocked("GET", "/api/p/yt/saved/file"))
            self.assertTrue(ts.public_blocked("POST", "/api/p/yt/saved/del"))
            self.assertFalse(ts.health()["keep_on_server"])
        finally:
            ts.PUBLIC_MODE = False


class KeptWithoutYouTube(unittest.TestCase):
    """#555: a kept video opens with its details and pictures when YouTube no longer has it."""
    VID = "eeeeeeeeeee"

    def setUp(self):
        import shutil
        shutil.rmtree(ts._saved_dir(), ignore_errors=True)
        self.saved = (ts.eng_api, ts.eng_img, dict(ts.vid_cache))
        ts.vid_cache.clear()
        fd, f = tempfile.mkstemp()
        os.write(fd, b"0123456789")
        os.close(fd)
        ts.saved_add(self.VID, f, "mp4", {"title": "Concert", "author": "Band", "authorId": "UC" + "b" * 22, "len": 300})
        self.gone = False
        ts.eng_api = lambda path, qs, *a, **k: (404, {"error": "Video unavailable"}) if self.gone else (200, {
            "videoId": self.VID, "title": "Concert (live)", "author": "Band", "description": "The set list", "lengthSeconds": 300,
            "adaptiveFormats": [{"url": "https://x"}], "recommendedVideos": [{"videoId": "a"}],
            "authorThumbnails": [{"url": "https://yt3.ggpht.com/pic=s48", "width": 48}, {"url": "https://yt3.ggpht.com/pic=s176", "width": 176}]})
        self.asked = []

        def img(path):
            self.asked.append(path)
            return (404, "text/plain", b"") if "maxres" in path or self.gone else (200, "image/jpeg", path.encode())
        ts.eng_img = img

    def tearDown(self):
        import shutil
        ts.eng_api, ts.eng_img, cache = self.saved
        ts.vid_cache.clear()
        ts.vid_cache.update(cache)
        shutil.rmtree(ts._saved_dir(), ignore_errors=True)

    def test_it_opens_from_the_kept_copy(self):
        self.assertTrue(ts.saved_keep_info(self.VID))
        self.gone = True
        code, body = ts.vid_fetch("/api/v1/videos/" + self.VID + "?hl=de")
        d = json.loads(body)
        self.assertEqual((code, d["title"], d["description"], d["adaptiveFormats"], d["recommendedVideos"]),
                         (200, "Concert (live)", "The set list", [], []))
        self.assertEqual(ts.saved_pic(self.VID), ("/vi/%s/hqdefault.jpg" % self.VID).encode())
        self.assertEqual(ts.saved_pic(self.VID, "ch.jpg"), b"/ggpht/pic=s176")
        self.assertIn(self.VID, d["authorThumbnails"][0]["url"])
        self.assertFalse(ts.vid_cache)                    # YouTube is asked again the next time
        ts.saved_del({"id": self.VID})
        self.assertEqual(os.listdir(ts._saved_dir()), ["index.json"])
        self.assertEqual(ts.vid_fetch("/api/v1/videos/" + self.VID)[0], 404)

    def test_one_kept_before_has_its_title_at_least(self):
        self.gone = True
        self.assertFalse(ts.saved_keep_info(self.VID))
        d = json.loads(ts.vid_fetch("/api/v1/videos/" + self.VID)[1])
        self.assertEqual((d["title"], d["author"], d["lengthSeconds"], d["authorThumbnails"]), ("Concert", "Band", 300, []))
        self.assertEqual(ts.vid_fetch("/api/v1/videos/fffffffffff")[0], 404)      # not kept: the error, as before

    def test_nothing_on_a_public_instance(self):
        self.gone, ts.PUBLIC_MODE = True, True
        try:
            self.assertEqual(ts.vid_fetch("/api/v1/videos/" + self.VID)[0], 404)
        finally:
            ts.PUBLIC_MODE = False


class SharedPlaylists(unittest.TestCase):
    """#668: a playlist other accounts of the server add to; it stays in its owner's library."""
    V = {"id": "jNQXAC9IVRw", "title": "Me at the zoo"}
    W = {"id": "dQw4w9WgXcQ", "title": "Song"}

    def setUp(self):
        self.saved = (ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, getattr(ts._req, "user", None), ts.jload(ts.USERS, {}))
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE = True, False, False
        ts.jsave(ts.USERS, {"sh_anna": {}, "sh_ben": {}, "sh_eve": {}})
        self.clean()
        self.hp = self.post("sh_anna", "pl/new", title="Family", video=self.V)[1]["id"]
        self.sh = "SH%s-sh_anna" % self.hp[2:]

    def tearDown(self):
        self.clean()
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, ts._req.user, users = self.saved
        ts.jsave(ts.USERS, users)

    def clean(self):
        import shutil
        for u in ("sh_anna", "sh_ben", "sh_eve"):
            shutil.rmtree(ts._udir(u), ignore_errors=True)
            os.makedirs(ts._udir(u))
        if os.path.exists(ts.SHARED):
            os.remove(ts.SHARED)

    def post(self, me, path, /, **b):
        ts._req.user = me
        return ts.ytlib_post("/api/p/yt/" + path, b)

    def lib(self, user):
        ts._req.user = user
        return ts.ytlib_get()

    def pl(self, user, pid):
        ts._req.user = user
        return ts.ytlib_query("/api/p/yt/pl", {"id": pid})

    def join(self):
        self.assertEqual(self.post("sh_anna", "pl/invite", id=self.hp, user=" SH_Ben ")[1]["invited"], ["sh_ben"])
        self.assertEqual(self.post("sh_ben", "pl/join", id=self.sh, on=True)[0], 200)

    def test_only_after_saying_yes(self):
        self.post("sh_anna", "pl/invite", id=self.hp, user="sh_ben")
        self.assertEqual(self.lib("sh_ben")["playlistInvites"], [{"id": self.sh, "title": "Family", "owner": "sh_anna"}])
        self.assertNotIn(self.sh, self.lib("sh_ben")["playlists"])
        self.assertIn("error", self.pl("sh_ben", self.sh))
        self.assertEqual(self.post("sh_ben", "list", list=self.sh, video=self.W, on=True)[0], 404)
        self.post("sh_ben", "pl/join", id=self.sh, on=False)
        self.assertEqual(self.lib("sh_ben")["playlistInvites"], [])
        self.assertEqual(self.post("sh_ben", "pl/join", id=self.sh, on=True)[0], 404)     # no invitation any more

    def test_both_add_and_remove(self):
        self.join()
        self.assertEqual(self.lib("sh_ben")["playlists"][self.sh]["shared"], {"owner": "sh_anna", "people": 1})
        code, r = self.post("sh_ben", "list", list=self.sh, video=self.W, on=True)
        self.assertEqual((code, r["playlist"]["count"]), (200, 2))
        items = self.pl("sh_anna", self.hp)["items"]
        self.assertEqual([(x["id"], x.get("by")) for x in items], [(self.V["id"], None), (self.W["id"], "sh_ben")])
        self.assertEqual(self.pl("sh_ben", self.sh)["members"], ["sh_ben"])
        self.assertEqual(self.post("sh_ben", "pl/move", id=self.sh, **{"from": 1, "to": 0})[0], 200)
        self.assertEqual(self.pl("sh_anna", self.hp)["items"][0]["id"], self.W["id"])
        self.assertEqual(self.post("sh_ben", "list", list=self.sh, video=self.V, on=False)[1]["playlist"]["count"], 1)
        self.assertEqual(self.lib("sh_anna")["playlists"][self.hp]["count"], 1)
        self.assertEqual(ts._yt_load("sh_ben")["playlists"], {})              # nothing of it in the other library

    def test_the_bell_tells_of_invitations_and_additions(self):
        news = lambda user: (setattr(ts._req, "user", user), ts.ytlib_query("/api/p/yt/pl/news", {}))[1]
        self.post("sh_anna", "pl/invite", id=self.hp, user="sh_ben")
        self.assertEqual(news("sh_ben"), {"invites": [{"id": self.sh, "title": "Family", "owner": "sh_anna"}], "added": []})
        self.post("sh_ben", "pl/join", id=self.sh, on=True)
        self.assertEqual(news("sh_ben"), {"invites": [], "added": []})        # (what was in it before isn't news)
        self.post("sh_ben", "list", list=self.sh, video=self.W, on=True)
        self.assertEqual([(x["list"], x["by"], x["id"], x["title"], x["video"]) for x in news("sh_anna")["added"]],
                         [(self.hp, "sh_ben", self.W["id"], "Family", "Song")])
        self.assertEqual(news("sh_ben")["added"], [])                          # not one's own
        self.assertEqual(news("sh_eve"), {"invites": [], "added": []})
        lib = ts._yt_load("sh_anna")
        lib["playlists"][self.hp]["items"][1]["added"] -= 15 * 86400
        ts.lib_save(ts._ytlib_file("sh_anna"), lib)
        self.assertEqual(news("sh_anna")["added"], [])                         # two weeks old

    def test_the_owner_decides(self):
        self.join()
        for path, b in (("pl/rename", {"title": "Mine"}), ("pl/del", {})):
            self.assertEqual(self.post("sh_ben", path, id=self.sh, **b)[0], 403)
        self.assertEqual(self.post("sh_ben", "pl/invite", id=self.sh, user="sh_eve")[0], 404)
        self.assertEqual(self.post("sh_anna", "pl/invite", id=self.hp, user="nobody_here")[0], 404)
        self.post("sh_anna", "pl/uninvite", id=self.hp, user="sh_ben")
        self.assertNotIn(self.sh, self.lib("sh_ben")["playlists"])
        self.assertEqual(self.post("sh_ben", "list", list=self.sh, video=self.W, on=True)[0], 404)

    def test_others_see_nothing(self):
        self.join()
        self.assertEqual((self.lib("sh_eve")["playlists"], self.lib("sh_eve")["playlistInvites"]), ({}, []))
        self.assertIn("error", self.pl("sh_eve", self.sh))
        for path, b in (("list", {"list": self.sh, "video": self.W, "on": True}), ("pl/move", {"id": self.sh, "from": 0, "to": 0}),
                        ("pl/join", {"id": self.sh, "on": True})):
            self.assertEqual(self.post("sh_eve", path, **b)[0], 404, path)
        self.assertIn("error", self.pl("sh_eve", self.hp))

    def test_deleted_playlist_and_account(self):
        self.join()
        self.post("sh_anna", "pl/del", id=self.hp)
        self.assertEqual(ts._shared_load(), {})
        self.assertEqual(self.lib("sh_ben")["playlists"], {})
        self.hp = self.post("sh_anna", "pl/new", title="Two")[1]["id"]
        self.sh = "SH%s-sh_anna" % self.hp[2:]
        self.join()
        ts.shared_forget("sh_anna")
        self.assertEqual(ts._shared_load(), {})

    def test_not_without_accounts_or_on_a_public_instance(self):
        ts.PUBLIC_MODE = True
        self.assertEqual(self.post("sh_anna", "pl/invite", id=self.hp, user="sh_ben")[0], 403)
        ts.PUBLIC_MODE, ts.ACCOUNTS = False, False
        self.assertEqual(self.post(None, "pl/invite", id=self.hp, user="sh_ben")[0], 403)


class PublicAccounts(unittest.TestCase):
    """A public instance's accounts keep their library on it; visitors without one keep theirs in the browser."""
    CID = "UC" + "p" * 22

    def setUp(self):
        self.saved = (ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, getattr(ts._req, "user", None), ts._yt_import_fill,
                      ts.jload(ts.USERS, {}))
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, ts._req.user = True, False, True, None
        ts._yt_import_fill = lambda *a: None          # no network in tests
        self.addCleanup(shutil.rmtree, os.path.join(ts.STATE, "users", "pa_anna"), True)

    def tearDown(self):
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, ts._req.user, ts._yt_import_fill, users = self.saved
        ts.jsave(ts.USERS, users)

    def importing(self):
        return ts.ytlib_import({"text": "Channel Id,Channel Url,Channel Title\n" + self.CID + ",x,Dogs\n"})

    def test_visitors_without_an_account_keep_nothing_here(self):
        self.assertFalse(ts.own_lib())
        for m, p in (("GET", "/api/p/yt/lib"), ("POST", "/api/p/yt/sub"), ("GET", "/api/p/yt/mstate"), ("GET", "/api/p/yt/home")):
            self.assertTrue(ts.public_blocked(m, p), (m, p))
        self.assertTrue(self.importing()[1]["dry"])

    def test_an_account_has_its_library_here(self):
        ts._req.user = "pa_anna"
        self.assertTrue(ts.own_lib())
        for m, p in (("GET", "/api/p/yt/lib"), ("POST", "/api/p/yt/sub"), ("GET", "/api/p/yt/mstate"), ("GET", "/api/p/yt/home"),
                     ("POST", "/api/p/yt/rec/sig"), ("GET", "/api/p/yt/feed")):
            self.assertFalse(ts.public_blocked(m, p), (m, p))
        # files on the server stay closed
        for m, p in (("POST", "/api/p/yt/dl"), ("GET", "/api/p/yt/saved"), ("GET", "/latest_version")):
            self.assertTrue(ts.public_blocked(m, p), (m, p))
        code, r = self.importing()
        self.assertEqual(code, 200)
        self.assertFalse(r.get("dry"))
        self.assertIn(os.path.join("users", "pa_anna"), ts._ytlib_file())
        self.assertIn(self.CID, ts._yt_load()["subs"])
        self.assertTrue(ts.health()["library_on_server"])

    def test_an_account_deletes_itself(self):
        salt = b"\1" * 16
        ts.jsave(ts.USERS, dict(self.saved[5], pa_anna={"salt": salt.hex(), "hash": ts._pw_hash("long secret", salt), "gen": 1}))
        ts._req.user = "pa_anna"
        self.importing()
        self.assertEqual(ts.auth_delete({"password": "nope"}, "pa_anna", "192.0.2.9")[0], 403)
        self.assertEqual(ts.auth_delete({"password": "long secret"}, "pa_anna", "192.0.2.9"), (200, {"ok": True}))
        self.assertNotIn("pa_anna", ts.jload(ts.USERS, {}))
        self.assertFalse(os.path.exists(os.path.join(ts.STATE, "users", "pa_anna")))
        ts.PUBLIC_MODE = False                        # a household's accounts are the owner's to remove
        self.assertEqual(ts.auth_delete({"password": "x"}, "pa_bob", "192.0.2.9")[0], 403)


@unittest.skipUnless(ts.cipher(), "needs pycryptodomex (comes with yt-dlp)")
class LockedLibraries(unittest.TestCase):
    """HT_ENCRYPT: a member's library is on the disk only locked, with a key that only the password opens"""
    PW, NEW = "a long secret", "another secret"
    CID = "UC" + "q" * 22

    def setUp(self):
        from unittest import mock
        names = ("ACCOUNTS", "GUESTS", "PUBLIC_MODE", "INVITE_ONLY", "_yt_import_fill")
        self.saved = {n: getattr(ts, n) for n in names}
        self.users = ts.jload(ts.USERS, {})
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, ts.INVITE_ONLY = True, False, True, False
        self.addCleanup(lambda: [setattr(ts, n, v) for n, v in self.saved.items()])
        self.addCleanup(lambda: ts.jsave(ts.USERS, self.users))
        self.addCleanup(self.me)
        for u in ("lk_anna", "lk_bob"):
            shutil.rmtree(os.path.join(ts.STATE, "users", u), True)
            self.addCleanup(shutil.rmtree, os.path.join(ts.STATE, "users", u), True)
        ts.jsave(ts.USERS, {"owner_x": {"salt": "00", "hash": "x", "gen": 1}})
        for d in (ts.auth_tries, ts.basic_ok, ts.basic_no, ts.basic_keys):
            d.clear()
        for p in (mock.patch.dict(os.environ, HT_ENCRYPT="1"), mock.patch.object(ts, "ROUNDS", 1000),
                  mock.patch.object(ts, "log", lambda *a, **k: None)):
            p.start()
            self.addCleanup(p.stop)

    def me(self, token=None):
        """this thread's request, as the handler sets it"""
        ts._req.user, ts._req.key = ts.session_open(token) if token else (None, None)
        return ts._req.user

    def signup(self, user="lk_anna"):
        code, d = ts.auth_signup({"username": user, "password": self.PW}, "192.0.2.%d" % len(user))
        self.assertEqual(code, 200)
        self.assertEqual(self.me(d["cookie"]), user)
        return d["cookie"]

    def login(self, pw=None, user="lk_anna"):
        code, d = ts.auth_login({"username": user, "password": pw or self.PW}, "192.0.2.77")
        self.assertEqual(code, 200)
        return d["cookie"]

    def plain_account(self):
        """an account from before, its library a plain file"""
        salt = b"\1" * 16
        ts.jsave(ts.USERS, dict(ts.jload(ts.USERS, {}), lk_anna={"salt": salt.hex(), "hash": ts._pw_hash(self.PW, salt), "gen": 1}))
        lib = {"subs": {self.CID: {"name": "Dogs \u00e9\U0001f436", "at": 1}}, "hist": [{"id": "abcdefghijk", "title": "secret film"}]}
        ts.jsave(self.file(), lib)
        ts.jsave(self.file("shorts.json"), {"ch": {self.CID: 3.5}, "learn": True})
        return lib

    def file(self, name="ytlib.json", user="lk_anna"):
        return os.path.join(ts.STATE, "users", user, name)

    def disk(self):
        """every byte the server keeps about its members"""
        out = b""
        for r, _, fs in os.walk(os.path.join(ts.STATE, "users")):
            for f in fs:
                with open(os.path.join(r, f), "rb") as fh:
                    out += fh.read()
        with open(ts.USERS, "rb") as fh:
            return out + fh.read()

    def add(self, vid="abcdefghijk", title="secret film"):
        self.assertEqual(ts.ytlib_post("/yt/pos", {"id": vid, "t": 5, "len": 60, "meta": {"id": vid, "title": title}})[0], 200)

    def hist(self):
        return [h["id"] for h in ts._yt_load()["hist"]]

    def test_nothing_readable_on_the_disk(self):
        cookie = self.signup()
        self.add()
        self.assertEqual(os.listdir(os.path.dirname(self.file())), ["ytlib.enc"])
        self.assertNotIn(b"secret film", self.disk())
        self.assertNotIn(b"abcdefghijk", self.disk())
        self.assertNotIn(ts._req.key, self.disk())
        self.assertNotIn(ts.text(ts._req.key).encode(), self.disk() + cookie.encode())    # nor in the open in the token
        self.me(self.login())                                    # a sign-in on another device
        self.assertEqual(self.hist(), ["abcdefghijk"])

    def test_every_kind_of_change_and_reading(self):
        self.signup()
        self.add()
        self.assertEqual(ts._shorts_file()[-11:], "shorts.json")
        with ts.sh_lock:
            d = ts._sh_load()
            d["ch"][self.CID] = 2.0
            ts.lib_save(ts._shorts_file(), d)
        self.assertEqual(ts._sh_load()["ch"], {self.CID: 2.0})
        ts._yt_import_fill = lambda *a: None
        self.assertEqual(ts.ytlib_import({"text": "Channel Id,Channel Url,Channel Title\n" + self.CID + ",x,Dogs\n"})[0], 200)
        self.assertIn(self.CID, ts.ytlib_get()["subs"])
        back = json.loads(ts.ytlib_export("json")[2])
        self.assertEqual((back["hist"][0]["title"], back["shorts"]["ch"]), ("secret film", {self.CID: 2.0}))
        self.assertEqual(sorted(os.listdir(os.path.dirname(self.file()))), ["shorts.enc", "ytlib.enc"])

    def test_titles_after_an_import_come_in_from_another_thread(self):
        self.signup()
        self.add(title="")
        ans = json.dumps({"title": "Found", "author": "A", "authorId": self.CID, "lengthSeconds": 9})
        old, ts._inv = ts._inv, lambda *a, **k: ans
        self.addCleanup(setattr, ts, "_inv", old)
        t = threading.Thread(target=self.saved["_yt_import_fill"], args=(False, ["abcdefghijk"], "lk_anna", ts._req.key))
        t.start()
        t.join(10)
        self.assertEqual(ts._yt_load()["hist"][0]["title"], "Found")

    def test_an_account_from_before_is_locked_when_it_signs_in(self):
        lib = self.plain_account()
        old = ts.session_make("lk_anna", 1)
        self.assertEqual(self.me(old), "lk_anna")                # until then everything is as it was
        self.assertEqual(self.hist(), ["abcdefghijk"])
        new = self.login()
        self.assertEqual(sorted(os.listdir(os.path.dirname(self.file()))), ["shorts.enc", "ytlib.enc"])
        self.assertEqual(self.me(new), "lk_anna")
        got = ts._yt_load()
        self.assertEqual({k: got[k] for k in lib}, lib)
        self.assertEqual(ts._sh_load()["ch"], {self.CID: 3.5})
        self.assertIsNone(self.me(old))                          # the other device signs in once more
        self.assertNotIn(b"secret film", self.disk())

    def test_stopped_half_way_nothing_is_lost(self):
        from unittest import mock
        self.plain_account()
        with mock.patch.object(ts, "lib_lock_files", side_effect=OSError("disk full")):
            self.me(self.login())
        self.assertEqual(os.listdir(os.path.dirname(self.file())).count("ytlib.json"), 1)
        self.assertEqual(self.hist(), ["abcdefghijk"])           # read as before
        self.add("bbbbbbbbbbb", "two")                          # and locked with its next change
        self.assertEqual(self.hist(), ["bbbbbbbbbbb", "abcdefghijk"])
        self.assertFalse(os.path.exists(self.file()))
        # both there (stopped after the locked one was written): the locked one is newer
        ts.jsave(self.file(), {"hist": []})
        self.assertEqual(len(self.hist()), 2)
        with mock.patch.object(ts.os, "replace", side_effect=OSError("disk full")):
            self.assertRaises(OSError, self.add, "ccccccccccc")
        self.assertEqual(len(self.hist()), 2)

    def test_a_library_that_does_not_open_is_never_written_over(self):
        self.signup()
        self.add()
        with open(self.file("ytlib.enc"), "rb") as f:
            whole = f.read()
        ts._req.key = b"\0" * 32
        self.assertRaises(ValueError, self.add, "bbbbbbbbbbb")
        ts._req.key = None
        self.assertRaises(ts.Locked, self.add, "bbbbbbbbbbb")
        self.assertRaises(ts.Locked, ts.lib_save, ts._ytlib_file(), {})
        with open(self.file("ytlib.enc"), "rb") as f:
            self.assertEqual(f.read(), whole)

    def test_one_members_file_does_not_open_as_anothers(self):
        self.signup("lk_bob")
        self.add()
        bob = ts._req.key
        self.signup()
        self.add("bbbbbbbbbbb")
        self.assertRaises(ts.Locked, ts._yt_load, "lk_bob")
        shutil.copy(self.file("ytlib.enc", "lk_bob"), self.file("ytlib.enc"))
        self.assertRaises(ValueError, ts._yt_load)
        ts._req.key = bob
        self.assertRaises(ValueError, ts._yt_load)               # bob's key, but the file says whose it is

    def test_a_new_password_keeps_the_library(self):
        old = self.signup()
        self.add()
        self.assertEqual(ts.auth_password({"old": "nope nope", "new": self.NEW}, "lk_anna", "192.0.2.9")[0], 403)
        code, d = ts.auth_password({"old": self.PW, "new": self.NEW}, "lk_anna", "192.0.2.9")
        self.assertEqual(code, 200)
        self.assertEqual(self.me(ts.session_make("lk_anna", 2, d["key"])), "lk_anna")
        self.assertEqual(self.hist(), ["abcdefghijk"])
        self.assertIsNone(self.me(old))
        self.assertEqual(ts.auth_login({"username": "lk_anna", "password": self.PW}, "192.0.2.8")[0], 401)
        self.me(self.login(self.NEW))
        self.assertEqual(self.hist(), ["abcdefghijk"])

    def test_a_new_password_for_an_account_from_before(self):
        self.plain_account()
        code, d = ts.auth_password({"old": self.PW, "new": self.NEW}, "lk_anna", "192.0.2.9")
        self.me(ts.session_make("lk_anna", 2, d["key"]))
        self.assertEqual(self.hist(), ["abcdefghijk"])
        self.me(self.login(self.NEW))
        self.assertEqual(self.hist(), ["abcdefghijk"])
        self.assertFalse(os.path.exists(self.file()))

    def test_the_owner_sets_a_password_but_opens_nothing(self):
        from unittest import mock
        self.signup()
        self.add()
        with mock.patch.object(ts, "settings_owner", lambda: "owner_x"):
            code, d = ts.users_act({"user": "lk_anna", "act": "password"})
        self.assertEqual((code, d["library_lost"]), (200, True))
        self.me(self.login(d["password"]))
        self.assertEqual(self.hist(), [])
        self.add("bbbbbbbbbbb", "new start")
        self.assertEqual(self.hist(), ["bbbbbbbbbbb"])
        self.assertTrue(any(".old-" in f for f in os.listdir(os.path.dirname(self.file()))))

    def test_apps_that_send_the_password(self):
        self.plain_account()
        for _ in range(3):
            self.assertEqual(ts.basic_account("LK_anna", self.PW, "192.0.2.5"), "lk_anna")
            ts._req.user, ts._req.key = "lk_anna", ts.basic_library_key("lk_anna", self.PW)
            self.assertEqual(self.hist(), ["abcdefghijk"])
        self.assertIsNone(ts.basic_library_key("lk_anna", "nope nope"))
        self.assertFalse(os.path.exists(self.file()))

    def test_a_tv_and_an_app_signed_in_with_a_code(self):
        cookie = self.signup()
        self.add()
        st, d, ck = ts.code_start(None, False, "192.0.2.20", "TV")
        self.assertEqual(ts.code_decide("allow", d["code"], "lk_anna", "192.0.2.21", "1", "lk_anna", ts._req.key)[0], 200)
        self.assertEqual(self.me(ts.code_poll(ck[0])[1]["cookie"]), "lk_anna")
        self.assertEqual(self.hist(), ["abcdefghijk"])
        self.me(cookie)
        c = ts.app_pair_start("TubeHaus", "192.0.2.22")
        self.assertEqual(ts.code_decide("allow", c, "lk_anna", "192.0.2.21", "1", "lk_anna", ts._req.key)[0], 200)
        self.assertEqual(self.me(ts.app_pair_poll(c)[1]["token"]), "lk_anna")
        self.assertEqual(self.hist(), ["abcdefghijk"])

    def test_the_whole_way_over_http(self):
        """sign-in, the cookie as it is sent, the library with it, a new password: as a browser does it"""
        import http.client
        self.plain_account()
        srv = ts.Server(("127.0.0.1", 0), ts.H)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        self.addCleanup(lambda: (srv.shutdown(), srv.server_close(), t.join(5)))

        def ask(path, body=None, cookie=""):
            c = http.client.HTTPConnection("127.0.0.1", srv.server_port, timeout=15)
            c.request("GET" if body is None else "POST", path, None if body is None else json.dumps(body),
                      {"Content-Type": "application/json", "Cookie": cookie})
            r = c.getresponse()
            d = json.loads(r.read() or b"null")
            c.close()
            return r.status, d, (r.getheader("Set-Cookie") or "").split(";")[0]
        code, d, cookie = ask("/api/p/auth/login", {"username": "lk_anna", "password": self.PW})
        self.assertEqual((code, d), (200, {"ok": True, "user": "lk_anna"}))         # and nothing about the key
        self.assertEqual(ask("/api/p/yt/hist", cookie=cookie)[1]["items"][0]["title"], "secret film")
        self.assertEqual(ask("/api/p/yt/pos", {"id": "abcdefghijk", "t": 3, "len": 60}, cookie)[0], 200)
        code, d, new = ask("/api/p/auth/password", {"old": self.PW, "new": self.NEW}, cookie)
        self.assertEqual((code, d), (200, {"ok": True}))
        self.assertEqual(ask("/api/p/yt/hist", cookie=new)[1]["total"], 1)
        self.assertEqual(ask("/api/p/yt/hist", cookie=cookie)[0], 403)               # the old cookie is over
        code, d, cookie = ask("/api/p/auth/signup", {"username": "lk_bob", "password": self.PW})
        self.assertEqual(ask("/api/p/yt/hist", cookie=cookie), (200, {"items": [], "total": 0}, ""))

    def test_tokens_that_were_changed(self):
        t = self.signup().split(".")
        other = self.signup("lk_bob").split(".")
        for bad in (t[:3] + t[4:], t[:3] + [other[3]] + t[4:], t + ["x"], t[:3], ["a"], t[:4] + ["\u00e9"]):
            self.assertEqual(ts.session_open(".".join(bad)), (None, None))

    def test_off_and_elsewhere_everything_stays_as_it_was(self):
        for public, value in ((True, ""), (True, "0"), (False, "1")):
            ts.PUBLIC_MODE = public
            os.environ["HT_ENCRYPT"] = value
            self.plain_account()
            self.assertEqual(self.login().count("."), 3)
            self.assertTrue(os.path.exists(self.file()))
        ts.PUBLIC_MODE, os.environ["HT_ENCRYPT"] = True, "1"
        self.me(self.login())
        os.environ["HT_ENCRYPT"] = "0"                          # switched off later: what is locked still opens
        self.me(self.login())
        self.assertEqual(self.hist(), ["abcdefghijk"])

    def test_deleting_the_account_takes_it_all(self):
        self.signup()
        self.add()
        self.assertEqual(ts.auth_delete({"password": self.PW}, "lk_anna", "192.0.2.9")[0], 200)
        self.assertFalse(os.path.exists(os.path.dirname(self.file())))


class LibraryFilesGoThroughOnePlace(unittest.TestCase):
    def test_no_library_file_is_read_or_written_directly(self):
        import pathlib
        root = pathlib.Path(ts.__dict__["_modules"][0].__file__).parent.parent
        for f in root.rglob("*.py"):
            for n, line in enumerate(f.read_text(encoding="utf-8").splitlines(), 1):
                if re.search(r"\b(jload|jsave|open)\((_ytlib_file|_shorts_file)", line):
                    self.fail("%s:%d: use lib_load and lib_save" % (f.name, n))


class ExactPublished(unittest.TestCase):
    """Recent videos Invidious dates at 00:00 UTC get their real time from the channel's RSS feed."""
    CID = "UC" + "a" * 22

    def setUp(self):
        self.old_get = ts.get
        self.calls = []
        ts.PUB_RSS.clear()
        ts.yt_feed["items"].clear()
        ts.RSS_DOWN["until"] = 0
        self.midnight = int(time.time()) // 86400 * 86400      # today 00:00 UTC, so within the 3 day window

    def tearDown(self):
        ts.get = self.old_get
        ts.PUB_RSS.clear()
        ts.yt_feed["items"].clear()

    def feed(self, vid, iso):
        return ('<feed xmlns="http://www.w3.org/2005/Atom" xmlns:yt="http://www.youtube.com/xml/schemas/2015">'
                "<entry><yt:videoId>%s</yt:videoId><published>%s</published></entry></feed>" % (vid, iso))

    def fake_get(self, body):
        def get(url, *a, **k):
            self.calls.append(url)
            return body
        ts.get = get

    def video(self, pub):
        return {"videoId": "vid00000001", "authorId": self.CID, "published": pub}

    def iso(self, ts_):
        return time.strftime("%Y-%m-%dT%H:%M:%S+00:00", time.gmtime(ts_))

    def test_not_midnight_is_left_alone(self):
        self.fake_get(self.feed("vid00000001", self.iso(self.midnight + 3600)))
        self.assertIsNone(ts.exact_published(self.video(self.midnight + 3600)))
        self.assertEqual(self.calls, [])

    def test_old_video_is_left_alone(self):
        old = self.midnight - 4 * 86400
        self.fake_get(self.feed("vid00000001", self.iso(old + 3600)))
        self.assertIsNone(ts.exact_published(self.video(old)))
        self.assertEqual(self.calls, [])

    def test_recent_midnight_gets_time_from_feed(self):
        exact = self.midnight + 5 * 3600 + 17 * 60
        self.fake_get(self.feed("vid00000001", self.iso(exact)))
        self.assertEqual(ts.exact_published(self.video(self.midnight)), exact)
        self.assertEqual(len(self.calls), 1)

    def test_subscription_feed_cache_is_used_before_fetching(self):
        exact = self.midnight + 7 * 3600
        ts.yt_feed["items"][self.CID] = [{"id": "other", "published": 1},
                                         {"id": "vid00000001", "published": exact}]
        self.fake_get("not xml")
        self.assertEqual(ts.exact_published(self.video(self.midnight)), exact)
        self.assertEqual(self.calls, [])

    def test_feed_time_too_far_from_the_date_is_ignored(self):
        self.fake_get(self.feed("vid00000001", self.iso(self.midnight + 2 * 86400 + 60)))
        self.assertIsNone(ts.exact_published(self.video(self.midnight)))


class UsageStats(unittest.TestCase):
    """Public instances count people and plays per hour, and nothing else."""

    def setUp(self):
        self.was = ts.PUBLIC_MODE
        ts.PUBLIC_MODE = True
        ts.stats.clear()
        ts.stats_seen.update(hour="", visitors=set(), watchers=set())

    def tearDown(self):
        ts.PUBLIC_MODE = self.was
        ts.stats.clear()

    def test_people_once_an_hour_events_each_time(self):
        for ip in ("1.2.3.4", "1.2.3.4", "5.6.7.8"):
            ts.stat("visitors", ip)
        ts.stat("watchers", "1.2.3.4"); ts.stat("watchers", "1.2.3.4")
        for _ in range(3):
            ts.stat("plays")
        ts.stat("signups")
        (row,) = ts.stats.values()
        self.assertEqual(row, {"visitors": 2, "watchers": 1, "plays": 3, "signups": 1})
        # nothing that identifies anyone is kept in the counts
        self.assertNotIn("1.2.3.4", json.dumps(ts.stats))

    def test_admin_page_sums_signups_by_day(self):
        ts.stat("plays")
        d = ts.admin_stats()
        self.assertEqual(sum(r.get("plays", 0) for r in d["hours"].values()), 1)
        self.assertIn("watching", d)
        self.assertIn("signups_by_day", d)

    def test_private_servers_count_nothing(self):
        ts.PUBLIC_MODE = False
        ts.stat("visitors", "1.2.3.4")
        self.assertEqual(ts.stats, {})


class FeedFallback(unittest.TestCase):
    """YouTube's RSS feeds go down now and then (404 for every channel): the subscription feed falls back to the
    channel's Videos tab (the built-in engine)."""
    CID = "UC" + "b" * 22

    def setUp(self):
        self.old_get, self.old_inv = ts.get, ts._inv
        self.calls = []
        ts.RSS_DOWN.update(until=0, fails=0)
        ts.yt_feed["items"].clear()

    def tearDown(self):
        ts.get, ts._inv = self.old_get, self.old_inv
        ts.RSS_DOWN.update(until=0, fails=0)
        ts.yt_feed["items"].clear()

    def fake(self, rss=None, rss_error=None, videos=None):
        inv = json.dumps({"videos": videos or [{"videoId": "inv00000001", "title": "From Invidious", "author": "Chan",
                                                "published": 1790000000, "viewCount": 5}]}).encode()
        def get(url, *a, **k):
            self.calls.append(url)
            if "feeds/videos.xml" in url:
                if rss_error:
                    raise urllib.error.HTTPError(url, rss_error, "Not Found", None, None)
                return rss
            raise AssertionError("only the RSS feed is fetched directly: " + url)

        def channel_page(path, *a, **k):
            self.calls.append(path)
            self.assertTrue(path.startswith("/api/v1/channels/%s/videos" % self.CID), path)
            return inv
        ts.get, ts._inv = get, channel_page

    def test_rss_404_uses_invidious_and_skips_rss_for_a_while(self):
        self.fake(rss_error=404)
        ts.yt_feed_one(self.CID)
        self.assertEqual([v["id"] for v in ts.yt_feed["items"][self.CID]], ["inv00000001"])
        self.assertEqual(ts.RSS_DOWN["until"], 0)    # one 404 is probably a deleted channel
        for _ in range(ts.RSS_DOWN_AFTER - 1):
            ts.yt_feed_one(self.CID)
        self.assertGreater(ts.RSS_DOWN["until"], time.time())
        self.calls.clear()
        ts.yt_feed_one(self.CID)                     # RSS is down: straight to the channel page
        self.assertFalse(any("feeds/videos.xml" in u for u in self.calls))

    def test_invidious_just_now_with_no_views_is_not_trusted(self):
        now = int(time.time())
        bogus = {"title": "Old", "author": "Chan", "published": now, "viewCount": 0}
        self.fake(rss_error=404, videos=[dict(bogus, videoId="old00000001")])
        ts.yt_feed_one(self.CID)                     # nothing known yet: no date rather than "just now"
        self.assertEqual(ts.yt_feed["items"][self.CID][0]["published"], 0)
        ts.yt_feed["items"][self.CID] = [{"id": "old00000001", "published": 1780000000, "views": 900}]
        self.fake(rss_error=404, videos=[dict(bogus, videoId="old00000001"), dict(bogus, videoId="new00000001")])
        ts.yt_feed_one(self.CID)
        got = {v["id"]: v for v in ts.yt_feed["items"][self.CID]}
        self.assertEqual((got["old00000001"]["published"], got["old00000001"]["views"]), (1780000000, 900))
        self.assertGreaterEqual(got["new00000001"]["published"], now)   # the channel was known: really new

    def test_working_rss_is_used(self):
        rss = ('<feed xmlns="http://www.w3.org/2005/Atom" xmlns:yt="http://www.youtube.com/xml/schemas/2015">'
               '<entry><yt:videoId>rss00000001</yt:videoId><title>From RSS</title>'
               '<published>2026-10-20T10:00:00+00:00</published></entry></feed>')
        self.fake(rss=rss.encode())
        ts.yt_feed_one(self.CID)
        self.assertEqual([v["id"] for v in ts.yt_feed["items"][self.CID]], ["rss00000001"])
        self.assertEqual(ts.RSS_DOWN["until"], 0)


class FeedLive(unittest.TestCase):
    """What is live now comes from the channel's Live tab: RSS lists only the newest uploads, so a stream that
    began hours or days ago was missing from Subscriptions, and one that was listed looked like an upload (#237)."""
    CID = "UC" + "l" * 22

    def setUp(self):
        self.old_api = ts.eng_api_now
        self.calls = []
        ts.feed_live.clear()
        ts.live_tried.clear()

    def tearDown(self):
        ts.eng_api_now = self.old_api
        ts.feed_live.clear()
        ts.live_tried.clear()

    def fake(self, videos=None, code=200, raises=None):
        def api(path, qs, *a, **k):
            cid = path.split("/")[4]
            self.calls.append(cid)
            self.assertEqual(path, "/api/v1/channels/%s/streams" % cid)
            if raises:
                raise raises
            return (code, {"videos": videos or []} if code == 200 else {"error": "nope"})
        ts.eng_api_now = api

    def test_live_now_is_on_top_and_an_rss_copy_is_not_shown_twice(self):
        now = time.time()
        self.fake([{"videoId": "live0000001", "title": "24/7 radio", "author": "Chan", "liveNow": True, "viewCount": 347},
                   {"videoId": "past0000001", "title": "Old stream", "published": int(now) - 3600}])
        ts.yt_feed_live(self.CID)
        st = ts.feed_live[self.CID]
        self.assertTrue(st["recent"])
        self.assertEqual([(e["id"], e["live"], e["views"]) for e in st["live"]], [("live0000001", True, 347)])
        rss = [{"id": "up000000001", "published": int(now) - 60}, {"id": "live0000001", "published": int(now) - 7200},
               {"id": "up000000002", "published": int(now) - 9000}]
        got = ts.with_live(rss, [self.CID])
        self.assertEqual([e["id"] for e in got], ["live0000001", "up000000001", "up000000002"])
        self.assertTrue(got[0]["live"])
        self.assertEqual(ts.with_live(rss, []), rss)      # not subscribed: not added

    def test_ended_stream_gets_its_length_from_the_live_tab(self):
        rss = [{"id": "past0000001", "len": 0, "lenAsked": True},
               {"id": "live0000001", "len": 0}, {"id": "soon0000001", "len": 0},
               {"id": "old00000001", "len": 90}]
        self.addCleanup(ts.yt_feed.__setitem__, "items", ts.yt_feed["items"])
        ts.yt_feed["items"] = {self.CID: rss}
        self.fake([{"videoId": "past0000001", "lengthSeconds": 11560},
                   {"videoId": "live0000001", "lengthSeconds": 100, "liveNow": True},
                   {"videoId": "soon0000001", "lengthSeconds": 120, "isUpcoming": True},
                   {"videoId": "old00000001", "lengthSeconds": 180}])
        ts.yt_feed_live(self.CID)
        self.assertEqual([e["len"] for e in rss], [11560, 0, 0, 90])
        self.addCleanup(setattr, ts, "_inv", ts._inv)
        ts._inv = lambda path, *a, **k: self.calls.append(path)
        refreshed = [{"id": "past0000001", "short": False}]
        ts._feed_lengths(self.CID, refreshed)
        self.assertEqual(refreshed[0]["len"], 11560)
        self.assertEqual(self.calls, [self.CID])

    def test_an_rss_refresh_keeps_a_length_found_while_it_was_running(self):
        self.addCleanup(ts.yt_feed.__setitem__, "items", ts.yt_feed["items"])
        ts.yt_feed["items"] = {self.CID: [{"id": "past0000001", "len": 0, "lenAsked": True}]}
        self.fake([{"videoId": "past0000001", "lengthSeconds": 11560}])
        self.addCleanup(setattr, ts, "get", ts.get)
        self.addCleanup(setattr, ts, "_inv", ts._inv)
        self.addCleanup(ts.RSS_DOWN.update, ts.RSS_DOWN.copy())
        ts.RSS_DOWN["until"] = 0
        ts.get = lambda *a: (b'<feed xmlns="http://www.w3.org/2005/Atom" xmlns:yt="http://www.youtube.com/xml/schemas/2015">'
                             b'<entry><yt:videoId>past0000001</yt:videoId></entry>'
                             b'<entry><yt:videoId>new00000001</yt:videoId></entry></feed>')

        def lengths(*a):
            ts.yt_feed_live(self.CID)  # RSS already copied the zero, then asked about the new upload
            return b'{"videos":[{"videoId":"new00000001","lengthSeconds":35}]}'
        ts._inv = lengths
        ts.yt_feed_one(self.CID)
        self.assertEqual([v["len"] for v in ts.yt_feed["items"][self.CID]], [11560, 35])

    def test_a_channel_with_many_streams_shows_its_most_watched_on_top(self):
        self.fake([{"videoId": "radio%07d" % i, "liveNow": True, "viewCount": i * 100} for i in range(1, 6)])
        ts.yt_feed_live(self.CID)
        rss = [{"id": "radio0000001", "published": 1}]
        got = ts.with_live(rss, [self.CID])
        self.assertEqual([e["id"] for e in got], ["radio0000005", "radio0000004", "radio0000003", "radio0000001"])
        self.assertTrue(got[-1]["live"])                  # live, but past the first few: marked where it is
        self.assertNotIn("live", rss[0])                  # the stored feed itself is not changed

    def test_first_seen_time_is_kept_for_every_live_stream(self):
        streams = [{"videoId": "radio%07d" % i, "liveNow": True, "viewCount": i * 100} for i in range(1, 6)]
        self.fake(streams)
        ts.yt_feed_live(self.CID)
        st = ts.feed_live[self.CID]
        self.assertEqual(len(st["seen"]), 5)              # also the two not shown on top
        st["seen"] = {k: 1000 for k in st["seen"]}
        streams[0]["viewCount"] = 99999                   # radio0000001 climbs into the top three
        ts.yt_feed_live(self.CID)
        top = ts.feed_live[self.CID]["live"]
        self.assertEqual(top[0]["id"], "radio0000001")
        self.assertEqual({e["published"] for e in top}, {1000})

    def test_channels_ordered_by_newest_live_and_streams_by_viewers_within(self):
        ts.feed_live["UC" + "a" * 22] = {"at": 0, "recent": True, "live": [
            {"id": "a_big000001", "published": 100, "views": 900}, {"id": "a_new000001", "published": 100, "views": 10}],
            "seen": {"a_big000001": 100, "a_new000001": 100, "a_off000001": 500}}   # its newest isn't on top
        ts.feed_live["UC" + "b" * 22] = {"at": 0, "recent": True, "seen": {"b_one000001": 300}, "live": [
            {"id": "b_one000001", "published": 300, "views": 50}]}
        got = ts.with_live([], ["UC" + "b" * 22, "UC" + "a" * 22])
        self.assertEqual([e["id"] for e in got], ["a_big000001", "a_new000001", "b_one000001"])
        got = ts.with_live([{"id": "a_off000001", "published": 9}], ["UC" + "a" * 22])
        self.assertTrue(got[-1]["live"])                         # live but not on top: marked where it is

    def test_how_often_the_live_tab_is_read(self):
        self.fake([{"videoId": "past0000001", "published": int(time.time()) - 400 * 86400}])
        ts.yt_feed_live(self.CID)
        self.assertFalse(ts.feed_live[self.CID]["recent"])       # streamed long ago: once a day
        self.assertFalse(ts.live_due(self.CID))
        self.assertFalse(ts.live_due(self.CID, time.time() + 3600))
        self.assertTrue(ts.live_due(self.CID, time.time() + 86401))
        ts.feed_live[self.CID]["recent"] = True                  # streams lately: every refresh
        self.assertTrue(ts.live_due(self.CID, time.time() + 900))
        self.assertTrue(ts.live_due("UC" + "z" * 22))           # never read

    def test_at_most_a_few_per_refresh_longest_unread_first(self):
        from concurrent.futures import ThreadPoolExecutor
        cids = ["UC%022d" % i for i in range(ts.LIVE_ASK_MAX + 5)]
        for i, c in enumerate(cids):                             # all due, the last ones tried longest ago
            ts.feed_live[c] = {"at": 0, "recent": True, "live": [], "seen": {}}
            ts.live_tried[c] = 10_000 - i
        self.fake([])
        with ThreadPoolExecutor(4) as ex:
            ts.yt_feed_lives(cids, ex)
        self.assertEqual(sorted(self.calls), sorted(cids[5:]))
        self.calls.clear()
        with ThreadPoolExecutor(4) as ex:                        # next refresh: the ones left out get their turn
            ts.yt_feed_lives(cids, ex)
        self.assertEqual(sorted(self.calls[:5]), sorted(cids[:5]))
        self.calls.clear()
        self.fake(code=502)                                      # never read, failing: they don't hold the others back
        bad = ["UC%022d" % (900 + i) for i in range(ts.LIVE_ASK_MAX)]
        with ThreadPoolExecutor(4) as ex:
            ts.yt_feed_lives(bad, ex)
        self.calls.clear()
        with ThreadPoolExecutor(4) as ex:
            ts.yt_feed_lives(bad + ["UC" + "n" * 22], ex)
        self.assertIn("UC" + "n" * 22, self.calls)               # the new channel gets its turn at once
        self.assertEqual(len(self.calls), ts.LIVE_ASK_MAX)

    def test_an_older_read_finishing_last_is_dropped(self):
        import threading as th
        go, started = th.Event(), th.Event()

        def slow(path, qs, *a, **k):                             # the first read sees the stream live, but is slow
            started.set()
            go.wait(5)
            return 200, {"videos": [{"videoId": "live0000001", "liveNow": True}]}
        ts.eng_api_now = slow
        t = th.Thread(target=ts.yt_feed_live, args=(self.CID,))
        t.start()
        started.wait(5)
        self.fake([])                                            # a later read: the stream has ended
        ts.yt_feed_live(self.CID)
        go.set()
        t.join(5)
        self.assertEqual(ts.feed_live[self.CID]["live"], [])     # the ended stream doesn't come back

    def test_unsubscribing_during_a_new_subscriptions_rss_read_keeps_it_out(self):
        for code in (200, 404):
            with self.subTest(code=code):
                started = []

                class Caught:                                      # the subscription's feed worker, run below by hand
                    def __init__(self, target, args=(), **k):
                        started.append((target, args))

                    def start(self):
                        pass

                def rss_read(cid):                                 # while the RSS is read, the person unsubscribes
                    ts.ytlib_post("/api/p/yt/sub", {"id": cid, "on": False})
                old = ts.threading.Thread, ts.yt_feed_one
                ts.threading.Thread = Caught
                try:
                    ts.ytlib_post("/api/p/yt/sub", {"id": self.CID, "name": "Chan", "on": True})
                finally:
                    ts.threading.Thread = old[0]
                self.assertEqual(len(started), 1)
                self.fake([{"videoId": "live0000001", "liveNow": True}], code=code)
                ts.yt_feed_one = rss_read
                try:
                    started[0][0](*started[0][1])
                finally:
                    ts.yt_feed_one = old[1]
                self.assertEqual(self.calls, [self.CID])           # the tab was read, and the answer thrown away
                self.assertNotIn(self.CID, ts.feed_live)
                self.assertNotIn(self.CID, ts._yt_load()["subs"])
                self.calls.clear()

    def test_an_older_404_finishing_last_is_dropped(self):
        import threading as th
        go, started = th.Event(), th.Event()

        def slow(path, qs, *a, **k):                               # the first read: no such tab, but slow
            started.set()
            go.wait(5)
            return 404, {"error": "nope"}
        ts.eng_api_now = slow
        t = th.Thread(target=ts.yt_feed_live, args=(self.CID,))
        t.start()
        started.wait(5)
        self.fake([{"videoId": "live0000001", "liveNow": True}])   # a later read finds it live
        ts.yt_feed_live(self.CID)
        go.set()
        t.join(5)
        self.assertEqual([e["id"] for e in ts.feed_live[self.CID]["live"]], ["live0000001"])

    def test_a_read_finishing_after_unsubscribe_is_dropped(self):
        def api(path, qs, *a, **k):
            ts.live_forget(self.CID)                             # unsubscribed while the tab was being read
            return 200, {"videos": [{"videoId": "live0000001", "liveNow": True}]}
        ts.eng_api_now = api
        ts.yt_feed_live(self.CID)
        self.assertNotIn(self.CID, ts.feed_live)
        self.fake([{"videoId": "live0000001", "liveNow": True}])
        planned = ts.live_gens([self.CID])                       # a refresh read the subscription list...
        ts.live_forget(self.CID)                                 # ...then the channel was unsubscribed
        from concurrent.futures import ThreadPoolExecutor
        with ThreadPoolExecutor(2) as ex:
            ts.yt_feed_lives([self.CID], ex, planned)
        self.assertNotIn(self.CID, ts.feed_live)
        ts.yt_feed_live(self.CID, planned[self.CID])             # also a new subscription's worker, after its RSS
        self.assertNotIn(self.CID, ts.feed_live)
        ts.yt_feed_live(self.CID)                                # subscribed again: read as usual
        self.assertIn(self.CID, ts.feed_live)

    def test_only_a_missing_live_tab_waits_a_day(self):
        self.fake([{"videoId": "live0000001", "liveNow": True}])
        ts.yt_feed_live(self.CID)
        known = dict(ts.feed_live[self.CID])
        self.fake(code=502)                                      # YouTube had a bad moment: keep what was known
        ts.yt_feed_live(self.CID)
        self.assertEqual(ts.feed_live[self.CID], known)
        self.fake(raises=OSError("timed out"))
        ts.yt_feed_live(self.CID)
        self.assertEqual(ts.feed_live[self.CID], known)
        self.fake(code=404)                                      # no such tab: nothing live, asked again tomorrow
        ts.yt_feed_live(self.CID)
        self.assertEqual(ts.feed_live[self.CID]["live"], [])
        self.assertFalse(ts.live_due(self.CID))


class Engine(unittest.TestCase):
    """The built-in YouTube engine's own reading of YouTube's texts and answers (no network)."""

    def test_local_streams(self):
        # ?local=true (Invidious clients): the stream addresses point at this server, the plain answer keeps YouTube's
        fake = {"videoId": "dQw4w9WgXcQ", "formatStreams": [], "adaptiveFormats": [
            {"itag": "140", "url": "https://rr1---sn-x.googlevideo.com/videoplayback?expire=1&itag=140"}]}
        old = ts.eng_video
        ts.eng_video = lambda vid, hl="", gl="", fast=False: fake
        try:
            code, d = ts.eng_api("/api/v1/videos/dQw4w9WgXcQ", {"local": "true"})
            self.assertEqual(code, 200)
            self.assertEqual(d["adaptiveFormats"][0]["url"],
                             "/companion/videoplayback?expire=1&itag=140&host=rr1---sn-x.googlevideo.com")
            code, d = ts.eng_api("/api/v1/videos/dQw4w9WgXcQ", {})
            self.assertTrue(d["adaptiveFormats"][0]["url"].startswith("https://"))
            self.assertTrue(fake["adaptiveFormats"][0]["url"].startswith("https://"))     # the cached copy untouched
        finally:
            ts.eng_video = old

    def test_comments_token(self):
        # the protobuf YouTube's page builds for a video's first comments page (one request instead of two)
        self.assertEqual(ts._pb_varint(300), bytes([0xAC, 0x02]))
        self.assertEqual(len(ts._pb_varint(-1)), 10)
        self.assertEqual(ts._pb([(1, 1), (2, "ab"), (3, [(1, 2)])]), bytes([0x08, 1, 0x12, 2, 0x61, 0x62, 0x1A, 2, 0x08, 2]))
        top, new = ts._comments_token("dQw4w9WgXcQ"), ts._comments_token("dQw4w9WgXcQ", newest=True)
        raw = base64.urlsafe_b64decode(top)
        self.assertEqual(raw.count(b"dQw4w9WgXcQ"), 2)
        self.assertNotEqual(top, new)
        self.assertTrue(raw.startswith(b"\x12"))

    def test_comment_edited(self):
        def page(when):
            return {"frameworkUpdates": {"entityBatchUpdate": {"mutations": [{"payload": {"commentEntityPayload": {
                        "properties": {"commentId": "c1", "publishedTime": when, "content": {"content": "ciao"}}}}}]}},
                    "onResponseReceivedEndpoints": [{"reloadContinuationItemsCommand": {
                        "continuationItems": [{"commentViewModel": {"commentId": "c1"}}]}}]}
        for when, edited, shown in (("2 giorni fa (modificato)", True, "2 giorni fa"), ("2일 전(수정됨)", True, "2일 전"),
                                    ("3 days ago (edited)", True, "3 days ago"), ("2 giorni fa", False, "2 giorni fa")):
            c = ts._comment_page(page(when))[0][0]
            self.assertEqual((c["isEdited"], c["publishedText"]), (edited, shown), when)

    def test_counts(self):
        for text, n in (("1.15 lakh views", 115000), ("1.001K views", 1001), ("1.2345K views", 1234),
                        ("1.2M views", 1200000), ("조회수 79만회", 790000), ("1,234 views", 1234), ("12万回視聴", 120000),
                        ("No views", 0), ("조회수 1.5억회", 150000000), ("1,5 mil visualizações", 1500),
                        # hl=pt; "mi" is a million there, not in hl=it's likes or at the start of a word
                        ("26,8\xa0mi de inscritos", 26800000), ("694\xa0mi de visualizações", 694000000),
                        ("1,4\xa0bi de visualizações", 1400000000), ("56.925.840 Mi piace", 56925840), ("12 miễn phí", 12),
                        # the same with the accent as a character of its own
                        ("12 bi\u0301ceps", 12), ("12 mi\u0300", 12),
                        ("2.3 млн просмотров", 2300000), ("구독자 123만명", 1230000),
                        ("13 тис. переглядів", 13000), ("1,7 млн переглядів", 1700000),
                        ("12.616 visualizzazioni", 12616), ("7,5K visualizzazioni", 7500), ("1,1\xa0Mln di visualizzazioni", 1100000),
                        # hl=ar, also in Arabic-Indic digits
                        ("25 مليون مشاهدة", 25000000), ("717 ألف مشترك", 717000), ("1.2 مليار مشاهدة", 1200000000),
                        ("3 آلاف مشاهدة", 3000), ("١٫٢ ألف مشاهدة", 1200), ("٨٥٠ مشاهدة", 850), ("1,234 مشاهدة", 1234)):
            self.assertEqual(ts.eng_count(text), n, text)
        self.assertIsNone(ts.eng_count(""))

    def test_ages(self):
        now = 2_000_000_000
        for text, sec in (("3 days ago", 3 * 86400), ("3일 전", 3 * 86400), ("Streamed 2 weeks ago", 14 * 86400),
                          ("5분 전", 300), ("1年前", 365 * 86400), ("hace 2 horas", 7200),
                          ("2 дні тому", 2 * 86400), ("17 год тому", 17 * 3600), ("1 год назад", 365 * 86400),
                          ("3 тижні тому", 21 * 86400), ("1 міс. тому", 30 * 86400), ("2 р. тому", 2 * 365 * 86400),
                          # hl=id: "minggu" is a week, not a minute; hl=pt: "mês" is a month
                          ("3 minggu yang lalu", 21 * 86400), ("há 1 mês", 30 * 86400), ("há 2 meses", 60 * 86400), ("5 min. fa", 300),
                          # as YouTube writes them with hl=hi, bn, vi, pl
                          ("12 घंटे पहले", 12 * 3600), ("1 दिन पहले", 86400), ("4 सप्ताह पहले", 28 * 86400),
                          ("2 माह पहले", 60 * 86400), ("10 वर्ष पहले", 3650 * 86400), ("46 मिनट पहले स्ट्रीम किया गया", 46 * 60),
                          ("9 ঘণ্টা আগে", 9 * 3600), ("1 দিন আগে", 86400), ("3 সপ্তাহ আগে", 21 * 86400),
                          ("2 মাস আগে", 60 * 86400), ("17 বছর পূর্বে", 17 * 365 * 86400), ("46 মিনিট আগে এ স্ট্রীম হয়েছে", 46 * 60),
                          ("18 giờ trước", 18 * 3600), ("Phát trực tiếp 4 ngày trước", 4 * 86400), ("2 tuần trước", 14 * 86400),
                          ("8 tháng trước", 240 * 86400), ("12 năm trước", 12 * 365 * 86400), ("Phát trực tiếp 46 phút trước", 46 * 60),
                          ("18 godzin temu", 18 * 3600), ("3 godziny temu", 3 * 3600), ("1 dzień temu", 86400), ("4 dni temu", 4 * 86400),
                          ("3 tygodnie temu", 21 * 86400), ("1 miesiąc temu", 30 * 86400), ("6 miesięcy temu", 180 * 86400),
                          ("1 rok temu", 365 * 86400), ("3 lata temu", 3 * 365 * 86400), ("12 lat temu", 12 * 365 * 86400),
                          ("Transmisja odbyła się 47 minut temu", 47 * 60),
                          ("20 ore fa", 20 * 3600), ("1 ora fa", 3600), ("1 giorno fa", 86400), ("Trasmesso in streaming 2 giorni fa", 2 * 86400),
                          ("2 settimane fa", 14 * 86400), ("3 mesi fa", 90 * 86400), ("1 anno fa", 365 * 86400),
                          ("2 h fa", 7200), ("1 g fa", 86400), ("2 gg fa", 2 * 86400), ("1 settimana fa", 7 * 86400), ("2 sett fa", 14 * 86400),
                          # hl=ar (#348): one and two have no digit, 11 and up take the singular
                          ("قبل 6 ساعات", 6 * 3600), ("قبل ساعة واحدة", 3600), ("قبل ساعتين", 7200), ("قبل 20 ساعة", 20 * 3600),
                          ("منذ يومين", 2 * 86400), ("قبل يوم واحد", 86400), ("قبل 3 أيام", 3 * 86400), ("قبل 15 يومًا", 15 * 86400),
                          ("قبل 45 دقيقة", 45 * 60), ("قبل 5 دقائق", 300), ("قبل دقيقتين", 120), ("قبل 30 ثانية", 30),
                          ("قبل أسبوع واحد", 7 * 86400), ("قبل أسبوعين", 14 * 86400), ("قبل 3 أسابيع", 21 * 86400),
                          ("قبل شهر واحد", 30 * 86400), ("قبل شهرين", 60 * 86400), ("قبل 4 أشهر", 120 * 86400), ("قبل 11 شهرًا", 330 * 86400),
                          ("قبل سنة واحدة", 365 * 86400), ("قبل سنتين", 2 * 365 * 86400), ("قبل 5 سنوات", 5 * 365 * 86400),
                          ("قبل عامين", 2 * 365 * 86400), ("تم البث المباشر قبل 3 ساعات", 3 * 3600)):
            self.assertEqual(now - ts.eng_ago(text, now), sec, text)
        for text, sec in (("18\u00a0min ago", 18 * 60), ("20h ago", 20 * 3600), ("13d ago", 13 * 86400), ("2w ago", 14 * 86400),
                          ("3mo ago", 90 * 86400), ("1y ago", 365 * 86400),     # the short ages next to a video
                          # the same with hl=es, fr, pt, de, pl, ru, id, tr, hi
                          ("hace 5 d", 5 * 86400), ("hace 2 sem.", 14 * 86400), ("hace 4 m", 120 * 86400), ("hace 17 a", 17 * 365 * 86400),
                          ("il y a 3\u00a0j", 3 * 86400), ("il y a 3 sem.", 21 * 86400), ("il y a 4 m.", 120 * 86400), ("il y a 15 a", 15 * 365 * 86400),
                          ("há 3 sem.", 21 * 86400), ("Transmitido há 2 sem.", 14 * 86400), ("vor 16 Std.", 16 * 3600),
                          ("3 tyg. temu", 21 * 86400), ("5 mies. temu", 150 * 86400),
                          ("54 мин. назад", 54 * 60), ("2 ч назад", 7200), ("3 нед. назад", 21 * 86400), ("4 мес. назад", 120 * 86400),
                          ("2 г. назад", 2 * 365 * 86400), ("18 л. назад", 18 * 365 * 86400),
                          ("52 mnt lalu", 52 * 60), ("2 mgg lalu", 14 * 86400), ("1 bln lalu", 30 * 86400), ("17 thn lalu", 17 * 365 * 86400),
                          ("51 dk. önce", 51 * 60), ("14 sa. önce", 14 * 3600), ("2 hf. önce yayınlandı", 14 * 86400),
                          ("54 मि॰ पहले", 54 * 60), ("4 मि॰ पहले स्ट्रीम किया गया", 240), ("10 घं॰ पहले", 10 * 3600)):
            self.assertEqual(now - ts.eng_ago(text, now), sec, text)
        for text in ("297K", "310M", "1.2B", "7", "1D", "5W", "2Y"):             # the short view counts beside them, and channel names
            self.assertEqual(ts.eng_ago(text, now), 0, text)
        for text in ("3 sem", "5 a", "4 m", "2 г.", "3 tyg.", "hace 3 a 5 personas",     # no "ago" beside it, or a range
                     "vor 3 J.", "vor 3 J", "hace 3 j", "il y a 3 d", "há 3 a", "3 sa. temu", "3 г. lalu"):     # another language's unit
            self.assertEqual(ts.eng_ago(text, now), 0, text)
        self.assertEqual(ts.eng_ago("214M views"), 0)
        for text in ("3 settembre 2024", "1 settore", "2 giornali", "6.5 ألف مشاهدة", "قبل الظهر"):     # Italian words that start like a unit
            self.assertEqual(ts.eng_ago(text, now), 0, text)

    def test_search_filters(self):
        self.assertEqual(ts._search_params({"type": "video"}), "EgIQAQ==")              # YouTube's own "Videos" filter
        self.assertEqual(ts._search_params({"features": "live"}), "EgJAAQ==")
        self.assertEqual(base64.b64decode(ts._search_params({"features": "hdr"})), bytes([0x12, 3, 0xC8, 1, 1]))   # field 25
        self.assertEqual(base64.b64decode(ts._search_params({"sort": "views", "date": "week"})), bytes([8, 3, 0x12, 2, 8, 3]))
        self.assertIsNone(ts._search_params({}))

    def test_storyboards(self):
        spec = "https://i.ytimg.com/sb/abc/storyboard3_L$L/$N.jpg?sqp=x|48#27#100#10#10#0#default#rs$A|80#45#150#10#10#2000#M$M#rs$B"
        sb = ts._storyboards(spec, "aaaaaaaaaaa")
        self.assertEqual(sb[1]["templateUrl"], "https://i.ytimg.com/sb/abc/storyboard3_L1/M$M.jpg?sqp=x&sigh=rs%24B")
        self.assertEqual((sb[1]["storyboardCount"], sb[1]["interval"], sb[1]["width"]), (2, 2000, 80))

    def test_stream_addresses(self):
        url = "https://rr1---sn-abc.googlevideo.com/videoplayback?expire=1&itag=140"
        self.assertEqual(ts.gv_url(ts._companion_url(url)), url)
        self.assertIsNone(ts.gv_url("/companion/videoplayback?itag=140&host=example.com"))   # only YouTube's video servers

    def test_items(self):
        root = {"contents": [
            {"videoRenderer": {"videoId": "aaaaaaaaaaa", "title": {"runs": [{"text": "A video"}]},
                               "longBylineText": {"runs": [{"text": "Chan", "navigationEndpoint": {"browseEndpoint": {"browseId": "UC" + "c" * 22}}}]},
                               "viewCountText": {"simpleText": "1,234 views"}, "publishedTimeText": {"simpleText": "2 days ago"},
                               "lengthText": {"simpleText": "3:05"}}},
            {"channelRenderer": {"channelId": "UC" + "d" * 22, "title": {"simpleText": "Other"},
                                 "subscriberCountText": {"simpleText": "@other"}, "videoCountText": {"simpleText": "1.5M subscribers"}}},
            {"playlistRenderer": {"playlistId": "PL123", "title": {"simpleText": "List"}, "videoCount": "12"}},
            {"continuationItemRenderer": {"continuationEndpoint": {"continuationCommand": {"token": "NEXT"}}}}]}
        items = ts.eng_items(root)
        self.assertEqual([i["type"] for i in items], ["video", "channel", "playlist"])
        v, c, p = items
        self.assertEqual((v["viewCount"], v["lengthSeconds"], v["author"], v["authorUrl"]), (1234, 185, "Chan", "/channel/UC" + "c" * 22))
        self.assertGreater(v["published"], time.time() - 3 * 86400)
        self.assertEqual((c["subCount"], c["channelHandle"]), (1500000, "@other"))
        self.assertEqual(p["videoCount"], 12)
        self.assertEqual(ts.eng_cont(root), "NEXT")

    def test_fields(self):
        self.assertEqual(ts._fields({"a": 1, "b": 2, "c": 3}, "a,c"), {"a": 1, "c": 3})
        self.assertEqual(ts._fields([{"a": 1, "b": 2}], "b"), [{"b": 2}])

    def test_description_links(self):
        d = {"content": "Hi https://x.com/y and #tag", "commandRuns": [
            {"startIndex": 3, "length": 15, "onTap": {"innertubeCommand": {"urlEndpoint": {"url": "https://www.youtube.com/redirect?q=https%3A%2F%2Fx.com%2Fy"}}}},
            {"startIndex": 23, "length": 4, "onTap": {"innertubeCommand": {"browseEndpoint": {"browseId": "FEhashtag"},
                                                                          "commandMetadata": {"webCommandMetadata": {"url": "/hashtag/tag"}}}}}]}
        self.assertEqual(ts.eng_text_html(d), 'Hi <a href="https://x.com/y">https://x.com/y</a> and <a href="/hashtag/tag">#tag</a>')


class PlaylistPages(unittest.TestCase):
    """?page=2 and on of a playlist. Built like YouTube's answers for a playlist of 321 videos (en/US, 2026-12-11), cut
    down: the videos' section ends with their "load more", and the section list has one of its own after it."""
    PL = "PL6fhs6TSspZv0F0YgsG-p7Mn189CU2XKS"

    @staticmethod
    def video(vid):
        return {"lockupViewModel": {"contentId": vid, "contentType": "LOCKUP_CONTENT_TYPE_VIDEO",
                                    "metadata": {"lockupMetadataViewModel": {"title": {"content": "Song " + vid}}}}}

    @staticmethod
    def cont(tok):
        return {"continuationItemViewModel": {"trigger": "CONTINUATION_TRIGGER_ON_ITEM_SHOWN", "continuationCommand": {
            "innertubeCommand": {"continuationCommand": {"token": tok, "request": "CONTINUATION_REQUEST_TYPE_BROWSE"}}}}}

    def first_page(self, more=True):
        videos = [self.video("a%010d" % i) for i in range(3)] + ([self.cont("VIDEOS-2")] if more else [])
        return {"contents": {"twoColumnBrowseResultsRenderer": {"tabs": [{"tabRenderer": {"content": {"sectionListRenderer": {
            "contents": [{"itemSectionRenderer": {"contents": videos}}, self.cont("OTHER")]}}}}]}}}

    def setUp(self):
        self.real_it_call, self.calls = ts.it_call, []
        ts.eng_pages.clear()
        ts.eng_pl_heads.clear()

    def tearDown(self):
        ts.it_call = self.real_it_call
        ts.eng_pages.clear()
        ts.eng_pl_heads.clear()

    def answer(self, first):
        later = {"VIDEOS-2": [self.video("b%010d" % i) for i in range(3)] + [self.cont("VIDEOS-3")],
                 "VIDEOS-3": [self.video("c%010d" % i) for i in range(2)],
                 "OTHER": [{"lockupViewModel": {"contentId": "PL" + "o" * 32, "contentType": "LOCKUP_CONTENT_TYPE_PLAYLIST",
                                                "metadata": {"lockupMetadataViewModel": {"title": {"content": "Other list"}}}}}]}

        def fake(endpoint, body, **kw):
            self.calls.append(body.get("continuation") or body.get("browseId"))
            if "browseId" in body:
                return first
            return {"onResponseReceivedActions": [{"appendContinuationItemsAction": {"continuationItems": later[body["continuation"]]}}]}
        ts.it_call = fake

    def page(self, n):
        return [(v["videoId"], v["index"]) for v in ts.eng_playlist(self.PL, {"page": str(n)}, "en", "US")["videos"]]

    def test_later_pages_go_on_from_the_videos_own_token(self):
        self.answer(self.first_page())
        self.assertEqual(self.page(1), [("a%010d" % i, i) for i in range(3)])
        self.assertEqual(self.page(2), [("b%010d" % i, 100 + i) for i in range(3)])
        self.assertEqual(self.page(3), [("c%010d" % i, 200 + i) for i in range(2)])
        self.assertNotIn("OTHER", self.calls)
        ts.eng_pages.clear()                     # page 2 asked first, without page 1 before it
        self.assertEqual([v for v, i in self.page(2)], ["b%010d" % i for i in range(3)])

    def test_says_whether_a_next_page_has_videos(self):
        self.answer(self.first_page())
        has = lambda n: ts.eng_playlist(self.PL, {"page": str(n)}, "en", "US")["hasMore"]
        self.assertEqual([has(1), has(2), has(3), has(4)], [True, True, False, False])
        ts.eng_pages.clear()                     # a later page first, its tokens walked to
        self.assertEqual([has(3), has(2)], [False, True])
        ts.eng_pages.clear()
        self.answer(self.first_page(more=False))
        self.assertFalse(has(1))

    def test_short_playlist_has_no_second_page(self):
        # no "load more" among the videos: page 2 is empty without asking YouTube for the section list's one
        self.answer(self.first_page(more=False))
        self.page(1)
        self.calls.clear()
        self.assertEqual(self.page(2), [])
        self.assertEqual(self.calls, [])

    def titled(self, title):
        first = self.first_page()
        first["metadata"] = {"playlistMetadataRenderer": {"title": title}}
        return first

    def title(self, n):
        return ts.eng_playlist(self.PL, {"page": str(n)}, "en", "US")["title"]

    def test_later_pages_keep_page_1s_header(self):
        self.answer(self.titled("Long list"))
        self.page(1)
        self.calls.clear()
        self.assertEqual([self.title(2), self.title(3)], ["Long list", "Long list"])
        self.assertEqual(self.calls, ["VIDEOS-2", "VIDEOS-3"])     # page 1 isn't asked again for its header

    def test_a_kept_header_is_asked_again_after_15_minutes(self):
        self.answer(self.titled("Long list"))
        self.page(1)
        self.answer(self.titled("Renamed"))
        self.assertEqual(self.title(2), "Long list")
        when, head = ts.eng_pl_heads[(self.PL, "en")]
        ts.eng_pl_heads[(self.PL, "en")] = (when - 901, head)
        self.calls.clear()
        self.assertEqual(self.title(2), "Renamed")
        self.assertEqual(self.calls, ["VIDEOS-2", "VL" + self.PL])


class TopicPages(unittest.TestCase):
    """YouTube's topic pages (Music, Live, ...): shelves read from its browse answer."""

    def test_a_number_in_the_channels_name_is_not_the_views(self):
        # next to a video, December 2026: the channel's name is not linked
        part = lambda *t: {"metadataParts": [{"text": {"content": x}} for x in t]}
        v = {"lockupViewModel": {"contentId": "a" * 11, "contentType": "LOCKUP_CONTENT_TYPE_VIDEO", "metadata": {"lockupMetadataViewModel": {
            "title": {"content": "Film"}, "metadata": {"contentMetadataViewModel": {"metadataRows": [part("Q36BN"), part("17만", "12년 전")]}}}}}}
        it = ts.eng_items(v)[0]
        self.assertEqual((it["author"], it["viewCount"], it["publishedText"]), ("Q36BN", 170000, "12년 전"))

    def test_a_shorts_age_in_search(self):
        v = {"shortsLockupViewModel": {"onTap": {"innertubeCommand": {"reelWatchEndpoint": {"videoId": "a" * 11}}},
                                       "overlayMetadata": {"primaryText": {"content": "Short"}, "secondaryText": {"content": "2.7M views · 1 day ago"}}}}
        it = ts.eng_items(v)[0]
        self.assertEqual((it["viewCountText"], it["viewCount"], it["publishedText"]), ("2.7M views", 2700000, "1 day ago"))

    def test_members_only_lockup_is_left_out(self):
        # a channel page: the "Members only" badge sits in a metadata row of its own (#720)
        def lockup(style):
            rows = [{"metadataParts": [{"text": {"content": "1K views"}}, {"text": {"content": "1 day ago"}}]},
                    {"badges": [{"badgeViewModel": {"badgeText": "x", "badgeStyle": style}}]}]
            return {"contentId": "a" * 11, "contentType": "LOCKUP_CONTENT_TYPE_VIDEO", "metadata": {"lockupMetadataViewModel": {
                "title": {"content": "Song"}, "metadata": {"contentMetadataViewModel": {"metadataRows": rows}}}}}
        self.assertIsNone(ts.topic_item("lockupViewModel", lockup("BADGE_MEMBERS_ONLY")))
        self.assertEqual(ts.topic_item("lockupViewModel", lockup("BADGE_DEFAULT"))["videoId"], "a" * 11)

    def answer(self):
        by = {"runs": [{"text": "Some Channel", "navigationEndpoint": {"browseEndpoint": {"browseId": "UC" + "a" * 22}}}]}
        video = {"videoRenderer": {"videoId": "aaaaaaaaaaa", "title": {"runs": [{"text": "A video"}]}, "longBylineText": by,
                                   "lengthText": {"simpleText": "1:02:03"}, "viewCountText": {"simpleText": "1,234 views"},
                                   "publishedTimeText": {"simpleText": "2 days ago"}}}
        members = {"videoRenderer": {"videoId": "bbbbbbbbbbb", "title": {"simpleText": "Members"}, "longBylineText": by,
                                     "badges": [{"metadataBadgeRenderer": {"style": "BADGE_STYLE_TYPE_MEMBERS_ONLY"}}]}}
        playlist = {"lockupViewModel": {
            "contentId": "PL" + "c" * 32, "contentType": "LOCKUP_CONTENT_TYPE_PLAYLIST",
            "contentImage": {"collectionThumbnailViewModel": {"primaryThumbnail": {"thumbnailViewModel": {
                "image": {"sources": [{"url": "https://i.ytimg.com/vi/ccccccccccc/hqdefault.jpg", "width": 480, "height": 360}]},
                "overlays": [{"thumbnailOverlayBadgeViewModel": {"thumbnailBadges": [{"thumbnailBadgeViewModel": {"text": "100 videos"}}]}}]}}}},
            "metadata": {"lockupMetadataViewModel": {"title": {"content": "Top 100"}, "metadata": {"contentMetadataViewModel": {"metadataRows": [
                {"metadataParts": [{"text": {"content": "Charts", "commandRuns": [{"onTap": {"innertubeCommand": {"browseEndpoint": {"browseId": "UC" + "d" * 22}}}}]}},
                                   {"text": {"content": "Playlist"}}]}]}}}}}}
        station = {"lockupViewModel": {"contentId": "RD" + "e" * 30, "contentType": "LOCKUP_CONTENT_TYPE_STATION",
                                       "metadata": {"lockupMetadataViewModel": {"title": {"content": "Mix"}}}}}
        shelf = lambda title, items: {"richSectionRenderer": {"content": {"richShelfRenderer": {
            "title": {"runs": [{"text": title}]}, "contents": [{"richItemRenderer": {"content": i}} for i in items]}}}}
        return {"contents": {"twoColumnBrowseResultsRenderer": {"tabs": [{"tabRenderer": {"selected": True, "content": {
            "richGridRenderer": {"contents": [shelf("Charts", [playlist, station]), shelf("Best of the week", [video, members, video]),
                                              shelf("Nothing", [station])]}}}}]}}}

    def setUp(self):
        ts.topic_cache.clear()

    def test_shelves_in_order_with_videos_and_playlists(self):
        shelves = ts.topic_shelves(self.answer())
        self.assertEqual([s["title"] for s in shelves], ["Charts", "Best of the week"])   # an empty shelf is left out
        pl = shelves[0]["items"]
        self.assertEqual(len(pl), 1)                                                    # the mix is left out
        self.assertEqual(pl[0]["type"], "playlist")
        self.assertEqual(pl[0]["videoCount"], 100)
        self.assertEqual(pl[0]["author"], "Charts")                                     # not "Playlist"
        v = shelves[1]["items"]
        self.assertEqual(len(v), 1)                                                     # members only and the repeat are left out
        self.assertEqual((v[0]["videoId"], v[0]["author"], v[0]["authorId"], v[0]["lengthSeconds"]),
                         ("aaaaaaaaaaa", "Some Channel", "UC" + "a" * 22, 3723))

    def test_grid_video_length_from_its_overlay(self):
        g = {"videoId": "fffffffffff", "title": {"simpleText": "Game"},
             "thumbnailOverlays": [{"thumbnailOverlayTimeStatusRenderer": {"text": {"simpleText": "53:08"}, "style": "DEFAULT"}}]}
        self.assertEqual(ts.topic_item("gridVideoRenderer", g)["lengthSeconds"], 3188)

    def test_unknown_topic(self):
        self.assertEqual(ts.topic_page({"key": "nope"}), {"error": "unknown topic"})

    def test_cached_then_an_old_copy_when_youtube_fails(self):
        calls = []
        real = ts.yt_browse
        try:
            ts.yt_browse = lambda body, region, hl: calls.append((body["browseId"], region, hl)) or self.answer()
            a = ts.topic_page({"key": "music", "region": "kr", "hl": "ko"})
            self.assertEqual(calls, [(ts.TOPICS["music"], "KR", "ko")])
            self.assertEqual(ts.topic_page({"key": "music", "region": "KR", "hl": "ko"}), a)
            self.assertEqual(len(calls), 1)
            ts.topic_cache[("music", "KR", "ko")] = (0, a)                              # gone stale

            def down(*args):
                raise OSError("timed out")
            ts.yt_browse = down
            self.assertEqual(ts.topic_page({"key": "music", "region": "KR", "hl": "ko"}), a)
            self.assertIn("error", ts.topic_page({"key": "live", "region": "KR", "hl": "ko"}))
        finally:
            ts.yt_browse = real


class RelatedLists(unittest.TestCase):
    """Mixes, albums and playlists next to a video (#328), and more pages of that list. The items are YouTube's
    own (the "next" answer for PeonBmeFR8o, en/US, 2026-12-06), cut down to what is read."""
    VID = "PeonBmeFR8o"

    @staticmethod
    def lockup(cid, ctype, title, rows, badge, seed=None):
        parts = lambda row: [{"text": {"content": t, **({"commandRuns": [{"onTap": {"innertubeCommand": {"browseEndpoint": {"browseId": c}}}}]} if c else {})}}
                             for t, c in row]
        image = {"sources": [{"url": "https://i.ytimg.com/vi/%s/hqdefault.jpg" % (seed or cid[:11]), "width": 336, "height": 188}]}
        badges = [{"thumbnailBadgeViewModel": {"text": badge, "badgeStyle": "THUMBNAIL_OVERLAY_BADGE_STYLE_DEFAULT"}}]
        v = {"contentId": cid, "contentType": ctype,
             "metadata": {"lockupMetadataViewModel": {"title": {"content": title}, "metadata": {"contentMetadataViewModel": {
                 "metadataRows": [{"metadataParts": parts(r)} for r in rows], "delimiter": " • "}}}}}
        if ctype == "LOCKUP_CONTENT_TYPE_VIDEO":
            v["contentImage"] = {"thumbnailViewModel": {"image": image, "overlays": [{"thumbnailBottomOverlayViewModel": {"badges": badges}}]}}
        else:
            v["contentImage"] = {"collectionThumbnailViewModel": {"primaryThumbnail": {"thumbnailViewModel": {
                "image": image, "overlays": [{"thumbnailOverlayBadgeViewModel": {"thumbnailBadges": badges}}]}}}}
            v["rendererContext"] = {"commandContext": {"onTap": {"innertubeCommand": {"watchEndpoint": {
                "videoId": seed or "rN-ElZwUADQ", "playlistId": cid}}}}}
        return {"lockupViewModel": v}

    def video(self, vid, title):
        return self.lockup(vid, "LOCKUP_CONTENT_TYPE_VIDEO", title, [[("Beyoncé", None)], [("364M", None), ("10y ago", None)]], "4:26")

    def test_channel_named_like_a_short_age(self):
        # the channel's name comes first and has no link here: "1D" is it, not an age of one day
        v = self.lockup("QxsmWxxouIM", "LOCKUP_CONTENT_TYPE_VIDEO", "Title", [[("1D", None)], [("364M", None), ("10y ago", None)]], "4:26")
        got = ts.eng_related({"results": [v]})[0][0]
        self.assertEqual((got["author"], got["publishedText"], got["viewCountText"]), ("1D", "10y ago", "364M"))

    @staticmethod
    def token(offset, vid="PeonBmeFR8o"):
        # as YouTube's: field 1 how many came before, field 2 the video (then more, left out here)
        return base64.urlsafe_b64encode(ts._pb([(1, offset), (2, [(2, vid)]), (3, 0), (5, "x" * 40)])).decode().replace("=", "%3D")

    def cont(self, offset):
        return {"continuationItemRenderer": {"trigger": "CONTINUATION_TRIGGER_ON_ITEM_SHOWN",
                                             "continuationEndpoint": {"continuationCommand": {"token": self.token(offset)}}}}

    def first_page(self):
        """the related list on the watch page: videos, the album "Lemonade", the "load more" item"""
        album = self.lockup("OLAK5uy_m9dO997hqyquaE-xTYmZUqhm2pyKbQj-k", "LOCKUP_CONTENT_TYPE_ALBUM", "Lemonade",
                            [[("Beyoncé", "UCuHzBCaKmtaLcRAOoazhCPA"), ("Album", "UCuHzBCaKmtaLcRAOoazhCPA")], [("View full playlist", None)]], "13 songs")
        return {"results": [self.video("QxsmWxxouIM", "Beyoncé - Sorry (Video)"), album,
                            self.video("WDZJPJV__bQ", "Beyoncé - Formation"), self.cont(20)]}

    def later_page(self, offset=40):
        """a later page ("next" with its token): mixes and a playlist among the videos"""
        rdem = self.lockup("RDEMENjbpvgLdYbcoTJt9iqLKg", "LOCKUP_CONTENT_TYPE_PLAYLIST", "Mix - Beyoncé", [[("Playlist", None)]], "Mix", "bnVUHWCynig")
        own = self.lockup("RDPeonBmeFR8o", "LOCKUP_CONTENT_TYPE_PLAYLIST", "Mix - Beyoncé - Hold Up (Video)", [[("Playlist", None)]], "Mix", "PeonBmeFR8o")
        pl = self.lockup("PLqDqMxZm_Q4gQ_JGodFc8fphtoyE_jrKT", "LOCKUP_CONTENT_TYPE_PLAYLIST", "Beyoncé Greatest Hits",
                         [[("Some One", "UC" + "s" * 22), ("Playlist", None)], [("View full playlist", None)]], "50 videos")
        return {"onResponseReceivedEndpoints": [{"appendContinuationItemsAction": {"continuationItems": [
            self.video("bnVUHWCynig", "Beyoncé - Halo"), rdem, own, self.video("fPgf2meEX1w", "Beyoncé - Crazy In Love"), pl,
            self.cont(offset)]}}]}

    def setUp(self):
        self.real_it_call = ts.it_call
        self.calls = []
        ts.api_cache.clear()

    def tearDown(self):
        ts.it_call = self.real_it_call
        ts.api_cache.clear()

    def answer(self, d):
        def fake(endpoint, body, **kw):
            self.calls.append((endpoint, body))
            if isinstance(d, Exception):
                raise d
            return d
        ts.it_call = fake

    def test_lists_land_in_their_own_field(self):
        videos, lists, more = ts.eng_related(self.first_page())
        self.assertEqual([v["videoId"] for v in videos], ["QxsmWxxouIM", "WDZJPJV__bQ"])
        self.assertTrue(all(v["type"] == "video" for v in videos))                  # recommendedVideos: videos only
        self.assertEqual(len(lists), 1)
        a = lists[0]
        self.assertEqual((a["type"], a["kind"], a["playlistId"], a["title"], a["author"], a["videoCount"], a["index"]),
                         ("playlist", "album", "OLAK5uy_m9dO997hqyquaE-xTYmZUqhm2pyKbQj-k", "Lemonade", "Beyoncé", 13, 1))
        self.assertNotIn("seed", a)
        self.assertEqual(more, self.token(20))

    def test_mixes_with_the_video_they_start_from(self):
        videos, lists, more = ts.eng_related(self.later_page())
        self.assertEqual([v["videoId"] for v in videos], ["bnVUHWCynig", "fPgf2meEX1w"])
        self.assertEqual([(x["kind"], x["playlistId"], x.get("seed"), x["index"]) for x in lists],
                         [("mix", "RDEMENjbpvgLdYbcoTJt9iqLKg", "bnVUHWCynig", 1), ("mix", "RDPeonBmeFR8o", "PeonBmeFR8o", 1),
                          ("playlist", "PLqDqMxZm_Q4gQ_JGodFc8fphtoyE_jrKT", None, 2)])
        self.assertEqual(lists[2]["author"], "Some One")
        # a mix whose seed YouTube doesn't name: RD + a video id still has one, other ids are left out
        bare = self.lockup("RDGMEMQ1dJ7wXfLlqCjwV0xfSNbA", "LOCKUP_CONTENT_TYPE_PLAYLIST", "Mix - Pop music", [], "Mix")
        del bare["lockupViewModel"]["rendererContext"]
        self.assertIsNone(ts.topic_item("lockupViewModel", bare["lockupViewModel"], lists=True))
        own = self.lockup("RDPeonBmeFR8o", "LOCKUP_CONTENT_TYPE_PLAYLIST", "Mix", [], "Mix")
        del own["lockupViewModel"]["rendererContext"]
        self.assertEqual(ts.topic_item("lockupViewModel", own["lockupViewModel"], lists=True)["seed"], "PeonBmeFR8o")

    def test_search_and_topics_still_leave_them_out(self):
        # the maintainer's choice for search and topic pages stays: no albums, no mixes there
        for root in (self.first_page(), self.later_page()):
            items = ts.eng_items(root)
            ids = [i.get("playlistId") for i in items if i.get("type") == "playlist"]
            self.assertNotIn("OLAK5uy_m9dO997hqyquaE-xTYmZUqhm2pyKbQj-k", ids)
            self.assertFalse([i for i in ids if i.startswith("RD")])
            self.assertFalse([i for i in items if "kind" in i or "seed" in i])
        self.assertEqual([i.get("playlistId") for i in ts.eng_items(self.later_page()) if i.get("type") == "playlist"],
                         ["PLqDqMxZm_Q4gQ_JGodFc8fphtoyE_jrKT"])
        self.assertEqual([i.get("playlistId") for i in ts.topic_items(self.later_page()) if i.get("type") == "playlist"],
                         ["PLqDqMxZm_Q4gQ_JGodFc8fphtoyE_jrKT"])

    def test_more_pages(self):
        self.answer(self.later_page())
        path = "/api/v1/videos/%s/related" % self.VID
        code, d = ts.eng_api(path, {"continuation": self.token(20), "hl": "en"})
        self.assertEqual(code, 200)
        self.assertEqual(self.calls, [("next", {"continuation": self.token(20)})])
        self.assertEqual(d["videoId"], self.VID)
        self.assertEqual([v["videoId"] for v in d["recommendedVideos"]], ["bnVUHWCynig", "fPgf2meEX1w"])
        self.assertEqual([x["kind"] for x in d["recommendedLists"]], ["mix", "mix", "playlist"])
        self.assertEqual(d["continuation"], self.token(40))
        self.assertEqual(ts.eng_api(path, {"continuation": self.token(20), "hl": "en"}), (code, d))
        self.assertEqual(len(self.calls), 1)                                         # kept, as other engine answers

    def test_more_pages_stop_somewhere(self):
        self.assertEqual(ts._related_token(self.token(ts.RELATED_DEEP), self.VID), ts.RELATED_DEEP)
        self.assertIsNone(ts._related_token(self.token(ts.RELATED_DEEP + 20), self.VID))
        self.answer(self.later_page(ts.RELATED_DEEP + 20))
        code, d = ts.eng_api("/api/v1/videos/%s/related" % self.VID, {"continuation": self.token(ts.RELATED_DEEP)})
        self.assertEqual(code, 200)
        self.assertNotIn("continuation", d)                                          # the last page

    def test_token_with_player_settings(self):
        # since December 2026 the video's id is followed by the player's settings, short or long
        for more in ([(24, 0), (25, 0)], [(24, 0), (6, "x" * 380)]):
            tok = base64.urlsafe_b64encode(ts._pb([(1, 20), (2, [(2, self.VID)] + more), (3, 0), (5, "y" * 40)])).decode()
            self.assertEqual(ts._related_token(tok, self.VID), 20)
            self.assertIsNone(ts._related_token(tok, "aaaaaaaaaaa"))

    def test_wrong_tokens(self):
        self.answer(self.later_page())
        path = "/api/v1/videos/%s/related" % self.VID
        bad = (base64.urlsafe_b64encode(ts._pb(f)).decode() for f in (
            [(1, 2 ** 28 + 20), (2, [(2, self.VID)]), (5, "x" * 40)],                # past RELATED_DEEP, 20 in its first 4 bytes
            [(2, [(2, self.VID)]), (5, "x" * 40)],                                   # no field 1
            [(5, "x" + self.VID + "x" * 40)]))                                       # the video's id, but not as field 2
        for tok in ("", "nope", "a" * 30, self.token(20, "dQw4w9WgXcQ"), self.token(ts.RELATED_DEEP + 20), "<script>" * 5, "x" * 20001, *bad):
            code, d = ts.eng_api(path, {"continuation": tok} if tok else {})
            self.assertEqual(code, 400, tok[:40])
            self.assertIn("error", d)
        self.assertEqual(self.calls, [])                                             # none of them asked YouTube
        self.answer(ts.EngError("YouTube didn't find that", 404))                    # a token YouTube doesn't know
        self.assertEqual(ts.eng_api(path, {"continuation": self.token(60)})[0], 400)
        self.answer(ts.EngError("YouTube answered 503", 502))
        self.assertEqual(ts.eng_api(path, {"continuation": self.token(80)})[0], 502)

    def test_same_limits_as_the_video(self):
        import urllib.request
        saved = ts.MAX_VIEWERS
        ts.viewers.clear()
        ts.MAX_VIEWERS = 1
        ts.viewers["10.9.9.9"] = time.time()                                        # the one viewer the server takes
        self.answer(self.later_page())
        srv = ts.Server(("127.0.0.1", 0), ts.H)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        try:
            url = "http://127.0.0.1:%d/api/v1/videos/%s/related?continuation=%s" % (srv.server_port, self.VID, self.token(20).replace("%", "%25"))
            with self.assertRaises(urllib.error.HTTPError) as e:
                urllib.request.urlopen(url, timeout=5)
            self.assertEqual(e.exception.code, 503)
            e.exception.close()
            ts.viewers.clear()
            with urllib.request.urlopen(url, timeout=5) as r:
                d = json.loads(r.read())
            self.assertEqual([x["playlistId"] for x in d["recommendedLists"]][:1], ["RDEMENjbpvgLdYbcoTJt9iqLKg"])
            self.assertEqual(self.calls, [("next", {"continuation": self.token(20)})])
        finally:
            srv.shutdown()
            srv.server_close()
            t.join(5)
            ts.MAX_VIEWERS = saved
            ts.viewers.clear()

    def test_mix_from_its_seed(self):
        panel = {"contents": {"twoColumnWatchNextResults": {"playlist": {"playlist": {"title": "Mix - Beyoncé", "contents": [
            {"playlistPanelVideoRenderer": {"videoId": "bnVUHWCynig", "title": {"simpleText": "Halo"}, "lengthText": {"simpleText": "4:21"}}}]}}}}}
        self.answer(panel)
        code, d = ts.eng_api_now("/api/v1/mixes/RDEMENjbpvgLdYbcoTJt9iqLKg", {"seed": "bnVUHWCynig"})
        self.assertEqual((code, d["title"], d["videos"][0]["videoId"]), (200, "Mix - Beyoncé", "bnVUHWCynig"))
        self.assertEqual(self.calls[-1][1], {"playlistId": "RDEMENjbpvgLdYbcoTJt9iqLKg", "videoId": "bnVUHWCynig"})
        ts.eng_mix("RDEMENjbpvgLdYbcoTJt9iqLKg", "en", "US")                         # no seed: the end of the id, as before
        self.assertEqual(self.calls[-1][1]["videoId"], "RDEMENjbpvgLdYbcoTJt9iqLKg"[-11:])
        ts.eng_mix("RDEMENjbpvgLdYbcoTJt9iqLKg", "en", "US", "not a video")
        self.assertEqual(self.calls[-1][1]["videoId"], "RDEMENjbpvgLdYbcoTJt9iqLKg"[-11:])
        ts.eng_mix("RDPeonBmeFR8o", "en", "US", "bnVUHWCynig")                       # RD<video>: that video, whatever comes
        self.assertEqual(self.calls[-1][1]["videoId"], "PeonBmeFR8o")

    def test_the_video_answer(self):
        # /api/v1/videos: recommendedVideos stays videos only (preloading, autoplay, the apps), at most 20 of them
        saved = ts.eng_player, dict(ts.eng_futs), dict(ts.eng_caps), ts._sabr["ok"]
        ts.eng_player = lambda vid: ({"playabilityStatus": {"status": "OK"}, "videoDetails": {"title": "Hold Up"},
                                      "streamingData": {"adaptiveFormats": []}}, "ANDROID_VR")
        ts._sabr["ok"] = False

        def video(page):
            ts.eng_futs.clear()
            ts.it_call = lambda endpoint, body, *a, **kw: ({"contents": {"twoColumnWatchNextResults": {
                "secondaryResults": {"secondaryResults": page}}}} if endpoint == "next" else {})
            return ts.eng_video(self.VID)
        try:
            later = self.later_page()["onResponseReceivedEndpoints"][0]["appendContinuationItemsAction"]["continuationItems"]
            page = self.first_page()
            page["results"][-1:-1] = [self.video("v%010d" % i, "Video %d" % i) for i in range(20)] + later[:-1]
            d = video(page)
            self.assertEqual(len(d["recommendedVideos"]), 20)
            self.assertTrue(all(v["type"] == "video" for v in d["recommendedVideos"]))
            self.assertEqual([(x["kind"], x["playlistId"]) for x in d["recommendedLists"]],
                             [("album", "OLAK5uy_m9dO997hqyquaE-xTYmZUqhm2pyKbQj-k"), ("mix", "RDEMENjbpvgLdYbcoTJt9iqLKg"),
                              ("mix", "RDPeonBmeFR8o"), ("playlist", "PLqDqMxZm_Q4gQ_JGodFc8fphtoyE_jrKT")])
            self.assertEqual(d["relatedContinuation"], self.token(20))
            d = video({"results": [self.video("QxsmWxxouIM", "Sorry")]})          # no lists, no more pages
            self.assertEqual((d["recommendedLists"], [v["videoId"] for v in d["recommendedVideos"]]), ([], ["QxsmWxxouIM"]))
            self.assertNotIn("relatedContinuation", d)
            d = video({"results": [self.video("QxsmWxxouIM", "Sorry"), self.cont(ts.RELATED_DEEP + 20)]})
            self.assertNotIn("relatedContinuation", d)                               # a token the related endpoint won't take
        finally:
            ts.eng_player = saved[0]
            ts.eng_futs.clear()
            ts.eng_futs.update(saved[1])
            ts.eng_caps.clear()
            ts.eng_caps.update(saved[2])
            ts._sabr["ok"] = saved[3]


class VideoMusic(unittest.TestCase):
    """The songs YouTube names in a video's description ("Music", #491). The cards are YouTube's own ("next" answers
    for 6uLPKdGU-xo, PeonBmeFR8o and 9A3HjZGbu38, December 2026), cut down to what is read."""
    COVER = "https://yt3.googleusercontent.com/"
    VLOG = [("Parallax", "Luwaks", "Reversed Beginning", "oLtXBc5cOgVrigNiZdYRVygL67CZC9xgxWx4sI24V5QC5up99LgHVmdMzVuBeuxvp9DCf5ArmJYjLHk", "cJbYtOJoNYs"),
            ("Around and Around", "Sun Chime", "Summaries", "giHohlddtQlxDF2hY4Qb47OKhN4ynWNcN9A1_SKqsJuZRN2lap14kYHGMuPtbzIvKPMp1VM_f8pS8gP1", "PI3DRycVynQ"),
            ("Amanecer", "El Neón", "Serpiente", "ZuSrzn615u-pLSujC0Jf1Z_UBfmfcdaHahaoHjr7dQMszO2c0sNJ7ekR-_MoGVgTjzmUqIjZzglJRLsh", "psRTVtON2U4"),
            ("Vegas", "Onda Norte", "Summer Feelings", "FrvUtJ0IOUr58rHuu_ASL3p-Ls1E4DMN6iDtz6dPX3btwxySI-ffpTwSDl-waBIxenCuhrog2_SfDZ8g", "m5LCsHOLCQg")]
    HOLD_UP = ("Hold Up", "Beyoncé", "Lemonade", "CAhOO7wXdAj71wilHYNJSMxdX0rXxZ1NTiuDR2-bZ_lG1LIIgMRuwMmf95K2eXOd8uuXs_uO4N8uLCe0", None)

    def card(self, song, artist, album, cover, vid):
        v = {"image": {"sources": [{"url": self.COVER + cover}]}, "imageStyle": "VIDEO_ATTRIBUTE_IMAGE_STYLE_SQUARE", "title": song, "subtitle": artist,
             "secondarySubtitle": {"content": album}, "overflowMenuOnTap": {"innertubeCommand": {"confirmDialogEndpoint": {}}}}
        if vid:
            v["onTap"] = {"innertubeCommand": {"commandMetadata": {"webCommandMetadata": {"url": "/watch?v=" + vid}}, "watchEndpoint": {"videoId": vid}}}
        return {"videoAttributeViewModel": v}

    @staticmethod
    def section(cards, icon="MUSIC", title="Music"):
        return {"horizontalCardListRenderer": {
            "cards": cards, "header": {"richListHeaderRenderer": {"title": {"simpleText": title}}},
            "footerButton": {"buttonViewModel": {"iconName": icon, "titleFormatted": {"content": title}}}}}

    @staticmethod
    def answer(*items):
        """a watch page's answer with these parts in its description panel, which stands among other panels"""
        return {"engagementPanels": [
            {"engagementPanelSectionListRenderer": {"content": {"adsEngagementPanelContentRenderer": {"hack": True}}}},
            {"engagementPanelSectionListRenderer": {"content": {"structuredDescriptionContentRenderer": {"items": [
                {"videoDescriptionHeaderRenderer": {}}, {"expandableVideoDescriptionBodyRenderer": {}}, *items,
                {"videoDescriptionInfocardsSectionRenderer": {}}]}}}}]}

    def song(self, c):
        m = {"song": c[0], "artist": c[1], "album": c[2], "cover": self.COVER + c[3]}
        return {**m, "videoId": c[4]} if c[4] else m

    def test_every_song_of_a_video(self):
        nx = self.answer(self.section([self.card(*c) for c in self.VLOG]))
        self.assertEqual(ts.video_music(nx), [self.song(c) for c in self.VLOG])

    def test_a_song_without_a_video_in_any_language(self):
        for title in ("Music", "Musik", "음악"):
            m = ts.video_music(self.answer(self.section([self.card(*self.HOLD_UP)], title=title)))
            self.assertEqual(m, [self.song(self.HOLD_UP)])
            self.assertNotIn("videoId", m[0])

    def test_people_and_chapters_are_no_songs(self):
        people = {"videoAttributesSectionViewModel": {"headerTitle": "People mentioned", "videoAttributeViewModels": [
            {"videoAttributeViewModel": {"title": "Mack Geiger", "subtitle": "Australian country musician"}}]}}
        chapters = {"horizontalCardListRenderer": {"cards": [{"macroMarkersListItemRenderer": {"title": {"simpleText": "Intro"}}}]}}
        self.assertEqual(ts.video_music(self.answer(people, chapters)), [])
        self.assertEqual(len(ts.video_music(self.answer(people, chapters, self.section([self.card(*self.HOLD_UP)])))), 1)

    def test_the_list_without_its_button(self):
        """YouTube sends the list without its button too (December 2026, by request): then its square song cards tell it"""
        bare = self.section([self.card(*c) for c in self.VLOG])
        del bare["horizontalCardListRenderer"]["footerButton"]
        self.assertEqual(ts.video_music(self.answer(bare)), [self.song(c) for c in self.VLOG])
        people = self.section([self.card(*self.HOLD_UP)])
        del people["horizontalCardListRenderer"]["footerButton"]
        people["horizontalCardListRenderer"]["cards"][0]["videoAttributeViewModel"]["imageStyle"] = "VIDEO_ATTRIBUTE_IMAGE_STYLE_CIRCLE"
        self.assertEqual(ts.video_music(self.answer(people)), [])
        mixed = self.section([self.card(*self.HOLD_UP), {"macroMarkersListItemRenderer": {"title": {"simpleText": "Intro"}}}])
        del mixed["horizontalCardListRenderer"]["footerButton"]
        self.assertEqual(ts.video_music(self.answer(mixed)), [])
        other = self.section([self.card(*self.HOLD_UP)], icon="PERSON")              # a button, but not music's
        self.assertEqual(ts.video_music(self.answer(other)), [])

    def test_odd_answers(self):
        for nx in ({}, None, {"engagementPanels": None}, {"engagementPanels": [None, "x"]}, self.answer(self.section(None)),
                   self.answer(self.section([None, {}, {"videoAttributeViewModel": None}, {"videoAttributeViewModel": {"subtitle": "no title"}}]))):
            self.assertEqual(ts.video_music(nx), [])
        bare = {"videoAttributeViewModel": {"title": "Song"}}
        self.assertEqual(ts.video_music(self.answer(self.section([bare]))), [{"song": "Song", "artist": "", "album": "", "cover": ""}])

    def test_only_youtubes_pictures_and_ids(self):
        c = self.card(*self.VLOG[0])
        c["videoAttributeViewModel"]["onTap"]["innertubeCommand"]["watchEndpoint"]["videoId"] = "../etc/pass"
        for url in ("https://example.org/a.jpg", "http://yt3.googleusercontent.com/a", "https://[x", None, 5):
            c["videoAttributeViewModel"]["image"]["sources"][0]["url"] = url
            self.assertEqual(ts.video_music(self.answer(self.section([c]))),
                             [{"song": "Parallax", "artist": "Luwaks", "album": "Reversed Beginning", "cover": ""}])

    def video(self, nx):
        """eng_video's answer with the watch page (next) answering nx, and what was asked of YouTube"""
        saved = ts.it_call, ts.eng_player, dict(ts.eng_futs), dict(ts.eng_caps), ts._sabr["ok"]
        ts.eng_futs.clear()
        ts._sabr["ok"] = False
        ts.eng_player = lambda _vid: ({"playabilityStatus": {"status": "OK"}, "videoDetails": {"title": "Sample"},
                                       "streamingData": {"adaptiveFormats": []}}, "ANDROID_VR")
        asked = []
        ts.it_call = lambda endpoint, body, *a, **kw: asked.append(endpoint) or (nx if endpoint == "next" else {})
        try:
            return ts.eng_video("aaaaaaaaaaa"), asked
        finally:
            ts.it_call, ts.eng_player = saved[0], saved[1]
            ts.eng_futs.clear()
            ts.eng_futs.update(saved[2])
            ts.eng_caps.clear()
            ts.eng_caps.update(saved[3])
            ts._sabr["ok"] = saved[4]
            ts.heat_cache.clear()

    def test_in_the_video_answer_without_another_request(self):
        out, asked = self.video(self.answer(self.section([self.card(*c) for c in self.VLOG])))
        self.assertEqual([m["song"] for m in out["music"]], ["Parallax", "Around and Around", "Amanecer", "Vegas"])
        self.assertEqual(sorted(asked), ["next", "player"])
        out, _ = self.video(self.answer())
        self.assertNotIn("music", out)


class MostReplayed(unittest.TestCase):
    """The "Most replayed" heat line, from YouTube's /next answer."""

    def answer(self, n=100, peak="2140"):
        markers = [{"startMillis": str(i * 2000), "durationMillis": "2000", "intensityScoreNormalized": (i % 10) / 9} for i in range(n)]
        ml = {"markerType": "MARKER_TYPE_HEATMAP", "markers": markers,
              "markersDecoration": {"timedMarkerDecorations": [{"decorationTimeMillis": peak, "label": {"runs": [{"text": "Most replayed"}]}}]}}
        return {"frameworkUpdates": {"entityBatchUpdate": {"mutations": [
            {"payload": {"somethingElse": {}}}, {"payload": {"macroMarkersListEntity": {"markersList": ml}}}]}}}

    def setUp(self):
        ts.heat_cache.clear()

    def test_heat_points_span_and_peak(self):
        h = ts.heat_from_next(self.answer())
        self.assertEqual(len(h["heat"]), 100)
        self.assertEqual(h["heat"][9], 1.0)
        self.assertEqual(h["span"], 200.0)
        self.assertEqual(h["peak"], 2.1)

    def test_no_heat_for_small_videos(self):
        self.assertEqual(ts.heat_from_next({})["heat"], [])
        self.assertEqual(ts.heat_from_next(self.answer(n=3))["heat"], [])
        self.assertIsNone(ts.heat_from_next(self.answer(peak=None))["peak"])

    def test_bad_id_and_cache(self):
        self.assertIn("error", ts.heat_page({"v": "../etc"}))
        calls = []
        real = ts.yt_next
        try:
            ts.yt_next = lambda vid: calls.append(vid) or self.answer()
            a = ts.heat_page({"v": "aaaaaaaaaaa"})
            self.assertEqual(ts.heat_page({"v": "aaaaaaaaaaa"}), a)
            self.assertEqual(calls, ["aaaaaaaaaaa"])
        finally:
            ts.yt_next = real

    def stub_next(self, fn):
        real = ts.yt_next
        ts.yt_next = fn
        self.addCleanup(setattr, ts, "yt_next", real)

    def expires_in(self, vid):
        return ts.heat_cache._data[vid][0] - time.time()

    def test_heat_kept_six_hours_none_ten_minutes(self):
        self.stub_next(lambda vid: self.answer() if vid == "aaaaaaaaaaa" else {})
        self.assertTrue(ts.heat_page({"v": "aaaaaaaaaaa"})["heat"])
        self.assertEqual(ts.heat_page({"v": "bbbbbbbbbbb"})["heat"], [])
        self.assertAlmostEqual(self.expires_in("aaaaaaaaaaa"), ts.HEAT_TTL, delta=5)
        self.assertAlmostEqual(self.expires_in("bbbbbbbbbbb"), ts.HEAT_MISS_TTL, delta=5)

    def test_past_its_time_it_is_asked_again(self):
        ts.heat_cache.put("aaaaaaaaaaa", {"heat": [0.5] * 10, "span": 1, "peak": None}, ttl=-1)
        self.stub_next(lambda vid: self.answer())
        self.assertEqual(len(ts.heat_page({"v": "aaaaaaaaaaa"})["heat"]), 100)

    def test_old_answer_when_youtube_fails(self):
        old = {"heat": [0.5] * 10, "span": 1, "peak": None}
        ts.heat_cache.put("aaaaaaaaaaa", old, ttl=-3600)
        ts.heat_cache.sweep()                                      # a week past its time it's still there

        def down(vid):
            raise urllib.error.URLError("down")
        self.stub_next(down)
        self.assertEqual(ts.heat_page({"v": "aaaaaaaaaaa"}), old)
        self.assertEqual(ts.heat_page({"v": "bbbbbbbbbbb"}), {"heat": [], "span": 0, "peak": None})

    def test_each_answer_is_a_copy(self):
        self.stub_next(lambda vid: self.answer())
        ts.heat_page({"v": "aaaaaaaaaaa"})["heat"].clear()
        self.assertEqual(len(ts.heat_page({"v": "aaaaaaaaaaa"})["heat"]), 100)

    def test_one_request_for_players_asking_at_once(self):
        gate, calls = threading.Event(), []

        def slow(vid):
            calls.append(vid)
            gate.wait(5)
            return self.answer()
        self.stub_next(slow)
        misses = ts.heat_cache.stats()["misses"]
        out = []
        threads = [threading.Thread(target=lambda: out.append(ts.heat_page({"v": "aaaaaaaaaaa"}))) for _ in range(4)]
        for t in threads:
            t.start()
        deadline = time.time() + 5
        while ts.heat_cache.stats()["misses"] - misses < 4 and time.time() < deadline:
            time.sleep(0.01)
        gate.set()
        for t in threads:
            t.join(5)
        self.assertEqual(calls, ["aaaaaaaaaaa"])
        self.assertEqual(len(out), 4)
        self.assertTrue(all(o == out[0] and o["heat"] for o in out))

    def watch(self, vid, nx):
        """eng_video with its watch page (next) answering nx"""
        saved = ts.it_call, ts.eng_player, dict(ts.eng_futs), dict(ts.eng_caps), ts._sabr["ok"]
        ts.eng_futs.clear()
        ts._sabr["ok"] = False
        ts.eng_player = lambda _vid: ({"playabilityStatus": {"status": "OK"}, "videoDetails": {"title": "Sample"},
                                       "streamingData": {"adaptiveFormats": []}}, "ANDROID_VR")
        ts.it_call = lambda endpoint, body, *a, **kw: nx if endpoint == "next" else {}
        try:
            ts.eng_video(vid)
        finally:
            ts.it_call, ts.eng_player = saved[0], saved[1]
            ts.eng_futs.clear()
            ts.eng_futs.update(saved[2])
            ts.eng_caps.clear()
            ts.eng_caps.update(saved[3])
            ts._sabr["ok"] = saved[4]

    def test_heat_from_the_watch_page_already_asked_for(self):
        calls = []
        self.stub_next(lambda vid: calls.append(vid) or {})
        self.watch("aaaaaaaaaaa", self.answer())
        self.assertEqual(len(ts.heat_page({"v": "aaaaaaaaaaa"})["heat"]), 100)
        self.assertAlmostEqual(self.expires_in("aaaaaaaaaaa"), ts.HEAT_TTL, delta=5)
        self.watch("bbbbbbbbbbb", {"contents": {}})                  # a video without one: kept as none, ten minutes
        self.assertEqual(ts.heat_page({"v": "bbbbbbbbbbb"})["heat"], [])
        self.assertAlmostEqual(self.expires_in("bbbbbbbbbbb"), ts.HEAT_MISS_TTL, delta=5)
        self.assertEqual(calls, [])

    def test_watch_page_without_heat_keeps_the_old_line(self):
        old = {"heat": [0.5] * 10, "span": 1, "peak": None}
        ts.heat_cache.put("aaaaaaaaaaa", old, ttl=-3600)
        self.watch("aaaaaaaaaaa", {"contents": {}})                  # a bot wall's answer has no heat line
        self.assertEqual(ts.heat_cache.get("aaaaaaaaaaa", allow_expired=True), old)
        self.assertAlmostEqual(self.expires_in("aaaaaaaaaaa"), ts.HEAT_MISS_TTL, delta=5)   # tried again in ten minutes
        self.watch("bbbbbbbbbbb", {})                                # no watch page at all: nothing kept
        self.assertIsNone(ts.heat_cache.get("bbbbbbbbbbb", allow_expired=True))

    def test_heat_page_without_heat_keeps_the_old_line_too(self):
        old = {"heat": [0.5] * 10, "span": 1, "peak": None}
        ts.heat_cache.put("aaaaaaaaaaa", old, ttl=-3600)
        self.stub_next(lambda vid: {})
        self.assertEqual(ts.heat_page({"v": "aaaaaaaaaaa"}), old)
        self.assertAlmostEqual(self.expires_in("aaaaaaaaaaa"), ts.HEAT_MISS_TTL, delta=5)

    def test_a_late_answer_without_heat_doesnt_undo_the_watch_pages(self):
        gate, asked = threading.Event(), threading.Event()

        def slow(vid):                                               # heat_page asked first, YouTube answers late
            asked.set()
            gate.wait(5)
            return {}
        self.stub_next(slow)
        out = []
        t = threading.Thread(target=lambda: out.append(ts.heat_page({"v": "aaaaaaaaaaa"})))
        t.start()
        self.assertTrue(asked.wait(5))
        self.watch("aaaaaaaaaaa", self.answer())                     # the watch page brings the line meanwhile
        gate.set()
        t.join(5)
        self.assertEqual(len(out[0]["heat"]), 100)
        self.assertEqual(len(ts.heat_cache.get("aaaaaaaaaaa")["heat"]), 100)
        self.assertAlmostEqual(self.expires_in("aaaaaaaaaaa"), ts.HEAT_TTL, delta=5)

    def test_dearrow_thumb_checks_its_input(self):
        self.assertEqual(ts.dearrow_thumb({"v": "aaaaaaaaaaa", "t": "1;x"})[0], 400)
        self.assertEqual(ts.dearrow_thumb({"v": "a/b", "t": "1.5"})[0], 400)


class YoutubeiKeptOpen(unittest.TestCase):
    """topics (yt_browse), the heat line (yt_next) and yt_call ask www.youtube.com through _it_post (kept-open,
    gzip'd) instead of a new connection and an uncompressed answer per request; music's answer comes gzip'd"""

    def setUp(self):
        self.sent, self.answer, self.it_post = [], (200, b'{"ok": 1}'), ts._it_post

        class NoUrllib:
            def open(self, req, timeout=None):
                raise AssertionError("a new urllib connection for " + req.full_url)
        for k in ("_it_post", "YT"):
            self.addCleanup(setattr, ts, k, getattr(ts, k))
        ts.YT = NoUrllib()
        ts._it_post = lambda path, data, headers, timeout: self.sent.append((path, json.loads(data), headers)) or self.answer

    def test_topics_heat_and_yt_call_go_through_it_post(self):
        self.assertEqual(ts.yt_browse({"browseId": "UCx"}, "KR", "ko"), {"ok": 1})
        self.assertEqual(ts.yt_next("aaaaaaaaaaa"), {"ok": 1})
        self.assertEqual(ts.yt_call("search", {"query": "q"}, region="DE"), {"ok": 1})
        self.assertEqual([(p, b.get("browseId") or b.get("videoId") or b["query"], b["context"]["client"]["gl"],
                           b["context"]["client"]["hl"]) for p, b, _ in self.sent],
                         [("/youtubei/v1/browse?prettyPrint=false", "UCx", "KR", "ko"),
                          ("/youtubei/v1/next?prettyPrint=false", "aaaaaaaaaaa", "US", "en"),
                          ("/youtubei/v1/search?prettyPrint=false", "q", "DE", "en")])
        self.assertFalse(any("Origin" in h for _, _, h in self.sent))       # music's alone
        self.answer = (404, b"")
        with self.assertRaises(urllib.error.HTTPError) as cm:
            ts.yt_next("aaaaaaaaaaa")
        cm.exception.close()
        self.assertEqual((cm.exception.code, cm.exception.reason), (404, "Not Found"))

    def test_after_a_pause_one_new_connection_not_the_next_dead_one(self):
        made, http, me = [], ts.http.client, threading.current_thread()

        class C:
            sock, will_close, status, dead = None, False, 200, False

            def __init__(self, *a, **k):
                if threading.current_thread() is me:
                    made.append(self)

            def request(self, *a, **k):
                if self.dead:
                    raise ConnectionResetError(104, "Connection reset by peer")

            def getresponse(self):
                return self

            def read(self):
                return gzip.compress(b'{"ok": 1}')

            def getheader(self, k, d=None):
                return "gzip" if k == "Content-Encoding" else d

            def close(self):
                pass

        def empty():
            while not ts._it_idle.empty():
                ts._it_idle.get_nowait()
        self.addCleanup(empty)
        self.addCleanup(setattr, http, "HTTPSConnection", http.HTTPSConnection)
        http.HTTPSConnection, ts._it_post = C, self.it_post
        empty()
        for _ in range(4):                  # YouTube closed them all while they sat idle
            C().dead = True
            ts._it_idle.put(made.pop())
        self.assertEqual((ts.yt_next("aaaaaaaaaaa"), ts.yt_browse({"browseId": "UCx"})), ({"ok": 1}, {"ok": 1}))
        self.assertEqual(len(made), 1)

    def test_music_answer_comes_gzipd(self):
        got = []

        class Music:
            def open(self, req, timeout=None):
                got.append((req.full_url, req.headers))
                return type("R", (), {"headers": {"Content-Encoding": "gzip"}, "read": lambda r: gzip.compress(b'{"n": 1}')})()
        ts.YT = Music()
        self.assertEqual(ts.yt_call("browse", {"browseId": "MPREb"}, music=True), {"n": 1})
        (url, h), = got
        self.assertEqual((url, h["Accept-encoding"], h["Origin"], h["Referer"], self.sent),
                         ("https://music.youtube.com/youtubei/v1/browse?prettyPrint=false", "gzip",
                          "https://music.youtube.com", "https://music.youtube.com/", []))


class Sidx(unittest.TestCase):
    @staticmethod
    def box(version, timescale, first_offset, refs, earliest=0):
        n = 8 if version else 4
        body = bytes([version, 0, 0, 0]) + (1).to_bytes(4, "big") + timescale.to_bytes(4, "big")
        body += earliest.to_bytes(n, "big") + first_offset.to_bytes(n, "big")
        body += (0).to_bytes(2, "big") + len(refs).to_bytes(2, "big")
        for size, duration, *flag in refs:
            body += (size | (flag[0] if flag else 0)).to_bytes(4, "big")
            body += duration.to_bytes(4, "big") + (0x90000000).to_bytes(4, "big")
        payload = b"sidx" + body
        return (len(payload) + 4).to_bytes(4, "big") + payload

    def test_version_0(self):
        b = self.box(0, 1000, 0, [(1000, 2500), (2000, 4000), (3000, 500)])
        refs, pos = ts._sidx(b)
        self.assertEqual([r[0] for r in refs], [1000, 2000, 3000])
        self.assertEqual([r[1] for r in refs], [2.5, 4.0, 0.5])
        self.assertEqual(pos, len(b))

    def test_version_1(self):
        b = self.box(1, 90000, 0, [(500, 180000), (700, 45000)], earliest=2 ** 33)
        refs, pos = ts._sidx(b)
        self.assertEqual([r[0] for r in refs], [500, 700])
        self.assertEqual([r[1] for r in refs], [2.0, 0.5])
        self.assertEqual(pos, len(b))

    def test_first_offset_moves_the_returned_offset(self):
        for version in (0, 1):
            b = self.box(version, 1000, 64, [(100, 1000)])
            self.assertEqual(ts._sidx(b)[1], len(b) + 64)

    def test_version_1_first_offset_is_64_bit(self):
        b = self.box(1, 1000, 2 ** 32 + 5, [(100, 1000)])
        self.assertEqual(ts._sidx(b)[1], len(b) + 2 ** 32 + 5)

    def test_offset_counts_bytes_before_the_box(self):
        prefix = b"\x00" * 20
        b = self.box(0, 1000, 8, [(100, 1000)])
        self.assertEqual(ts._sidx(prefix + b)[1], len(prefix) + len(b) + 8)

    def test_reference_type_bit_is_not_part_of_the_size(self):
        b = self.box(0, 1000, 0, [(1234, 1000, 0x80000000)])
        self.assertEqual(ts._sidx(b)[0], [(1234, 1.0)])

    def test_no_references(self):
        b = self.box(0, 1000, 0, [])
        self.assertEqual(ts._sidx(b), ([], len(b)))

    def test_without_a_sidx_box(self):
        for data in (b"", b"\x00\x00\x00\x08ftyp", b"sidx", b"\x00sidx"):
            with self.assertRaises(ValueError):
                ts._sidx(data)


class CommentsTurnedOff(unittest.TestCase):
    """a video whose comments are off: its watch page is asked for once, not by the warm and the page on every visit"""
    VID = "aaaaaaaaaaa"
    PAGE = {"contents": {"twoColumnWatchNextResults": {"results": {"results": {"contents": []}}}}, "engagementPanels": []}

    def setUp(self):
        self.real_it_call = ts.it_call
        self.calls = []
        ts.api_cache.clear()
        ts.comments_off.clear()

    def tearDown(self):
        ts.it_call = self.real_it_call
        ts.api_cache.clear()
        ts.comments_off.clear()

    def ask(self, watch_page, sorts=("top", "top", "new")):
        def fake(endpoint, body, **kw):
            self.calls.append(body)
            return watch_page if "videoId" in body else {}
        ts.it_call = fake
        return [ts.eng_api("/api/v1/comments/" + self.VID, {"sort_by": s, "hl": "en"})[0] for s in sorts]

    def test_kept_for_a_while(self):
        self.assertEqual(self.ask(self.PAGE), [404, 404, 404])
        self.assertEqual(len(self.calls), 2)                    # the first comments page, then the watch page: once

    def test_not_kept_without_a_whole_watch_page(self):
        live = {"contents": {"twoColumnWatchNextResults": dict(self.PAGE["contents"]["twoColumnWatchNextResults"],
                                                              conversationBar={"liveChatRenderer": {}})}}
        # a consent or bot page has no comments either, and a stream's comments may open when it ends: neither is "off" for 10 minutes
        for page in ({"playabilityStatus": {"status": "LOGIN_REQUIRED"}}, live):
            with self.subTest(page=page):
                self.calls.clear()
                self.assertEqual(self.ask(page, ("top", "top")), [404, 404])
                self.assertEqual(len(self.calls), 4)


class Health(unittest.TestCase):
    def test_health(self):
        h = ts.health()
        self.assertTrue(h["ok"])
        self.assertFalse(h["warp_proxy"])


class KeptAliveReplies(unittest.TestCase):
    """head and body go out as two writes: on a kept-alive socket Nagle held the body back ~40 ms for the delayed ACK"""
    def setUp(self):
        import socket
        self.nodelay = []

        class Probe(ts.H):
            # the socket option as the server set it
            def setup(self_):
                super().setup()
                self.nodelay.append(self_.connection.getsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY))
        srv = ts.Server(("127.0.0.1", 0), Probe)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        self.port = srv.server_port

        def stop():
            srv.shutdown()
            srv.server_close()
            t.join(5)
        self.addCleanup(stop)

    def test_nagle_is_off(self):
        import http.client
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        self.addCleanup(conn.close)
        for _ in range(2):
            conn.request("GET", "/api/p/health")
            self.assertTrue(json.loads(conn.getresponse().read())["ok"])
        self.assertEqual(len(self.nodelay), 1)              # both on one kept-alive socket
        self.assertTrue(self.nodelay[0])


class InstanceLinks(unittest.TestCase):
    def test_links_are_checked(self):
        raw = json.dumps([{"name": "Hub", "url": "https://home.example/"}, {"name": "TV app", "url": "/y/tv.apk"},
                          {"name": "bad", "url": "javascript:alert(1)"}, {"name": "", "url": "https://x/"},
                          {"name": "other site", "url": "//evil.example/"}, "junk"])
        self.assertEqual(ts._links(raw), [{"name": "Hub", "url": "https://home.example/"}, {"name": "TV app", "url": "/y/tv.apk"}])
        self.assertEqual(ts._links(""), [])
        self.assertEqual(ts._links("not json"), [])
        self.assertEqual(ts._links('{"name": "x"}'), [])


class HlsOneQuality(unittest.TestCase):
    def setUp(self):
        fmt = lambda itag, size, fps, br: {"itag": itag, "url": "u", "init": "0-1", "index": "2-3", "size": size, "fps": fps,
                                           "bitrate": br, "type": 'video/mp4; codecs="avc1.64002a"'}
        self.d = {"adaptiveFormats": [fmt("137", "1920x1080", 30, 4000000), fmt("299", "1920x1080", 60, 6000000),
                                      fmt("136", "1280x720", 30, 2000000), fmt("160", "256x144", 30, 100000),
                                      {"itag": "140", "url": "u", "init": "0-1", "index": "2-3", "bitrate": 128000,
                                       "type": 'audio/mp4; codecs="mp4a.40.2"'}]}
        self._vj = ts._video_json
        self._warm = ts.HLS_WARM_POOL.submit
        ts._video_json = lambda vid: self.d
        ts.HLS_WARM_POOL.submit = lambda *a, **kw: None

    def tearDown(self):
        ts._video_json = self._vj
        ts.HLS_WARM_POOL.submit = self._warm

    def variants(self, h):
        return re.findall(r"\n(\w{11}/\d+)\.m3u8", ts.hls_master("aaaaaaaaaaa", h))

    def test_all_qualities_without_a_cap(self):
        self.assertEqual(self.variants(0), ["aaaaaaaaaaa/160", "aaaaaaaaaaa/136", "aaaaaaaaaaa/137", "aaaaaaaaaaa/299"])

    def test_best_one_up_to_the_cap(self):
        self.assertEqual(self.variants(4320), ["aaaaaaaaaaa/299"])     # 1080p60 over 1080p30
        self.assertEqual(self.variants(720), ["aaaaaaaaaaa/136"])
        self.assertEqual(self.variants(100), ["aaaaaaaaaaa/160"])      # nothing that small: the smallest


class OtherSites(unittest.TestCase):
    """Personal parts answer only TubeHaus' own pages; client addresses can't be made up."""

    class Fake:
        def __init__(self, headers, peer="127.0.0.1"):
            self.headers, self.client_address, self.sent = headers, (peer, 1234), None
            self.close_connection = False

        def send(self, code, obj):
            self.sent = code

    def ask(self, path, headers, peer="127.0.0.1"):
        f = self.Fake(headers, peer)
        return ts.H.cross_site(f, path), f.sent

    def ip(self, xff, peer="127.0.0.1"):
        return ts.H.client_ip(self.Fake({"X-Forwarded-For": xff} if xff else {}, peer))

    def test_which_parts_are_personal(self):
        for p in ("/api/p/yt/lib", "/api/p/yt/pl/new", "/api/p/yt/dl", "/api/p/auth/login", "/api/p/admin/stats"):
            self.assertTrue(ts.personal(p), p)
        for p in ("/api/p/health", "/api/p/live/x.m3u8", "/api/p/hls/aaaaaaaaaaa.m3u8", "/api/p/sub/aaaaaaaaaaa.vtt",
                  "/api/p/yt/dathumb?v=1", "/api/p/auth/check", "/api/v1/videos/aaaaaaaaaaa", "/companion/x"):
            self.assertFalse(ts.personal(p), p)

    def test_own_page_and_apps_pass(self):
        self.assertEqual(self.ask("/api/p/yt/lib", {"Sec-Fetch-Site": "same-origin", "Origin": "https://t.example"}), (False, None))
        self.assertEqual(self.ask("/api/p/yt/lib", {}), (False, None))             # apps and scripts send neither
        self.assertEqual(self.ask("/api/p/yt/lib", {"Origin": "https://t.example", "Host": "t.example"}), (False, None))

    def test_other_sites_are_refused(self):
        self.assertEqual(self.ask("/api/p/yt/lib", {"Sec-Fetch-Site": "cross-site"}), (True, 403))
        self.assertEqual(self.ask("/api/p/yt/pl/new", {"Origin": "https://evil.example", "Host": "t.example"}), (True, 403))
        self.assertEqual(self.ask("/api/p/yt/pl/new", {"Sec-Fetch-Site": "same-site", "Origin": "https://evil.sslip.io",
                                                      "Host": "t.sslip.io"}), (True, 403))
        self.assertEqual(self.ask("/api/p/yt/pl/new", {"Origin": "null", "Host": "t.example"}), (True, 403))

    def test_app_sign_in_page_opens_after_single_sign_on(self):
        # #122: the provider's site sends the browser back, and the last hop to this page counts as cross-site
        top = lambda h: ts.H.top_page(self.Fake(h))
        self.assertTrue(top({"Sec-Fetch-Site": "cross-site", "Sec-Fetch-Mode": "navigate", "Sec-Fetch-Dest": "document"}))
        self.assertTrue(top({}))                                                       # older browsers send none
        self.assertFalse(top({"Sec-Fetch-Site": "cross-site", "Sec-Fetch-Mode": "cors", "Sec-Fetch-Dest": "empty"}))
        self.assertFalse(top({"Sec-Fetch-Site": "cross-site", "Sec-Fetch-Mode": "navigate", "Sec-Fetch-Dest": "iframe"}))
        # the Allow button's post still has to come from the server's own page
        self.assertEqual(self.ask("/api/p/auth/app/allow", {"Sec-Fetch-Site": "cross-site"}), (True, 403))

    def test_playback_stays_open(self):
        self.assertEqual(self.ask("/api/p/live/aaaaaaaaaaa.m3u8", {"Sec-Fetch-Site": "cross-site"}), (False, None))

    def test_client_address(self):
        self.assertEqual(self.ip(""), "127.0.0.1")
        self.assertEqual(self.ip("9.9.9.9"), "9.9.9.9")
        self.assertEqual(self.ip("1.2.3.4, 9.9.9.9"), "9.9.9.9")          # the visitor wrote 1.2.3.4
        self.assertEqual(self.ip("9.9.9.9, 172.18.0.1"), "9.9.9.9")       # nginx, then Caddy
        self.assertEqual(self.ip("192.168.1.5"), "192.168.1.5")                   # at home
        self.assertEqual(self.ip("1.2.3.4", peer="8.8.4.4"), "8.8.4.4") # not from a proxy: ignored

    def test_client_address_behind_cloudflare(self):
        old, ts.PUBLIC_PROXIES = ts.PUBLIC_PROXIES, 1
        try:
            self.assertEqual(self.ip("1.2.3.4, 9.9.9.9, 104.16.0.1"), "9.9.9.9")
        finally:
            ts.PUBLIC_PROXIES = old


class SharedTls(unittest.TestCase):
    """https to YouTube and Google uses one TLS context: Python 3.11 built a new one, and read the system's
    certificates into it, for every request and every kept-open connection"""
    def test_a_request_builds_no_context_of_its_own(self):
        import socket
        import ssl
        from unittest import mock
        for o in (ts.YT, ts.PIC):
            self.assertTrue(any(isinstance(h, ts._GoogleOnly) for h in o.handlers))     # redirects still checked
        s = socket.socket()
        s.bind(("127.0.0.1", 0))                    # bound, not listening: each request is refused at connect
        url = "https://127.0.0.1:%d/" % s.getsockname()[1]
        made, old = [], ssl._create_default_https_context
        try:
            with mock.patch.object(ssl, "_create_default_https_context", lambda *a, **k: made.append(1) or old(*a, **k)), \
                    mock.patch.dict(os.environ, no_proxy="*", NO_PROXY="*"), \
                    mock.patch.object(ts, "google_host", lambda u: True):
                for fetch in (lambda: ts.YT.open(url, timeout=2), lambda: ts.PIC.open(url, timeout=2), lambda: ts.get(url, 2)):
                    with self.assertRaises(OSError):
                        fetch()
        finally:
            s.close()
        self.assertEqual(made, [])

    def test_the_kept_open_connections_use_it(self):
        from unittest import mock
        made = []

        class Conn:
            sock = None

            def __init__(self, *a, context=None, **k):
                made.append(context)

            def request(self, *a, **k):
                raise OSError("no network here")

            def close(self):
                pass

        def pic(*a, **k):
            raise OSError("no network here")
        with mock.patch.object(ts.http.client, "HTTPSConnection", Conn), \
                mock.patch.multiple(ts, _it_idle=ts.queue.LifoQueue(), _gv_idle={}, _IMG_CONNS={},   # none kept yet
                                    _img_proxied=lambda h: False, PIC=mock.Mock(open=pic), YT=mock.Mock(open=pic)):
            ts._it_conn(2)
            ts._gv_conn("rr1---sn-x.googlevideo.com", 2)
            for fetch in (lambda: ts.GVPool().get("https://rr1---sn-x.googlevideo.com/videoplayback", 2),
                          lambda: ts._img_fetch_ka("https://i.ytimg.com/vi/x/hqdefault.jpg", 2)):
                with self.assertRaises(OSError):
                    fetch()
        self.assertEqual(made, [ts.TLS] * 4)


class HouseholdAccounts(unittest.TestCase):
    """HT_ACCOUNTS=1 without public mode: one library per account, password change, casting per account."""

    def setUp(self):
        self.old = (ts.ACCOUNTS, ts.PUBLIC_MODE, ts.USERS, getattr(ts._req, "user", None))
        ts.ACCOUNTS, ts.PUBLIC_MODE = True, False
        ts.USERS = os.path.join(tempfile.mkdtemp(prefix="th-users-"), "users.json")
        ts.auth_tries.clear()

    def tearDown(self):
        ts.ACCOUNTS, ts.PUBLIC_MODE, ts.USERS, ts._req.user = self.old
        ts.auth_tries.clear()

    def as_user(self, u):
        ts._req.user = u

    def test_each_account_has_its_own_library(self):
        self.as_user("hh_anna")
        self.assertEqual(ts.ytlib_post("/api/p/yt/pos", {"id": "aaaaaaaaaaa", "t": 30, "len": 100})[0], 200)
        self.as_user("hh_ben")
        self.assertNotIn("aaaaaaaaaaa", ts._yt_load()["pos"])
        ts.ytlib_post("/api/p/yt/pos", {"id": "bbbbbbbbbbb", "t": 5, "len": 100})
        self.as_user("hh_anna")
        self.assertEqual(set(ts._yt_load()["pos"]), {"aaaaaaaaaaa"})
        self.assertTrue(os.path.exists(os.path.join(ts.STATE, "users", "hh_anna", "ytlib.json")))
        self.assertIn("hh_ben", ts._lib_owners())
        self.assertIsNone(ts._lib_owners()[0])                      # and the shared one
        self.assertNotIn("bbbbbbbbbbb", ts._yt_load(None)["pos"])   # nothing went into the shared library

    def test_a_channel_stays_in_the_feed_while_another_account_follows_it(self):
        cid = "UC" + "h" * 22
        started = []

        class Caught:                                              # the subscription's feed worker, run below by hand
            def __init__(self, target, args=(), **k):
                started.append((target, args))

            def start(self):
                pass
        old = ts.yt_feed_one, ts.yt_feed_live, ts.threading.Thread
        ts.yt_feed_one = ts.yt_feed_live = lambda *a, **k: None   # no network here
        ts.threading.Thread = Caught
        try:
            for u in ("hh_cara", "hh_dan"):
                self.as_user(u)
                ts.ytlib_post("/api/p/yt/sub", {"id": cid, "name": "Shared", "on": True})
            ts.threading.Thread = old[2]
            self.assertEqual(len(started), 2)
            for target, args in started:                           # while the stubs are in place
                target(*args)
            ts.yt_feed["items"][cid] = [{"id": "vid00000001", "published": 1}]
            ts.feed_live[cid] = {"at": time.time(), "recent": True, "live": [], "seen": {}}
            ts.ytlib_post("/api/p/yt/sub", {"id": cid, "on": False})      # dan leaves, cara still follows
            self.assertIn(cid, ts.yt_feed["items"])
            self.assertIn(cid, ts.feed_live)
            self.as_user("hh_cara")
            ts.ytlib_post("/api/p/yt/sub", {"id": cid, "on": False})      # the last one leaves
            self.assertNotIn(cid, ts.yt_feed["items"])
            self.assertNotIn(cid, ts.feed_live)
        finally:
            ts.yt_feed_one, ts.yt_feed_live, ts.threading.Thread = old

    def test_account_folders_stay_inside_users(self):
        for bad in ("../etc", "a/b", "..", "AB", "x", "", None, "a"*25):
            self.assertIsNone(ts._udir(bad), bad)
        self.assertTrue(ts._udir("hh_anna").endswith(os.path.join("users", "hh_anna")))

    def test_no_accounts_means_the_shared_library(self):
        ts.ACCOUNTS = False
        self.as_user("hh_anna")
        self.assertEqual(ts._ytlib_file(), ts.YTLIB)

    def test_a_public_instances_accounts_keep_their_own_library(self):
        ts.PUBLIC_MODE = True
        self.as_user("hh_anna")
        self.assertIn(os.path.join("users", "hh_anna"), ts._ytlib_file())
        ts._req.user = None                       # a visitor without an account: no library calls at all
        self.assertFalse(ts.own_lib())
        self.assertTrue(ts.public_blocked("GET", "/api/p/yt/lib"))

    def test_first_account_takes_over_the_shared_library(self):
        ts.jsave(ts.YTLIB, {"subs": {"UCaaaaaaaaaaaaaaaaaaaaaa": {"name": "x"}}, "hist": [], "pos": {}})
        try:
            self.assertEqual(ts.auth_signup({"username": "hh_first", "password": "a fine password"}, "7.7.7.7")[0], 200)
            self.assertIn("UCaaaaaaaaaaaaaaaaaaaaaa", ts._yt_load("hh_first")["subs"])
            self.assertEqual(ts.auth_signup({"username": "hh_second", "password": "a fine password"}, "7.7.7.8")[0], 200)
            self.assertEqual(ts._yt_load("hh_second")["subs"], {})
        finally:
            os.remove(ts.YTLIB)

    def test_password_change(self):
        _, d = ts.auth_signup({"username": "hh_pw", "password": "old password 1"}, "8.8.8.1")
        old_cookie = d["cookie"]
        self.assertEqual(ts.auth_password({"old": "wrong one!", "new": "new password 2"}, "hh_pw", "8.8.8.1")[0], 403)
        self.assertEqual(ts.auth_password({"old": "old password 1", "new": "short"}, "hh_pw", "8.8.8.1")[0], 400)
        self.assertEqual(ts.auth_password({"old": "old password 1", "new": "x"}, None, "8.8.8.1")[0], 401)
        code, _ = ts.auth_password({"old": "old password 1", "new": "new password 2"}, "hh_pw", "8.8.8.1")
        self.assertEqual(code, 200)
        self.assertIsNone(ts.session_user(old_cookie))              # other devices are signed out
        self.assertEqual(ts.session_user(ts.session_make("hh_pw", ts.jload(ts.USERS, {})["hh_pw"]["gen"])), "hh_pw")
        self.assertEqual(ts.auth_login({"username": "hh_pw", "password": "new password 2"}, "8.8.8.2")[0], 200)
        self.assertEqual(ts.auth_login({"username": "hh_pw", "password": "old password 1"}, "8.8.8.3")[0], 401)

    def test_casting_stays_within_an_account(self):
        self.as_user("hh_tvowner")
        ts.cast_wait({"id": "tv-living-room", "name": "TV", "tv": "1"})
        self.assertIn("tv-living-room", [x["id"] for x in ts.cast_devices()["devices"]])
        self.as_user("hh_other")
        self.assertNotIn("tv-living-room", [x["id"] for x in ts.cast_devices()["devices"]])
        code, _ = ts.cast_send({"to": "tv-living-room", "cmd": {"type": "toggle"}})
        self.assertEqual(code, 404)
        self.assertEqual(ts.cast_wait({"id": "tv-living-room", "name": "x"}), {"error": "bad id"})

    def test_a_screen_open_to_every_account(self):
        self.as_user("hh_family_tv")
        ts.cast_wait({"id": "tv-shared-room", "name": "TV", "tv": "1", "open": "1"})
        self.as_user("hh_kid")
        seen = [x for x in ts.cast_devices()["devices"] if x["id"] == "tv-shared-room"]
        self.assertEqual(len(seen), 1)
        self.assertFalse(seen[0]["mine"])
        self.assertEqual(ts.cast_send({"to": "tv-shared-room", "from": "Phone", "cmd": {"type": "toggle"}})[0], 200)
        self.assertEqual(ts.cast_q[-1]["from"], "Phone (hh_kid)")      # the TV is told whose phone sent it
        # still only its own account may take over its id
        self.assertEqual(ts.cast_wait({"id": "tv-shared-room", "name": "x"}), {"error": "bad id"})
        # a guest (no account) can't send to it
        self.as_user(None)
        self.assertNotIn("tv-shared-room", [x["id"] for x in ts.cast_devices()["devices"]])
        self.assertEqual(ts.cast_send({"to": "tv-shared-room", "cmd": {"type": "toggle"}})[0], 404)
        # and closed again, it's its own account's only
        self.as_user("hh_family_tv")
        ts.cast_wait({"id": "tv-shared-room", "name": "TV", "tv": "1", "open": "0"})
        self.as_user("hh_kid")
        self.assertNotIn("tv-shared-room", [x["id"] for x in ts.cast_devices()["devices"]])

    def test_a_screen_says_what_it_plays(self):
        self.as_user("hh_state_tv")
        ts.cast_wait({"id": "tv-state-room", "name": "TV", "tv": "1", "open": "1", "remote": "1"})
        self.assertEqual(ts.screen_state_post({"id": "tv-state-room", "v": "dQw4w9WgXcQ", "pos": 61000, "len": 212000, "playing": True})[0], 200)
        self.as_user("hh_state_phone")       # another account may read it, as it may send to it
        self.assertTrue([x for x in ts.cast_devices()["devices"] if x["id"] == "tv-state-room"][0]["remote"])
        code, d = ts.screen_state_get({"id": "tv-state-room"})
        self.assertEqual(code, 200)
        self.assertEqual((d["now"]["v"], d["now"]["pos"], d["now"]["playing"]), ("dQw4w9WgXcQ", 61000, True))
        # but not say it for the TV
        self.assertEqual(ts.screen_state_post({"id": "tv-state-room", "v": "dQw4w9WgXcQ"})[0], 404)
        self.assertEqual(ts.cast_send({"to": "tv-state-room", "cmd": {"type": "seek", "to": 90}})[0], 200)
        self.assertEqual(ts.cast_q[-1]["cmd"], {"type": "seek", "to": 90})
        self.assertEqual(ts.cast_send({"to": "tv-state-room", "cmd": {"type": "pause"}})[0], 200)
        # a malformed moment is refused, not a dropped connection
        self.assertEqual(ts.cast_send({"to": "tv-state-room", "cmd": {"type": "seek", "to": "abc"}})[0], 400)
        self.assertEqual(ts.cast_send({"to": "tv-state-room", "cmd": {"type": "seek", "d": "abc"}})[0], 400)
        self.assertEqual(ts.cast_send({"to": "tv-state-room", "cmd": {"type": "play", "id": "dQw4w9WgXcQ", "t": "abc"}})[0], 400)
        self.assertEqual(ts.cast_send({"to": "tv-state-room", "cmd": {"type": "play", "id": "dQw4w9WgXcQ", "t": float("inf")}})[0], 400)
        self.assertEqual(ts.cast_send({"to": "tv-state-room", "cmd": {"type": "seek", "to": float("inf")}})[0], 400)
        self.assertEqual(ts.cast_send({"to": "tv-state-room", "cmd": {"type": "seek", "d": float("inf")}})[0], 400)
        self.assertEqual(ts.cast_send({"to": "tv-state-room", "cmd": {"type": "play", "id": "dQw4w9WgXcQ", "t": 999999}})[0], 200)
        self.assertEqual(ts.cast_q[-1]["cmd"], {"type": "play", "id": "dQw4w9WgXcQ", "t": 86400})
        self.assertEqual(ts.screen_state_post({"id": "tv-state-room", "v": "dQw4w9WgXcQ", "pos": float("inf"), "len": 1000})[0], 400)
        self.assertEqual(ts.screen_state_post({"id": "tv-state-room", "v": "dQw4w9WgXcQ", "pos": 0, "len": float("inf")})[0], 400)
        # the screen renewing its poll keeps the state it reported
        self.as_user("hh_state_tv")
        ts.cast_wait({"id": "tv-state-room", "name": "TV", "tv": "1", "open": "1", "remote": "1"})
        self.as_user("hh_state_phone")
        self.assertEqual(ts.screen_state_get({"id": "tv-state-room"})[1]["now"]["v"], "dQw4w9WgXcQ")
        self.as_user(None)
        self.assertEqual(ts.screen_state_get({"id": "tv-state-room"})[0], 404)

    def test_listening_room_shares_its_songs(self):
        songs = [{"id": f"song{i:07d}", "title": f"Song {i}", "artist": "A", "len": 200, "art": "https://lh3.googleusercontent.com/x"} for i in range(3)]
        code, a = ts.party_create({"kind": "music", "v": "song0000000", "playing": True, "name": "Ann", "queue": {"songs": songs, "rep": "all"}})
        self.assertEqual((code, a["kind"], a["lead"]), (200, "music", True))
        rc = a["code"]
        try:
            b = ts.party_join({"code": rc, "name": "Ben"})[1]
            self.assertEqual([x["id"] for x in b["queue"]["songs"]], [x["id"] for x in songs])
            self.assertEqual((b["queue"]["rep"], b["queue"]["mine"], b["lead"]), ("all", False, False))
            # a message doesn't carry the songs again
            ts.party_update({"code": rc, "me": b["me"], "say": "hi"})
            self.assertNotIn("queue", ts.party_wait({"code": rc, "me": a["me"], "since": str(b["seq"])})[1])
            # another song and a new list: both come together, cleaned
            bad = [{"id": "nope"}, "x", {"id": "song0000009", "title": "T" * 999, "len": "abc", "art": "javascript:alert(1)", "artistId": "../x", "auto": 1}]
            seq = ts.parties[rc]["seq"]
            self.assertEqual(ts.party_update({"code": rc, "me": b["me"], "v": "song0000009", "i": 0, "playing": True, "queue": {"songs": bad, "rep": "?"}})[0], 200)
            got = ts.party_wait({"code": rc, "me": a["me"], "since": str(seq)})[1]
            self.assertEqual((got["state"]["v"], got["state"]["i"], got["lead"], got["queue"]["rep"]), ("song0000009", 0, False, "off"))
            self.assertEqual(got["queue"]["songs"], [{"id": "song0000009", "len": 0, "art": "", "title": "T" * 200, "artist": "", "album": "", "artistId": "", "albumId": "", "auto": True}])
            # Ben leaves: Ann adds the songs from now on
            ts.party_update({"code": rc, "me": b["me"], "leave": True})
            self.assertTrue(ts.party_wait({"code": rc, "me": a["me"], "since": "0"})[1]["lead"])
        finally:
            with ts.party_cond:
                ts.parties.pop(rc, None)
        # a room for videos has no songs
        code, v = ts.party_create({"v": "dQw4w9WgXcQ", "name": "Host", "queue": {"songs": songs}})
        self.assertEqual((v["kind"], "queue" in v), ("video", False))
        with ts.party_cond:
            ts.parties.pop(v["code"], None)

    def test_party_members_never_see_each_others_ids(self):
        songs = [{"id": "song0000000", "title": "One"}]
        a = ts.party_create({"kind": "music", "v": "song0000000", "playing": True, "name": "Ann", "queue": {"songs": songs}})[1]
        rc = a["code"]
        try:
            b = ts.party_join({"code": rc, "name": "Ben"})[1]
            ts.party_update({"code": rc, "me": a["me"], "react": ts.PARTY_REACTS[0]})
            ts.party_update({"code": rc, "me": a["me"], "say": "hi"})
            for me, other, mine in ((a, b, True), (b, a, False)):
                got = ts.party_wait({"code": rc, "me": me["me"], "since": "0"})[1]
                self.assertNotIn(other["me"], json.dumps(got))
                self.assertEqual((got["state"]["mine"], got["queue"]["mine"], got["reacts"][0]["mine"]), (mine,) * 3)
            self.assertNotIn(a["me"], json.dumps(b))
        finally:
            with ts.party_cond:
                ts.parties.pop(rc, None)

    def test_party_join_evicts_stale_members(self):
        code, room = ts.party_create({"v": "dQw4w9WgXcQ", "name": "Host"})
        self.assertEqual(code, 200)
        rc = room["code"]
        try:
            old = time.time() - 120
            expired = time.time() - 1900
            with ts.party_cond:
                for i in range(19):
                    ts.parties[rc]["members"][f"stale{i:011d}"] = {"name": f"Gone{i}", "seen": old}
                ts.parties[rc]["members"]["ancient000000001"] = {"name": "Ancient", "seen": expired}
            code, joined = ts.party_join({"code": rc, "name": "Newcomer"})
            self.assertEqual(code, 200)
            self.assertIn("Newcomer", joined["members"])
            self.assertIn("Host", joined["members"])
            self.assertEqual(len(joined["members"]), 2)
            # members only away for a minute can still resume polling, while 30-minute idle entries are dropped
            self.assertEqual(ts.party_wait({"code": rc, "me": "stale00000000000", "since": "0"})[0], 200)
            self.assertEqual(ts.party_update({"code": rc, "me": "stale00000000001", "say": "back"})[0], 200)
            with ts.party_cond:
                self.assertNotIn("ancient000000001", ts.parties[rc]["members"])
        finally:
            with ts.party_cond:
                ts.parties.pop(rc, None)

    def test_party_join_limits_and_malformed_inputs(self):
        code, room = ts.party_create({"v": "dQw4w9WgXcQ", "name": "Host"})
        self.assertEqual(code, 200)
        rc = room["code"]
        try:
            now = time.time()
            with ts.party_cond:
                for i in range(19):
                    ts.parties[rc]["members"][f"actv{i:012d}"] = {"name": f"User{i}", "seen": now}
            # 20 active members block a newcomer, but an existing member can rejoin
            self.assertEqual(ts.party_join({"code": rc, "name": "Extra"})[0], 403)
            self.assertEqual(ts.party_join({"code": rc, "me": [], "name": "Extra"})[0], 403)
            code, rejoined = ts.party_join({"code": rc, "me": room["me"], "name": "Host"})
            self.assertEqual(code, 200)
            self.assertEqual(rejoined["me"], room["me"])
            # huge integer t does not raise OverflowError in _party_state
            code, _ = ts.party_update({"code": rc, "me": room["me"], "v": "dQw4w9WgXcQ", "t": 10**400, "playing": False})
            self.assertEqual(code, 200)
            with ts.party_cond:
                self.assertEqual(ts.parties[rc]["state"]["t"], 0.0)
        finally:
            with ts.party_cond:
                ts.parties.pop(rc, None)

    def test_library_calls_need_a_sign_in(self):
        class F:
            sent = None
            def send(self, code, obj): self.sent = code
        f = F()
        self.as_user(None)
        self.assertTrue(ts.H.needs_sign_in(f, "/api/p/yt/lib"))
        self.assertEqual(f.sent, 401)
        self.assertFalse(ts.H.needs_sign_in(f, "/api/p/auth/login"))
        self.assertFalse(ts.H.needs_sign_in(f, "/api/p/live/aaaaaaaaaaa.m3u8"))
        self.as_user("hh_anna")
        self.assertFalse(ts.H.needs_sign_in(f, "/api/p/yt/lib"))




class CleanCaptions(unittest.TestCase):
    RAW = ("WEBVTT\nKind: captions\nLanguage: en\n\n"
           "00:03:08.000 --> 00:03:09.000 align:start position:0%\n \nhaven't been doing that yet.\n\n"
           "00:03:09.000 --> 00:03:10.500\nhaven't been doing that yet.\n"
           "Now<00:03:09.217><c> is</c><00:03:09.316><c> the</c><00:03:09.417><c> time.</c>\n")

    def test_word_timings_and_settings_go(self):
        out = ts._clean_vtt(self.RAW)
        self.assertNotIn("<", out)
        self.assertNotIn("align:", out)
        self.assertIn("Now is the time.", out)
        # the rolling line shows once
        self.assertEqual(out.count("haven't been doing that yet."), 1)

    def test_line_after_a_pause(self):
        # a cue after a pause has " " as its top line; the words under it belong to the cue and keep its start
        raw = ("WEBVTT\n\n00:00:05.200 --> 00:00:06.230\n \nWhat's<00:00:05.360><c> up,</c><00:00:05.480><c> friend?</c>\n\n"
               "00:00:06.230 --> 00:00:06.240\nWhat's up, friend?\n \n\n"
               "00:00:06.240 --> 00:00:07.790\nWhat's up, friend?\nanother<00:00:06.480><c> video.</c>\n")
        out = ts._clean_vtt(raw)
        self.assertIn("00:00:05.200 --> 00:00:06.230\nWhat's up, friend?\n", out)
        self.assertIn("00:00:06.240 --> 00:00:07.790\nanother video.\n", out)
        self.assertEqual(out.count("What's up, friend?"), 1)


class TitleTranslation(unittest.TestCase):
    def setUp(self):
        self.asked = []
        self.real = ts._translate_auto

        def fake(lines, tl):
            self.asked.append(list(lines))
            return [(None, False) if l == "no answer" else (None, True) if l.startswith("mine:") else ("[%s] %s" % (tl, l), True) for l in lines]
        ts._translate_auto = fake
        ts.tr_mem, ts.tr_saved = {}, 0.0

    def tearDown(self):
        ts._translate_auto = self.real
        ts.tr_mem = None

    def test_translated_once_and_remembered(self):
        code, d = ts.titles_tr({"tl": "ko", "q": ["Why is the sky blue?", "mine: already Korean", "Why is the sky blue?"]})
        self.assertEqual(code, 200)
        self.assertEqual(d["t"], ["[ko] Why is the sky blue?", "mine: already Korean", "[ko] Why is the sky blue?"])
        self.assertEqual(self.asked, [["Why is the sky blue?", "mine: already Korean"]])       # each title once
        ts.titles_tr({"tl": "ko", "q": ["Why is the sky blue?", "mine: already Korean"]})
        self.assertEqual(len(self.asked), 1)                                                   # nothing asked again
        self.assertEqual(ts.jload(ts.TR_FILE, {})["ko"]["Why is the sky blue?"], "[ko] Why is the sky blue?")

    def test_each_language_has_its_own(self):
        ts.titles_tr({"tl": "ko", "q": ["Hello"]})
        self.assertEqual(ts.titles_tr({"tl": "ja", "q": ["Hello"]})[1]["t"], ["[ja] Hello"])
        self.assertEqual(len(self.asked), 2)

    def test_no_answer_is_asked_again_later(self):
        self.assertEqual(ts.titles_tr({"tl": "ko", "q": ["no answer"]})[1]["t"], ["no answer"])
        ts.titles_tr({"tl": "ko", "q": ["no answer"]})
        self.assertEqual(len(self.asked), 2)

    def test_bad_requests_and_limits(self):
        self.assertEqual(ts.titles_tr({"tl": "../x", "q": ["a"]})[0], 400)
        self.assertEqual(ts.titles_tr({"tl": "ko", "q": "a"})[0], 400)
        code, d = ts.titles_tr({"tl": "ko", "q": ["t%d" % i for i in range(200)] + ["x" * 5000]})
        self.assertEqual(len(d["t"]), 60)                                                      # 60 titles a request
        self.assertTrue(all(len(x) <= 300 for q in self.asked for x in q))

    def test_only_so_many_are_kept(self):
        keep, ts.TR_KEEP = ts.TR_KEEP, 5
        try:
            ts.titles_tr({"tl": "ko", "q": ["a%d" % i for i in range(9)]})
            self.assertEqual(list(ts.tr_mem["ko"]), ["a4", "a5", "a6", "a7", "a8"])
        finally:
            ts.TR_KEEP = keep

    def test_not_on_public_instances(self):
        ts.PUBLIC_MODE = True
        try:
            self.assertTrue(ts.public_blocked("POST", "/api/p/yt/tr"))
        finally:
            ts.PUBLIC_MODE = False
        self.assertTrue(ts.personal("/api/p/yt/tr"))            # other web sites can't use it as a translator


class MusicSongsFromAlbums(unittest.TestCase):
    """Music search: a song's album recording first, the music videos and lyric uploads of it left out."""

    def setUp(self):
        self.albums = {
            "MPREb_lovepoem": {"songs": [ts._m_song("aaaaaaaaaaa", "Blueming", "IU", album="Love poem", album_id="MPREb_lovepoem"),
                                         ts._m_song("bbbbbbbbbbb", "Love poem", "IU", album="Love poem", album_id="MPREb_lovepoem")]},
            "MPREb_karaoke": {"songs": [ts._m_song("ccccccccccc", "Blueming", "Karaoke Kings", album="Hits", album_id="MPREb_karaoke")]},
        }
        self._album, self._song_of = ts._album_cached, ts.music_song_of
        ts._album_cached = lambda bid, hl, region: self.albums[bid]
        ts.music_song_of = lambda *a: {}

    def tearDown(self):
        ts._album_cached, ts.music_song_of = self._album, self._song_of

    def test_album_track_first_and_its_videos_dropped(self):
        videos = [ts._m_song("v0000000001", "[MV] IU(아이유) _ Blueming(블루밍)", "1theK (원더케이)"),
                  ts._m_song("v0000000002", "IU Blueming Lyrics (아이유 블루밍 가사)", "Lemoring"),
                  ts._m_song("v0000000003", "[IU] Blueming Live Clip (2019 IU Tour Concert)", "이지금 [IU Official]"),
                  ts._m_song("v0000000004", "Through the Night(밤편지)", "이지금 [IU Official]")]
        albums = [{"id": "MPREb_karaoke", "sub": "Single • Karaoke Kings • 2020", "kind": "album"},
                  {"id": "MPREb_lovepoem", "sub": "EP • IU • 2019", "kind": "album"}]
        out = ts.music_songs_first_from_albums("아이유 블루밍", [], albums, videos, "ko", "KR")
        self.assertEqual(out[0]["id"], "aaaaaaaaaaa")                  # IU's own recording, not the karaoke album
        ids = [s["id"] for s in out]
        self.assertNotIn("ccccccccccc", ids)
        self.assertNotIn("v0000000001", ids)                          # the music video of the same song
        self.assertNotIn("v0000000002", ids)                          # a lyric upload of it
        self.assertEqual(ids[-1], "v0000000003")                      # a live version: kept, last
        self.assertIn("v0000000004", ids)                             # another song stays

    def test_nothing_found_keeps_the_videos(self):
        videos = [ts._m_song("v0000000009", "Some vlog", "Someone")]
        self.assertEqual(ts.music_songs_first_from_albums("abc xyz", [], [], videos, "en", "US"), videos)


class MusicAnswersKeptPerSong(unittest.TestCase):
    """Lyrics and a video's song are kept under what they were found from, not only the video id."""

    def setUp(self):
        self.real = ts.music_lyrics, ts.music_song_of
        self.calls = []
        ts.music_lyrics = lambda title, artist, length: self.calls.append(("lyrics", title, artist, length)) or {"for": title}
        ts.music_song_of = lambda title, artist, length, hl, region: self.calls.append(("song", title, artist, length)) or {"for": title}
        self.kept = dict(ts.music_cache)
        ts.music_cache.clear()

    def tearDown(self):
        ts.music_lyrics, ts.music_song_of = self.real
        ts.music_cache.clear()
        ts.music_cache.update(self.kept)

    def ask(self, what, **qs):
        return ts.music_api("/api/p/yt/music/" + what, {"v": "aaaaaaaaaaa", **qs})

    def test_another_title_for_the_same_video_gets_its_own_answer(self):
        for what in ("lyrics", "song"):
            self.calls.clear()
            self.assertEqual(self.ask(what, title="Blueming", artist="IU", len="217"), (200, {"for": "Blueming"}))
            self.assertEqual(self.ask(what, title="[MV] IU(아이유) _ Blueming(블루밍)", artist="1theK (원더케이)", len="217"),
                             (200, {"for": "[MV] IU(아이유) _ Blueming(블루밍)"}))
            self.assertEqual(self.ask(what, title="Blueming", artist="IU", len="240"), (200, {"for": "Blueming"}))
            self.assertEqual(len(self.calls), 3, what)                # another length is another answer too

    def test_the_same_song_is_asked_once(self):
        for what in ("lyrics", "song"):
            self.calls.clear()
            self.ask(what, title="Blueming", artist="IU", len="217")
            self.assertEqual(self.ask(what, title=" Blueming ", artist="IU  ", len="217"), (200, {"for": "Blueming"}))
            self.assertEqual(len(self.calls), 1, what)

    def test_a_song_without_a_title_is_turned_away(self):
        self.assertEqual(self.ask("lyrics", artist="IU"), (400, {"error": "bad song"}))
        self.assertEqual(self.ask("song", title="Blueming", v="bad"), (400, {"error": "bad song"}))
        self.assertEqual(self.calls, [])



class ApiAnswersKept(unittest.TestCase):
    def setUp(self):
        self.real = ts.eng_api_now
        self.calls = []
        ts.api_cache.clear()

    def tearDown(self):
        ts.eng_api_now = self.real
        ts.api_cache.clear()

    def answer(self, code, obj):
        def fake(path, qs, hl="", gl=""):
            self.calls.append(path)
            return code, obj
        ts.eng_api_now = fake

    def test_answers_are_kept_in_a_cache_with_a_byte_budget_and_each_read_is_a_copy(self):
        self.answer(200, [{"title": "Ä", "videoId": "a" * 11}])
        _, first = ts.eng_api("/api/v1/search", {"q": "x"})
        first[0]["title"] = "changed by a reader"
        code, again = ts.eng_api("/api/v1/search", {"q": "x"})
        self.assertEqual((code, again), (200, [{"title": "Ä", "videoId": "a" * 11}]))
        self.assertEqual(self.calls, ["/api/v1/search"])
        self.assertIs(ts.CACHES.get("api"), ts.api_cache)
        self.assertGreater(ts.api_cache.stats()["bytes"], 0)

    def test_an_error_is_sent_not_kept_and_a_failed_refresh_keeps_the_answer_and_the_stats_line(self):
        self.answer(502, {"error": "YouTube"})
        self.assertEqual(ts.eng_api("/api/v1/search", {"q": "x"}), (502, {"error": "YouTube"}))
        self.assertEqual(ts.eng_api("/api/v1/search", {"q": "x"}), (502, {"error": "YouTube"}))
        self.assertEqual(len(self.calls), 2)
        self.assertEqual(len(ts.api_cache), 0)
        key = ("/api/v1/search", (("q", "x"),), "", "")
        ts.api_cache.put(key, [{"videoId": "b" * 11}], ttl=-100)   # past its TTL, still served
        started = []

        class Caught:                                              # the refresh thread, run below by hand
            def __init__(self, target, args, **k):
                started.append((target, args))

            def start(self):
                pass
        thread = ts.threading.Thread
        ts.threading.Thread = Caught
        try:
            self.assertEqual(ts.eng_api("/api/v1/search", {"q": "x"}), (200, [{"videoId": "b" * 11}]))
        finally:
            ts.threading.Thread = thread
        for tag in ("cache:api", "cache:api:refresh"):
            ts._log_at.pop(tag, None)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            target, args = started[0]
            target(*args)                                          # YouTube says 502 again
            ts.mem_gc()
        self.assertEqual(ts.api_cache.get(key), [{"videoId": "b" * 11}])
        self.assertIn("[cache:api] 1 entries", out.getvalue())   # the failure doesn't hold back the stats line
        self.assertIn("[cache:api:refresh] FAIL", out.getvalue())

    def test_a_long_query_counts_against_the_budget_too(self):
        # a 70-byte answer under a query of 4,000 characters, each one new: the keys are what fills the memory
        self.answer(200, {"ucid": "UC" + "a" * 22, "pageType": "WEB_PAGE_TYPE_CHANNEL"})
        budget = ts.api_cache.max_bytes
        ts.api_cache.max_bytes = 1024 * 1024
        evicted = ts.api_cache.evictions                  # clear() doesn't reset the counter
        try:
            for i in range(1000):
                ts.eng_api("/api/v1/resolveurl", {"url": "https://youtu.be/abcdefghijk", "pad": "x" * 4000 + str(i)})
            st = ts.api_cache.stats()
            self.assertLessEqual(st["bytes"], 1024 * 1024)
            self.assertLessEqual(sum(ts._footprint(k) for k in ts.api_cache._data), st["bytes"])  # the keys are in it
            self.assertLess(len(ts.api_cache), 250)                # over 4 KB an entry with its key, not 70 bytes
            self.assertEqual(st["evictions"] - evicted, 1000 - len(ts.api_cache))
        finally:
            ts.api_cache.max_bytes = budget


class MemoryCaches(unittest.TestCase):
    UCID = "UC" + "memcachetest" + "0" * 10      # its own: other tests subscribe to UCaaa... and fetch it behind

    def setUp(self):
        self._it_call = ts.it_call
        self.calls = 0

        def fake(endpoint, body, **k):
            self.calls += 1
            return {"contents": {"page": body["browseId"]}}
        ts.it_call = fake
        self.saved = [(c, dict(c)) for c in (ts.eng_ch_cache, ts.eng_ch_chips, ts.vid_cache, ts.eng_pl_heads)]
        for c, _ in self.saved:
            c.clear()
        ts.api_cache.clear()

    def tearDown(self):
        ts.it_call = self._it_call
        for c, before in self.saved:
            c.clear()
            c.update(before)
        ts.api_cache.clear()

    def test_feed_reads_dont_keep_channel_pages(self):
        quiet = ts.ch_unkept(lambda: ts._ch_browse(self.UCID, "en", "US"))
        self.assertEqual(quiet(), {"contents": {"page": self.UCID}})
        self.assertEqual(ts.eng_ch_cache, {})
        ts._ch_browse(self.UCID, "en", "US")                      # someone opening the channel: kept
        self.assertEqual(len(ts.eng_ch_cache), 1)
        quiet()                                                    # and a feed read still uses it
        self.assertEqual(self.calls, 2)

    def test_pages_are_kept_again_after_a_feed_read_fails(self):
        def boom():
            raise RuntimeError("YouTube")
        with self.assertRaises(RuntimeError):
            ts.ch_unkept(boom)()
        ts._ch_browse(self.UCID, "en", "US")
        self.assertEqual(len(ts.eng_ch_cache), 1)

    def test_a_stale_answer_refreshed_behind_a_feed_read_keeps_no_page(self):
        path = f"/api/v1/channels/{self.UCID}/videos"
        key = (path, (), "", "")
        ts.api_cache.put(key, {"videos": [], "continuation": None}, ttl=-100)   # past its TTL, not stale
        started = []

        class Caught:                                              # the refresh thread, run below by hand: no timing
            def __init__(self, target, args, **k):
                started.append((target, args))

            def start(self):
                pass
        thread = ts.threading.Thread
        ts.threading.Thread = Caught
        try:
            code, _ = ts.ch_unkept(lambda: ts.eng_api(path, {}))()
        finally:
            ts.threading.Thread = thread
        self.assertEqual(code, 200)
        self.assertEqual(len(started), 1)
        target, args = started[0]
        target(*args)                                              # in this thread, outside ch_unkept
        self.assertEqual(self.calls, 1)                            # it was refreshed behind the answer...
        self.assertEqual(ts.eng_ch_cache, {})                      # ...without keeping the page
        self.assertNotIn(key, ts.api_cache._busy)

    def _tab(self):
        chips = [{"chipViewModel": {"text": t, "tapCommand": {"innertubeCommand": {"continuationCommand": {"token": "TOK-" + t}}}}}
                 for t in ("latest", "popular", "oldest")]
        return {"metadata": {"channelMetadataRenderer": {"title": "Mem", "externalId": self.UCID}},
                "contents": {"twoColumnBrowseResultsRenderer": {"tabs": [{"tabRenderer": {"selected": True, "content": {
                    "richGridRenderer": {"header": {"chipBarViewModel": {"chips": chips}}, "contents": []}}}}]}}}

    def test_a_tabs_answer_isnt_kept_but_its_sort_chips_are(self):
        asked = []

        def fake(endpoint, body, **k):
            asked.append(body.get("continuation") or body.get("params"))
            return self._tab() if body.get("browseId") else {"onResponseReceivedActions": []}
        ts.it_call = fake
        for sort in ("newest", "popular", "oldest"):
            r = ts.eng_channel_tab(self.UCID, "videos", {"sort_by": sort}, "en", "US")
            self.assertEqual(r, {"videos": [], "continuation": None})
        self.assertEqual(ts.eng_ch_cache, {})                      # the tab's whole answer isn't kept...
        self.assertEqual(ts.eng_ch_chips[(self.UCID, "en", "videos")][1:], ("Mem", ["TOK-latest", "TOK-popular", "TOK-oldest"]))
        tab = ts.urllib.parse.unquote(ts.CH_TABS["videos"])
        self.assertEqual(asked, [tab, "TOK-popular", "TOK-oldest"])  # ...yet a sort asks only for its chip, as before
        ts.eng_channel_tab(self.UCID, "playlists", {}, "en", "US")
        self.assertNotIn((self.UCID, "en", "playlists"), ts.eng_ch_chips)  # playlists aren't sorted
        ts.ch_unkept(lambda: ts.eng_channel_tab(self.UCID, "streams", {}, "en", "US"))()
        self.assertNotIn((self.UCID, "en", "streams"), ts.eng_ch_chips)   # the feed's reads keep nothing

    def test_only_so_many_channel_pages_are_kept(self):
        ids = ["UC%022d" % i for i in range(ts.CH_KEEP + 5)]
        for c in ids:
            ts._ch_browse(c, "en", "US")
        self.assertEqual(len(ts.eng_ch_cache), ts.CH_KEEP)
        self.assertEqual(ts._ch_browse(ids[-1], "en", "US"), {"contents": {"page": ids[-1]}})   # the newest, still kept
        self.assertEqual(self.calls, len(ids))

    def test_videos_are_kept_up_to_a_size(self):
        keep, ts.VID_KEEP_MB = ts.VID_KEEP_MB, 1
        try:
            for i in range(5):
                ts.vid_store("/api/v1/videos/x?%d" % i, 200, ts.json.dumps({"videoId": "x", "pad": "a" * 400000}).encode())
        finally:
            ts.VID_KEEP_MB = keep
        self.assertEqual([k[-1] for k in ts.vid_cache], ["3", "4"])

    def test_the_memory_line_names_every_store(self):
        self.assertIn("channels 0", ts.mem_line())

    def test_feed_jobs_are_marked(self):
        self.assertEqual(ts.yt_feed_one.__name__, "yt_feed_one")
        for fn in (ts.yt_feed_one, ts.yt_fill_thumbs):
            self.assertEqual(fn.__code__.co_name, "run", fn.__name__ + " isn't wrapped by ch_unkept")

    def test_gc_drops_only_entries_too_old_to_be_served(self):
        now = time.time()
        ts.eng_ch_cache.update({"old": (now - ts.CH_TTL - 1, {}), "new": (now - 5, {})})
        ts.eng_ch_chips.update({"old": (now - ts.CH_TTL - 1, "", []), "new": (now - 5, "", [])})
        ts.vid_cache.update({"old": (now - ts.VID_STALE - 1, 200, b"{}"), "new": (now, 200, b"{}")})
        ts.eng_pl_heads.update({"old": (now - 901, {}), "new": (now - 5, {})})
        ts.mem_gc()
        self.assertEqual(set(ts.eng_ch_cache), {"new"})
        self.assertEqual(set(ts.eng_ch_chips), {"new"})
        self.assertEqual(set(ts.vid_cache), {"new"})
        self.assertEqual(set(ts.eng_pl_heads), {"new"})

    def test_youtubes_answers_for_a_video_go_once_its_full_answer_is_cached(self):
        # ?fast=1 and the full answer share the three requests to YouTube; once the full one is in vid_cache, where a
        # ?fast=1 looks first, they go. A fast or live answer keeps them (30 s), and mem_gc drops them once older than that
        saved = ts.eng_player, dict(ts.eng_futs), dict(ts.eng_caps), ts._sabr["ok"]
        live = []
        ts.eng_player = lambda vid: ({"playabilityStatus": {"status": "OK"}, "videoDetails": {"title": "Hold Up", "isLive": bool(live)},
                                      "streamingData": {"adaptiveFormats": []}}, "ANDROID_VR")
        ts.it_call = lambda endpoint, body, *a, **kw: {}          # put back by tearDown
        ts._sabr["ok"] = False
        path = "/api/v1/videos/futsTest-01"
        ts.eng_futs.clear()
        try:
            ts.vid_fetch(path + "?fast=1")
            self.assertEqual([k[0] for k in ts.eng_futs], ["futsTest-01"])
            ts.vid_fetch(path)
            self.assertIn(path, ts.vid_cache)
            self.assertEqual(ts.eng_futs, {})
            live.append(1)
            ts.vid_fetch(path + "?hl=de")
            self.assertNotIn(path + "?hl=de", ts.vid_cache)
            key = next(iter(ts.eng_futs))
            self.assertEqual(key[:2], ("futsTest-01", "de"))
            ts.eng_futs[key] = ts.eng_futs[key][:3] + (time.time() - 31,)
            ts.mem_gc()
            self.assertEqual(ts.eng_futs, {})
        finally:
            ts.eng_player = saved[0]
            ts.eng_futs.clear()
            ts.eng_futs.update(saved[1])
            ts.eng_caps.clear()
            ts.eng_caps.update(saved[2])
            ts._sabr["ok"] = saved[3]

    def test_warming_skips_a_video_warmed_while_it_waited(self):
        # several clicks' warmings can pick the same related video: the one that waited its second finds it cached
        first, second = "/api/v1/videos/warmTest-01", "/api/v1/videos/warmTest-02"
        fetched = []

        class Clock:                                               # during the wait before the first: another warming lands
            def sleep(self, s):
                ts.vid_cache.setdefault(first, (time.time(), 200, b"{}"))

            def __getattr__(self, name):
                return getattr(time, name)
        saved = ts.time, ts.vid_fetch
        ts.time, ts.vid_fetch = Clock(), fetched.append
        try:
            ts.vid_bg(None, {"recommendedVideos": [{"videoId": first[-11:]}, {"videoId": second[-11:]}]})
        finally:
            ts.time, ts.vid_fetch = saved
        self.assertEqual(fetched, [second])

    def test_warming_reuses_an_answer_cached_before_it_took_the_fetch(self):
        # another warming can finish between this one's look into vid_cache and its turn to fetch: the look that
        # decides is the one under the lock that picks who fetches, so the finished answer is used, not fetched again
        key = "/api/v1/videos/warmTest-03"
        fetched = []
        ts.vid_cache[key] = (time.time() - 10 * 3600, 200, b'{"videoId": "warmTest-03"}')
        saved = ts.vid_fetch
        ts.vid_fetch = lambda k: fetched.append(k) or (200, b"{}")
        try:
            self.assertEqual(ts.vid_fetch_once(key, cached_ok=True), (200, b'{"videoId": "warmTest-03"}'))
            self.assertEqual(fetched, [])
            ts.vid_fetch_once(key)                                   # a click (or HLS) with an old entry still fetches
            self.assertEqual(fetched, [key])
            self.assertNotIn(key, ts.vid_wait)
        finally:
            ts.vid_fetch = saved
            ts.vid_cache.pop(key, None)

    @unittest.skipUnless(platform.libc_ver()[0] == "glibc", "glibc only")
    def test_malloc_trim_found_on_glibc(self):
        self.assertIsNotNone(ts._malloc_trim)


class CacheClass(unittest.TestCase):
    """ts.Cache: byte budget, ttl/stale/keep, LRU, single-flight, sweep, stats."""

    def make(self, max_bytes=10000, ttl=60, **k):
        name = "test-%d" % id(self)
        c = ts.Cache(name, max_bytes / (1024 * 1024), ttl, **k)
        self.addCleanup(ts.CACHES.pop, name, None)
        return c

    def test_registered_by_name(self):
        c = self.make()
        self.assertIs(ts.CACHES[c.name], c)
        self.assertIs(ts.CACHES["heat"], ts.heat_cache)

    def test_a_cache_of_tiny_values_counts_the_key_and_the_entry(self):
        # comments-off keeps 1 byte per video and a heat miss 32: counting only those, a full cache held 262,144
        # and 131,072 entries, about 68 and 42 MB of memory for budgets of 0.25 and 4 MB
        for cache, value in ((ts.comments_off, 1), (ts.heat_cache, {"heat": [], "span": 0, "peak": None})):
            with cache._lk:
                saved = cache._data.copy(), cache.bytes, cache.max_bytes, cache.evictions
            self.addCleanup(self._restore, cache, saved)
            cache.clear()
            cache.max_bytes = 256 * 1024
            blob = len(cache._encode(value))
            for i in range(5000):
                cache.put("v%010d" % i, value)
            self.assertLessEqual(cache.bytes, 256 * 1024, cache.name)
            self.assertLess(len(cache), 750, cache.name)            # ~400 bytes an entry, not 1 or 32 (200: ~1000)
            self.assertTrue(all(e[1] >= blob + ts.CACHE_ENTRY_BYTES for e in cache._data.values()), cache.name)

    @staticmethod
    def _restore(cache, saved):
        with cache._lk:
            cache._data, cache.bytes, cache.max_bytes, cache.evictions = saved

    def test_fresh_stale_and_gone(self):
        c = self.make(stale=60)
        c.put("fresh", 1)
        c.put("stale", 2, ttl=-10)
        c.put("gone", 3, ttl=-61)
        self.assertEqual([c.get(k) for k in ("fresh", "stale", "gone", "never")], [1, 2, None, None])
        self.assertEqual(c.get("gone", allow_expired=True), 3)
        self.assertEqual(c.stats()["hits"], 2)
        self.assertEqual(c.stats()["misses"], 2)                  # the expired read counts as neither

    def test_ttl_from_the_value(self):
        c = self.make(ttl=lambda v: 60 if v else -1)
        c.put("full", [1])
        c.put("empty", [])
        self.assertEqual(c.get("full"), [1])
        self.assertIsNone(c.get("empty"))
        c.put("empty", [], ttl=60)                                 # an explicit ttl wins
        self.assertEqual(c.get("empty"), [])

    def test_json_values_are_copies(self):
        c = self.make()
        v = {"a": [1, 2]}
        c.put("k", v)
        v["a"].append(3)
        c.get("k")["a"].append(4)
        self.assertEqual(c.get("k"), {"a": [1, 2]})
        fetched = c.get_or_fetch("f", lambda: {"b": [1]})
        fetched["b"].append(2)
        self.assertEqual(c.get("f"), {"b": [1]})

    def test_bytes_store(self):
        c = self.make(store="bytes")
        c.put("k", b"\x00\xffabc")
        self.assertEqual(c.get("k"), b"\x00\xffabc")
        self.assertEqual(c.stats()["bytes"], 5)

    def test_least_recently_used_goes_first_by_bytes(self):
        c = self.make(max_bytes=30)
        for k in "abc":
            c.put(k, "x" * 8)                                      # 10 bytes each as JSON
        self.assertEqual(c.stats()["bytes"], 30)
        c.get("a")                                                 # used: b is now the oldest
        c.put("d", "x" * 8)
        self.assertEqual([c.get(k) is not None for k in "abcd"], [True, False, True, True])
        self.assertEqual(c.stats()["evictions"], 1)
        c.put("a", "x" * 18)                                       # replaced: its old size is given back
        self.assertEqual(c.stats()["bytes"], 30)
        self.assertEqual(len(c), 2)

    def test_a_value_over_the_budget_is_not_kept(self):
        c = self.make(max_bytes=30)
        c.put("a", "x")
        c.put("big", "x" * 100)
        self.assertIsNone(c.get("big"))
        self.assertEqual(c.get("a"), "x")
        self.assertEqual(c.stats()["evictions"], 0)

    def test_sweep_keeps_what_can_still_be_read(self):
        c = self.make(stale=10, keep=100)
        c.put("fresh", 1)
        c.put("kept", 2, ttl=-50)
        c.put("dead", 3, ttl=-101)
        self.assertEqual(c.sweep(), 1)
        self.assertEqual(c.get("kept", allow_expired=True), 2)
        self.assertEqual(c.sweep(time.time() + 200), 2)
        self.assertEqual(c.stats()["entries"], 0)
        self.assertEqual(c.stats()["bytes"], 0)

    def test_sweep_without_stale_or_keep_drops_at_ttl(self):
        c = self.make()
        c.put("a", 1, ttl=-1)
        c.put("b", 1)
        c.sweep()
        self.assertEqual(len(c), 1)

    def test_clear(self):
        c = self.make()
        c.put("a", 1)
        c.clear()
        self.assertEqual((len(c), c.stats()["bytes"]), (0, 0))

    def test_stats(self):
        c = self.make(max_bytes=1024)
        c.put("a", 1)
        c.get("a")
        c.get("b")
        self.assertEqual(c.stats(), {"entries": 1, "bytes": 1, "hits": 1, "misses": 1, "evictions": 0, "max_bytes": 1024})

    def test_get_or_fetch_fresh_hit_doesnt_fetch(self):
        c = self.make()
        calls = []
        self.assertEqual(c.get_or_fetch("k", lambda: calls.append(1) or "v"), "v")
        self.assertEqual(c.get_or_fetch("k", lambda: calls.append(1) or "w"), "v")
        self.assertEqual(calls, [1])

    def test_stale_is_answered_and_fetched_again_behind(self):
        c = self.make(stale=60)
        c.put("k", "old", ttl=-1)
        started = []

        class Caught:                                              # the refresh thread, run below by hand
            def __init__(self, target, args, **k):
                started.append((target, args))

            def start(self):
                pass
        thread = ts.threading.Thread
        ts.threading.Thread = Caught
        try:
            self.assertEqual(c.get_or_fetch("k", lambda: "new"), "old")
            self.assertEqual(c.get_or_fetch("k", lambda: "newer"), "old")   # one refresh at a time
        finally:
            ts.threading.Thread = thread
        self.assertEqual(len(started), 1)
        target, args = started[0]
        target(*args)
        self.assertEqual(c.get("k"), "new")
        self.assertEqual(c._busy, {})

    def test_a_failed_refresh_behind_is_logged_and_released(self):
        c = self.make(stale=60)
        c.put("k", "old", ttl=-1)
        logged = []
        log = ts.log
        ts.log = lambda tag, msg, *a, **k: logged.append(tag)
        try:
            ev = threading.Event()
            c._busy["k"] = ev

            def boom():
                raise RuntimeError("YouTube")
            c._fetch_put("k", boom, None, ev)
        finally:
            ts.log = log
        self.assertEqual(logged, ["cache:" + c.name + ":refresh"])
        self.assertEqual(c._busy, {})
        self.assertTrue(ev.is_set())
        self.assertEqual(c.get("k"), "old")

    def run_together(self, c, fetch, n=6):
        """n threads ask for one missing key at once; returns their answers (or exceptions)"""
        gate, out = threading.Event(), []

        def one():
            try:
                out.append(c.get_or_fetch("k", lambda: fetch(gate)))
            except Exception as e:
                out.append(e)
        threads = [threading.Thread(target=one) for _ in range(n)]
        for t in threads:
            t.start()
        deadline = time.time() + 5
        while c.stats()["misses"] < n and time.time() < deadline:    # all have looked and found nothing
            time.sleep(0.01)
        gate.set()
        for t in threads:
            t.join(5)
        return out

    def test_single_flight_one_fetch_for_many(self):
        c = self.make()
        calls = []

        def fetch(gate):
            calls.append(1)
            gate.wait(5)
            return {"v": 1}
        out = self.run_together(c, fetch)
        self.assertEqual(calls, [1])
        self.assertEqual(out, [{"v": 1}] * 6)
        self.assertEqual(c._busy, {})

    def test_single_flight_error_waiters_fetch_themselves(self):
        c = self.make()
        calls = []

        def fetch(gate):
            calls.append(1)
            if len(calls) == 1:
                gate.wait(5)
                raise RuntimeError("YouTube")
            return "v"
        out = self.run_together(c, fetch)
        self.assertEqual(sum(isinstance(o, RuntimeError) for o in out), 1)   # the one that asked first
        self.assertEqual(out.count("v"), 5)
        self.assertGreaterEqual(len(calls), 2)
        self.assertEqual(c.get("k"), "v")
        self.assertEqual(c._busy, {})

    def test_mem_gc_sweeps_and_logs_each_cache(self):
        c = self.make()
        c.put("a", 1, ttl=-1)
        logged = []
        log = ts.log
        ts.log = lambda tag, msg, *a, **k: logged.append((tag, k.get("every")))
        try:
            ts.mem_gc()
        finally:
            ts.log = log
        self.assertEqual(len(c), 0)
        self.assertIn(("cache:" + c.name, ts.CACHE_STATS_EVERY), logged)
        self.assertIn(("cache:heat", ts.CACHE_STATS_EVERY), logged)

class FeedPersist(unittest.TestCase):
    """The subscription feed is saved after each refresh and read back at startup, so a restart doesn't ask
    every channel's Videos tab for lengths again."""
    CID = "UC" + "feedpersist" + "0" * 11        # its own: other tests leave feed fetches running behind
    VISITOR = "UC" + "feedvisitor" + "0" * 11
    RSS = ('<feed xmlns="http://www.w3.org/2005/Atom" xmlns:yt="http://www.youtube.com/xml/schemas/2015">'
           '<entry><yt:videoId>rss00000001</yt:videoId><title>One</title>'
           '<published>2026-11-20T10:00:00+00:00</published></entry>'
           '<entry><yt:videoId>rss00000002</yt:videoId><title>Two</title>'
           '<published>2026-11-21T10:00:00+00:00</published></entry></feed>').encode()

    def setUp(self):
        self.dir = tempfile.mkdtemp(dir=STATE)
        self.path = os.path.join(self.dir, "feed.json")
        self.old_get, self.old_inv, self.old_updated = ts.get, ts._inv, ts.yt_feed["updated"]
        self.calls = []
        ts.RSS_DOWN.update(until=0, fails=0)
        ts.CH_GONE.pop(self.CID, None)
        for c in (self.CID, self.VISITOR):
            ts.yt_feed["items"].pop(c, None)

    def tearDown(self):
        ts.get, ts._inv = self.old_get, self.old_inv
        ts.yt_feed["updated"] = self.old_updated
        ts.RSS_DOWN.update(until=0, fails=0)
        for c in (self.CID, self.VISITOR):
            ts.yt_feed["items"].pop(c, None)

    def entry(self, vid, **k):
        return dict({"id": vid, "title": "T", "author": "Chan", "authorId": self.CID, "published": 1790000000,
                     "views": 1, "short": False, "len": 300}, **k)

    def write(self, v):
        with open(self.path, "w", encoding="utf-8") as f:
            f.write(v if isinstance(v, str) else json.dumps(v))

    def fake(self):
        page = json.dumps({"videos": [{"videoId": "rss00000001", "lengthSeconds": 61},
                                      {"videoId": "rss00000002", "lengthSeconds": 62}]}).encode()

        def get(url, *a, **k):
            self.calls.append(url)
            if "feeds/videos.xml" in url:
                return self.RSS
            raise AssertionError("only the RSS feed is fetched directly: " + url)

        def inv(path, *a, **k):
            self.calls.append(path)
            return page
        ts.get, ts._inv = get, inv

    def mine(self, part):                        # other tests' feed fetches may run through the stubs too
        return [u for u in self.calls if part in u and (self.CID in u or "/rss0000000" in u)]

    def test_missing_file(self):
        self.assertEqual(ts.feed_load(os.path.join(self.dir, "none.json")), 0)
        self.assertNotIn(self.CID, ts.yt_feed["items"])

    def test_corrupt_file(self):
        self.write('{"updated": 1, "items": {')
        self.assertEqual(ts.feed_load(self.path), 0)
        self.write("[1, 2]")
        self.assertEqual(ts.feed_load(self.path), 0)
        self.assertNotIn(self.CID, ts.yt_feed["items"])

    def test_old_or_future_file_is_ignored(self):
        for at in (time.time() - ts.FEED_MAX_AGE - 60, time.time() + 3600, "yesterday", None):
            self.write({"updated": at, "items": {self.CID: [self.entry("old00000001")]}})
            self.assertEqual(ts.feed_load(self.path), 0, at)
        self.assertNotIn(self.CID, ts.yt_feed["items"])

    def test_valid_file_drops_only_bad_entries(self):
        at = time.time() - 1000
        self.write({"updated": at, "items": {
            self.CID: [self.entry("ok000000001"), {"id": 5, "published": 1}, {"id": "x", "published": "1"},
                       {"id": "y", "published": True}, {"published": 1}, "junk"],
            "not a channel": [self.entry("bad00000001")], self.VISITOR: "junk"}})
        self.assertEqual(ts.feed_load(self.path), 1)
        self.assertEqual([e["id"] for e in ts.yt_feed["items"][self.CID]], ["ok000000001"])
        self.assertNotIn("not a channel", ts.yt_feed["items"])
        self.assertNotIn(self.VISITOR, ts.yt_feed["items"])
        self.assertGreaterEqual(ts.yt_feed["updated"], at)     # its saved time (a refresh behind may be newer)
        self.assertLess(ts.yt_feed["updated"], time.time() - 900)   # so the feed endpoint still refreshes

    def test_save_writes_only_subscriptions(self):
        ts.yt_feed["items"][self.CID] = [self.entry("sub00000001")]
        ts.yt_feed["items"][self.VISITOR] = [self.entry("vis00000001", authorId=self.VISITOR)]   # public mode
        ts.feed_save([self.CID, "UC" + "nothingyet" + "0" * 12], self.path)
        with open(self.path, encoding="utf-8") as f:
            d = json.load(f)
        self.assertEqual(set(d["items"]), {self.CID})
        self.assertEqual(d["items"][self.CID][0]["id"], "sub00000001")
        self.assertIn("updated", d)

    def test_nothing_to_save_keeps_the_file(self):
        self.write({"updated": 1, "items": {}})
        ts.feed_save([self.CID], self.path)                     # no feed yet (YouTube down): the old file stays
        with open(self.path, encoding="utf-8") as f:
            self.assertEqual(json.load(f), {"updated": 1, "items": {}})
        ts.feed_save([], os.path.join(self.dir, "new.json"))
        self.assertFalse(os.path.exists(os.path.join(self.dir, "new.json")))

    def test_after_a_restart_a_known_channel_asks_no_channel_page(self):
        self.write({"updated": time.time() - 3600, "items": {self.CID: [
            self.entry("rss00000001", len=600), self.entry("rss00000002", len=0, lenAsked=True)]}})
        self.assertEqual(ts.feed_load(self.path), 1)
        self.fake()
        ts.yt_feed_one(self.CID)
        self.assertEqual(len(self.mine("feeds/videos.xml")), 1)
        self.assertEqual(self.mine("/api/v1/"), [])            # neither the Videos tab nor a video one by one
        got = {e["id"]: e for e in ts.yt_feed["items"][self.CID]}
        self.assertEqual((got["rss00000001"]["len"], got["rss00000002"]["len"]), (600, 0))
        self.assertTrue(got["rss00000002"]["lenAsked"])        # a past live's 0 isn't asked again
        ts.yt_feed["items"].pop(self.CID)                      # without the saved feed: the Videos tab is read
        ts.yt_feed_one(self.CID)
        self.assertEqual(self.mine("/api/v1/channels/"), ["/api/v1/channels/%s/videos" % self.CID])
        self.assertEqual([e["len"] for e in ts.yt_feed["items"][self.CID]], [61, 62])

    def test_a_gone_channel_isnt_asked_for_its_picture_either(self):
        # its feed and its page said it isn't there: its picture isn't asked for every 15 minutes either
        saved = ts.ACCOUNTS, ts.PUBLIC_MODE, ts.jsave
        ts.ACCOUNTS, ts.PUBLIC_MODE = False, False
        self.addCleanup(lambda: (setattr(ts, "ACCOUNTS", saved[0]), setattr(ts, "PUBLIC_MODE", saved[1]),
                                 setattr(ts, "jsave", saved[2]), ts.CH_GONE.pop(self.CID, None)))
        saved[2](ts.YTLIB, {"subs": {self.CID: {"name": "Gone", "thumb": ""}}})   # imported without a picture
        self.addCleanup(os.remove, ts.YTLIB)

        def get(url, *a, **k):
            self.calls.append(url)
            raise urllib.error.HTTPError(url, 404, "Not Found", {}, None)

        def inv(path, *a, **k):
            self.calls.append(path)
            raise ts.EngError("This channel does not exist", 404)
        ts.get, ts._inv = get, inv
        saves = []
        ts.jsave = lambda path, d: saves.append(path)
        for _ in range(3):                                    # three refreshes, in yt_feed_refresh's order
            ts.yt_feed_one(self.CID)
            ts.yt_fill_thumbs()
        self.assertGreater(ts.CH_GONE.get(self.CID, 0), time.time())
        self.assertIn("/api/v1/channels/%s/videos" % self.CID, self.mine("/api/v1/channels/"))
        self.assertEqual(self.mine("?fields=author,authorThumbnails"), [])
        self.assertNotIn(ts.YTLIB, saves)                    # other tests' feed refreshes may save theirs



class ImageCache(unittest.TestCase):
    """eng_img caches successful Google/YouTube images in memory with LRU byte eviction."""

    def setUp(self):
        self._orig_fetch = ts._img_fetch_ka
        self._orig_max_bytes = ts._IMG_CACHE_MAX_BYTES
        with ts._IMG_CACHE_LK:
            ts._IMG_CACHE.clear()
            ts._IMG_CACHE_BYTES = 0

    def tearDown(self):
        ts._img_fetch_ka = self._orig_fetch
        ts._IMG_CACHE_MAX_BYTES = self._orig_max_bytes
        with ts._IMG_CACHE_LK:
            ts._IMG_CACHE.clear()
            ts._IMG_CACHE_BYTES = 0

    def test_cached_on_second_request(self):
        calls = []
        def fake_fetch(url, timeout=20):
            calls.append(url)
            return 200, "image/jpeg", b"JPEGDATA"
        ts._img_fetch_ka = fake_fetch
        r1 = ts.eng_img("/vi/aaaaaaaaaaa/mqdefault.jpg")
        r2 = ts.eng_img("/vi/aaaaaaaaaaa/mqdefault.jpg")
        self.assertEqual(r1, (200, "image/jpeg", b"JPEGDATA"))
        self.assertEqual(r2, r1)
        self.assertEqual(len(calls), 1)

    def test_non_200_not_cached(self):
        calls = []
        def fake_fetch(url, timeout=20):
            calls.append(url)
            return 404, "text/plain", b"not found"
        ts._img_fetch_ka = fake_fetch
        self.assertEqual(ts.eng_img("/vi/bbbbbbbbbbb/mqdefault.jpg")[0], 404)
        self.assertEqual(ts.eng_img("/vi/bbbbbbbbbbb/mqdefault.jpg")[0], 404)
        self.assertEqual(len(calls), 2)

    def test_through_the_proxy_where_the_picture_servers_cant_be_reached(self):
        # #684: a server that reaches YouTube only through HT_YT_PROXY showed no channel pictures (502)
        from unittest import mock
        url, asked = "https://yt3.ggpht.com/a", []

        class Way:
            def __init__(self, name, fails=None):
                self.name, self.fails = name, fails

            def open(self, req, timeout=None):
                asked.append(self.name)
                if self.fails:
                    raise self.fails
                return mock.Mock(headers={"Content-Type": "image/webp"}, read=lambda: b"img")

        class Conn:
            def __init__(self, *a, **k):
                pass

            def request(self, *a, **k):
                asked.append("connection")
                raise OSError("no route")

            def close(self):
                pass

        def run(proxy, pic):
            return mock.patch.multiple(ts, YT_WAY=bool(proxy), YT=Way("proxy"), PIC=Way("direct", pic), _IMG_CONNS={},
                                       _IMG_NO_WAY={}, _img_proxied=lambda h: False)
        with mock.patch.object(ts.http.client, "HTTPSConnection", Conn):
            with run("127.0.0.1:40000", OSError("no route")):
                self.assertEqual(ts._img_fetch_ka(url), (200, "image/webp", b"img"))
                self.assertEqual(ts._img_fetch_ka(url), (200, "image/webp", b"img"))
                # the second picture doesn't wait for a direct connection again
                self.assertEqual(asked, ["connection", "direct", "proxy", "proxy"])
            del asked[:]
            with run("", OSError("no route")):               # none set: as before
                self.assertRaises(OSError, ts._img_fetch_ka, url)
            with run("127.0.0.1:40000", ts.urllib.error.HTTPError(url, 404, "gone", {}, None)):
                self.assertRaises(ts.urllib.error.HTTPError, ts._img_fetch_ka, url)
            self.assertNotIn("proxy", asked)

    def test_byte_budget_evicts_oldest(self):
        ts._IMG_CACHE_MAX_BYTES = 10
        ts._img_fetch_ka = lambda url, timeout=20: (200, "image/jpeg", b"123456")
        ts.eng_img("/vi/ccccccccccc/mqdefault.jpg")
        ts.eng_img("/vi/ddddddddddd/mqdefault.jpg")
        with ts._IMG_CACHE_LK:
            self.assertEqual(len(ts._IMG_CACHE), 1)
            self.assertLessEqual(ts._IMG_CACHE_BYTES, 10)


class HlsMasterWarmup(unittest.TestCase):
    """hls_master pre-warms the selected video and default audio media playlists on a dedicated pool,
    and hls_media shares in-flight builds between warmups and client requests."""

    def setUp(self):
        self._orig_vj = ts._video_json
        self._orig_submit = ts.HLS_WARM_POOL.submit
        self._orig_build = ts._hls_media_build
        self._orig_wait_timeout = ts.HLS_WAIT_TIMEOUT
        with ts.hls_lk:
            ts.hls_cache.clear()
            ts.hls_wait.clear()

    def tearDown(self):
        ts._video_json = self._orig_vj
        ts.HLS_WARM_POOL.submit = self._orig_submit
        ts._hls_media_build = self._orig_build
        ts.HLS_WAIT_TIMEOUT = self._orig_wait_timeout
        with ts.hls_lk:
            ts.hls_cache.clear()
            ts.hls_wait.clear()

    def _wrap_wait_event(self, key, entered):
        with ts.hls_lk:
            ev = ts.hls_wait[key]
            orig_wait = ev.wait
            def tracked_wait(timeout=None):
                entered.set()
                return orig_wait(timeout)
            ev.wait = tracked_wait

    def test_submits_video_and_audio_warmup(self):
        ts._video_json = lambda vid: {
            "adaptiveFormats": [
                {"itag": "137", "type": 'video/mp4; codecs="avc1.640028"', "size": "1920x1080",
                 "bitrate": "3000000", "fps": 30, "index": "0-100", "init": "0-50", "url": "https://rr1.googlevideo.com/v"},
                {"itag": "140", "type": 'audio/mp4; codecs="mp4a.40.2"', "bitrate": "128000",
                 "index": "0-100", "init": "0-50", "url": "https://rr1.googlevideo.com/a"},
            ]
        }
        submitted = []
        ts.HLS_WARM_POOL.submit = lambda fn, *a, **kw: submitted.append(a)
        m3u = ts.hls_master("eeeeeeeeeee", h=1080)
        self.assertIn("eeeeeeeeeee/137.m3u8", m3u)
        self.assertEqual(submitted, [("eeeeeeeeeee", "137"), ("eeeeeeeeeee", "140")])

    def test_hls_media_deduplicates_inflight_requests(self):
        import threading
        started, entered, release = threading.Event(), threading.Event(), threading.Event()
        calls = []

        def slow_build(vid, itag):
            calls.append((vid, itag))
            started.set()
            release.wait(5)
            text = "#EXTM3U\n#EXT-X-ENDLIST\n"
            with ts.hls_lk:
                ts.hls_cache[(vid, itag)] = (ts.time.time(), text)
            return text

        ts._hls_media_build = slow_build
        results = []
        t1 = threading.Thread(target=lambda: results.append(ts.hls_media("fffffffffff", "137")))
        t1.start()
        self.assertTrue(started.wait(5))
        self._wrap_wait_event(("fffffffffff", "137"), entered)
        t2 = threading.Thread(target=lambda: results.append(ts.hls_media("fffffffffff", "137")))
        t2.start()
        self.assertTrue(entered.wait(5))
        release.set()
        t1.join(5)
        t2.join(5)
        self.assertEqual(len(calls), 1)
        self.assertEqual(results, ["#EXTM3U\n#EXT-X-ENDLIST\n", "#EXTM3U\n#EXT-X-ENDLIST\n"])

    def test_hls_media_releases_waiter_on_failure_with_active_follower(self):
        import threading
        started, entered, release = threading.Event(), threading.Event(), threading.Event()
        calls = []
        errs, results = [], []

        def flaky_build(vid, itag):
            calls.append((vid, itag))
            if len(calls) == 1:
                started.set()
                release.wait(5)
                raise RuntimeError("boom")
            text = "#EXTM3U\n#EXT-X-ENDLIST\n"
            with ts.hls_lk:
                ts.hls_cache[(vid, itag)] = (ts.time.time(), text)
            return text

        def run_owner():
            try:
                ts.hls_media("ggggggggggg", "137")
            except RuntimeError as e:
                errs.append(e)

        ts._hls_media_build = flaky_build
        t1 = threading.Thread(target=run_owner)
        t1.start()
        self.assertTrue(started.wait(5))
        self._wrap_wait_event(("ggggggggggg", "137"), entered)
        t2 = threading.Thread(target=lambda: results.append(ts.hls_media("ggggggggggg", "137")))
        t2.start()
        self.assertTrue(entered.wait(5))
        release.set()
        t1.join(5)
        t2.join(5)
        self.assertEqual(len(errs), 1)
        self.assertEqual(results, ["#EXTM3U\n#EXT-X-ENDLIST\n"])
        self.assertEqual(len(calls), 2)
        with ts.hls_lk:
            self.assertNotIn(("ggggggggggg", "137"), ts.hls_wait)

    def test_hls_media_timeout_does_not_duplicate_active_build(self):
        import threading
        started, entered, release = threading.Event(), threading.Event(), threading.Event()
        calls, errs = [], []
        ts.HLS_WAIT_TIMEOUT = 0.05

        def slow_build(vid, itag):
            calls.append((vid, itag))
            started.set()
            release.wait(5)
            text = "#EXTM3U\n#EXT-X-ENDLIST\n"
            with ts.hls_lk:
                ts.hls_cache[(vid, itag)] = (ts.time.time(), text)
            return text

        def run_follower():
            try:
                ts.hls_media("hhhhhhhhhhh", "137")
            except TimeoutError as e:
                errs.append(e)

        ts._hls_media_build = slow_build
        t1 = threading.Thread(target=lambda: ts.hls_media("hhhhhhhhhhh", "137"))
        t1.start()
        self.assertTrue(started.wait(5))
        self._wrap_wait_event(("hhhhhhhhhhh", "137"), entered)
        t2 = threading.Thread(target=run_follower)
        t2.start()
        self.assertTrue(entered.wait(5))
        t2.join(5)
        release.set()
        t1.join(5)
        self.assertEqual(len(errs), 1)
        self.assertEqual(len(calls), 1)


class DrcAudioFallbackTest(unittest.TestCase):
    def setUp(self):
        self._old_video_json = ts._video_json

    def tearDown(self):
        ts._video_json = self._old_video_json

    @staticmethod
    def _fmt(itag, mime, url, bitrate=128000, size=None, audio_track=None):
        f = {
            "itag": itag,
            "type": mime,
            "url": url,
            "init": "0-100",
            "index": "101-200",
            "bitrate": bitrate,
        }
        if size:
            f["size"] = size
        if audio_track:
            f["audioTrack"] = audio_track
        return f

    def test_hls_and_dash_fall_back_to_drc_when_only_drc_audio_exists(self):
        video = self._fmt("137", 'video/mp4; codecs="avc1.640028"', "https://rr1.googlevideo.com/videoplayback?itag=137", bitrate=2000000, size="1920x1080")
        drc_audio = self._fmt("140", 'audio/mp4; codecs="mp4a.40.2"', "https://rr1.googlevideo.com/videoplayback?itag=140&xtags=drc%3D1", bitrate=128000)
        ts._video_json = lambda vid: {"videoId": vid, "lengthSeconds": 120, "adaptiveFormats": [video, drc_audio]}

        vids, auds = ts._hls_formats(ts._video_json("drc00000001"))
        self.assertEqual(len(vids), 1)
        self.assertEqual(len(auds), 1)
        self.assertEqual(auds[0]["itag"], "140")

        mpd = ts.dash_mpd("drc00000001")
        self.assertIn('contentType="audio"', mpd)
        self.assertIn('id="140"', mpd)

    def test_hls_and_dash_prefer_non_drc_when_both_exist(self):
        video = self._fmt("137", 'video/mp4; codecs="avc1.640028"', "https://rr1.googlevideo.com/videoplayback?itag=137", bitrate=2000000, size="1920x1080")
        plain = self._fmt("140", 'audio/mp4; codecs="mp4a.40.2"', "https://rr1.googlevideo.com/videoplayback?itag=140&plain=1", bitrate=128000)
        drc_higher = self._fmt("140", 'audio/mp4; codecs="mp4a.40.2"', "https://rr1.googlevideo.com/videoplayback?itag=140&xtags=drc%3D1", bitrate=256000)
        ts._video_json = lambda vid: {"videoId": vid, "lengthSeconds": 120, "adaptiveFormats": [video, drc_higher, plain]}

        _, auds = ts._hls_formats(ts._video_json("drc00000002"))
        self.assertEqual(len(auds), 1)
        self.assertIn("plain=1", auds[0]["url"])

        mpd = ts.dash_mpd("drc00000002")
        self.assertIn("plain=1", mpd)
        self.assertNotIn("drc%3D1", mpd)

    def test_hls_media_keeps_the_requested_language_when_its_only_copy_is_drc(self):
        en = self._fmt("140", 'audio/mp4; codecs="mp4a.40.2"', "https://rr1.googlevideo.com/videoplayback?itag=140&xtags=acont%3Doriginal%3Alang%3Den")
        ko = self._fmt("140", 'audio/mp4; codecs="mp4a.40.2"', "https://rr1.googlevideo.com/videoplayback?itag=140&xtags=acont%3Ddubbed%3Alang%3Dko%3Adrc%3D1")
        ts._video_json = lambda vid: {"videoId": vid, "lengthSeconds": 120, "adaptiveFormats": [en, ko]}

        class Resp:
            def read(self):
                return b"sidx"

        old_open, old_sidx = ts.gv_open, ts._sidx
        ts.gv_open = lambda url, rng=None, timeout=60: Resp()
        ts._sidx = lambda b: ([(1000, 5.0)], 0)
        try:
            text = ts._hls_media_build("drc00000003", "140-ko")
            en_text = ts._hls_media_build("drc00000003", "140-en")
        finally:
            ts.gv_open, ts._sidx = old_open, old_sidx
            with ts.hls_lk:
                for k in [k for k in ts.hls_cache if k[0] == "drc00000003"]:
                    del ts.hls_cache[k]
        self.assertIn("lang%3Dko", text)
        self.assertNotIn("lang%3Den", text)
        self.assertIn("lang%3Den", en_text)

    def test_eng_video_keeps_drc_audio_only_without_a_regular_copy(self):
        def raw(itag, mime, url, drc=False):
            return {"itag": itag, "mimeType": mime, "url": url, "bitrate": 128000, "isDrc": drc,
                    "initRange": {"start": "0", "end": "100"}, "indexRange": {"start": "101", "end": "200"}}

        formats = [
            raw(137, 'video/mp4; codecs="avc1.640028"', "https://rr1.googlevideo.com/videoplayback?itag=137"),
            raw(140, 'audio/mp4; codecs="mp4a.40.2"', "https://rr1.googlevideo.com/videoplayback?itag=140&plain=1"),
            raw(140, 'audio/mp4; codecs="mp4a.40.2"', "https://rr1.googlevideo.com/videoplayback?itag=140&xtags=drc%3D1", True),
            raw(251, 'audio/webm; codecs="opus"', "https://rr1.googlevideo.com/videoplayback?itag=251&xtags=drc%3D1", True),
        ]
        saved = (ts.it_call, ts.eng_player, dict(ts.eng_futs), dict(ts.eng_caps), ts._sabr["ok"])
        ts.eng_futs.clear()
        ts._sabr["ok"] = False
        ts.eng_player = lambda _vid: ({"playabilityStatus": {"status": "OK"}, "videoDetails": {"title": "Sample"},
                                       "streamingData": {"adaptiveFormats": formats}}, "IOS_PRODUCER")
        ts.it_call = lambda *a, **k: {}
        try:
            out = ts.eng_video("drc00000004")
        finally:
            ts.it_call, ts.eng_player = saved[0], saved[1]
            ts.eng_futs.clear()
            ts.eng_futs.update(saved[2])
            ts.eng_caps.clear()
            ts.eng_caps.update(saved[3])
            ts._sabr["ok"] = saved[4]
        audio = [(f["itag"], f["url"]) for f in out["adaptiveFormats"] if f["type"].startswith("audio/")]
        self.assertEqual([a[0] for a in audio], ["140", "251"])
        self.assertIn("plain=1", audio[0][1])

    def test_drc_only_language_survives_without_audio_track_ids(self):
        # no audioTrack: the language is only in the URL's xtags; a regular English 140 must not hide a DRC-only Korean 140
        en = {"itag": 140, "mimeType": 'audio/mp4; codecs="mp4a.40.2"',
              "url": "https://rr1.googlevideo.com/videoplayback?itag=140&xtags=acont%3Doriginal%3Alang%3Den"}
        ko = {"itag": 140, "mimeType": 'audio/mp4; codecs="mp4a.40.2"', "isDrc": True,
              "url": "https://rr1.googlevideo.com/videoplayback?itag=140&xtags=acont%3Ddubbed%3Alang%3Dko%3Adrc%3D1"}
        en_drc = dict(ko, url="https://rr1.googlevideo.com/videoplayback?itag=140&xtags=acont%3Doriginal%3Alang%3Den%3Adrc%3D1")
        self.assertEqual(ts._non_drc_first([en, en_drc, ko]), [en, ko])

    def test_sabr_drc_copy_stays_drc_after_fmt(self):
        # a SABR format's URL is /companion/sabr?..., with no readable drc=1: isDrc must survive _fmt for _atrack
        raw = {"itag": 251, "mimeType": 'audio/webm; codecs="opus"', "isDrc": True, "bitrate": 160000,
               "url": "/companion/sabr?v=drc00000005&itag=251"}
        self.assertTrue(ts._atrack(ts._fmt(raw))["drc"])
        self.assertFalse(ts._atrack(ts._fmt(dict(raw, isDrc=False)))["drc"])

    def test_voice_boost_copy_is_not_the_plain_sound(self):
        # YouTube lists a sound up to three times under one itag; the voice boost copy can have the highest bitrate
        plain = {"itag": 140, "mimeType": 'audio/mp4; codecs="mp4a.40.2"', "bitrate": 130992, "url": "/companion/sabr?v=vb000000001&itag=140"}
        boost = dict(plain, isVb=True, bitrate=131018, url=plain["url"] + "&xtags=" + self._b64_xtags(vb="1"))
        self.assertEqual(ts._non_drc_first([boost, plain]), [plain])
        self.assertEqual(ts._non_drc_first([boost]), [boost])
        self.assertTrue(ts._atrack(ts._fmt(boost))["drc"])

    @staticmethod
    def _b64_xtags(**kv):
        # a format's xtags as YouTube sends them on SABR: url-safe base64 of {1: {1: key, 2: value}} entries
        def field(n, b):
            return bytes([n << 3 | 2, len(b)]) + b
        raw = b"".join(field(1, field(1, k.encode()) + field(2, v.encode())) for k, v in kv.items())
        return base64.urlsafe_b64encode(raw).decode()

    def test_sabr_url_with_padded_base64_xtags_keeps_its_language(self):
        x = self._b64_xtags(acont="dubbed", lang="ko")
        self.assertTrue(x.endswith("="))
        raw = {"itag": 140, "mimeType": 'audio/mp4; codecs="mp4a.40.2"', "isDrc": True, "xtags": x,
               "url": "/companion/sabr?" + urllib.parse.urlencode({"v": "drc00000006", "itag": 140, "xtags": x})}
        t = ts._atrack(ts._fmt(raw))
        self.assertEqual((t["lang"], t["kind"], t["drc"]), ("ko", "dubbed", True))

    def test_bare_hls_reference_serves_the_drc_only_original_not_a_dub(self):
        orig = self._fmt("140", 'audio/mp4; codecs="mp4a.40.2"', "/companion/sabr?v=drc00000007&itag=140")
        orig["isDrc"] = True
        dub = self._fmt("140", 'audio/mp4; codecs="mp4a.40.2"', "https://rr1.googlevideo.com/videoplayback?itag=140&xtags=acont%3Ddubbed%3Alang%3Dko")
        ts._video_json = lambda vid: {"videoId": vid, "lengthSeconds": 120, "adaptiveFormats": [dub, orig]}

        class Resp:
            def read(self):
                return b"sidx"

        old_open, old_sidx = ts.gv_open, ts._sidx
        ts.gv_open = lambda url, rng=None, timeout=60: Resp()
        ts._sidx = lambda b: ([(1000, 5.0)], 0)
        try:
            text = ts._hls_media_build("drc00000007", "140")
        finally:
            ts.gv_open, ts._sidx = old_open, old_sidx
            with ts.hls_lk:
                for k in [k for k in ts.hls_cache if k[0] == "drc00000007"]:
                    del ts.hls_cache[k]
        self.assertIn("/companion/sabr?v=drc00000007", text)
        self.assertNotIn("lang%3Dko", text)

    def test_saving_a_drc_only_track_uses_its_drc_copy(self):
        en = self._fmt("140", 'audio/mp4; codecs="mp4a.40.2"', "https://rr1.googlevideo.com/videoplayback?itag=140&xtags=acont%3Doriginal%3Alang%3Den")
        ko = self._fmt("140", 'audio/mp4; codecs="mp4a.40.2"', "https://rr1.googlevideo.com/videoplayback?itag=140&xtags=acont%3Ddubbed%3Alang%3Dko%3Adrc%3D1")
        ko_plain = dict(ko, url="https://rr1.googlevideo.com/videoplayback?itag=140&xtags=acont%3Ddubbed%3Alang%3Dko&plain=1")
        ts._video_json = lambda vid: {"videoId": vid, "lengthSeconds": 120, "adaptiveFormats": [en, ko]}
        self.assertEqual(ts._ytdl_track_url("drc00000008", "140", "ko.dubbed"), ko["url"])
        ts._video_json = lambda vid: {"videoId": vid, "lengthSeconds": 120, "adaptiveFormats": [en, ko, ko_plain]}
        self.assertEqual(ts._ytdl_track_url("drc00000008", "140", "ko.dubbed"), ko_plain["url"])
        with self.assertRaises(IOError):
            ts._ytdl_track_url("drc00000008", "140", "fr.dubbed")


class ImgProxyTest(unittest.TestCase):
    def test_proxy_in_environment_goes_through_pic(self):
        calls = []

        class R:
            headers = {"Content-Type": "image/webp"}

            def read(self):
                return b"img"

        old_pic, old_conn = ts.PIC, ts.http.client.HTTPSConnection
        old_env = {k: os.environ.get(k) for k in ("HTTPS_PROXY", "https_proxy", "NO_PROXY", "no_proxy")}
        try:
            for k in old_env:
                os.environ.pop(k, None)
            os.environ["HTTPS_PROXY"] = "http://127.0.0.1:3128"

            class P:
                def open(self, req, timeout=None):
                    calls.append(req.full_url)
                    return R()

            ts.PIC = P()

            def no_direct(*a, **k):
                raise AssertionError("a direct connection was opened despite HTTPS_PROXY")

            ts.http.client.HTTPSConnection = no_direct
            status, ctype, body = ts._img_fetch_ka("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg")
            self.assertEqual((status, ctype, body), (200, "image/webp", b"img"))
            self.assertEqual(calls, ["https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"])
        finally:
            ts.PIC, ts.http.client.HTTPSConnection = old_pic, old_conn
            for k, v in old_env.items():
                if v is None:
                    os.environ.pop(k, None)
                else:
                    os.environ[k] = v

class CaptionsExtractionTest(unittest.TestCase):
    def setUp(self):
        self._it_call = ts.it_call
        self._eng_player = ts.eng_player
        self._eng_futs = dict(ts.eng_futs)
        self._eng_caps = dict(ts.eng_caps)
        self._sabr_ok = ts._sabr["ok"]
        self._yt = ts.YT
        ts.eng_futs.clear()
        ts.eng_caps.clear()
        ts._sabr["ok"] = False

    def tearDown(self):
        ts.it_call = self._it_call
        ts.eng_player = self._eng_player
        ts.eng_futs.clear()
        ts.eng_futs.update(self._eng_futs)
        ts.eng_caps.clear()
        ts.eng_caps.update(self._eng_caps)
        ts._sabr["ok"] = self._sabr_ok
        ts.YT = self._yt

    def test_ios_producer_fetches_caption_tracks_from_android_vr(self):
        vid = "YeBP6qAIUa4"
        calls = []

        def fake_player(_vid):
            return ({
                "playabilityStatus": {"status": "OK"},
                "videoDetails": {"title": "Sample"},
                "streamingData": {"adaptiveFormats": []},
            }, "IOS_PRODUCER")

        def fake_it_call(endpoint, body, client=None, cid=None, ua=None, hl=None, gl=None, timeout=None):
            name = client["clientName"] if isinstance(client, dict) else "WEB"
            calls.append((endpoint, name))
            if endpoint == "player" and name == "WEB":
                return {
                    "playabilityStatus": {"status": "OK"},
                    "captions": {"playerCaptionsTracklistRenderer": {"captionTracks": [
                        {"baseUrl": "https://www.youtube.com/api/timedtext?v=YeBP6qAIUa4&exp=xpe", "languageCode": "en", "name": {"simpleText": "English"}}
                    ]}},
                }
            if endpoint == "player" and name == "ANDROID_VR":
                return {
                    "captions": {"playerCaptionsTracklistRenderer": {"captionTracks": [
                        {"baseUrl": "https://www.youtube.com/api/timedtext?v=YeBP6qAIUa4&lang=en&fmt=srv3", "languageCode": "en", "name": {"simpleText": "English"}}
                    ]}},
                }
            return {}

        ts.eng_player = fake_player
        ts.it_call = fake_it_call

        out = ts.eng_video(vid)
        self.assertIn(("player", "ANDROID_VR"), calls)
        self.assertEqual(len(out["captions"]), 1)
        self.assertEqual(out["captions"][0]["label"], "English")
        self.assertIn("fmt=srv3", ts.eng_caps[vid][1][0]["baseUrl"])

    def test_eng_caption_replaces_existing_fmt_param(self):
        vid = "YeBP6qAIUa5"
        fetched = []

        class Resp:
            def read(self):
                return b"WEBVTT\n\n00:00:00.000 --> 00:00:01.000\nHi\n"

        class FakeYT:
            def open(self, req, timeout=None):
                fetched.append(req.full_url)
                return Resp()

        ts.YT = FakeYT()
        ts.eng_caps[vid] = (time.time(), [{
            "label": "English",
            "language_code": "en",
            "kind": "",
            "baseUrl": "https://www.youtube.com/api/timedtext?v=YeBP6qAIUa5&lang=en&fmt=srv3",
        }])

        data = ts.eng_caption(vid, label="English", tlang="es")
        self.assertIn(b"WEBVTT", data)
        self.assertEqual(len(fetched), 1)
        qs = ts.urllib.parse.parse_qs(ts.urllib.parse.urlsplit(fetched[0]).query)
        self.assertEqual(qs["fmt"], ["vtt"])
        self.assertEqual(qs["tlang"], ["es"])


class CodeSignIn(unittest.TestCase):
    """Signing a TV (or any browser) in with a code: it waits, a phone that is signed in allows it (signin_codes)."""
    TV_UA = "Mozilla/5.0 (SMART-TV; LINUX; Tizen 6.5) AppleWebKit/537.36 (KHTML, like Gecko) 85.0.4183.93/6.5 TV Safari/537.36"

    def setUp(self):
        import hashlib
        saved = {k: getattr(ts, k) for k in ("ACCOUNTS", "USERS", "GUESTS", "PUBLIC_MODE", "INVITE_ONLY", "OIDC", "OIDC_ONLY",
                                             "OIDC_ISSUER", "OIDC_ID", "OIDC_SECRET", "_pw_hash", "SIGNINS")}

        def restore():
            for k, v in saved.items():
                setattr(ts, k, v)
            ts.sign_codes.clear()
            ts.app_pairs.clear()
            ts.auth_tries.clear()
            ts.oidc_pending.clear()
        self.addCleanup(restore)
        d = tempfile.mkdtemp(prefix="th-codes-")
        self.addCleanup(shutil.rmtree, d, True)
        ts.USERS = os.path.join(d, "users.json")
        ts.SIGNINS = os.path.join(d, "signins.json")
        ts.ACCOUNTS, ts.GUESTS, ts.PUBLIC_MODE, ts.INVITE_ONLY, ts.OIDC, ts.OIDC_ONLY = True, False, False, False, False, False
        ts._pw_hash = lambda pw, salt: hashlib.sha256(salt + pw.encode()).hexdigest()
        ts.jsave(ts.USERS, {u: {"salt": "00", "hash": "x", "gen": 1, "created": 1} for u in ("alice", "bob")})
        ts.sign_codes.clear()
        ts.app_pairs.clear()
        ts.auth_tries.clear()
        srv = ts.Server(("127.0.0.1", 0), ts.H)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        self.port = srv.server_port

        def stop():
            srv.shutdown()
            srv.server_close()
            t.join(5)
        self.addCleanup(stop)

    def http(self, method, path, body=None, jar=None, headers=None, raw=None):
        """(status, JSON answer, Set-Cookie lines, response); jar: this device's cookies, updated from the answer"""
        import http.client
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        h = {"Content-Type": "application/json"} if body is not None or raw is not None else {}
        h.update(headers or {})
        if jar:
            h["Cookie"] = "; ".join("%s=%s" % kv for kv in jar.items())
        conn.request(method, path, raw if raw is not None else None if body is None else json.dumps(body), h)
        r = conn.getresponse()
        data = r.read()
        conn.close()
        sets = r.headers.get_all("Set-Cookie") or []
        if jar is not None:
            for line in sets:
                k, _, v = line.split(";")[0].partition("=")
                if "Max-Age=0" in line:
                    jar.pop(k, None)
                else:
                    jar[k] = v
        try:
            data = json.loads(data or b"{}")
        except ValueError:
            pass
        return r.status, data, sets, r

    def phone(self, user="alice"):
        return {ts.COOKIE: ts.session_make(user, 1)}

    def start(self, jar, body=None, ip="192.168.1.20", ua=None, **kw):
        return self.http("POST", "/api/p/auth/code/start", body or {}, jar=jar,
                         headers={"X-Forwarded-For": ip, "User-Agent": ua or self.TV_UA, **kw.get("headers", {})})

    def poll(self, jar):
        ts.sign_codes.get(self.code_of(jar), {})["last"] = 0.0      # no waiting between polls in a test
        return self.http("POST", "/api/p/auth/code/poll", {}, jar=jar)

    def code_of(self, jar):
        return (jar.get(ts.CODE_COOKIE) or ".").split(".")[0]

    def decide(self, what, code, user="alice", ip="192.168.1.30", shown=None, **kw):
        """shown: the account the confirm page showed, which Allow sends along (by default the one signed in)"""
        body = {"code": code, "user": shown or user} if what == "allow" else {"code": code}
        return self.http("POST", "/api/p/auth/code/" + what, body, jar=self.phone(user) if user else {},
                         headers={"X-Forwarded-For": ip, **kw.get("headers", {})})[:2]

    def add_users(self, *names):
        users = ts.jload(ts.USERS, {})
        users.update({u: {"salt": "00", "hash": "x", "gen": 1, "created": 1} for u in names})
        ts.jsave(ts.USERS, users)

    def bump_gen(self, user="alice"):
        """a password change: every session of the account ends"""
        users = ts.jload(ts.USERS, {})
        users[user]["gen"] = users[user].get("gen", 1) + 1
        ts.jsave(ts.USERS, users)
        return users[user]["gen"]

    def test_start_gives_a_code_and_keeps_the_secret_in_a_strict_cookie(self):
        tv = {}
        st, d, sets, _ = self.start(tv, headers={"X-Forwarded-Proto": "http"})
        self.assertEqual(st, 200)
        self.assertRegex(d["code"], r"^[A-HJ-NP-Z2-9]{8}$")
        self.assertEqual((d["expires_in"], d["interval"]), (600, 3))
        self.assertEqual(set(d), {"code", "expires_in", "interval"})
        (line,) = sets
        value = line.split(";")[0].split("=", 1)[1]
        code, secret = value.split(".")
        self.assertEqual(code, d["code"])
        self.assertEqual(len(secret), 43)
        self.assertNotIn(secret, json.dumps(d))
        self.assertNotIn(secret, json.dumps(ts.sign_codes))                 # only its hash is kept
        for part in ("HttpOnly", "SameSite=Strict", "Path=/api/p/auth/code;"):
            self.assertIn(part, line)
        self.assertEqual(int(re.search(r"Max-Age=(\d+)", line)[1]), 660)    # 10 min and twice the 30 s an Allow is kept
        self.assertNotIn("Secure", line)                                    # an http page would throw it away
        st, d, sets, _ = self.start({}, headers={"X-Forwarded-Proto": "https"})
        self.assertIn("Secure", sets[0])

    def test_a_reload_gets_the_same_code_and_new_gets_another(self):
        tv = {}
        first = self.start(tv)[1]["code"]
        st, d, sets, _ = self.start(tv)
        self.assertEqual((st, d["code"], sets), (200, first, []))           # same code, cookie left as it is
        ts.auth_tries.clear()
        for _ in range(20):
            self.assertEqual(self.start(tv)[1]["code"], first)              # reusing never counts against the limit
        self.assertEqual(self.start({})[0], 200)
        second = self.start(tv, {"new": True})[1]["code"]
        self.assertNotEqual(second, first)
        self.assertNotIn(first, ts.sign_codes)                              # the old one is gone
        self.assertEqual(self.code_of(tv), second)
        d = self.poll(tv)[1]
        self.assertEqual((d["state"], d["code"], set(d)), ("waiting", second, {"state", "code", "expires_in"}))
        self.assertGreater(d["expires_in"], 590)

    def test_a_reload_after_allow_or_deny_keeps_the_answer(self):
        for what, state in (("allow", "ok"), ("deny", "denied")):
            tv = {}
            code = self.start(tv)[1]["code"]
            self.assertEqual(self.decide(what, code)[0], 200)
            st, d, sets, _ = self.start(tv)                                 # the page reloads before its next poll
            self.assertEqual((st, d["code"], sets), (200, code, []))
            self.assertEqual(self.poll(tv)[1]["state"], state)
            ts.auth_tries.clear()
        tv = {}
        code = self.start(tv)[1]["code"]
        self.assertEqual(self.decide("allow", code)[0], 200)
        self.assertNotEqual(self.start(tv, {"new": True})[1]["code"], code)  # asking for a new one on purpose still does

    def test_poll_needs_the_secret(self):
        tv = {}
        code = self.start(tv)[1]["code"]
        secret = tv[ts.CODE_COOKIE].split(".")[1]
        wrong = "A" * 43 if secret != "A" * 43 else "B" * 43
        for jar in ({}, {ts.CODE_COOKIE: "garbage"}, {ts.CODE_COOKIE: code + "." + wrong}, {ts.CODE_COOKIE: code}):
            st, d, sets, _ = self.http("POST", "/api/p/auth/code/poll", {}, jar=dict(jar))
            self.assertEqual((st, d, sets), (404, {"error": "expired"}, []), jar)   # (it may answer another tab)
        self.assertEqual(self.poll(tv)[1]["state"], "waiting")              # the right one still waits

    def test_a_stale_poll_keeps_the_newer_cookie(self):
        tv = {}
        self.start(tv)
        stale = dict(tv)                    # a poll one tab sent just before another tab asked for a new code
        second = self.start(tv, {"new": True})[1]["code"]
        st, d, sets, _ = self.http("POST", "/api/p/auth/code/poll", {}, jar=stale)
        self.assertEqual((st, d, sets), (404, {"error": "expired"}, []))  # clearing would take the new code's cookie
        self.assertEqual(self.code_of(tv), second)
        st, d, sets, _ = self.start(tv)                                     # that tab then asks which code to show
        self.assertEqual((st, d["code"], sets), (200, second, []))
        self.assertEqual(self.decide("allow", second)[0], 200)
        self.assertEqual(self.poll(tv)[1], {"state": "ok", "user": "alice"})

    def test_the_apps_code_only_poll_never_hands_out_a_web_code(self):
        tv = {}
        code = self.start(tv)[1]["code"]
        self.assertEqual(self.http("GET", "/api/p/auth/app/poll?c=" + code)[:2], (404, {"error": "expired"}))
        self.assertEqual(self.decide("allow", code), (200, {"ok": True, "kind": "browser"}))
        self.assertEqual(self.http("GET", "/api/p/auth/app/poll?c=" + code)[:2], (404, {"error": "expired"}))
        self.assertEqual(self.poll(tv)[1], {"state": "ok", "user": "alice"})

    def test_look_allow_and_deny_need_an_account(self):
        tv = {}
        code = self.start(tv)[1]["code"]
        for what in ("look", "allow", "deny"):
            self.assertEqual(self.decide(what, code, user=None), (401, {"error": "Please sign in"}))
        st, d = self.decide("look", code.lower()[:4] + "-" + code.lower()[4:])
        self.assertEqual(st, 200)
        self.assertEqual((d["code"], d["kind"], d["device"], d["app_name"], d["near"], d["user"]),
                         (code, "browser", ["tv", "Samsung TV", "Safari"], None, True, "alice"))
        self.assertLessEqual(d["age"], 2)
        self.assertGreater(d["expires_in"], 590)
        self.assertNotIn(tv[ts.CODE_COOKIE].split(".")[1], json.dumps(d))
        self.assertNotIn("192.168", json.dumps(d))                          # only near or not, never the address
        self.assertFalse(self.decide("look", code, ip="8.8.8.8")[1]["near"])

    def test_allow_then_poll_signs_the_tv_in_once(self):
        tv = {}
        code = self.start(tv)[1]["code"]
        self.assertEqual(self.poll(tv)[1]["state"], "waiting")
        self.assertEqual(self.decide("allow", code), (200, {"ok": True, "kind": "browser"}))
        original = tv[ts.CODE_COOKIE]
        st, d, sets, _ = self.poll(tv)
        self.assertEqual((st, d), (200, {"state": "ok", "user": "alice"}))  # no token in the answer
        session = [s for s in sets if s.startswith(ts.COOKIE + "=")]
        gone = [s for s in sets if s.startswith(ts.CODE_COOKIE + "=")]
        self.assertEqual((len(session), len(gone)), (1, 1))
        self.assertIn("HttpOnly", session[0])
        self.assertIn("Path=/;", session[0])
        self.assertEqual(ts.session_user(session[0].split(";")[0].split("=", 1)[1]), "alice")
        self.assertIn("Max-Age=0", gone[0])
        self.assertEqual(ts.session_user(tv[ts.COOKIE]), "alice")
        self.assertEqual(self.decide("look", code)[0], 409)                  # used
        ts.sign_codes[code]["exp"] = time.time() - 1                        # (kept a moment for a lost answer)
        st, d, sets, _ = self.http("POST", "/api/p/auth/code/poll", {}, jar={ts.CODE_COOKIE: original})
        self.assertEqual((st, d), (404, {"error": "expired"}))              # the real cookie can't collect it again
        self.assertFalse(any(s.startswith(ts.COOKIE + "=") for s in sets))
        self.assertEqual(self.decide("look", code)[0], 404)                  # gone

    def test_a_lost_ok_answer_can_be_collected_again(self):
        tv = {}
        code = self.start(tv)[1]["code"]
        self.assertEqual(self.decide("allow", code)[0], 200)
        keep = dict(tv)                                                     # the answer to this poll never arrives
        self.assertEqual(self.poll(tv)[1]["state"], "ok")
        ts.sign_codes.get(code, {})["last"] = 0.0
        st, d, sets, _ = self.http("POST", "/api/p/auth/code/poll", {}, jar=dict(keep))
        self.assertEqual((st, d), (200, {"state": "ok", "user": "alice"}))
        session = [s.split(";")[0].split("=", 1)[1] for s in sets if s.startswith(ts.COOKIE + "=")]
        self.assertEqual(ts.session_user(session[0]), "alice")
        self.assertEqual(self.decide("allow", code, user="bob")[0], 409)     # nobody else can decide it meanwhile
        self.assertLessEqual(ts.sign_codes[code]["exp"], time.time() + ts.CODE_KEEP)
        ts.sign_codes[code]["last"] = 0.0
        self.bump_gen()                                                     # a password change still cancels it
        st, d, sets, _ = self.http("POST", "/api/p/auth/code/poll", {}, jar=dict(keep))
        self.assertEqual((st, d), (404, {"error": "expired"}))
        self.assertFalse(any(s.startswith(ts.COOKIE + "=") for s in sets))
        self.assertNotIn(code, ts.sign_codes)

    def test_an_allow_in_the_last_seconds_is_still_collected(self):
        tv = {}
        code = self.start(tv)[1]["code"]
        app = self.http("POST", "/api/p/auth/app/start", {"name": "Pixel TV"})[1]["code"]
        ts.sign_codes[code]["exp"] = ts.app_pairs[app]["exp"] = time.time() + 5
        self.assertEqual(self.decide("allow", code)[0], 200)
        self.assertEqual(self.decide("allow", app)[0], 200)
        ts.sign_codes[code]["exp"] -= 10                                     # the device asks 10 s later
        ts.app_pairs[app]["exp"] -= 10
        self.assertEqual(self.poll(tv)[1], {"state": "ok", "user": "alice"})
        st, d, _, _ = self.http("GET", "/api/p/auth/app/poll?c=" + app)
        self.assertEqual((st, d.get("user")), (200, "alice"))

    def test_the_code_cookie_lasts_as_long_as_an_allow_can_be_collected(self):
        # a browser drops th_code at its Max-Age: an Allow in the code's last second must still find it on the device
        from unittest import mock
        now = [time.time()]
        with mock.patch.object(ts.time, "time", lambda: now[0]):
            tv = {}
            t0 = now[0]
            st, d, sets, _ = self.start(tv)
            max_age = int(re.search(r"Max-Age=(\d+)", sets[0])[1])
            now[0] = t0 + ts.CODE_TTL - 1
            self.assertEqual(self.decide("allow", d["code"])[0], 200)
            now[0] = t0 + ts.CODE_TTL + 10                                  # a hidden tab asks every 10 s
            if now[0] >= t0 + max_age:
                tv.pop(ts.CODE_COOKIE)
            self.assertEqual(self.poll(tv)[1], {"state": "ok", "user": "alice"})

    def test_a_lost_ok_after_a_late_allow_keeps_its_full_window(self):
        # allowed in the code's last second, first ok at the end of that window and lost: asking again still gets it for
        # CODE_KEEP after that ok (th_code too), and no longer however often it asks
        from unittest import mock
        now = [time.time()]
        with mock.patch.object(ts.time, "time", lambda: now[0]):
            tv = {}
            t0 = now[0]
            st, d, sets, _ = self.start(tv)
            max_age = int(re.search(r"Max-Age=(\d+)", sets[0])[1])
            sent = lambda jar: dict(jar) if now[0] < t0 + max_age else {}  # a browser drops th_code at its Max-Age
            now[0] = t0 + ts.CODE_TTL
            self.assertEqual(self.decide("allow", d["code"])[0], 200)
            now[0] = t0 + ts.CODE_TTL + ts.CODE_KEEP                        # the last moment to collect it
            keep = dict(tv)                                                 # the answer to this poll never arrives
            self.assertEqual(self.poll(sent(tv))[1], {"state": "ok", "user": "alice"})
            for later in (ts.CODE_KEEP // 2, ts.CODE_KEEP - 1):
                now[0] = t0 + ts.CODE_TTL + ts.CODE_KEEP + later
                self.assertEqual(self.poll(sent(keep))[1], {"state": "ok", "user": "alice"}, later)
            now[0] = t0 + ts.CODE_TTL + 2 * ts.CODE_KEEP + 1
            self.assertEqual(self.poll(dict(keep))[:2], (404, {"error": "expired"}))

    def test_the_first_decision_stands(self):
        tv = {}
        code = self.start(tv)[1]["code"]
        self.assertEqual(self.decide("allow", code)[0], 200)
        self.assertEqual(self.decide("allow", code, user="bob"), (409, {"error": "This code has already been used"}))
        self.assertEqual(self.decide("deny", code, user="bob")[0], 409)
        self.assertEqual(self.decide("look", code, user="bob")[0], 409)
        self.assertEqual(self.poll(tv)[1]["user"], "alice")
        tv = {}
        code = self.start(tv)[1]["code"]
        self.assertEqual(self.decide("deny", code)[0], 200)
        self.assertEqual(self.decide("allow", code, user="bob")[0], 409)

    def test_deny(self):
        tv = {}
        code = self.start(tv)[1]["code"]
        self.assertEqual(self.decide("deny", code), (200, {"ok": True, "kind": "browser"}))
        st, d, sets, _ = self.poll(tv)
        self.assertEqual((st, d), (200, {"state": "denied"}))
        self.assertFalse(any(s.startswith(ts.COOKIE + "=") for s in sets))
        self.assertNotIn(ts.CODE_COOKIE, tv)
        self.assertEqual(self.http("POST", "/api/p/auth/code/poll", {}, jar=tv)[0], 404)

    def test_expired_codes(self):
        tv = {}
        code = self.start(tv)[1]["code"]
        ts.sign_codes[code]["exp"] = time.time() - 1
        self.assertEqual(self.decide("look", code), (404, {"error": "This code is wrong or has expired"}))
        self.assertEqual(self.decide("allow", code)[0], 404)
        self.assertEqual(self.poll(tv)[:2], (404, {"error": "expired"}))
        self.assertNotIn(code, ts.sign_codes)

    def test_polling_too_fast_is_slowed_down(self):
        from unittest import mock
        tv = {}
        self.start(tv)
        with mock.patch.object(ts, "CODE_GAP", 3600):                       # however slow the machine running this
            self.assertEqual(self.http("POST", "/api/p/auth/code/poll", {}, jar=tv)[0], 200)
            st, d, sets, _ = self.http("POST", "/api/p/auth/code/poll", {}, jar=tv)
        self.assertEqual((st, d, sets), (429, {"error": "slow down"}, []))

    def test_a_password_change_in_between_cancels_it(self):
        tv = {}
        code = self.start(tv)[1]["code"]
        self.assertEqual(self.decide("allow", code)[0], 200)
        users = ts.jload(ts.USERS, {})
        users["alice"]["gen"] = 2
        ts.jsave(ts.USERS, users)
        st, d, sets, _ = self.poll(tv)
        self.assertEqual((st, d), (404, {"error": "expired"}))
        self.assertFalse(any(s.startswith(ts.COOKIE + "=") for s in sets))
        tv = {}
        code = self.start(tv)[1]["code"]
        self.assertEqual(self.decide("allow", code, user="nobody")[0], 401)   # an account that is gone

    def test_an_allow_that_outlives_a_password_change_is_refused(self):
        """the session is checked when the request's head arrives: a password change while its body is still on
        the way (sent slowly on purpose) must not let the old session allow a device"""
        import socket

        def slow_post(path, ctype, body):
            gen = ts.jload(ts.USERS, {})["alice"]["gen"]
            s = socket.create_connection(("127.0.0.1", self.port), timeout=10)
            s.sendall(("POST %s HTTP/1.1\r\nHost: x\r\nContent-Type: %s\r\nCookie: %s=%s\r\nContent-Length: %d\r\n"
                       "Connection: close\r\n\r\n" % (path, ctype, ts.COOKIE, ts.session_make("alice", gen), len(body))).encode())
            time.sleep(0.3)                 # the server has read the head and checked the session: it waits for the body
            self.bump_gen()
            s.sendall(body.encode())
            answer = b""
            while True:
                chunk = s.recv(65536)
                if not chunk:
                    break
                answer += chunk
            s.close()
            return int(answer.split(b" ", 2)[1])
        tv = {}
        code = self.start(tv)[1]["code"]
        app = self.http("POST", "/api/p/auth/app/start", {"name": "Pixel TV"})[1]["code"]
        for c in (code, app):
            self.assertEqual(slow_post("/api/p/auth/code/allow", "application/json", json.dumps({"code": c, "user": "alice"})), 401)
        slow_post("/api/p/auth/app/allow", "application/x-www-form-urlencoded", "c=" + app)    # the apps' own page
        self.assertEqual(self.poll(tv)[1]["state"], "waiting")
        self.assertEqual(self.http("GET", "/api/p/auth/app/poll?c=" + app)[:2], (200, {"waiting": True}))
        now = {ts.COOKIE: ts.session_make("alice", ts.jload(ts.USERS, {})["alice"]["gen"])}     # signed in again
        self.assertEqual(self.http("POST", "/api/p/auth/code/allow", {"code": code, "user": "alice"}, jar=now)[0], 200)
        self.assertEqual(self.poll(tv)[1], {"state": "ok", "user": "alice"})

    def test_allow_approves_only_the_account_the_page_showed(self):
        tv = {}
        code = self.start(tv)[1]["code"]
        # the page showed bob, then this browser was signed in to alice in another tab
        st, d = self.decide("allow", code, user="alice", shown="bob")
        self.assertEqual((st, d.get("user")), (409, "alice"))
        st, d, _, _ = self.http("POST", "/api/p/auth/code/allow", {"code": code}, jar=self.phone())
        self.assertEqual(st, 409)                                           # an Allow that doesn't say whom
        self.assertEqual(self.poll(tv)[1]["state"], "waiting")
        self.assertEqual(self.decide("look", code)[0], 200)                  # not a miss, and nothing decided
        self.assertEqual(self.decide("allow", code), (200, {"ok": True, "kind": "browser"}))
        self.assertEqual(self.poll(tv)[1], {"state": "ok", "user": "alice"})

    def test_others_misses_never_block_a_right_code(self):
        self.add_users("carol", "dave")
        tv = {}
        code = self.start(tv)[1]["code"]
        for user in ("alice", "bob"):                                       # 40 misses from one address
            for i in range(20):
                self.assertEqual(self.decide("look", "WRONG%03d" % i, user=user)[0], 404)
        self.assertEqual(self.decide("look", code, user="carol")[0], 200)
        self.assertEqual(self.decide("allow", code, user="carol")[0], 200)
        tv = {}
        code = self.start(tv)[1]["code"]
        self.assertEqual(self.decide("look", "WRONG999", user="dave")[0], 404)
        self.assertEqual(self.decide("look", code, user="dave")[0], 429)     # missed too: the full budget holds him back
        self.assertEqual(self.decide("look", code)[0], 429)
        self.assertEqual(self.decide("look", code, ip="192.168.1.31", user="dave")[0], 200)

    def test_limits(self):
        for i in range(20):
            self.assertEqual(self.start({}, ip="203.0.113.5")[0], 200)
        self.assertEqual(self.start({}, ip="203.0.113.5")[:2], (429, {"error": "Too many attempts. Please wait a few minutes"}))
        self.assertEqual(self.start({}, ip="203.0.113.6")[0], 200)           # another address
        for i in range(20):                                                  # one IPv6 connection: its /64
            self.assertEqual(self.start({}, ip="2001:db8:1:2::%x" % (i + 1))[0], 200)
        self.assertEqual(self.start({}, ip="2001:db8:1:2:ffff::1")[0], 429)
        ts.auth_tries.clear()
        tv = {}
        code = self.start(tv)[1]["code"]
        waiting = dict(ts.sign_codes)
        for i in range(ts.CODE_MAX - len(ts.sign_codes)):
            ts.sign_codes["Z%07d" % i] = dict(waiting[code], exp=time.time() + 600)
        st, d, _, _ = self.start({}, ip="198.51.100.1")
        self.assertEqual((st, d), (503, {"error": "Too many people are signing in right now. Please try again in a few minutes"}))
        self.assertEqual(len(ts.sign_codes), ts.CODE_MAX)                    # nothing was cleared
        self.assertEqual(self.decide("allow", code)[0], 200)
        self.assertEqual(self.poll(tv)[1]["state"], "ok")
        # look: only wrong codes count, 20 per account (and 40 per address)
        for i in range(25):
            self.assertEqual(self.decide("look", "Z%07d" % i)[0], 200)        # right ones never count
        for i in range(20):
            self.assertEqual(self.decide("look", "WRONG%03d" % i)[0], 404)
        self.assertEqual(self.decide("look", "Z0000001"), (429, {"error": "Too many attempts. Please wait a few minutes"}))
        self.assertEqual(self.decide("look", "Z0000001", user="bob")[0], 200)
        for i in range(20):
            self.assertEqual(self.decide("look", "WRONG%03d" % i, user="bob")[0], 404)
        self.assertEqual(self.decide("look", "Z0000001", user="bob")[0], 429)

    def test_other_sites_and_forms_are_refused(self):
        tv = {}
        code = self.start(tv)[1]["code"]
        for path in ("start", "poll", "allow"):
            for h in ({"Sec-Fetch-Site": "cross-site"}, {"Origin": "https://evil.example"}):
                st = self.http("POST", "/api/p/auth/code/" + path, {"code": code}, jar=dict(tv, **self.phone()), headers=h)[0]
                self.assertEqual(st, 403, (path, h))
            for ctype, raw in (("text/plain", '{"code": "%s"}' % code), ("application/x-www-form-urlencoded", "code=" + code)):
                st, d, _, _ = self.http("POST", "/api/p/auth/code/" + path, raw=raw, jar=dict(tv, **self.phone()),
                                        headers={"Content-Type": ctype})
                self.assertEqual((st, d), (415, {"error": "Send JSON"}), (path, ctype))
        self.assertEqual(self.decide("look", code)[0], 200)                  # still waiting, nobody allowed it

    def test_sso_only_accounts(self):
        ts.OIDC, ts.OIDC_ONLY = True, True
        ts.jsave(ts.USERS, {"sso_carol": {"salt": "", "hash": "", "gen": 1, "created": 1, "oidc": "x"}})
        tv = {}
        code = self.start(tv)[1]["code"]
        self.assertEqual(self.decide("allow", code, user="sso_carol")[0], 200)
        self.assertEqual(self.poll(tv)[1], {"state": "ok", "user": "sso_carol"})
        self.assertEqual(ts.session_user(tv[ts.COOKIE]), "sso_carol")
        self.assertEqual(list(ts.jload(ts.USERS, {})), ["sso_carol"])         # no account made

    def test_without_accounts_there_is_nothing(self):
        ts.ACCOUNTS = False
        for path in ("start", "poll", "cancel", "look", "allow", "deny"):
            self.assertEqual(self.http("POST", "/api/p/auth/code/" + path, {})[0], 404, path)
        self.assertEqual(self.http("GET", "/activate?c=ABCD2345")[0], 404)
        self.assertFalse(self.http("GET", "/api/p/auth/me")[1]["code_sign_in"])

    def test_activate_redirects_to_the_page(self):
        st, _, _, r = self.http("GET", "/activate?c=ab%0d%0acd-2345")
        self.assertEqual((st, r.getheader("Location")), (302, "/y/activate.html?c=abcd2345"))
        st, _, _, r = self.http("GET", "/activate?c=" + "A" * 20)
        self.assertEqual(r.getheader("Location"), "/y/activate.html?c=" + "A" * 8)
        st, _, _, r = self.http("GET", "/activate")
        self.assertEqual((st, r.getheader("Location")), (302, "/y/activate.html"))
        self.assertTrue(self.http("GET", "/api/p/auth/me")[1]["code_sign_in"])

    def test_cancel(self):
        tv = {}
        code = self.start(tv)[1]["code"]
        st, d, sets, _ = self.http("POST", "/api/p/auth/code/cancel", {}, jar=tv)
        self.assertEqual((st, d), (200, {"ok": True}))
        self.assertIn("Max-Age=0", sets[0])
        self.assertNotIn(code, ts.sign_codes)
        self.assertEqual(self.http("POST", "/api/p/auth/code/cancel", {})[:2], (200, {"ok": True}))

    def test_sso_round_trip_comes_back_to_activate(self):
        from unittest import mock

        class Answer:
            def __init__(self, d):
                self.d = json.dumps(d).encode()

            def read(self):
                return self.d

            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

        def urlopen(req, timeout=None):
            if req.full_url.endswith("/token"):
                return Answer({"access_token": "at"})
            return Answer({"sub": "dora", "preferred_username": "dora"})
        conf = {"authorization_endpoint": "https://idp.example/auth", "token_endpoint": "https://idp.example/token",
                "userinfo_endpoint": "https://idp.example/userinfo"}
        ts.OIDC, ts.OIDC_ISSUER, ts.OIDC_ID, ts.OIDC_SECRET = True, "https://idp.example", "tubehaus", ""
        back = "/activate?c=ABCD2345"
        with mock.patch.object(ts, "_oidc_conf", lambda: conf), mock.patch.object(ts.urllib.request, "urlopen", urlopen):
            st, _, _, r = self.http("GET", "/api/p/auth/oidc?r=" + ts.urllib.parse.quote(back, safe=""))
            state = ts.urllib.parse.parse_qs(ts.urllib.parse.urlsplit(r.getheader("Location")).query)["state"][0]
            st, _, _, r = self.http("GET", "/api/p/auth/oidc/callback?state=%s&code=c" % state,
                                    headers={"Cookie": "%s=%s" % (ts.OIDC_COOKIE, state)})
        self.assertEqual((st, r.getheader("Location")), (302, back))

    def test_app_codes_can_be_allowed_at_activate(self):
        st, d, _, _ = self.http("POST", "/api/p/auth/app/start", {"name": "Pixel TV"})
        self.assertEqual(st, 200)
        code = d["code"]
        self.assertEqual(d["path"], "/api/p/auth/app?c=" + code)
        self.assertEqual(self.http("GET", "/api/p/auth/app/poll?c=" + code)[:2], (200, {"waiting": True}))
        st, d = self.decide("look", code[:4] + "-" + code[4:])
        self.assertEqual((st, d["kind"], d["app_name"], d["device"]), (200, "app", "Pixel TV", None))
        self.assertLessEqual(d["age"], 2)
        self.assertEqual(self.decide("allow", code), (200, {"ok": True, "kind": "app"}))
        self.assertEqual(self.decide("allow", code, user="bob")[0], 409)
        st, d, _, _ = self.http("GET", "/api/p/auth/app/poll?c=" + code)
        self.assertEqual((st, d["user"]), (200, "alice"))
        st, me, _, _ = self.http("GET", "/api/p/auth/me", headers={"Authorization": "Bearer " + d["token"]})
        self.assertEqual(me["user"], "alice")
        self.assertEqual(self.http("GET", "/api/p/auth/app/poll?c=" + code)[0], 404)
        code = self.http("POST", "/api/p/auth/app/start", {"name": "Pixel TV"})[1]["code"]
        self.assertEqual(self.decide("deny", code), (200, {"ok": True, "kind": "app"}))
        self.assertEqual(self.http("GET", "/api/p/auth/app/poll?c=" + code)[0], 404)    # to the app: expired

    def test_the_first_allow_of_an_app_code_stands(self):
        code = self.http("POST", "/api/p/auth/app/start", {"name": "Pixel TV"})[1]["code"]
        self.assertTrue(ts.app_pair_allow(code, "alice"))
        self.assertFalse(ts.app_pair_allow(code, "bob"))                   # nobody can take it over
        self.assertTrue(ts.app_pair_allow(code, "alice"))                  # the same Allow twice is fine
        # the old page's one-click form, as bob: sent to /activate, nothing allowed
        st, _, _, r = self.http("POST", "/api/p/auth/app/allow", raw="c=" + code, jar=self.phone("bob"),
                                headers={"Content-Type": "application/x-www-form-urlencoded"})
        self.assertEqual((st, r.getheader("Location")), (303, "/activate?c=" + code))
        st, d, _, _ = self.http("GET", "/api/p/auth/app/poll?c=" + code)
        self.assertEqual((st, d["user"]), (200, "alice"))

    def test_the_apps_page_is_the_activate_page(self):
        code = self.http("POST", "/api/p/auth/app/start", {"name": "Pixel TV"})[1]["code"]
        st, _, _, r = self.http("GET", "/api/p/auth/app?c=" + code, jar=self.phone())
        self.assertEqual((st, r.getheader("Location")), (302, "/activate?c=" + code))
        st, _, _, r = self.http("GET", "/api/p/auth/app?c=" + code + "%0d%0aX:y")
        self.assertEqual(st, 302)
        self.assertTrue(r.getheader("Location").startswith("/login?r="))
        self.assertIsNone(ts.app_pairs[code]["user"])

    def test_sign_out_everywhere_ends_every_session_of_the_account(self):
        alice, bob = self.phone(), self.phone("bob")
        tv = {}
        self.start(tv)
        self.decide("allow", self.code_of(tv))
        self.assertEqual(self.poll(tv)[1]["state"], "ok")
        self.assertEqual(self.http("GET", "/api/p/auth/me", jar=dict(tv))[1]["user"], "alice")
        app = self.http("POST", "/api/p/auth/app/start", {"name": "Pixel TV"})[1]["code"]
        self.decide("allow", app)
        token = self.http("GET", "/api/p/auth/app/poll?c=" + app)[1]["token"]
        late = self.http("POST", "/api/p/auth/app/start", {"name": "Old phone"})[1]["code"]
        self.decide("allow", late)                                          # allowed, not collected yet
        waiting = {}
        self.start(waiting)
        self.decide("allow", self.code_of(waiting))
        self.assertEqual(self.http("POST", "/api/p/auth/logout", {"all": True})[0], 401)
        self.assertEqual(self.http("POST", "/api/p/auth/logout", {"all": True}, jar=dict(alice),
                                   headers={"Sec-Fetch-Site": "cross-site"})[0], 403)
        st, d, sets, _ = self.http("POST", "/api/p/auth/logout", {"all": True}, jar=dict(alice))
        self.assertEqual((st, d), (200, {"ok": True}))
        self.assertTrue(any("Max-Age=0" in x for x in sets))
        self.assertEqual(ts.jload(ts.USERS, {})["alice"]["gen"], 2)
        for jar in (alice, tv):
            self.assertIsNone(self.http("GET", "/api/p/auth/me", jar=dict(jar))[1]["user"])
        self.assertIsNone(self.http("GET", "/api/p/auth/me", headers={"Authorization": "Bearer " + token})[1]["user"])
        self.assertEqual(self.http("GET", "/api/p/auth/app/poll?c=" + late)[0], 404)
        self.assertEqual(self.poll(waiting)[0], 404)
        self.assertEqual(self.http("GET", "/api/p/auth/me", jar=dict(bob))[1]["user"], "bob")    # nobody else's
        st, _, sets, _ = self.http("POST", "/api/p/auth/logout", {}, jar=dict(bob))   # this device only
        self.assertEqual(st, 200)
        self.assertEqual(ts.jload(ts.USERS, {})["bob"]["gen"], 1)

    def test_an_app_allowed_before_a_new_password_gets_nothing(self):
        code = self.http("POST", "/api/p/auth/app/start", {"name": "Pixel TV"})[1]["code"]
        self.decide("allow", code)
        users = ts.jload(ts.USERS, {})
        users["alice"]["gen"] = 5
        ts.jsave(ts.USERS, users)
        self.assertEqual(self.http("GET", "/api/p/auth/app/poll?c=" + code)[:2], (404, {"error": "expired"}))
        self.assertEqual(ts.signin_list("alice"), [])

    def test_sign_ins_are_listed_for_the_account_alone(self):
        self.assertEqual(self.http("GET", "/api/p/auth/signins")[0], 401)
        tv = {}
        self.start(tv)
        self.decide("allow", self.code_of(tv))
        self.poll(tv)
        app = self.http("POST", "/api/p/auth/app/start", {"name": "Pixel <b>TV</b>"})[1]["code"]
        self.decide("allow", app)
        self.http("GET", "/api/p/auth/app/poll?c=" + app)
        st, d, _, _ = self.http("GET", "/api/p/auth/signins", jar=self.phone())
        self.assertEqual(st, 200)
        self.assertEqual([x["how"] for x in d["signins"]], ["app", "code"])
        self.assertEqual(d["signins"][0]["app"], "Pixel bTVb")
        self.assertEqual(d["signins"][1]["dev"], ["tv", "Samsung TV", "Safari"])
        self.assertNotIn("192.168", json.dumps(d))                          # never an address
        self.assertEqual(self.http("GET", "/api/p/auth/signins", jar=self.phone("bob"))[1]["signins"], [])
        for i in range(30):
            ts.signin_note("alice", "password")
        self.assertEqual(len(ts.signin_list("alice")), 20)
        ts.signin_note("alice", "made-up")                                  # only known ways are written
        self.assertEqual({x["how"] for x in ts.signin_list("alice")}, {"password"})
        users = ts.jload(ts.USERS, {})
        del users["alice"]
        ts.jsave(ts.USERS, users)
        ts.signin_note("bob", "password")                                   # a gone account's history goes too
        self.assertNotIn("alice", ts.jload(ts.SIGNINS, {}))

    def test_a_full_list_of_app_codes_refuses_new_ones_and_keeps_the_waiting(self):
        far = time.time() + 600
        for i in range(2000):
            ts.app_pairs["W%07d" % i] = {"exp": far, "t0": far - 600, "ip": None, "user": None, "gen": None, "name": "an app"}
        st, d, _, _ = self.http("POST", "/api/p/auth/app/start", {"name": "Pixel TV"})
        self.assertEqual((st, d), (503, {"error": ts.CODE_BUSY}))
        self.assertEqual(len(ts.app_pairs), 2000)                           # nothing was cleared
        self.assertEqual(self.http("GET", "/api/p/auth/app/poll?c=W0000007")[:2], (200, {"waiting": True}))
        ts.app_pairs["W0000001"]["exp"] = time.time() - 1                   # an expired one makes room
        self.assertEqual(self.http("POST", "/api/p/auth/app/start", {"name": "Pixel TV"})[0], 200)

    def test_app_codes_never_take_a_waiting_sign_in_code(self):
        from unittest import mock
        ts.sign_codes["ABCD2345"] = {"exp": time.time() + 600}
        with mock.patch.object(ts.secrets, "choice", side_effect=list("ABCD2345") + list("ABCD2346")):
            self.assertEqual(ts.app_pair_start("Pixel TV"), "ABCD2346")

    def test_app_polls_always_get_their_answer(self):
        """404 is what ends a released app's wait: wrong codes from the same address never turn it into "too many"
        (guessing gets nowhere anyway: 2^40 codes, at most 2000 alive)"""
        start = lambda: self.http("POST", "/api/p/auth/app/start", {"name": "Pixel TV"})[1]["code"]
        poll = lambda c: self.http("GET", "/api/p/auth/app/poll?c=" + c, headers={"X-Forwarded-For": "192.168.1.20"})[:2]
        code, denied, expired = start(), start(), start()
        self.assertEqual({poll("WRONG%03d" % i)[0] for i in range(150)}, {404})
        self.assertEqual(poll(code), (200, {"waiting": True}))
        self.assertEqual(self.decide("deny", denied)[0], 200)
        self.assertEqual(poll(denied), (404, {"error": "expired"}))
        ts.app_pairs[expired]["exp"] = time.time() - 1
        self.assertEqual(poll(expired), (404, {"error": "expired"}))
        self.assertTrue(ts.app_pair_allow(code, "alice"))
        st, d = poll(code)
        self.assertEqual((st, d["user"]), (200, "alice"))

    def test_look_at_an_app_code_shows_its_age_and_network(self):
        code = self.http("POST", "/api/p/auth/app/start", {"name": "Pixel TV"}, headers={"X-Forwarded-For": "192.168.1.20"})[1]["code"]
        self.assertEqual(ts.app_pairs[code]["ip"], "192.168.1.20")
        st, d = self.decide("look", code)
        self.assertEqual((st, d["near"]), (200, True))
        self.assertLessEqual(d["age"], 2)
        ts.app_pairs[code]["t0"] -= 300
        st, d = self.decide("look", code, ip="8.8.8.8")
        self.assertEqual((st, d["near"]), (200, False))
        self.assertGreaterEqual(d["age"], 300)
        self.assertNotIn("192.168", json.dumps(d))                          # never an address

    def test_device_and_network(self):
        dev = ts._device_of
        self.assertEqual(dev(self.TV_UA), ["tv", "Samsung TV", "Safari"])
        self.assertEqual(dev("Mozilla/5.0 (Web0S; Linux/SmartTV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/79.0.3945.79 Safari/537.36 WebAppManager"),
                         ["tv", "LG TV", "Chrome"])
        self.assertEqual(dev("Mozilla/5.0 (Linux; Android 9; AFTMM Build/PS7633) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"),
                         ["tv", "Fire TV", "Chrome"])
        self.assertEqual(dev("Mozilla/5.0 (Linux; Android 12; BRAVIA 4K VH2 Build/STT1.211025.001.Z4; wv) AppleWebKit/537.36 Chrome/120.0 Safari/537.36 Android TV"),
                         ["tv", "Android TV", "Chrome"])
        self.assertEqual(dev("Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Mobile/15E148 Safari/604.1"),
                         ["phone", "iPhone", "Safari"])
        self.assertEqual(dev("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36 Edg/131.0"),
                         ["computer", "Windows", "Edge"])
        self.assertEqual(dev(""), [None, None, None])
        self.assertEqual(dev("<script>alert(1)</script>" * 50), [None, None, None])
        near = ts._near
        self.assertTrue(near("9.9.9.9", "9.9.9.9"))
        self.assertIsNone(near("172.18.0.5", "172.18.0.5"))                 # a proxy that hides everyone: no hint
        self.assertIsNone(near("127.0.0.1", "127.0.0.1"))
        self.assertTrue(near("192.168.1.5", "10.0.0.2"))                     # both at home
        self.assertTrue(near("100.64.0.12", "192.168.1.9"))                  # a tailnet phone and the LAN TV
        self.assertTrue(near("9.9.9.9", "9.9.9.200"))                        # the same /24
        self.assertTrue(near("2a01:4f8:1:2::1", "2a01:4f8:1:2:abcd::9"))     # the same /64
        self.assertFalse(near("9.9.9.9", "8.8.8.8"))
        self.assertFalse(near("100.64.0.12", "8.8.8.8"))
        self.assertFalse(near("2a01:4f8:1:2::1", "2a01:4f8:1:3::1"))
        self.assertFalse(near("9.9.9.9", "2a01:4f8::1"))
        self.assertIsNone(near("nonsense", "9.9.9.9"))
        self.assertIsNone(near(None, "9.9.9.9"))
        self.assertEqual(ts._net_key("2001:db8:1:2:3:4:5:6"), "2001:db8:1:2::/64")
        self.assertEqual(ts._net_key("::ffff:203.0.113.7"), "203.0.113.7")

    def test_send_cookie_with_more_cookies(self):
        class Fake:
            headers = {"X-Forwarded-Proto": "https"}

            def __init__(self):
                self.lines, self.wfile = [], __import__("io").BytesIO()

            def send_response(self, code):
                self.code = code

            def send_header(self, k, v):
                self.lines.append((k, v))

            def end_headers(self):
                pass

            def secure(self):
                return True
        f = Fake()
        ts.H.send_cookie(f, 200, {"ok": True}, ts.session_make("alice", 1), 60, also=("th_code=; Path=/api/p/auth/code; Max-Age=0",))
        cookies = [v for k, v in f.lines if k == "Set-Cookie"]
        self.assertEqual(len(cookies), 2)
        self.assertTrue(cookies[0].startswith(ts.COOKIE + "=alice."))
        self.assertEqual(cookies[1], "th_code=; Path=/api/p/auth/code; Max-Age=0")


class CaddyCompression(unittest.TestCase):
    # the server never compresses: Caddy's encode does, for the types its match lists
    def match(self, name):
        text = (pathlib.Path(__file__).resolve().parent.parent / "deploy" / name).read_text(encoding="utf-8")
        block = re.search(r"\n\tencode [^\n]*\{\n\t\tmatch \{\n(.*?)\n\t\t\}", text, re.S)
        self.assertIsNotNone(block, name)
        return re.findall(r"header Content-Type (\S+)", block.group(1))

    def compressed(self, pats, ctype):
        return any(ctype.startswith(p[:-1]) if p.endswith("*") else ctype == p for p in pats)

    def test_playlists_are_compressed_and_media_is_not(self):
        lists = {n: self.match(n) for n in ("Caddyfile.docker", "Caddyfile.example", "Caddyfile.public")}
        pats = lists["Caddyfile.docker"]
        for n, other in lists.items():
            self.assertEqual(other, pats, n)
        # the HLS and DASH lists, JSON and HTML compressed; media streams not
        for t in ("application/vnd.apple.mpegurl", "application/dash+xml", "application/json", "text/html; charset=utf-8"):
            self.assertTrue(self.compressed(pats, t), t)
        for t in ("video/mp4", "audio/webm", "video/mp2t"):
            self.assertFalse(self.compressed(pats, t), t)


class LiveCaptions(unittest.TestCase):
    def test_sound_tag_filter_keeps_speech_between_tags(self):
        for tag_only in ("[Music]", "(applause)", "[Music] (applause)", "（拍手）", "【音楽】", "♪ Music ♪", "*cough*"):
            self.assertIsNotNone(ts.CC_TAG.fullmatch(tag_only), tag_only)
        for spoken in (
            "[Music] Welcome back [applause]",
            "(sigh) Let's begin (laughs)",
            "♪ Music ♪ Wait, listen to this ♪",
            "*applause* Thank you *cheers*",
        ):
            self.assertIsNone(ts.CC_TAG.fullmatch(spoken), spoken)


class EndedLive(unittest.TestCase):
    """a live stream that has just ended: until YouTube has made a video of it, its formats have no index, only the
    live stream's numbered pieces (&sq=), and asked for whole they never answer"""
    GV = "https://rr1---sn-x.googlevideo.com/videoplayback?expire=1&live=1&itag="

    def setUp(self):
        import tubehaus.core.workers as workers, tubehaus.streams.googlevideo as gv, tubehaus.streams.hls as hls
        self.hls, self.asked = hls, []
        self.saved = workers._video_json, gv.gv_open
        self.addCleanup(lambda: (setattr(workers, "_video_json", self.saved[0]), setattr(gv, "gv_open", self.saved[1]),
                                 hls.sq_cache.clear(), hls.hls_cache.clear()))
        hls.sq_cache.clear(); hls.hls_cache.clear()
        self.d = {"videoId": "ended000001", "isPostLiveDvr": True, "lengthSeconds": 500, "adaptiveFormats": [
            {"itag": "136", "type": 'video/mp4; codecs="avc1.4d401f"', "size": "1280x720", "fps": 30, "bitrate": "1500000", "url": self.GV + "136"},
            {"itag": "140", "type": 'audio/mp4; codecs="mp4a.40.2"', "bitrate": "130000", "url": self.GV + "140"}]}
        self.head = {"X-Head-Seqnum": "99", "X-Head-Time-Millis": "495000"}      # the last piece starts at 495 s
        box = lambda kind, n: n.to_bytes(4, "big") + kind + bytes(n - 8)
        test = self

        class R:
            status, headers = 206, self.head
            def read(self, n=-1): return box(b"ftyp", 24) + box(b"moov", 608) + box(b"emsg", 100)

        def gv_open(url, rng=None, timeout=60):
            test.asked.append((url, rng))
            if "&sq=" not in url:
                raise TimeoutError("The read operation timed out")
            return R()
        workers._video_json, gv.gv_open = lambda vid: self.d, gv_open

    def test_dash_lists_the_pieces(self):
        mpd = self.hls.dash_mpd("ended000001")
        self.assertIn('mediaPresentationDuration="PT500.000S"', mpd)
        self.assertEqual(mpd.count("<SegmentTemplate "), 2)
        self.assertIn('&amp;sq=$Number$" startNumber="0" timescale="1000000" duration="5000000" presentationTimeOffset="0"/>', mpd)
        self.assertNotIn("SegmentBase", mpd)
        self.assertEqual(len(self.asked), 1)                      # one small question, nothing asked for whole
        self.hls.dash_mpd("ended000001")
        self.assertEqual(len(self.asked), 1)

    def test_only_the_last_hours_of_a_long_stream(self):
        self.d["lengthSeconds"] = 300                              # YouTube offers the last 300 of its 500 s
        mpd = self.hls.dash_mpd("ended000001")
        self.assertIn('startNumber="40" timescale="1000000" duration="5000000" presentationTimeOffset="200000000"/>', mpd)
        self.assertIn('mediaPresentationDuration="PT300.000S"', mpd)

    def test_hls_lists_the_pieces(self):
        text = self.hls.hls_media("ended000001", "136")
        self.assertIn('&sq=0",BYTERANGE="632@0"', text)
        self.assertEqual(text.count("#EXTINF:5.000,"), 100)
        self.assertTrue(text.rstrip().endswith("&sq=99\n#EXT-X-ENDLIST"))
        self.assertEqual(self.hls.hls_media("ended000001", "136"), text)
        self.assertTrue(callable(self.hls.hls_cache[("ended000001", "136")][1]))    # not megabytes of text
        self.assertIn("RESOLUTION=1280x720", self.hls.hls_master("ended000001"))

    def test_an_ordinary_video_stays_as_it_was(self):
        for f in self.d["adaptiveFormats"]:
            f.update(init="0-631", index="632-900")
        mpd = self.hls.dash_mpd("ended000001")                     # (YouTube has finished with it)
        self.assertEqual((mpd.count("SegmentBase indexRange"), "SegmentTemplate" in mpd, self.asked), (2, False, []))


class FeedConnections(unittest.TestCase):
    """the channels' feeds come over a kept connection, not one (and one DNS lookup) for each subscription"""

    def setUp(self):
        from unittest import mock
        test = self
        self.made, self.asked, self.answer = [], [], 200

        class Conn:
            def __init__(c, host, *a, **k):
                c.dead = False
                test.made.append(c)

            def request(c, method, path, headers=None):
                if c.dead:
                    raise ConnectionResetError("closed meanwhile")
                if test.answer is None:
                    raise OSError("no route")
                test.asked.append(path)

            def getresponse(c):
                return mock.Mock(status=test.answer, read=lambda: b"<feed/>", getheader=lambda k, d=None: d)

            def close(c):
                c.dead = True
        for p in (mock.patch.object(ts.http.client, "HTTPSConnection", Conn),
                  mock.patch.multiple(ts, _IMG_CONNS={}, _img_proxied=lambda h: False)):
            p.start()
            self.addCleanup(p.stop)

    def feed(self, i=0):
        return ts.get("https://www.youtube.com/feeds/videos.xml?channel_id=UC%022d" % i, 5)

    def test_one_connection_for_all_channels(self):
        for i in range(120):
            self.assertEqual(self.feed(i), b"<feed/>")
        self.assertEqual((len(self.made), len(self.asked)), (1, 120))
        self.assertEqual(self.asked[7], "/feeds/videos.xml?channel_id=UC%022d" % 7)

    def test_a_closed_channel_is_an_error_and_keeps_the_connection(self):
        self.answer = 404
        for _ in range(2):
            with self.assertRaises(urllib.error.HTTPError) as e:
                self.feed()
            self.assertEqual(e.exception.code, 404)
        self.assertEqual(len(self.made), 1)

    def test_connections_closed_meanwhile(self):
        with concurrent.futures.ThreadPoolExecutor(6) as ex:
            list(ex.map(self.feed, range(12)))
        n = len(self.made)
        for c in self.made:
            c.dead = True
        self.assertEqual(self.feed(), b"<feed/>")
        self.assertEqual(self.feed(), b"<feed/>")
        self.assertEqual(len(self.made), n + 1)

    def test_no_way_there_is_tried_once(self):
        self.answer = None
        self.assertRaises(OSError, self.feed)
        self.assertEqual(len(self.made), 1)


class WorkerConnections(unittest.TestCase):
    """the main server keeps its connections to the workers and uses them again"""

    def setUp(self):
        self.opened, self.close_after, self.wait, self.size = [], False, 0, 0
        test = self

        class H(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def setup(self):
                super().setup()
                test.opened.append(self.connection)

            def do_GET(self):
                time.sleep(test.wait)
                body = b"x" * test.size or json.dumps({"path": self.path, "key": self.headers.get("X-TH-Key")}).encode()
                self.send_response(404 if "/missing" in self.path else 200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                try:
                    self.wfile.write(body)
                except OSError:
                    pass
                if test.close_after:                # without saying so: as a worker that is started again
                    self.close_connection = True

            def log_message(self, *a):
                pass
        self.srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), H)
        self.srv.daemon_threads = True
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()
        self.base = "http://127.0.0.1:%d" % self.srv.server_address[1]
        self.key = "http", self.base[7:]

    def tearDown(self):
        for _, c in ts._wk_idle.pop(self.key, []):
            c.close()
        self.srv.shutdown()
        self.srv.server_close()

    def ask(self, path="/w1/api/p/health?a=1", timeout=5, **k):
        return ts._worker_ask(self.base + path, {"X-TH-Key": "k"}, timeout, **k)

    def test_one_connection_for_many_questions(self):
        for i in range(5):
            code, _, body = self.ask("/w%d/api/p/health?a=1" % i)
            self.assertEqual((code, json.loads(body)), (200, {"path": "/w%d/api/p/health?a=1" % i, "key": "k"}))
        self.assertEqual(self.ask("/missing")[0], 404)              # an error's answer too, and its connection stays
        self.ask()
        self.assertEqual(len(self.opened), 1)

    def test_a_connection_closed_meanwhile_is_replaced(self):
        self.close_after = True
        for _ in range(3):
            self.assertEqual(self.ask()[0], 200)
            time.sleep(0.05)
        self.assertEqual(len(self.opened), 3)

    def test_old_ones_are_not_used(self):
        self.ask()
        ts._wk_idle[self.key][0] = (time.time() - ts.WK_IDLE_S - 1, ts._wk_idle[self.key][0][1])
        self.ask()
        self.assertEqual(len(self.opened), 2)

    def test_no_answer_in_time(self):
        self.ask()
        self.wait = 0.6
        with self.assertRaises(TimeoutError):                       # not asked twice
            self.ask(timeout=0.2)
        self.assertEqual(len(self.opened), 1)
        self.assertFalse(ts._wk_idle.get(self.key))
        self.wait = 0
        self.assertEqual(self.ask()[0], 200)

    def test_cannot_be_reached(self):
        with socket.socket() as x:
            x.bind(("127.0.0.1", 0))
            port = x.getsockname()[1]
        with self.assertRaises(urllib.error.URLError):
            ts._worker_ask("http://127.0.0.1:%d/" % port, {}, 5)

    def test_an_answer_cut_at_the_limit_is_not_kept(self):
        self.size = 200000
        self.assertEqual(len(self.ask(limit=1000)[2]), 1000)
        self.assertFalse(ts._wk_idle.get(self.key))

    def test_many_at_once(self):
        with concurrent.futures.ThreadPoolExecutor(16) as ex:
            got = list(ex.map(lambda i: json.loads(self.ask("/n%d" % i)[2])["path"], range(200)))
        self.assertEqual(got, ["/n%d" % i for i in range(200)])     # nobody gets another one's answer
        self.assertLessEqual(len(ts._wk_idle[self.key]), ts.WK_KEEP)


class StreamWorkers(unittest.TestCase):
    """a public instance over several servers: the main one picks a worker by the viewer's country, passes the
    request for a video's formats on to it, and sends the apps' stream addresses over to it"""
    NAMES = ("WORKER_KEY", "WORKER_ID", "WORKER_URL", "WORKERS", "WORKER_ROUTES", "SELF_MAX_HEIGHT",
             "EGRESS_SOFT", "EGRESS_HARD", "vid_fetch", "LOCAL_WORKERS", "WORKERS_FILE", "ROUTES_SRC", "_workers_seen")

    def setUp(self):
        self.saved = {n: getattr(ts, n) for n in self.NAMES}
        self.geo = {k: ts._geo[k] for k in ("v4", "v6", "month")}
        self.eg = dict(ts.egress)
        self.up = dict(ts.worker_up)
        ts.WORKER_KEY = "k" * 32
        ts.worker_up.clear()
        ts.vid_cache.clear()
        # 8.0.0.0-8.255.255.255 US, 85.0.0.0-85.255.255.255 DE, 1.0.0.0-1.255.255.255 KR
        path = os.path.join(STATE, "geo-test.csv.gz")
        with gzip.open(path, "wt") as fh:
            fh.write("1.0.0.0,1.255.255.255,KR\n8.0.0.0,8.255.255.255,US\n85.0.0.0,85.255.255.255,DE\n"
                     "2a00:1450::,2a00:1450::ffff,DE\n")
        ts._geo.update(ts.geo_load(path), month="test")

    def tearDown(self):
        for n, v in self.saved.items():
            setattr(ts, n, v)
        ts._geo.update(self.geo)
        ts.egress.clear(); ts.egress.update(self.eg)
        ts.worker_up.clear(); ts.worker_up.update(self.up)
        ts.vid_cache.clear()

    def main(self, workers):
        ts.WORKER_ID = ""
        ts.WORKERS = workers
        ts.WORKER_ROUTES = ts._routes_parse("na=ca*,de*;eu=de*,ca*;as=self")
        ts.SELF_MAX_HEIGHT = 720

    def test_country_and_region(self):
        self.assertEqual(ts.country_of("8.8.8.8"), "US")
        self.assertEqual(ts.country_of("85.1.2.3"), "DE")
        self.assertEqual(ts.country_of("2a00:1450::5"), "DE")
        self.assertEqual(ts.country_of("9.9.9.9"), "US")         # past the last US range's end is someone else's in
        self.assertEqual(ts.country_of("0.1.2.3"), "")            # the real list; before the first range: nobody's
        self.assertEqual(ts.country_of("192.168.1.2"), "")
        self.assertEqual([ts.region_of_country(c) for c in ("US", "BR", "DE", "SA", "ZA", "KR", "AU", "")],
                         ["na", "na", "eu", "eu", "eu", "as", "as", "as"])

    def test_full_box_sends_new_viewers_on(self):
        self.main({"kb1": "https://b/w1", "kb2": "https://b/w2", "kr1": "https://r/w1", "de1": "https://d/w1"})
        ts.WORKER_ROUTES = ts._routes_parse("as=kb*,kr*,de*,self")
        ts.LOCAL_WORKERS = ("kr",)
        self.addCleanup(ts.worker_load.clear)
        self.addCleanup(ts._groups_full.clear)
        who = lambda: ts.worker_for("1.2.3.4")[:2]
        self.assertEqual(who(), "kb")                         # nothing known: room
        ts.worker_load.update(kb1=80, kb2=78, kr1=20)
        self.assertEqual(who(), "kr")
        ts.worker_load.update(kr1=90)
        self.assertEqual(who(), "de")                         # both near ones full: the distant one
        ts.worker_load.update(kb1=60, kb2=60)
        self.assertEqual(who(), "de")                         # not back at once
        ts.worker_load.update(kb1=40, kb2=40)
        self.assertEqual(who(), "kb")
        ts.worker_load.update(kb1=99, kb2=99, de1=99)
        self.assertEqual(who(), "kb")                         # all full: as before
        ts.worker_load.update(de1=5)
        ts.worker_up["de1"] = False
        self.assertEqual(who(), "kb")                         # the one with room is down: a full one, not nobody

    def test_viewer_picks_a_place(self):
        self.main({"kb1": "https://b/w1", "de1": "https://d/w1"})
        self.assertEqual(ts.stream_choices(), ["as", "eu"])           # the Americas' first is Europe's: no third choice
        ts.WORKER_ROUTES = ts._routes_parse("na=ca*,de*;eu=de*,kb*;as=kb*,de*,self")
        self.assertEqual(ts.stream_choices(), ["as", "eu"])
        self.assertEqual(ts.worker_for("1.2.3.4"), "kb1")
        self.assertEqual(ts.worker_for("1.2.3.4", "eu"), "de1")
        self.assertEqual(ts.worker_for("85.1.2.3", "as"), "kb1")
        self.assertEqual(ts.worker_for("1.2.3.4", "xx"), "kb1")       # anything else: as if nothing was picked
        ts.worker_up["de1"] = False
        self.assertEqual(ts.worker_for("1.2.3.4", "eu"), "kb1")       # down: the next, not nobody
        self.assertEqual(ts.health()["stream_servers"], ["as", "eu"])
        ts.WORKER_ROUTES = ts._routes_parse("na=de*;eu=de*;as=de*")
        self.assertEqual(ts.stream_choices(), [])                     # one place only: nothing to pick

    def test_loop_asks_every_worker(self):
        self.main({"kb1": "https://b/w1", "kb2": "https://b/w2", "de1": "https://d/w1"})
        saved = ts._worker_ping, ts.geo_refresh, ts.time.sleep
        asked = []

        class Done(Exception):
            pass

        def stop(s):
            raise Done
        try:
            ts._worker_ping, ts.geo_refresh, ts.time.sleep = asked.append, lambda: None, stop
            with self.assertRaises(Done):
                ts.workers_loop()
        finally:
            ts._worker_ping, ts.geo_refresh, ts.time.sleep = saved
        self.assertEqual(sorted(asked), ["de1", "kb1", "kb2"])

    def test_cpu_load(self):
        self.addCleanup(ts._cpu_last.update, dict(ts._cpu_last))
        ts._cpu_last.update(t=0.0, busy=0, all=0, pct=None)
        self.assertIsNone(ts.cpu_load("cpu  100 0 100 800 0 0 0 0 0 0"))
        self.assertEqual(ts.cpu_load("cpu  160 0 110 830 0 0 0 0 0 0"), 70)

    def test_routes_in_the_list_file(self):
        self.main({})
        ts.WORKERS_FILE = os.path.join(STATE, "workers-routes.txt")
        self.addCleanup(setattr, ts, "_file_routes", "")
        with open(ts.WORKERS_FILE, "w") as fh:
            fh.write("routes as=kb*,de*,self   # Asia\nkb1=https://b/w1\nde1=https://d/w1\n")
        ts._workers_seen = None
        ts.workers_reload()
        self.assertEqual(sorted(ts.WORKERS), ["de1", "kb1"])
        self.assertEqual(ts.WORKER_ROUTES, {"as": [["kb1"], ["de1"], ["self"]]})

    def test_worker_list_file_is_read_again_when_it_changes(self):
        self.main({"kr1": "https://m.example/w1"})
        path = os.path.join(STATE, "workers-test.txt")
        ts.WORKERS_FILE, ts.ROUTES_SRC, ts._workers_seen = path, "as=kb*,kr*,self", None
        with open(path, "w") as fh:
            fh.write("# this box\nkr1=https://m.example/w1, kr2=https://m.example/w2\nkb1=https://kb.example/w1\n")
        ts.workers_reload()
        self.assertEqual(sorted(ts.WORKERS), ["kb1", "kr1", "kr2"])
        self.assertEqual(ts.WORKER_ROUTES["as"], [["kb1"], ["kr1", "kr2"], ["self"]])
        ts.worker_up["kr2"] = False
        with open(path, "w") as fh:
            fh.write("kr1=https://m.example/w1\n")
        os.utime(path, (1, 1))
        ts.workers_reload()
        self.assertEqual(ts.WORKERS, {"kr1": "https://m.example/w1"})
        self.assertEqual(ts.WORKER_ROUTES["as"], [["kr1"], ["self"]])
        self.assertNotIn("kr2", ts.worker_up)
        os.remove(path)
        ts._workers_seen = None
        ts.workers_reload()                       # gone: the list stays as it was
        self.assertEqual(ts.WORKERS, {"kr1": "https://m.example/w1"})

    def test_routes_leave_out_unknown_workers(self):
        self.main({"ca": "https://ca.example"})
        self.assertEqual(ts._routes_parse("na=ca,de;eu=de,ca;as=self;xx=ca"), {"na": [["ca"]], "eu": [["ca"]], "as": [["self"]]})
        self.assertEqual(ts._workers_parse("ca=https://ca.example/, de=ftp://x, self=https://s, =https://y, ca2=https://ca.example/w2/"),
                         {"ca": "https://ca.example", "ca2": "https://ca.example/w2"})

    def test_several_workers_on_one_box_share_its_viewers(self):
        self.main({"ca1": "https://ca.example/w1", "ca2": "https://ca.example/w2", "ca3": "https://ca.example/w3",
                   "de1": "https://de.example/w1"})
        ts.WORKER_ROUTES = ts._routes_parse("na=ca*,de*;eu=de*,ca*;as=self")
        self.assertEqual(ts.WORKER_ROUTES["na"], [["ca1", "ca2", "ca3"], ["de1"]])
        got = {ts.worker_for("8.0.%d.%d" % (i, i * 7 % 250)) for i in range(60)}
        self.assertEqual(got, {"ca1", "ca2", "ca3"})                        # spread over the box
        self.assertEqual(ts.worker_for("8.1.2.3"), ts.worker_for("8.1.2.3"))   # and a viewer keeps one
        ts.worker_up.update(ca1=False, ca2=False, ca3=False)
        self.assertEqual(ts.worker_for("8.1.2.3"), "de1")

    def test_worker_by_region_and_health(self):
        self.main({"ca": "https://ca.example", "de": "https://de.example"})
        self.assertEqual(ts.worker_for("8.8.8.8"), "ca")
        self.assertEqual(ts.worker_for("85.1.1.1"), "de")
        self.assertEqual(ts.worker_for("1.2.3.4"), "self")
        self.assertEqual(ts.worker_for("10.0.0.1"), "self")      # unknown: this server
        ts.worker_up["ca"] = False
        self.assertEqual(ts.worker_for("8.8.8.8"), "de")
        ts.worker_up["de"] = False
        self.assertIsNone(ts.worker_for("8.8.8.8"))              # the Americas never fall back to this server

    def test_monthly_allowance(self):
        self.main({"ca": "https://ca.example", "de": "https://de.example"})
        ts.EGRESS_SOFT, ts.EGRESS_HARD = 100, 200
        month = time.strftime("%Y-%m", time.gmtime())
        ts.egress.update(month="2000-01", bytes=10**12, last=None)
        self.assertEqual(ts.egress_state(), "ok")                # an old month counts nothing
        ts.egress_tick(1000)
        self.assertEqual((ts.egress["month"], ts.egress["bytes"]), (month, 0))
        ts.egress_tick(1150)
        self.assertEqual(ts.egress_state(), "soft")
        self.assertEqual(ts.worker_for("1.2.3.4"), "ca")         # Asia over to a worker
        ts.worker_up.update(ca=False, de=False)
        self.assertEqual(ts.worker_for("1.2.3.4"), "self")       # none answering: here, until the hard line
        ts.egress_tick(40)                                       # the machine restarted: the counter began again
        self.assertEqual(ts.egress["bytes"], 190)
        ts.egress_tick(60)
        self.assertEqual(ts.egress_state(), "hard")
        self.assertIsNone(ts.worker_for("1.2.3.4"))

    def test_workers_on_this_box_count_as_this_server(self):
        self.main({"kr1": "https://m.example/w1", "kr2": "https://m.example/w2", "ca1": "https://ca.example"})
        ts.LOCAL_WORKERS = ("kr",)
        ts.WORKER_ROUTES = ts._routes_parse("na=ca*,kr*;eu=kr*;as=kr*,self")
        ts.EGRESS_SOFT, ts.EGRESS_HARD = 100, 200
        ts.egress.update(month=time.strftime("%Y-%m", time.gmtime()), bytes=0, last=None)
        self.assertIn(ts.worker_for("1.2.3.4"), ("kr1", "kr2"))   # Asia: this box's workers
        ts.egress["bytes"] = 150
        self.assertEqual(ts.worker_for("1.2.3.4"), "ca1")         # past the soft line: away from this box
        ts.worker_up["ca1"] = False
        self.assertIn(ts.worker_for("1.2.3.4"), ("kr1", "kr2"))   # nobody else: still here
        ts.egress["bytes"] = 250
        self.assertIsNone(ts.worker_for("1.2.3.4"))               # past the hard line: not from this box at all

    def test_a_worker_keeps_to_its_own_limit(self):
        class Req:
            path = "/api/v1/videos/abcdefghijk"
        ts.WORKER_ID, ts.WORKERS, ts.SELF_MAX_HEIGHT = "kr1", {}, 1080
        self.assertFalse(ts.worker_forward(Req(), Req.path))
        self.assertEqual(ts._req.cap, 1080)
        ts.SELF_MAX_HEIGHT = 0
        ts.worker_forward(Req(), Req.path)
        self.assertEqual(ts._req.cap, 0)

    def test_a_worker_past_its_month_is_left_out(self):
        from unittest import mock
        self.main({"kr1": "https://w.example/w1", "ca1": "https://ca.example"})
        ts.WORKER_ROUTES = ts._routes_parse("as=kr*,ca*")
        answer = {"worker": "kr1", "egress": "ok"}

        with mock.patch.object(ts, "_worker_ask", lambda *a, **k: (200, {}, json.dumps(answer).encode())):
            ts._worker_ping("kr1")
            self.assertTrue(ts.worker_up["kr1"])
            answer["egress"] = "hard"
            ts._worker_ping("kr1")
        self.assertFalse(ts.worker_up["kr1"])
        self.assertEqual(ts.worker_for("1.2.3.4"), "ca1")
        ts.WORKER_ID, ts.EGRESS_HARD = "kr1", 100                 # and a worker says where it stands
        ts.egress.update(month=time.strftime("%Y-%m", time.gmtime()), bytes=150, last=None)
        self.assertEqual(ts.health()["egress"], "hard")

    def test_sabr_signature(self):
        ts.WORKER_ID, ts.WORKER_URL = "ca", "https://ca.example"
        u = ts.worker_mark("/companion/sabr?v=abcdefghijk&itag=299", True)
        self.assertTrue(u.startswith("https://ca.example/companion/sabr?v=abcdefghijk&itag=299&thw=ca&tht="))
        self.assertTrue(ts.sabr_sig_ok(u))
        self.assertFalse(ts.sabr_sig_ok(u.replace("itag=299", "itag=137")))
        self.assertFalse(ts.sabr_sig_ok("/companion/sabr?v=abcdefghijk&itag=299"))
        exp = int(time.time()) - 5
        old = "/companion/sabr?v=abcdefghijk&itag=299&tht=%d.%s" % (exp, ts._sabr_sig("abcdefghijk", "299", exp))
        self.assertFalse(ts.sabr_sig_ok(old))
        ts.WORKER_KEY = "other" * 8
        self.assertFalse(ts.sabr_sig_ok(u))

    def test_worker_marks_its_streams(self):
        ts.WORKER_ID, ts.WORKER_URL = "ca", "https://ca.example"
        gv = "https://rr1---sn-x.googlevideo.com/videoplayback?expire=1&itag=137"
        self.assertEqual(ts.worker_mark(gv, False), gv + "&thw=ca")
        self.assertEqual(ts._companion_url(gv),
                         "https://ca.example/companion/videoplayback?expire=1&itag=137&host=rr1---sn-x.googlevideo.com&thw=ca")
        body = ts.worker_json(json.dumps({"adaptiveFormats": [{"url": gv}], "formatStreams": [{"url": "/companion/sabr?v=abcdefghijk&itag=18"}]}).encode())
        d = json.loads(body)
        self.assertEqual(d["adaptiveFormats"][0]["url"], gv + "&thw=ca")
        self.assertTrue(d["formatStreams"][0]["url"].startswith("/companion/sabr?v=abcdefghijk&itag=18&thw=ca&tht="))
        # what goes to YouTube has neither
        self.assertEqual(ts.gv_url("/companion/videoplayback?expire=1&itag=137&host=rr1---sn-x.googlevideo.com&thw=ca&tht=1.x"),
                         "https://rr1---sn-x.googlevideo.com/videoplayback?expire=1&itag=137")

    def test_cap(self):
        d = {"adaptiveFormats": [{"type": "video/mp4", "size": "1920x1080"}, {"type": "video/mp4", "size": "1280x720"},
                                 {"type": "audio/mp4"}],
             "formatStreams": [{"type": "video/mp4", "qualityLabel": "360p"}]}
        got = ts.cap_formats(d, 720)
        self.assertEqual([f.get("size") for f in got["adaptiveFormats"]], ["1280x720", None])
        self.assertEqual(len(got["formatStreams"]), 1)
        self.assertEqual(len(d["adaptiveFormats"]), 3)            # the cached answer stays whole
        self.assertIs(ts.cap_formats(d, 0), d)

    def serve(self):
        import http.client
        srv = ts.Server(("127.0.0.1", 0), ts.H)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        self.addCleanup(lambda: (srv.shutdown(), srv.server_close(), t.join(5)))

        def get(path, ip="", headers=None):
            c = http.client.HTTPConnection("127.0.0.1", srv.server_port, timeout=10)
            h = dict(headers or {})
            if ip:
                h["X-Forwarded-For"] = ip
            c.request("GET", path, headers=h)
            r = c.getresponse()
            b = r.read()
            c.close()
            return r.status, b, r
        return get

    def fake_worker(self, seen):
        import http.server

        class W(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                seen.append((self.path, self.headers.get("X-TH-Key")))
                b = json.dumps({"videoId": "abcdefghijk", "from": "worker"}).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(b)))
                self.end_headers()
                self.wfile.write(b)

            def log_message(self, *a):
                pass
        srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), W)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        self.addCleanup(lambda: (srv.shutdown(), srv.server_close(), t.join(5)))
        return "http://127.0.0.1:%d" % srv.server_port

    def failing_worker(self, code, body, ctype="application/json", asked=None, wait=0):
        import http.server

        class W(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                if asked is not None:
                    asked.append(self.path)
                time.sleep(wait)
                self.send_response(code)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *a):
                pass
        srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), W)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        self.addCleanup(lambda: (srv.shutdown(), srv.server_close(), t.join(5)))
        return "http://127.0.0.1:%d" % srv.server_port

    def test_a_video_that_fails_leaves_the_workers_up(self):
        asked = []
        w = self.failing_worker(502, b'{"error": "Couldn\'t make the stream list: no streams"}', asked=asked)
        self.main({"ca%d" % i: w for i in range(1, 7)})
        ts.WORKER_ROUTES = ts._routes_parse("na=ca*")
        get = self.serve()
        st, b, _ = get("/api/p/dash/abcdefghijk.mpd", ip="8.8.8.8")
        self.assertEqual((st, json.loads(b)["error"]), (502, "Couldn't make the stream list: no streams"))
        self.assertEqual(len(asked), 2)                           # one more try, not every worker there is
        self.assertFalse([k for k, up in ts.worker_up.items() if not up])

    def test_the_second_worker_gets_the_video(self):
        for code, body in ((502, b'{"error": "no streams"}'), (403, "{\"error\": \"Sign in to confirm you\u2019re not a bot\"}".encode())):
            seen = []
            self.main({"ca": self.failing_worker(code, body), "de": self.fake_worker(seen)})
            st, b, _ = self.serve()("/api/v1/videos/abcdefghijk", ip="8.8.8.8")
            self.assertEqual((st, json.loads(b)["from"], len(seen)), (200, "worker", 1))
            self.assertTrue(ts.worker_up.get("ca", True))
        # an ordinary refusal is the video's own: no second worker
        seen = []
        self.main({"ca": self.failing_worker(403, b'{"error": "This video is private"}'), "de": self.fake_worker(seen)})
        self.assertEqual((self.serve()("/api/v1/videos/abcdefghijk", ip="8.8.8.8")[0], seen), (403, []))

    def test_a_worker_that_is_gone_counts_as_down(self):
        # the web server in front of it answers, without the worker's {"error": ...}
        self.main({"ca": self.failing_worker(502, b"", "text/plain"), "de": self.fake_worker([])})
        self.assertEqual(self.serve()("/api/v1/videos/abcdefghijk", ip="8.8.8.8")[0], 200)
        self.assertFalse(ts.worker_up["ca"])

    def test_main_passes_formats_on_and_streams_over(self):
        seen = []
        self.main({"ca": self.fake_worker(seen), "de": "https://de.example"})
        ts.vid_fetch = lambda key: (200, json.dumps({"videoId": "abcdefghijk", "adaptiveFormats": [
            {"type": "video/mp4", "size": "1920x1080", "url": "https://r.googlevideo.com/videoplayback?a=1"},
            {"type": "video/mp4", "size": "854x480", "url": "https://r.googlevideo.com/videoplayback?a=2"}]}).encode())
        get = self.serve()
        st, b, _ = get("/api/v1/videos/abcdefghijk?hl=en", ip="8.8.8.8")
        self.assertEqual((st, json.loads(b)["from"]), (200, "worker"))
        self.assertEqual(seen, [("/api/v1/videos/abcdefghijk?hl=en", "k" * 32)])
        # Asia: from here, no higher than 720
        st, b, _ = get("/api/v1/videos/abcdefghijk", ip="1.2.3.4")
        self.assertEqual([f["size"] for f in json.loads(b)["adaptiveFormats"]], ["854x480"])
        # an app's address for the worker's stream: over to it
        st, _, r = get("/companion/videoplayback?a=1&host=r.googlevideo.com&thw=ca", ip="8.8.8.8")
        self.assertEqual(st, 307)
        self.assertEqual(r.getheader("Location"), ts.WORKERS["ca"] + "/companion/videoplayback?a=1&host=r.googlevideo.com&thw=ca")
        self.assertEqual(get("/companion/videoplayback?a=1&host=r.googlevideo.com&thw=zz")[0], 404)
        # a worker that doesn't answer: the next one in the route
        ts.WORKERS["ca"] = "http://127.0.0.1:9"
        st, b, _ = get("/api/v1/videos/abcdefghijk", ip="8.8.8.8")
        self.assertFalse(ts.worker_up["ca"])
        ts.worker_up["de"] = False
        self.assertEqual(get("/api/v1/videos/abcdefghijk", ip="8.8.8.8")[0], 503)

    def test_worker_answers_only_streams_and_the_main_server(self):
        ts.WORKER_ID, ts.WORKER_URL, ts.WORKERS = "ca", "https://ca.example", {}
        ts.vid_fetch = lambda key: (200, json.dumps({"videoId": "abcdefghijk", "adaptiveFormats": [
            {"type": "video/mp4", "size": "1920x1080", "url": "https://r.googlevideo.com/videoplayback?a=1"}]}).encode())
        get = self.serve()
        self.assertEqual(get("/api/v1/videos/abcdefghijk")[0], 404)                       # no key
        self.assertEqual(get("/api/v1/videos/abcdefghijk", headers={"X-TH-Key": "nope"})[0], 404)
        self.assertEqual(get("/api/v1/search?q=x", headers={"X-TH-Key": "k" * 32})[0], 404)   # only formats
        self.assertEqual(get("/")[0], 404)
        st, b, _ = get("/api/v1/videos/abcdefghijk", headers={"X-TH-Key": "k" * 32})
        self.assertEqual(json.loads(b)["adaptiveFormats"][0]["url"], "https://r.googlevideo.com/videoplayback?a=1&thw=ca")
        st, b, _ = get("/api/p/health")
        self.assertEqual(json.loads(b)["worker"], "ca")
        self.assertEqual(get("/companion/sabr?v=abcdefghijk&itag=299")[0], 403)          # unsigned
        st, _, r = get("/companion/videoplayback?a=1")                                    # no host: refused, CORS once
        self.assertEqual(st, 400)
        self.assertEqual(len(r.headers.get_all("Access-Control-Allow-Origin")), 1)

    def test_hard_line_stops_this_servers_streams(self):
        self.main({})
        ts.EGRESS_HARD = 100
        ts.egress.update(month=time.strftime("%Y-%m", time.gmtime()), bytes=500, last=None)
        get = self.serve()
        self.assertEqual(get("/companion/videoplayback?a=1&host=r.googlevideo.com")[0], 503)
        self.assertEqual(get("/api/v1/videos/abcdefghijk", ip="1.2.3.4")[0], 503)


class RefusedAddress(unittest.TestCase):
    """YouTube answering 403 to every client is about the address: a new one, then the video again"""

    def setUp(self):
        self.saved = ts.it_call, ts.warp_rotate, ts.eng_reroll, ts.WARP_ROTATE, ts.YT_WAY
        self.rotated, self.rerolled = [], []
        ts.warp_rotate = lambda why, t, gap=0: (self.rotated.append(why), True)[1]
        ts.eng_reroll = lambda: (self.rerolled.append(1), True)[1]
        ts.WARP_ROTATE, ts.YT_WAY = True, True

    def tearDown(self):
        ts.it_call, ts.warp_rotate, ts.eng_reroll, ts.WARP_ROTATE, ts.YT_WAY = self.saved

    def answer(self, *a, **k):
        if not self.rotated:
            raise ts.EngError("YouTube answered 403", 502, refused=True)
        return {"playabilityStatus": {"status": "OK"}, "streamingData": {"adaptiveFormats": [{"url": "https://x/"}]}}

    def test_every_client_refused_gets_a_new_address(self):
        ts.it_call = self.answer
        d, client = ts._eng_player("dQw4w9WgXcQ", 3)
        self.assertTrue(client)
        self.assertEqual((self.rotated, self.rerolled), (["player refused"], []))

    def test_other_errors_keep_the_address(self):
        def fail(*a, **k):
            raise ts.EngError("YouTube is busy", 502)
        ts.it_call = fail
        self.assertIsNone(ts._eng_player("dQw4w9WgXcQ", 3)[1])
        self.assertEqual(self.rotated, [])

    def test_a_box_worker_is_ready_only_when_videos_come(self):
        import io
        from tubehaus.core import warp
        from tubehaus.youtube import video
        way = os.path.join(STATE, "tunnel-settle")
        open(way, "w").close()
        turns, slept, ready, works = [], [], [], [2]
        left = [6, 0, 3, 3]                                 # how many new addresses it could have; it takes one each time

        def rotate(why, started, gap=0):
            if not left[len(slept)]:
                return False
            left[len(slept)] -= 1
            turns.append(why)
            return True

        def opened(url, headers, timeout):
            ready.append(warp.settled["ok"])
            if len(turns) < works[0]:                       # the player answers, the video servers don't
                raise urllib.error.HTTPError(url, 403, "Forbidden", {}, None)
            return io.BytesIO(b"video")
        answer = {"playabilityStatus": {"status": "OK"}, "streamingData": {"adaptiveFormats": [{"url": "https://x/"}]}}
        with mock.patch.multiple(video, YT_FROM=way, YT_WAY=True, WARP_ROTATE=True, warp_rotate=rotate, yt_open=opened,
                                 it_call=lambda *a, **k: answer, _doubt={"at": 0.0, "lk": threading.Lock()}), \
                mock.patch.object(warp, "YT_FROM", way), mock.patch.dict(warp.settled, ok=False), \
                mock.patch.object(video.time, "sleep", slept.append):
            self.assertTrue(warp.warp_missing())
            video.warp_settle()
            self.assertFalse(warp.warp_missing())
            self.assertEqual((left, set(ready), len(slept)), ([5, 0, 2, 3], {False}, 3))
            self.assertTrue(all(0.7 * w <= s <= 1.5 * w for s, w in zip(slept, (60, 120, 240))), slept)
            seen = []
            with mock.patch.object(video, "warp_settle", lambda: seen.append(warp.settled["ok"])):
                video.warp_doubt()                          # it still works: nothing changes
                [t.join(5) for t in threading.enumerate() if t.name == "warp-doubt"]
                self.assertEqual((seen, warp.settled["ok"]), ([], True))
                works[0], video._doubt["at"] = 99, 0.0
                video.warp_doubt()
                [t.join(5) for t in threading.enumerate() if t.name == "warp-doubt"]
                self.assertEqual(seen, [False])

    def test_checked_at_the_start(self):
        ts.it_call = self.answer
        ts.warp_settle()
        self.assertEqual(self.rotated, ["refused at the start"])
        ts.warp_settle()
        self.assertEqual(len(self.rotated), 1)


class SabrLoginRequired(unittest.TestCase):
    """SABR /prepare answering with YouTube's bot wall rotates WARP once and retries fresh (#727)"""
    OK = {"playabilityStatus": {"status": "OK"},
          "streamingData": {"adaptiveFormats": [{"itag": 140, "url": "/companion/sabr?v=dQw4w9WgXcQ&itag=140"}]}}
    BOT = {"playabilityStatus": {"status": "LOGIN_REQUIRED", "reason": "Sign in to confirm you're not a bot"}}

    class _Resp(io.BytesIO):
        def __enter__(self):
            return self

        def __exit__(self, *a):
            self.close()

    def setUp(self):
        self.saved = ts.SABR, ts._sabr["ok"], ts.sabr_get, ts.warp_rotate, ts.warp_sorry
        ts.SABR = "only"
        ts._sabr["ok"] = True
        self.asked, self.rotated = [], []

    def tearDown(self):
        ts.SABR, ts._sabr["ok"], ts.sabr_get, ts.warp_rotate, ts.warp_sorry = self.saved

    def answers(self, *items):
        it = iter(items)

        def get(path, rng=None, timeout=60):
            self.asked.append(path)
            nxt = next(it)
            if isinstance(nxt, Exception):
                raise nxt
            return self._Resp(json.dumps(nxt).encode())
        ts.sabr_get = get

    def rotate(self, ok=True, exc=None):
        def rot(why, started, gap=None):
            self.rotated.append((why, started))
            if exc is not None:
                raise exc
            return ok
        ts.warp_rotate = rot

    def test_bot_wall_rotates_and_retries_fresh(self):
        self.answers(self.BOT, self.OK)
        self.rotate(ok=True)
        res = ts.eng_sabr("dQw4w9WgXcQ", "en", "US")
        self.assertEqual(res, self.OK)
        self.assertEqual([w for w, _ in self.rotated], ["SABR LOGIN_REQUIRED"])
        self.assertEqual(len(self.asked), 2)
        self.assertNotIn("fresh=1", self.asked[0])
        self.assertIn("fresh=1", self.asked[1])

    def test_login_required_without_reason_rotates_at_most_once(self):
        self.answers({"playabilityStatus": {"status": "LOGIN_REQUIRED"}}, self.BOT)
        self.rotate(ok=True)
        self.assertIsNone(ts.eng_sabr("dQw4w9WgXcQ"))
        self.assertEqual([w for w, _ in self.rotated], ["SABR LOGIN_REQUIRED"])
        self.assertEqual(len(self.asked), 2)

    def test_no_rotation_allowed_does_not_retry(self):
        self.answers(self.BOT)
        self.rotate(ok=False)
        self.assertIsNone(ts.eng_sabr("dQw4w9WgXcQ"))
        self.assertEqual([w for w, _ in self.rotated], ["SABR LOGIN_REQUIRED"])
        self.assertEqual(len(self.asked), 1)

    def test_rotation_failure_returns_none(self):
        import subprocess
        self.answers(self.BOT)
        self.rotate(exc=subprocess.TimeoutExpired(["warp-cli"], 30))
        self.assertIsNone(ts.eng_sabr("dQw4w9WgXcQ"))
        self.assertEqual([w for w, _ in self.rotated], ["SABR LOGIN_REQUIRED"])
        self.assertEqual(len(self.asked), 1)

    def test_non_bot_refusals_do_not_rotate(self):
        cases = [
            {"playabilityStatus": {"status": "LOGIN_REQUIRED", "reason": "Sign in to confirm your age"}},
            {"playabilityStatus": {"status": "ERROR", "reason": "Video unavailable"}},
            {"playabilityStatus": {"status": "UNPLAYABLE", "reason": "This video is not available"}},
            {"playabilityStatus": {"status": "OK"}, "streamingData": {}},
        ]
        for body in cases:
            self.asked.clear()
            self.rotated.clear()
            self.answers(body)
            self.rotate(ok=True)
            self.assertIsNone(ts.eng_sabr("dQw4w9WgXcQ"))
            self.assertEqual((len(self.asked), self.rotated), (1, []))

    def test_watch_page_sorry_502_retries_fresh_and_handles_rotate_error(self):
        err = urllib.error.HTTPError("http://127.0.0.1/prepare", 502, "Bad Gateway", None, io.BytesIO(b""))
        ts.warp_sorry = lambda: True
        self.answers(err, self.OK)
        self.rotate(ok=True)
        self.assertEqual(ts.eng_sabr("dQw4w9WgXcQ"), self.OK)
        self.assertEqual([w for w, _ in self.rotated], ["watch page sorry"])
        self.assertIn("fresh=1", self.asked[1])

        self.asked.clear()
        self.rotated.clear()
        self.answers(urllib.error.HTTPError("http://127.0.0.1/prepare", 502, "Bad Gateway", None, io.BytesIO(b"")))
        self.rotate(exc=OSError("warp-cli missing"))
        self.assertIsNone(ts.eng_sabr("dQw4w9WgXcQ"))
        self.assertEqual([w for w, _ in self.rotated], ["watch page sorry"])


class WorkerBox(unittest.TestCase):
    """server/box.py: all the stream workers of a machine in one program"""
    def test_compose(self):
        f = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "deploy", "box.py")
        spec = importlib.util.spec_from_file_location("box_compose", f)
        m = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(m)
        out = m.compose(12)
        self.assertIn('HT_BOX_WORKERS: "12"', out)
        self.assertNotIn("../server", out)
        self.assertIn("../server:/app/server:ro", m.compose(1, checkout=True))
        self.assertIn('HT_BOX_FROM: "21"', m.compose(2, first=21))
        self.assertEqual(re.findall(r"(?m)^  (\w+):", out), ["caddy", "box", "box"])       # one program (and its volume)

    def test_ports(self):
        f = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "server", "box.py")
        spec = importlib.util.spec_from_file_location("box", f)
        m = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(m)
        self.assertEqual([m.port_of(n) for n in (1, 9, 10, 31)], [3101, 3109, 31010, 31031])

    def test_the_helper_is_asked_for_and_asked_again(self):
        """a worker's thread of the shared helper: begun before each request, on the port it names; one that was just
        ending, or whose deno begins again, is asked once more, and not for ever"""
        calls, saved = [], (ts.SABR_BOX, ts.SABR_BOX_WAIT, ts.urllib.request.urlopen)
        down = {"n": 2}

        def urlopen(r, timeout=0):
            url = r if isinstance(r, str) else r.full_url
            calls.append(url.split("127.0.0.1:")[1])
            if down["n"] > 0 and len(calls) > 1:
                down["n"] -= 1
                raise urllib.error.URLError(ConnectionRefusedError())
            return io.BytesIO(b"%d" % (5000 + len(calls)) if "start" in url else b"ok")
        ts.SABR_BOX, ts.urllib.request.urlopen = "http://127.0.0.1:1/start?x=3", urlopen
        try:
            self.assertEqual(ts.sabr_get("/track?v=x").read(), b"ok")
            self.assertEqual(calls, ["1/start?x=3", "5001/track?v=x", "1/start?x=3", "1/start?x=3", "5004/track?v=x"])
            down["n"], ts.SABR_BOX_WAIT = 10**6, 0.5
            t0 = time.time()
            with self.assertRaises(OSError):
                ts.sabr_get("/track?v=x")
            self.assertLess(time.time() - t0, 3)
        finally:
            ts.SABR_BOX, ts.SABR_BOX_WAIT, ts.urllib.request.urlopen = saved

    def test_a_worker_without_its_way_out_says_so(self):
        """its tunnel is down: its health is a 503, so the main server sends nobody there"""
        from tubehaus.core import warp
        saved = warp.YT_FROM
        try:
            warp.YT_FROM = os.path.join(STATE, "no-such-tunnel")
            self.assertFalse(ts.health()["ok"])
            open(warp.YT_FROM, "w").close()
            self.assertTrue(ts.health()["ok"])
            warp.YT_FROM = ""
            self.assertTrue(ts.health()["ok"])
        finally:
            warp.YT_FROM = saved

    def test_everything_to_youtube_leaves_from_the_tunnel(self):
        """from the address in the file, a new one as soon as it changes; without it nothing goes out at all"""
        from tubehaus.core import base
        seen, saved = [], base.YT_FROM
        srv = socket.create_server(("127.0.0.1", 0))
        srv.settimeout(5)
        way = os.path.join(STATE, "tunnel")
        try:
            base.YT_FROM = way
            for a in ("127.0.0.5", "127.0.0.9") if platform.system() != "Darwin" else ("127.0.0.1",):
                with open(way, "w") as fh:
                    fh.write(a + "\n")
                self.assertEqual(base.ytdlp_way(), ["--source-address", a])
                base._connect_from(srv.getsockname(), 5).close()
                c, who = srv.accept()
                c.close()
                seen.append(who[0] == a)
            self.assertTrue(all(seen))
            self.assertIsInstance(base.yt_conn("www.youtube.com", 5), base._FromWay)
            with open(way, "w") as fh:
                fh.write("10.99.1.2")                      # the tunnel's address is gone from this machine
            with self.assertRaises(OSError):
                base._connect_from(srv.getsockname(), 5)
            os.remove(way)
            for go in (lambda: base._connect_from(srv.getsockname(), 5), lambda: base.yt_conn("www.youtube.com", 5).connect(), base.ytdlp_way):
                with self.assertRaises(OSError):
                    go()
            srv.settimeout(0.2)
            with self.assertRaises(OSError):
                srv.accept()                               # nothing came another way
        finally:
            base.YT_FROM = saved
            srv.close()

    def test_a_video_goes_from_the_helpers_files_to_the_player(self):
        """each byte once and in order, over the ends of the helper's files, also when a file is taken away under it, and
        when the helper ends in the middle and begins again on another port"""
        from tubehaus.streams import sabr_file
        data = os.urandom(3_000_000)
        d = os.path.join(STATE, "helper")
        os.makedirs(d, exist_ok=True)
        block, said = 1_000_000, []
        state = {"die": 2, "hide": True, "port": 0}

        def put(k):
            with open(os.path.join(d, "f.%d" % k), "wb") as fh:
                fh.write(data[k * block:(k + 1) * block])

        class Helper(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_GET(self):
                q = dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(self.path).query))
                said.append((self.path.split("?")[0], q))
                m = re.match(r"bytes=(\d+)-(\d*)", self.headers.get("Range") or "")
                start, end = int(m[1]) if m else 0, int(m[2]) if m and m[2] else len(data) - 1
                if self.path.startswith("/left"):
                    return self.answer(200, b"bye")
                if start >= len(data):
                    return self.answer(416, b"")
                at = int(q.get("at") or start)
                k = at // block
                if k == 2 and state["die"]:                 # the helper is gone, and gone again when asked once more
                    state["die"] -= 1
                    self.close_connection = True
                    return
                if k == 1 and state["hide"] and not q.get("lost"):
                    if os.path.exists(os.path.join(d, "f.1")):
                        os.remove(os.path.join(d, "f.1"))
                else:
                    put(k)
                n = min(end + 1, (k + 1) * block, at + 300_000) - at
                self.answer(200, json.dumps({"path": os.path.join(d, "f.%d" % k), "off": at - k * block, "n": n, "rq": 7, "start": start,
                                             "end": end, "length": len(data), "type": "video/mp4", "ranged": bool(m)}).encode())

            def answer(self, code, b):
                self.send_response(code)
                self.send_header("Content-Length", str(len(b)))
                self.end_headers()
                self.wfile.write(b)

            def log_message(self, *a):
                pass
        srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Helper)
        srv.daemon_threads = True
        threading.Thread(target=srv.serve_forever, daemon=True).start()

        def play(rng, read=None):
            a, b = socket.socketpair()
            f = sabr_file.SabrFile("v=x&itag=1", rng)
            got = []

            def reader():
                while True:
                    x = b.recv(65536)
                    if not x:
                        return
                    got.append(x)
                    if read and sum(map(len, got)) > read:
                        return b.close()
            t = threading.Thread(target=reader)
            t.start()
            try:
                f.send_to(a)
            finally:
                f.close()
                a.close()
                t.join(5)
                b.close()
            return b"".join(got)
        try:
            with mock.patch.object(sabr_file, "sabr_port", lambda: srv.server_port):
                self.assertTrue(play(None) == data)
                self.assertEqual(state["die"], 0)
                self.assertTrue(any(q.get("lost") for _, q in said))
                self.assertEqual(said[-1][0], "/left")
                state["hide"] = False
                self.assertTrue(play("bytes=999990-1000009") == data[999990:1000010])
                self.assertTrue(play("bytes=2999999-") == data[-1:])
                with self.assertRaises(urllib.error.HTTPError) as e:
                    play("bytes=3000000-")
                self.assertEqual(e.exception.code, 416)
                with self.assertRaises(OSError):                # the player leaves: no more is asked for, and the helper hears it
                    play(None, read=200_000)
                self.assertEqual(said[-1][0], "/left")
        finally:
            srv.shutdown()
            srv.server_close()

    def test_requests_are_counted(self):
        """a worker may only begin anew while nothing is being answered; health checks are nobody watching"""
        srv = ts.Server(("127.0.0.1", 0), ts.H)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        try:
            for path, seen in (("/api/p/health", False), ("/api/p/nothing", True)):
                c = http.client.HTTPConnection("127.0.0.1", srv.server_address[1], timeout=10)
                c.request("GET", path)
                c.getresponse().read()
                c.close()
                for _ in range(100):
                    if not srv.busy and bool(srv.last) == seen:
                        break
                    time.sleep(0.02)
                self.assertEqual((srv.busy, bool(srv.last)), (0, seen), path)
        finally:
            srv.shutdown()
            srv.server_close()


class MoreWorkers(unittest.TestCase):
    """deploy/more-workers.py: many workers on one box, two of them making the tokens"""

    def test_two_make_tokens_the_rest_borrow(self):
        import importlib.util
        f = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "deploy", "more-workers.py")
        spec = importlib.util.spec_from_file_location("more_workers", f)
        m = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(m)
        y = m.compose(30)
        self.assertEqual(y.count("HT_SABR_SHARE"), 2)
        self.assertEqual(y.count("HT_SABR_MINTER"), 28)
        self.assertEqual(y.count("HT_SABR_MINTER: http://w1:3034,http://w2:3034"), 14)
        self.assertIn("HT_WORKER_URL: https://${TUBEHAUS_WORKER_SITE}/w30\n", y)
        self.assertNotIn("../server", y)
        self.assertEqual(m.compose(30, True).count("../server"), 30)


class LiveCorsHeaders(unittest.TestCase):
    """Live endpoints emit a single Access-Control-Allow-Origin header."""

    def _serve(self):
        import http.client
        srv = ts.Server(("127.0.0.1", 0), ts.H)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        self.addCleanup(lambda: (srv.shutdown(), srv.server_close(), t.join(5)))

        def req(method, path):
            c = http.client.HTTPConnection("127.0.0.1", srv.server_port, timeout=10)
            c.request(method, path)
            r = c.getresponse()
            body = r.read()
            c.close()
            return r.status, body, r
        return req

    def test_live_responses_send_cors_once(self):
        class FakeResp:
            headers = {"Content-Type": "application/vnd.apple.mpegurl", "Cache-Control": "no-cache"}
            def read(self):
                return b"#EXTM3U\n"

        saved = ts.sabr_get, ts.LIVECC_ENGINES, ts.WORKER_ID
        ts.sabr_get = lambda *a, **k: FakeResp()
        ts.LIVECC_ENGINES = []
        ts.WORKER_ID = ""
        self.addCleanup(lambda: setattr(ts, "sabr_get", saved[0]) or setattr(ts, "LIVECC_ENGINES", saved[1]) or setattr(ts, "WORKER_ID", saved[2]))

        req = self._serve()

        st, _, r = req("GET", "/api/p/live/sabr/master.m3u8?v=abcdefghijk")
        self.assertEqual(st, 200)
        self.assertEqual(r.headers.get_all("Access-Control-Allow-Origin"), ["*"])

        st, _, r = req("GET", "/api/p/live/abcdefghijk/cc.json")
        self.assertEqual(st, 200)
        self.assertEqual(r.headers.get_all("Access-Control-Allow-Origin"), ["*"])

        st, _, r = req("OPTIONS", "/api/p/live/abcdefghijk.m3u8")
        self.assertEqual(st, 204)
        self.assertEqual(r.headers.get_all("Access-Control-Allow-Origin"), ["*"])

        st, _, r = req("GET", "/api/p/live/bad")
        self.assertEqual(st, 400)
        self.assertEqual(r.headers.get_all("Access-Control-Allow-Origin"), ["*"])

        st, _, r = req("HEAD", "/api/p/live/abcdefghijk.m3u8")
        self.assertEqual(st, 200)
        self.assertEqual(r.headers.get_all("Access-Control-Allow-Origin"), ["*"])


if __name__ == "__main__":
    unittest.main()
