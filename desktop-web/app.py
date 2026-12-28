"""TubeHaus for the desktop: the server and its web pages in one program, for this computer alone.

The window (window.cs, WebView2) starts this with a port and a key and shows the page. Nothing here is a copy: the
pages are web/, the server is server/, so what works on a server works here. Only this computer can reach it
(127.0.0.1), and only with the key the window was given: another program, or a page in a browser, gets a 403.

    python app.py <port> <key> <folder for the library>
"""
import hashlib
import hmac
import http.client
import io
import json
import mimetypes
import os
import re
import socket
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = HERE if os.path.isdir(os.path.join(HERE, "web")) else os.path.dirname(HERE)      # installed, or the repository
PORT, KEY, DATA = int(sys.argv[1]), sys.argv[2], sys.argv[3]
with socket.socket() as _s:                                 # the SABR helper's own port: a free one, not always 3033
    _s.bind(("127.0.0.1", 0))
    SABR_PORT = _s.getsockname()[1]
if os.environ.get("TUBEHAUS_SABR", "").isdigit():           # the window's program delivers SABR itself (app/src/deliver.rs)
    SABR_PORT = int(os.environ["TUBEHAUS_SABR"])
    os.environ["HT_SABR_READY"] = "1"
    os.environ["HT_LISTS_ELSEWHERE"] = "1"                  # and answers YouTube's lists (app/src/youtube)
os.makedirs(DATA, exist_ok=True)
os.environ.update({"HT_BIND": "127.0.0.1", "HT_PORT": str(PORT), "HT_STATE": DATA, "HT_PUBLIC_MODE": "0", "HT_ACCOUNTS": "0",
                   "HT_YT_PROXY": "", "HT_WARP_ROTATE": "0", "HT_TRUST_PROXY": "0", "HT_SABR_PORT": str(SABR_PORT)})
sys.path.insert(0, os.path.join(ROOT, "server"))

from tubehaus import app                                    # noqa: E402
from tubehaus.web.handler import H, Server                  # noqa: E402
from tubehaus.youtube import trending_cache, tv_client      # noqa: E402
from tubehaus.youtube.client import EngError                # noqa: E402

WINDOW = os.environ.get("TUBEHAUS_WINDOW", "")              # the port of the window's program: it knows videos (app/src/youtube)
eng_video = tv_client.eng_video


def window_video(vid, hl="", gl="", fast=False):
    """a video from the window's program, so YouTube is asked once for both. What it may not play (made for some of
    YouTube's own programs, or for adults) is looked up here, with the TV's and the embedded player"""
    q = urllib.parse.urlencode({"v": vid, "hl": hl, "region": gl, "fast": "1" if fast else ""})
    r = urllib.request.Request("http://127.0.0.1:%s/desk/video?%s" % (WINDOW, q), headers={"Cookie": "thkey=" + KEY})
    try:
        with urllib.request.urlopen(r, timeout=90) as a:
            d = json.load(a)
    except urllib.error.HTTPError as e:
        said = json.load(e)
        if said.get("shut"):
            return eng_video(vid, hl, gl, fast)
        raise EngError(said.get("error") or "This video is unavailable", e.code)
    with tv_client.eng_caps_lk:
        tv_client.eng_caps[vid] = (time.time(), d.pop("captionAddresses", []))
    return d


if WINDOW:
    tv_client.eng_video = trending_cache.eng_video = window_video

WEB = os.path.realpath(os.path.join(ROOT, "web"))
COOKIE = "thkey"
# the addresses that are pages of the web app (deploy/Caddyfile.docker's @page)
PAGE = re.compile(r"/(watch|results|shorts(/.*)?|(channel|c|user)/.*|@.*|playlist|feed/.*|settings|hashtag/.*)?")
# pictures: from YouTube itself, as every other app on this computer gets them (it is this computer that would fetch them
# here too). A browser opens only six connections to one address, and a page of thumbnails held them all while the
# video waited
PICTURE = re.compile(r"/vi(?:_webp)?/([\w-]{11})/(\w+)\.(jpg|webp)")
# what Home is made of. Right after a start these answer with what they said last time, and ask YouTube beside it, so
# Home is there at once instead of after several seconds
FIRST = re.compile(r"/api/(?:v1/trending|p/yt/(?:feed|home|shorts/next|hist))")
FIRST_S, FIRST_OLD = 25, 3 * 86400
KEPT = os.path.join(DATA, "first")
STARTED = time.time()
NOT_PAGE = re.compile(r"/feed/(channel|playlist|private|webhook).*")
mimetypes.add_type("text/javascript", ".js")
mimetypes.add_type("font/woff2", ".woff2")
mimetypes.add_type("application/manifest+json", ".webmanifest")


def kept(path):
    return os.path.join(KEPT, hashlib.sha256(path.encode()).hexdigest()[:24])


class Both(io.RawIOBase):
    """what is written goes to the page, and is kept as well"""
    def __init__(self, to):
        self.to, self.all = to, []

    def write(self, b):
        self.all.append(bytes(b))
        return self.to.write(b)

    def flush(self):
        self.to.flush()

    def writable(self):
        return True


def ask_again(path):
    c = http.client.HTTPConnection("127.0.0.1", PORT, timeout=60)
    try:
        c.request("GET", path, headers={"Cookie": f"{COOKIE}={KEY}", "X-Desk": "fresh"})
        c.getresponse().read()
    except OSError:
        pass
    finally:
        c.close()


class Desk(H):
    def first(self):
        """one of Home's parts: last time's answer when TubeHaus has just been opened; always kept for the next time"""
        f = kept(self.path)
        if time.time() - STARTED < FIRST_S and not self.headers.get("X-Desk"):
            try:
                if time.time() - os.path.getmtime(f) < FIRST_OLD:
                    with open(f, "rb") as h:
                        b = h.read()
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json; charset=utf-8")
                    self.send_header("Content-Length", str(len(b)))
                    self.end_headers()
                    self.wfile.write(b)
                    threading.Thread(target=ask_again, args=(self.path,), daemon=True).start()
                    return
            except OSError:
                pass
        real = self.wfile
        self.wfile = both = Both(real)
        try:
            super().do_GET()
        finally:
            self.wfile = real
        head, _, body = b"".join(both.all).partition(b"\r\n\r\n")
        if head.startswith(b"HTTP/1.1 200") and body[:1] in b"{[" and len(body) > 200:
            os.makedirs(KEPT, exist_ok=True)
            with open(f + ".new", "wb") as h:
                h.write(body)
            os.replace(f + ".new", f)

    def mine(self):
        """the window itself: it brings the key as a cookie, and asks for this computer by its number (another name
        that leads here, set up by a web site, is not it)"""
        if (self.headers.get("Host") or "") != "127.0.0.1:%d" % PORT:
            return False
        got = re.search(r"(?:^|;\s*)" + COOKIE + r"=([\w-]+)", self.headers.get("Cookie") or "")
        return bool(got and hmac.compare_digest(got[1], KEY))

    def refuse(self):
        self.close_connection = True
        self.send_response(403)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def to(self, where):
        self.send_response(302)
        self.send_header("Location", where)
        self.send_header("Cache-Control", "private, max-age=86400")
        self.send_header("Content-Length", "0")
        self.end_headers()

    def file(self, path, forever=False, folder=WEB):
        full = os.path.realpath(os.path.join(folder, path.lstrip("/")))
        if not full.startswith(folder + os.sep) or not os.path.isfile(full):
            self.send_response(404)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        with open(full, "rb") as f:
            b = f.read()
        if path == "/index.html":
            b = b.replace(b"<head>", b'<head>\n<script src="/desk/desk.js"></script>\n<link rel="stylesheet" href="/desk/desk.css">', 1)
        self.send_response(200)
        t = mimetypes.guess_type(full)[0] or "application/octet-stream"
        self.send_header("Content-Type", t + ("; charset=utf-8" if t.startswith("text/") else ""))
        self.send_header("Content-Length", str(len(b)))
        self.send_header("Cache-Control", "private, max-age=2592000" if forever else "no-cache")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "same-origin")
        self.end_headers()
        self.wfile.write(b)

    def do_GET(self):
        path, _, query = self.path.partition("?")
        if path == "/desk/open" and hmac.compare_digest(query, KEY) and self.headers.get("Host") == "127.0.0.1:%d" % PORT:
            self.send_response(302)                         # the window's first address: the key goes into its cookie
            self.send_header("Set-Cookie", f"{COOKIE}={KEY}; Path=/; HttpOnly; SameSite=Strict")
            self.send_header("Location", "/")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        if not self.mine():
            return self.refuse()
        if path.startswith("/y/"):
            return self.file(path, forever=path.startswith("/y/font/") or (path.startswith("/y/lib/") and "v=" in query))
        if path in ("/desk/desk.js", "/desk/desk.css"):
            return self.file(path[5:], folder=os.path.realpath(HERE))
        pic = PICTURE.fullmatch(path)
        if pic and pic[2] not in ("maxres", "maxresdefault"):     # (the biggest isn't there for every video: the server tries others)
            return self.to(f"https://i.ytimg.com{path}")
        if PAGE.fullmatch(path) and not NOT_PAGE.fullmatch(path) and "text/html" in (self.headers.get("Accept") or ""):
            return self.file("/index.html")
        if FIRST.fullmatch(path):
            return self.first()
        return super().do_GET()

    def do_POST(self):
        return super().do_POST() if self.mine() else self.refuse()

    def do_HEAD(self):
        return super().do_HEAD() if self.mine() else self.refuse()


def old_app():
    """the folder of the TubeHaus app this one follows"""
    home = os.path.expanduser("~")
    return os.path.join(os.environ.get("APPDATA") or (os.path.join(home, "Library", "Application Support") if sys.platform == "darwin"
                        else os.environ.get("XDG_CONFIG_HOME") or os.path.join(home, ".config")), "TubeHaus")


def bring_over(folder=None):
    """the first start: the subscriptions, history, playlists and likes of the app until now are copied in. Its files
    are only read, so it goes on as it was; asked once, whatever comes of it"""
    done = os.path.join(DATA, "brought-over")
    if os.path.exists(done):
        return None
    from tubehaus.library.import_export import ytlib_import
    said = "nothing there"
    try:
        with open(os.path.join(folder or old_app(), "library.json"), encoding="utf-8") as f:
            lib = json.load(f)
        # added to what is here: nothing of either is lost
        code, d = ytlib_import({"name": "library.json", "text": json.dumps({"format": "tubehaus-backup", "version": 1, **lib})})
        said = json.dumps(d) if code == 200 else d.get("error", "")
    except (OSError, ValueError, KeyError, TypeError) as e:
        said = repr(e)[:200]
    with open(done, "w", encoding="utf-8") as f:
        f.write(said)
    print("[desk] library of the app until now:", said, flush=True)
    return said


def gone_with_window():
    """the window holds the other end of stdin: when it closes, or crashes, this ends too"""
    try:
        while sys.stdin.buffer.read(1):
            pass
    finally:
        os._exit(0)


if __name__ == "__main__":
    if "--stay" not in sys.argv:
        threading.Thread(target=gone_with_window, daemon=True).start()
    app.H, app.Server = Desk, Server
    bring_over()
    app.main()
