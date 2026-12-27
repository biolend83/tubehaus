"""TubeHaus for the desktop: the server and its web pages in one program, for this computer alone.

The window (window.cs, WebView2) starts this with a port and a key and shows the page. Nothing here is a copy: the
pages are web/, the server is server/, so what works on a server works here. Only this computer can reach it
(127.0.0.1), and only with the key the window was given: another program, or a page in a browser, gets a 403.

    python app.py <port> <key> <folder for the library>
"""
import hmac
import mimetypes
import os
import re
import socket
import sys
import threading

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = HERE if os.path.isdir(os.path.join(HERE, "web")) else os.path.dirname(HERE)      # installed, or the repository
PORT, KEY, DATA = int(sys.argv[1]), sys.argv[2], sys.argv[3]
with socket.socket() as _s:                                 # the SABR helper's own port: a free one, not always 3033
    _s.bind(("127.0.0.1", 0))
    SABR_PORT = _s.getsockname()[1]
os.makedirs(DATA, exist_ok=True)
os.environ.update({"HT_BIND": "127.0.0.1", "HT_PORT": str(PORT), "HT_STATE": DATA, "HT_PUBLIC_MODE": "0", "HT_ACCOUNTS": "0",
                   "HT_YT_PROXY": "", "HT_WARP_ROTATE": "0", "HT_TRUST_PROXY": "0", "HT_SABR_PORT": str(SABR_PORT)})
sys.path.insert(0, os.path.join(ROOT, "server"))

from tubehaus import app                                    # noqa: E402
from tubehaus.web.handler import H, Server                  # noqa: E402

WEB = os.path.realpath(os.path.join(ROOT, "web"))
COOKIE = "thkey"
# the addresses that are pages of the web app (deploy/Caddyfile.docker's @page)
PAGE = re.compile(r"/(watch|results|shorts(/.*)?|(channel|c|user)/.*|@.*|playlist|feed/.*|settings|hashtag/.*)?")
# pictures: from YouTube itself, as every other app on this computer gets them (it is this computer that would fetch them
# here too). A browser opens only six connections to one address, and a page of thumbnails held them all while the
# video waited
PICTURE = re.compile(r"/vi(?:_webp)?/([\w-]{11})/(\w+)\.(jpg|webp)")
NOT_PAGE = re.compile(r"/feed/(channel|playlist|private|webhook).*")
mimetypes.add_type("text/javascript", ".js")
mimetypes.add_type("font/woff2", ".woff2")
mimetypes.add_type("application/manifest+json", ".webmanifest")


class Desk(H):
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
        return super().do_GET()

    def do_POST(self):
        return super().do_POST() if self.mine() else self.refuse()

    def do_HEAD(self):
        return super().do_HEAD() if self.mine() else self.refuse()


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
    app.main()
