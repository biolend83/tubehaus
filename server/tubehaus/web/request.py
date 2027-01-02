"""Reading a request and sending an answer: what every address uses."""
import json
import os
import re
import time
import urllib.parse

from ..core.base import PUBLIC, PUBLIC_PROXIES
from ..core.logs_caches import log
from ..core.images import _IMG_TYPES
from ..accounts.accounts import COOKIE
from ..core.limits import _private_peer, personal
from ..core.workers import WORKER_ID

NEXT = object()     # a group of addresses says with this: not one of mine, try the next group


class Request:
    """Reading a request and sending an answer: what every address uses."""

    def parse_request(self):
        ok = super().parse_request()
        if ok:
            self._busy = True
            with self.server.busy_lk:
                self.server.busy += 1
        return ok

    def handle_one_request(self):
        self._busy = False
        try:
            return self._one_request()
        finally:
            if self._busy:
                with self.server.busy_lk:
                    self.server.busy -= 1
                    if not self.path.split("?")[0].endswith("/api/p/health"):
                        self.server.last = time.time()

    def _one_request(self):
        # Handler exceptions used to escape into a socketserver traceback nobody reads.
        t0 = time.time()
        try:
            return super().handle_one_request()
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True
        except Exception as ex:
            self.close_connection = True
            log("http", "%s %s unhandled %s: %s" % (getattr(self, "command", "?"),
                str(getattr(self, "path", "?"))[:60], type(ex).__name__, str(ex)[:120]), t0, every=0)

    def send_file_range(self, path, ctype):
        """a file on disk, with Range (the player seeks in it)"""
        size = os.path.getsize(path)
        start, end = 0, size - 1
        m = re.fullmatch(r"bytes=(\d*)-(\d*)", (self.headers.get("Range") or "").strip())
        partial = bool(m and (m.group(1) or m.group(2)))
        if partial:
            if m.group(1):
                start = int(m.group(1))
                end = min(int(m.group(2)), size - 1) if m.group(2) else size - 1
            else:
                start = max(0, size - int(m.group(2)))
            if start > end or start >= size:
                self.send_response(416)
                self.send_header("Content-Range", f"bytes */{size}")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
        self.send_response(206 if partial else 200)
        self.send_header("Content-Type", ctype)
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Cache-Control", "private, max-age=3600")
        if partial:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.send_header("Content-Length", str(end - start + 1))
        self.end_headers()
        if self.command == "HEAD":
            return
        try:
            with open(path, "rb") as f:
                f.seek(start)
                left = end - start + 1
                while left > 0:
                    chunk = f.read(min(1 << 20, left))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    left -= len(chunk)
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True

    def send_page(self, page):
        b = page.encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'")
        self.send_header("X-Frame-Options", "DENY")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def send(self, code, obj, also=()):
        b = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        for c in also:                         # more cookies (signin_codes)
            self.send_header("Set-Cookie", c)
        if not personal(self.path):
            self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def do_OPTIONS(self):
        self.send_response(204)
        if personal(self.path):                # no permission for other web sites: the browser stops there
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type, Range")
        self.send_header("Access-Control-Max-Age", "86400")
        self.send_header("Content-Length", "0")
        self.end_headers()

    def qs(self):
        return {k: v[0] for k, v in urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query).items()}

    def client_ip(self):
        # a proxy adds the address it saw to the end of X-Forwarded-For; what comes before that is
        # whatever the visitor wrote, so it's read from the end, and only from a proxy we can trust
        peer = self.client_address[0]
        hops = [h.strip() for h in (self.headers.get("X-Forwarded-For") or "").split(",") if h.strip()]
        if not hops or not _private_peer(peer):
            return peer
        skip = PUBLIC_PROXIES
        for h in reversed(hops):
            if _private_peer(h):           # another proxy of ours (or a visitor on the home network)
                continue
            if skip:
                skip -= 1
                continue
            return h
        return hops[0]                     # all private: someone at home, as the first proxy saw them

    def secure(self):
        """ " Secure" unless the page was opened over plain http (http://<server>:8080 at home, as the app
        stores set it up): browsers throw a Secure cookie from an http page away, and signing in just reloads"""
        proto = (self.headers.get("X-Forwarded-Proto") or "").split(",")[0].strip().lower()
        return not (proto == "http" or (not proto and PUBLIC.startswith("http://")))

    def send_cookie(self, code, obj, value, max_age, also=()):
        # session tokens are user.expiry.generation.hex-signature, with the locked key of a locked library (vault)
        # before the signature; anything else is never sent
        if not (isinstance(value, str) and re.fullmatch(r"[a-z0-9_]{3,24}\.\d+\.\d+\.([\w-]{96}\.)?[0-9a-f]{64}", value, re.A)):
            value = ""
        value = "".join(c for c in value if c in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_.-")
        flags = "HttpOnly; Secure; SameSite=Lax" if self.secure() else "HttpOnly; SameSite=Lax"
        b = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Set-Cookie", f"{COOKIE}={value}; Path=/; Max-Age={int(max_age)}; {flags}")
        for c in also:
            self.send_header("Set-Cookie", c)
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def picture(self, code, ctype, body):
        ctype = _IMG_TYPES.get((ctype or "").split(";")[0].strip().lower(), "application/octet-stream")   # a known picture type, never YouTube's header text
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Cache-Control", "public, max-age=86400" if code == 200 else "public, max-age=300")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def end_headers(self):
        has_acao = b"access-control-allow-origin" in b"".join(getattr(self, "_headers_buffer", [])).lower()
        if WORKER_ID and self.path.startswith("/companion/") and not has_acao:
            # streams for the main server's pages (once: a second copy of the header and the browser refuses it)
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Access-Control-Expose-Headers", "Content-Length, Content-Range")
            has_acao = True
        if "/live/" in self.path and not has_acao:
            self.send_header("Access-Control-Allow-Origin", "*")
        super().end_headers()

    def do_HEAD(self):
        # Shaka guesses the manifest type from a HEAD's Content-Type
        p = self.path.split("?")[0]
        if self.basic_guard(p.rstrip("/")):
            return
        self.send_response(200)
        self.send_header("Connection", "close")   # nothing to frame a HEAD reply with
        if "/live/" in p:
            self.send_header("Content-Type", "video/mp2t" if "/live/s/" in p or "/live/q/" in p else "application/vnd.apple.mpegurl")
        self.end_headers()

    def log_message(self, *a):
        pass
