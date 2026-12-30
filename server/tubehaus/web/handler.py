"""Every request arrives here, and goes to the group of addresses it belongs to."""
import hmac
import json
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from ..core import base
from ..core.base import ADMIN_TOKEN, MAX_BODY, MAX_CONN
from ..library.library import _req
from ..accounts.accounts import auth_lk
from ..core.limits import admin_fails, admin_stats, odd_path, public_blocked, stat
from ..core.workers import WORKER_ID, worker_gate
from .access import Access
from .account_routes import AccountRoutes
from .library_routes import LibraryRoutes
from .live_out import LiveOut
from .media_routes import MediaRoutes
from .request import NEXT, Request
from .stream_out import StreamOut


class H(Request, Access, AccountRoutes, LibraryRoutes, MediaRoutes, StreamOut, LiveOut, BaseHTTPRequestHandler):
    # Invidious re-dialled TCP for every companion call under HTTP/1.0; 1.1 keeps
    # the socket. Every reply below either sends a real Content-Length or sets
    # close_connection, so the framing stays honest. Bodies are unchanged.
    protocol_version = "HTTP/1.1"
    # a connection that says nothing for this long is dropped, so idle or deliberately slow
    # clients can't sit on the request slots (kept-alive sockets wait for their next request the same way)
    timeout = 30
    # head and body are two writes: with Nagle a small body on a kept-alive socket
    # waits ~40 ms for the client's delayed ACK
    disable_nagle_algorithm = True

    def do_GET(self):
        self.__dict__.pop("_basic", None)
        self.__dict__.pop("_held_off", None)
        _req.user = self.cookie_user() if base.ACCOUNTS else None
        _req.gen = self._gen if _req.user else None
        _req.key = self._key if _req.user else None
        p = self.path.split("?")[0].rstrip("/")
        if worker_gate(self, p):
            return
        if odd_path(p):
            return self.send(404, {"error": "not found"})
        if self.basic_guard(p):
            return
        if self.get_sign_in(p) is not NEXT:
            return
        # Caddy sends only the link readers of chat apps here for these two; a browser gets the app
        if p == "/watch" or p.startswith("/shorts/"):
            return self.link_preview(p)
        if self.cross_site(p) or self.needs_sign_in(p):
            return
        if self.get_account(p) is not NEXT:
            return
        if self.over_limit(p):
            return
        if p.endswith("/api/p/admin/stats"):
            # the key, not the account, opens it; after 10 wrong keys in 10 minutes nothing is checked
            if not (base.PUBLIC_MODE and ADMIN_TOKEN):
                return self.send(404, {"error": "not found"})
            ip, now = self.client_ip(), time.time()
            with auth_lk:
                fails = admin_fails[ip] = [t for t in admin_fails.get(ip, []) if now - t < 600]
            if len(fails) >= 10:
                return self.send(429, {"error": "Too many wrong keys. Please wait a few minutes"})
            if not hmac.compare_digest(self.headers.get("X-Admin-Token", "").encode(), ADMIN_TOKEN.encode()):
                with auth_lk:
                    admin_fails.setdefault(ip, []).append(now)
                return self.send(403, {"error": "Wrong key"})
            return self.send(200, admin_stats())
        # (a /latest_version without a title is the music player's audio, a redirect to the stream: open)
        if public_blocked("GET", p) and not (p == "/latest_version" and not self.qs().get("title")):
            return self.send(403, {"error": "Not available on public instances"})
        if self.get_library(p) is not NEXT:
            return
        if self.get_media(p) is not NEXT:
            return
        self.send(404, {"error": "not found"})

    def do_POST(self):
        self.__dict__.pop("_basic", None)
        self.__dict__.pop("_held_off", None)
        _req.user = self.cookie_user() if base.ACCOUNTS else None
        _req.key = self._key if _req.user else None
        _req.gen = self._gen if _req.user else None    # what an Allow checks again once the body is in (signin_codes)
        p = self.path.split("?")[0].rstrip("/")
        if WORKER_ID:                              # a worker takes nothing sent to it
            self.close_connection = True
            return self.send(404, {"error": "not found"})
        if odd_path(p):
            self.close_connection = True
            return self.send(404, {"error": "not found"})
        if self.basic_guard(p):
            return
        try:
            n = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            n = -1
        if n < 0 or n > MAX_BODY:        # never wait for, or keep, more than that in memory
            self.close_connection = True
            return self.send(413, {"error": "That is too much to send at once"})
        if self.cross_site(p) or self.needs_sign_in(p):
            self.close_connection = True
            return
        body_bytes = self.rfile.read(n)
        try:
            body = json.loads(body_bytes or b"{}")
        except Exception:
            body = {}
        body = body if isinstance(body, dict) else {}
        if self.post_account(p, body, body_bytes) is not NEXT:
            return
        if self.over_limit(p):
            return
        if p.endswith("/api/p/stat/play"):           # the player started a video (public instances count it)
            stat("plays")
            return self.send(200, {"ok": True})
        if public_blocked("POST", p):
            return self.send(403, {"error": "Not available on public instances"})
        if self.post_library(p, body) is not NEXT:
            return
        self.send(404, {"error": "not found"})


class Server(ThreadingHTTPServer):
    """At most MAX_CONN requests at once; beyond that answer 503 right away instead of piling up threads."""
    daemon_threads = True
    # listen(5) overflowed on bursts of new connections (Caddy refilling its idle pool, clients on :3010):
    # ~0.2 s extra behind Caddy, 1-7 s SYN retries for direct clients; the kernel still caps this at somaxconn
    request_queue_size = 128
    slots = threading.BoundedSemaphore(MAX_CONN) if MAX_CONN else None
    busy, last = 0, 0.0              # requests being answered now, and when the last one that was no health check ended
    busy_lk = threading.Lock()
    BUSY = b'{"error": "This server is busy right now. Try again soon"}'

    def process_request(self, request, client_address):
        if self.slots and not self.slots.acquire(timeout=0.2):   # short: never stall the accept loop
            try:
                request.sendall(b"HTTP/1.1 503 Service Unavailable\r\nContent-Type: application/json\r\n"
                                b"Retry-After: 10\r\nConnection: close\r\nContent-Length: %d\r\n\r\n" % len(self.BUSY) + self.BUSY)
            except OSError:
                pass
            self.shutdown_request(request)
            return
        super().process_request(request, client_address)

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            if self.slots:
                self.slots.release()
