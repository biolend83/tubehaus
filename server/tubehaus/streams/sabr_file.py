"""A format the SABR helper keeps on disk, sent to the player straight from there.

The helper (server/sabr/sabr.mjs) writes what YouTube sends to files and says where a byte lies; the kernel then moves the
bytes from the file to the player's connection (sendfile). Before, each byte was read by the helper, sent to this server,
read here and sent on: three times through a program for nothing."""
import http.client
import json
import os
import secrets
import time
import urllib.error
import urllib.parse

from ..youtube.video import SABR_BOX, sabr_port

BACK_S = 12            # the helper may be beginning again (a box's supervisor does that within seconds): the player's
#                        connection waits this long for it and then goes on where it was


def send_part(sock, f, off, n):
    """n bytes of a file from off on; how many went. By the kernel, where it can (not on Windows)"""
    if hasattr(os, "sendfile"):
        return sock.sendfile(f, off, n)
    f.seek(off)
    b = f.read(n)
    sock.sendall(b)
    return len(b)


class SabrFile:
    """one player's request: q is the format's v=, itag= and xtags=, rng the player's Range"""

    def __init__(self, q, rng=None):
        self.q, self.rng, self.id, self.rq, self.c = q, rng, secrets.token_hex(8), 0, None
        self.first = self.where()                    # (HTTPError: the helper's no)
        self.start, self.end = self.first["start"], self.first["end"]

    def ask(self, path):
        if self.c is None:
            self.c = http.client.HTTPConnection("127.0.0.1", sabr_port(), timeout=100)
        self.c.request("GET", path, headers={"Range": self.rng} if self.rng else {})
        r = self.c.getresponse()
        body = r.read()
        if r.status != 200:
            raise urllib.error.HTTPError(path, r.status, body[:200].decode("utf8", "replace"), r.headers, None)
        return body

    def where(self, at=None, lost=False):
        """where byte at lies (once it is there), and how many follow it"""
        path = "/where?%s&r=%s" % (self.q, self.id)
        until = time.monotonic() + BACK_S
        while True:
            try:
                got = json.loads(self.ask(path + ("&at=%d" % at if at is not None else "") + ("&rq=%d" % self.rq if self.rq else "")
                                          + ("&lost=1" if lost else "")))
                self.rq = got["rq"]
                return got
            except urllib.error.HTTPError as ex:
                # (503 from a box: this worker's thread couldn't begin just now)
                if not (ex.code == 503 and SABR_BOX) or time.monotonic() > until:
                    raise
            except (OSError, http.client.HTTPException, ValueError) as ex:
                self.shut()
                self.rq = 0                          # (a helper that began again counts anew)
                if isinstance(ex, TimeoutError) or time.monotonic() > until:
                    raise
            time.sleep(0.3)

    def send_to(self, sock):
        """all of it to the player; the number of bytes sent"""
        at, got, lost = self.start, self.first, 0
        while True:
            try:
                f = open(got["path"], "rb", buffering=0)
            except OSError:                          # taken away between the answer and now: fetched again
                lost += 1
                if lost > 3:
                    raise
                got = self.where(at, lost=True)
                continue
            with f:
                n = send_part(sock, f, got["off"], got["n"])
            if not n:
                lost += 1
                if lost > 3:
                    raise OSError("nothing at %d" % at)
                got = self.where(at, lost=True)
                continue
            at, lost = at + n, 0
            if self.end is not None and at > self.end:
                return at - self.start
            got = self.where(at)

    def shut(self):
        if self.c:
            self.c.close()
            self.c = None

    def close(self):
        """the player has all it asked for, or left"""
        try:
            if self.c:
                self.c.timeout = 2
                if self.c.sock:
                    self.c.sock.settimeout(2)
                self.ask("/left?r=" + self.id)
        except (OSError, http.client.HTTPException):
            pass
        self.shut()
