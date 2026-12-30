#!/usr/bin/env python3
"""All the stream workers of one machine in one program (deploy/box.py writes its compose file).

Until 3.2 each worker was a whole server in its own container: Python, deno and WARP, 540 MB each, also with nobody
watching. Here a worker is a small process begun as a copy of this one (they share its memory), the workers of a group
use one deno (sabr/box.mjs) that gives a worker its own thread only while somebody watches there, one or two other
denos make the tokens for all, and each worker's WARP address is a tunnel of the kernel's (ways.py), not a program.

    HT_BOX_WORKERS=30            w1 ... w30, listening on 310<n>: 3101 ... 3109, 31010, 31011, ...
    HT_BOX_FROM=21               w21, w22, ... instead: beside workers that already run, whose viewers may finish there
    HT_BOX_ID=ca                 their names: ca1, ca2, ...
    HT_BOX_URL=https://<box>     their addresses: https://<box>/w1, ...
    HT_BOX_WARP=1                a tunnel for each worker (needs Linux and NET_ADMIN); 0: straight out
    HT_BOX_GROUPS=3              denos for the streams (one for ten workers): one that ends takes only its own along
    HT_BOX_MAKERS=2              denos that make tokens (two from twelve workers on: one goes on while the other begins)
    HT_BOX_DISK_MB=6000          for the pieces of all videos together
Everything else (HT_WORKER_KEY, HT_PUBLIC_URL, ...) is for each worker, as in docker-compose.worker.yml.

This program only looks after the others: every part is begun again when it ends, and ended when it no longer answers.
Nothing that goes wrong with one part may end this program, or another part.
"""
import compileall
import ctypes
import gc
import json
import os
import shutil
import signal
import socket
import subprocess
import sys
import threading
import time
# what every worker imports, loaded once here so that its memory is shared (nothing of tubehaus: that reads the environment)
import base64, collections, concurrent.futures, email.message, hashlib, hmac, html, http.client, http.cookies, http.server  # noqa: E401,F401
import ipaddress, queue, random, secrets, select, sqlite3, ssl, unicodedata, urllib.error, urllib.parse, urllib.request, xml.etree.ElementTree, zlib  # noqa: E401,F401

HERE = os.path.dirname(os.path.abspath(__file__))


def _int(key, default):
    try:
        return int(os.environ.get(key) or default)
    except ValueError:
        return default


COUNT = max(1, min(99, _int("HT_BOX_WORKERS", 4)))
FROM = max(1, min(100 - COUNT, _int("HT_BOX_FROM", 1)))
ALL = range(FROM, FROM + COUNT)
STATE = os.environ.get("HT_STATE") or "/data"
WARP = os.environ.get("HT_BOX_WARP", "1") != "0"
WAYS = os.path.join(STATE, "ways")
GROUPS = max(1, min(COUNT, _int("HT_BOX_GROUPS", (COUNT + 9) // 10)))
MAKERS = max(1, min(2, COUNT, _int("HT_BOX_MAKERS", 2 if COUNT >= 12 else 1)))
DISK_MB = _int("HT_BOX_DISK_MB", 6000)
BASE = _int("HT_BOX_PORTS", 3400)                  # 3400 + g: a group's deno; 3500 + m, 3510 + m: a maker and what it shares; 3520: ways.py
AGAIN = 75                                         # a worker that ended to give its memory back
CHECK, ANSWER, MISSES = 20, 10, 3                  # each part is asked every 20 s and has 10 s; silent three times: begun again
NO_TOKENS = 240                                    # a maker without a token for this long: begun again, through another address


def port_of(n):
    return int("310%d" % n)


def streams_port(g):
    return BASE + g


def maker_port(m):
    return BASE + 100 + m


def share_port(m):
    return BASE + 110 + m


def ways_port():
    return BASE + 120


def way(n):
    """the file that holds the address of worker n's tunnel, there while it works"""
    return os.path.join(WAYS, "from", "w%d" % n) if WARP else ""


def powerless():
    """in a new process: only ways.py keeps the right to change the network (NET_ADMIN and the rest of what the container
    was given). What talks to viewers and to YouTube has none"""
    class Head(ctypes.Structure):
        _fields_ = [("version", ctypes.c_uint32), ("pid", ctypes.c_int)]
    c = ctypes.CDLL(None, use_errno=True)
    c.prctl(38, 1, 0, 0, 0)                        # no program begun from here gets more than it has (PR_SET_NO_NEW_PRIVS)
    if c.capset(ctypes.byref(Head(0x20080522, 0)), ctypes.byref((ctypes.c_uint32 * 6)())):
        raise OSError(ctypes.get_errno(), "capset")


def begin(cmd, env, rights=False):
    return subprocess.Popen(cmd, env=env, stdin=subprocess.DEVNULL, preexec_fn=powerless if WARP and not rights else None)


def say(*a):
    try:
        print("[box]", *a, flush=True)
    except (OSError, ValueError):
        pass


class Tagged:
    """a worker's output with its name in front of each line. Whole lines only, each in one go: its threads, and the
    other workers, write to the same place"""

    def __init__(self, out, tag):
        self.out, self.tag, self.part, self.lk = out, tag, {}, threading.Lock()

    def write(self, s):
        me = threading.get_ident()
        with self.lk:
            *lines, rest = (self.part.pop(me, "") + s).split("\n")
            if rest:
                self.part[me] = rest[-4000:]
            if lines:
                try:
                    self.out.write("".join(self.tag + x + "\n" for x in lines))
                    self.out.flush()
                except (OSError, ValueError):
                    pass                           # nobody reads the log: no reason to fail a viewer's request
        return len(s)

    def flush(self):
        pass

    def __getattr__(self, k):
        return getattr(self.out, k)


# ---------------------------------------------------------------- a worker (in its own process)
def worker_env(n, again):
    e = {"HT_WORKER_ID": "%s%d" % (os.environ.get("HT_BOX_ID", "w"), n),
         "HT_WORKER_URL": "%s/w%d" % (os.environ.get("HT_BOX_URL", "").rstrip("/"), n),
         "HT_STATE": os.path.join(STATE, "w%d" % n), "HT_PORT": str(port_of(n)),
         "HT_YT_PROXY": "", "HT_YT_FROM": way(n), "HT_WARP_CTL": "http://127.0.0.1:%d/?x=%d" % (ways_port(), n) if WARP else "",
         "HT_SABR_BOX": "http://127.0.0.1:%d/start?x=%d" % (streams_port((n - FROM) % GROUPS), n),
         "HT_BOX_WORKER": str(n), "HT_AGAIN": "1" if again else ""}
    if os.environ.get("HT_BOX_EGRESS"):
        e["HT_EGRESS_FILE"] = os.path.join(os.environ["HT_BOX_EGRESS"], "w%d.json" % n)
    return e


def serve_worker(n):
    sys.stdout = Tagged(sys.stdout, "w%d " % n)
    sys.stderr = Tagged(sys.stderr, "w%d " % n)
    sys.path.insert(0, HERE)
    from tubehaus.app import main as serve
    serve()


class Copy:
    """a process begun as a copy of this one, with the few things of subprocess.Popen used here"""

    def __init__(self, n, socks, again):
        sys.stdout.flush()
        self.code = None
        self.pid = os.fork()
        if self.pid == 0:
            try:
                for s in (signal.SIGTERM, signal.SIGINT):
                    signal.signal(s, signal.SIG_DFL)
                try:
                    ctypes.CDLL(None).prctl(1, signal.SIGTERM)          # ends with the program that began it
                except (OSError, AttributeError):
                    pass
                for k, s in socks.items():
                    if k != n:
                        s.close()
                if WARP:
                    powerless()
                os.environ.update(worker_env(n, again), HT_LISTEN_FD=str(socks[n].fileno()))
                serve_worker(n)
            except BaseException as ex:          # noqa: B036 (this copy must never go on as the program itself)
                try:
                    print("FAIL " + repr(ex)[:300], flush=True)
                except BaseException:            # noqa: B036
                    pass
            finally:
                os._exit(1)

    def poll(self):
        if self.code is None:
            try:
                pid, status = os.waitpid(self.pid, os.WNOHANG)
                if pid:
                    self.code = os.waitstatus_to_exitcode(status)
            except ChildProcessError:
                self.code = 1
        return self.code

    def _signal(self, s):
        if self.poll() is None:                  # (never a pid that is somebody else's by now)
            try:
                os.kill(self.pid, s)
            except OSError:
                pass

    def kill(self):
        self._signal(signal.SIGKILL)

    def terminate(self):
        self._signal(signal.SIGTERM)


# ---------------------------------------------------------------- the parts
class Part:
    """one process this program looks after"""
    slowest = 60           # seconds at most between two starts of a part that keeps ending

    def __init__(self, name, port):
        self.name, self.port = name, port
        self.proc, self.began, self.due = None, 0.0, 0.0        # due: when to begin it (None: it runs)
        self.fails, self.misses, self.next, self.ask = 0, 0, 0.0, None

    def begin(self, again):
        """the new process, or None: not yet (tried again in 2 s)"""
        raise NotImplementedError

    def answered(self, body, now):
        """what it said to a check"""


class Worker(Part):
    slowest = 30           # (its port stays open meanwhile, so who comes waits)

    def __init__(self, n, socks):
        super().__init__("w%d" % n, port_of(n))
        self.n, self.socks = n, socks

    def begin(self, again):
        if hasattr(os, "fork"):
            return Copy(self.n, self.socks, again)
        return begin([sys.executable, "-X", "utf8", os.path.abspath(__file__), "--worker", str(self.n)],
                     dict(os.environ, **worker_env(self.n, again)))


class Tunnels(Part):
    """ways.py. When it ends or hangs, the tunnels themselves go on; it finds them again"""
    slowest = 30

    def __init__(self):
        super().__init__("ways", ways_port())

    def begin(self, again):
        return begin([sys.executable, "-X", "utf8", os.path.join(HERE, "ways.py")],
                     dict(os.environ, HT_WAYS="%d-%d" % (ALL[0], ALL[-1]), HT_WAYS_PORT=str(self.port), HT_WAYS_DIR=WAYS), rights=True)


def deno(script, **env):
    e = dict(os.environ, DENO_DIR=os.path.join(STATE, "deno"), DENO_NO_UPDATE_CHECK="1", NO_COLOR="1",
             MALLOC_ARENA_MAX="2", MALLOC_TRIM_THRESHOLD_="131072", **env)
    flags = "--v8-flags=--expose-gc" + ("" if script == "sabr.mjs" else ",--optimize-for-size,--max-semi-space-size=2")
    return begin([shutil.which("deno") or "/usr/local/bin/deno", "run", "--allow-all", "--quiet", "--no-lock", flags,
                  os.path.join(HERE, "sabr", script)], e)


class Streams(Part):
    def __init__(self, g):
        super().__init__("streams%d" % (g + 1), streams_port(g))
        self.g = g

    def begin(self, again):
        # each group asks another maker first
        makers = ",".join("http://127.0.0.1:%d" % share_port((self.g + k) % MAKERS) for k in range(MAKERS))
        return deno("box.mjs", HT_SABR_MINTER=makers, HT_BOX_PORT=str(self.port), HT_BOX_FROM_DIR=os.path.join(WAYS, "from") if WARP else "",
                    HT_BOX_DIR=os.path.join(STATE, "sabr", str(self.g + 1)), HT_BOX_DISK_MB=str(max(200, DISK_MB // GROUPS)),
                    HT_SABR_IDLE_SEC=os.environ.get("HT_SABR_IDLE_SEC") or "120")


class Maker(Part):
    def __init__(self, m):
        super().__init__("tokens%d" % (m + 1), maker_port(m))
        self.m, self.turn, self.had = m, m, 0.0

    def begin(self, again):
        # through one worker's address; the next one's each time, so that a dead one doesn't leave all without
        ready = [n for n in ALL if not WARP or os.path.exists(way(n))]
        if not ready:                              # no tunnel is up yet
            return None
        through = way(ready[self.turn % len(ready)])
        self.turn += MAKERS
        self.had = time.monotonic()
        return deno("sabr.mjs", HT_SABR_PORT=str(self.port), HT_SABR_SHARE=str(share_port(self.m)), HT_SABR_SHARE_HOST="127.0.0.1",
                    HT_SABR_DIR=os.path.join(STATE, "sabr-maker%d" % (self.m + 1)), HT_SABR_MINTER="", HT_YT_FROM=through)

    def answered(self, body, now):
        try:
            if json.loads(body.split(b"\r\n\r\n", 1)[1]).get("minter"):
                self.had = now
        except (ValueError, IndexError, AttributeError):
            pass
        if now - self.had > NO_TOKENS:
            say("%s: no token for %d s, begun again" % (self.name, now - self.had))
            self.had = now
            self.proc.kill()


class Ask:
    """one check without waiting for it: GET /health (or a worker's) on 127.0.0.1"""

    def __init__(self, port, path, now):
        self.until, self.got, self.sent = now + ANSWER, b"", False
        self.req = ("GET %s HTTP/1.0\r\nHost: box\r\n\r\n" % path).encode()
        self.s = socket.socket()
        try:
            self.s.setblocking(False)
            self.s.connect_ex(("127.0.0.1", port))
        except OSError:
            self.s.close()
            raise

    def step(self, now):
        """None: not yet; False: no answer; else the answer"""
        try:
            if not self.sent:
                if select.select([], [self.s], [], 0)[1]:
                    self.s.send(self.req)
                    self.sent = True
            elif select.select([self.s], [], [], 0)[0]:
                b = self.s.recv(65536)
                self.got += b
                if not b or len(self.got) > 1 << 20:
                    return self.got if self.got.startswith(b"HTTP/") else False
        except BlockingIOError:
            pass
        except (OSError, ValueError):
            return False
        return False if now > self.until else None

    def close(self):
        self.s.close()


class Box:
    """begins the parts, sees when one ends or falls silent, and begins it again"""

    def __init__(self, parts):
        self.parts, self.stopping = parts, False

    def begin(self, p, now):
        again = p.began > 0
        try:
            proc = p.begin(again)
        except Exception as ex:                    # no memory for a process just now, a program that isn't there, ...
            p.fails += 1
            p.due = now + min(p.slowest, 2 ** min(p.fails, 9))
            say("%s could not begin: %s" % (p.name, repr(ex)[:160]))
            return
        if proc is None:
            p.due = now + 2
            return
        p.proc, p.began, p.due, p.misses, p.next = proc, now, None, 0, now + CHECK * 2
        # when the machine has no memory left, a part goes and not this program, which begins it again: the token makers
        # first, nobody's video stops with them
        try:
            with open("/proc/%d/oom_score_adj" % proc.pid, "w") as fh:
                fh.write("700" if isinstance(p, Maker) else "300")
        except (OSError, AttributeError):
            pass

    def quiet(self, p):
        if p.ask:
            p.ask.close()
            p.ask = None

    def look(self, p, now):
        if p.proc is None:
            if p.due is not None and now >= p.due:
                self.begin(p, now)
            return
        code = p.proc.poll()
        if code is not None:
            self.quiet(p)
            p.proc = None
            if code == AGAIN:                      # it gave its memory back; at once
                self.begin(p, now)
                return
            p.fails = 1 if now - p.began > 600 else p.fails + 1
            wait = 0 if p.fails == 1 else min(p.slowest, 2 ** min(p.fails - 1, 9))
            p.due = now + wait
            say("%s ended (%s), again in %d s" % (p.name, code, wait))
            return
        if p.ask:
            r = p.ask.step(now)
            if r is None:
                return
            self.quiet(p)
            p.next = now + CHECK
            if r is not False:
                p.misses = 0
                p.answered(r, now)
                return
            p.misses += 1
            if p.misses >= MISSES:
                p.misses = 0
                say("%s has not answered for %d s: ended" % (p.name, MISSES * CHECK))
                p.proc.kill()
        elif now >= p.next:
            try:
                p.ask = Ask(p.port, "/api/p/health" if isinstance(p, Worker) else "/health", now)
            except OSError:                        # (no socket left here: says nothing about the part)
                p.next = now + CHECK

    def step(self, now):
        for p in self.parts:
            if self.stopping:
                return
            try:
                self.look(p, now)
            except Exception as ex:                # one part's trouble stays its own
                self.quiet(p)
                p.next = now + CHECK
                say("%s: %s" % (p.name, repr(ex)[:200]))

    def stop(self, *_):
        self.stopping = True

    def end(self, patience=3):
        for p in self.parts:
            self.quiet(p)
            if p.proc:
                p.proc.terminate()
        until = time.monotonic() + patience
        while time.monotonic() < until and any(p.proc and p.proc.poll() is None for p in self.parts):
            time.sleep(0.05)
        for p in self.parts:
            if p.proc and p.proc.poll() is None:
                p.proc.kill()

    def run(self):
        while not self.stopping:
            self.step(time.monotonic())
            time.sleep(0.25)
        self.end()


def listen(n):
    s = socket.socket()
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.bind((os.environ.get("HT_BIND") or "0.0.0.0", port_of(n)))
    s.listen(128)
    s.set_inheritable(True)
    return s


def main():
    os.environ["HT_STATE"] = STATE
    os.makedirs(STATE, exist_ok=True)
    # what a program that was cut off left behind of its videos
    shutil.rmtree(os.path.join(STATE, "sabr"), ignore_errors=True)
    try:                                           # compiled once for all, also where the code is read-only
        sys.pycache_prefix = os.path.join(STATE, "pyc")
        os.environ["PYTHONPYCACHEPREFIX"] = sys.pycache_prefix
        compileall.compile_dir(os.path.join(HERE, "tubehaus"), quiet=2)
        # each script read once by a deno that ends (see sabr_loop)
        subprocess.run([shutil.which("deno") or "/usr/local/bin/deno", "cache", "--quiet", "--no-lock"]
                       + [os.path.join(HERE, "sabr", f) for f in ("sabr.mjs", "box.mjs", "bgproc.mjs")],
                       env=dict(os.environ, DENO_DIR=os.path.join(STATE, "deno")), timeout=120, check=False)
    except Exception as ex:                        # only saves memory and time
        say("could not prepare: %s" % repr(ex)[:160])
    socks = {n: listen(n) for n in ALL} if hasattr(os, "fork") else {}
    streams, makers, workers = [Streams(g) for g in range(GROUPS)], [Maker(m) for m in range(MAKERS)], [Worker(n, socks) for n in ALL]
    box = Box(([Tunnels()] if WARP else []) + streams + makers + workers)
    signal.signal(signal.SIGTERM, box.stop)
    signal.signal(signal.SIGINT, box.stop)
    now = time.monotonic()                         # (one processor: not all at once)
    for i, p in enumerate(workers):
        p.due = now + 0.15 * i
    for i, p in enumerate(makers):
        p.due = now + 60 * i
    who = os.environ.get("HT_BOX_ID", "w")
    say("%d workers, %s%d ... %s%d; %d for the streams, %d for the tokens" % (COUNT, who, ALL[0], who, ALL[-1], GROUPS, MAKERS))
    gc.collect()
    if hasattr(gc, "freeze"):
        gc.freeze()                                # the copies leave these pages alone, so they stay shared
    box.run()


if __name__ == "__main__":
    if sys.argv[1:2] == ["--worker"]:              # where a process can't be copied (Windows)
        serve_worker(int(sys.argv[2]))
    else:
        main()
