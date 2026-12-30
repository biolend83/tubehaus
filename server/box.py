#!/usr/bin/env python3
"""All the stream workers of one machine in one program (deploy/box.py writes its compose file).

Until 3.2 each worker was a whole server in its own container: Python, deno and WARP, 540 MB each, also with nobody
watching. Here a worker is a small process begun as a copy of this one (they share its memory), all of them use one
deno (sabr/box.mjs) that gives a worker its own thread only while somebody watches there, one other deno makes the
tokens for all, and only WARP, the worker's address, stays a container of its own (deploy/warp-exit.sh).

    HT_BOX_WORKERS=31            w1 ... w31, listening on 310<n>: 3101 ... 3109, 31010, 31011, ...
    HT_BOX_FROM=21               w21, w22, ... instead: beside workers that already run, whose viewers may finish there
    HT_BOX_ID=ca                 their names: ca1, ca2, ...
    HT_BOX_URL=https://<box>     their addresses: https://<box>/w1, ...
    HT_BOX_EXIT=x%d:40001        worker n's WARP container (empty: straight out)
    HT_BOX_CTL=/ctl              where the WARP containers take orders
Everything else (HT_WORKER_KEY, HT_PUBLIC_URL, ...) is for each worker, as in docker-compose.worker.yml.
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
import time
import urllib.request
# what every worker imports, loaded once here so that its memory is shared (nothing of tubehaus: that reads the environment)
import base64, collections, concurrent.futures, email.message, hashlib, hmac, html, http.client, http.cookies, http.server  # noqa: E401,F401
import ipaddress, queue, random, secrets, select, sqlite3, ssl, threading, unicodedata, urllib.error, urllib.parse, xml.etree.ElementTree, zlib  # noqa: E401,F401

HERE = os.path.dirname(os.path.abspath(__file__))
COUNT = int(os.environ.get("HT_BOX_WORKERS") or 4)
FROM = int(os.environ.get("HT_BOX_FROM") or 1)
ALL = range(FROM, FROM + COUNT)
STATE = os.environ.get("HT_STATE") or "/data"
EXIT = os.environ.get("HT_BOX_EXIT", "x%d:40001")
CTL = os.environ.get("HT_BOX_CTL", "/ctl")
MAKER, SHARE, STREAMS = 3033, 3034, 3035          # the token maker (and what it shares), the streams' deno
FIRST = 3300                                       # worker n's thread in it listens on 3300 + n
AGAIN = 75                                         # a worker that ended to give its memory back

running, due, tries, began = {}, {}, {}, {}       # pid -> name; name -> when to start it; ... -> failed starts; ... -> since when
maker_exit = [0]


def say(*a):
    print("[box]", *a, flush=True)


class Tagged:
    """a worker's output with its name in front of each line"""

    def __init__(self, out, tag):
        self.out, self.tag, self.fresh = out, tag, True

    def write(self, s):
        if s:
            lines = s.split("\n")
            text = ("\n" + self.tag).join(lines[:-1]) + "\n" + (self.tag + lines[-1] if lines[-1] else "") if len(lines) > 1 else s
            self.out.write((self.tag if self.fresh else "") + text)
            self.fresh = s.endswith("\n")
        return len(s)

    def flush(self):
        self.out.flush()

    def __getattr__(self, k):
        return getattr(self.out, k)


def port_of(n):
    return int("310%d" % n)


def worker(n, socks, again):
    """in the copy: this worker's settings, then the server itself"""
    for s in (signal.SIGTERM, signal.SIGINT):
        signal.signal(s, signal.SIG_DFL)
    try:
        ctypes.CDLL(None).prctl(1, signal.SIGTERM)          # ends with the program that began it
    except (OSError, AttributeError):
        pass
    for k, s in socks.items():
        if k != n:
            s.close()
    e = os.environ
    e.update(HT_WORKER_ID="%s%d" % (e.get("HT_BOX_ID", "w"), n), HT_WORKER_URL="%s/w%d" % (e.get("HT_BOX_URL", "").rstrip("/"), n),
             HT_STATE=os.path.join(STATE, "w%d" % n), HT_LISTEN_FD=str(socks[n].fileno()), HT_PORT=str(port_of(n)),
             HT_YT_PROXY=EXIT % n if EXIT else "", HT_WARP_CTL=os.path.join(CTL, "x%d" % n) if EXIT else "",
             HT_SABR_PORT=str(FIRST + n), HT_SABR_BOX="http://127.0.0.1:%d/start?x=%d" % (STREAMS, n))
    if e.get("HT_BOX_EGRESS"):
        e["HT_EGRESS_FILE"] = os.path.join(e["HT_BOX_EGRESS"], "w%d.json" % n)
    if again:
        e["HT_AGAIN"] = "1"
    sys.stdout = Tagged(sys.stdout, "w%d " % n)
    sys.path.insert(0, HERE)
    from tubehaus.app import main as serve
    serve()


def deno(script, **env):
    e = dict(os.environ, DENO_DIR=os.path.join(STATE, "deno"), DENO_NO_UPDATE_CHECK="1", NO_COLOR="1",
             MALLOC_ARENA_MAX="2", MALLOC_TRIM_THRESHOLD_="131072", **env)
    flags = "--v8-flags=--expose-gc" + ("" if script == "sabr.mjs" else ",--optimize-for-size,--max-semi-space-size=2")
    return subprocess.Popen([shutil.which("deno") or "/usr/local/bin/deno", "run", "--allow-all", "--quiet", "--no-lock", flags,
                             os.path.join(HERE, "sabr", script)], env=e, stdin=subprocess.DEVNULL).pid


def start(name, socks, again=False):
    began[name] = time.time()
    if name == "tokens":
        # through one worker's address; the next one's after each failure, so that a dead one doesn't leave all without
        ready = [k for k in ALL if not EXIT or os.path.exists(os.path.join(CTL, "x%d" % k))]
        if not ready:                              # no WARP container is up yet
            due[name] = began[name] + 2
            return
        n = ready[maker_exit[0] % len(ready)]
        maker_exit[0] += 1
        px = {"HTTPS_PROXY": "http://" + EXIT % n, "HTTP_PROXY": "http://" + EXIT % n, "NO_PROXY": "127.0.0.1,localhost"} if EXIT else {}
        pid = deno("sabr.mjs", HT_SABR_PORT=str(MAKER), HT_SABR_SHARE=str(SHARE), HT_SABR_SHARE_HOST="127.0.0.1",
                   HT_SABR_DIR=os.path.join(STATE, "sabr-maker"), **px)
    elif name == "streams":
        pid = deno("box.mjs", HT_SABR_MINTER="http://127.0.0.1:%d" % SHARE, HT_BOX_PORT=str(STREAMS), HT_BOX_FIRST=str(FIRST),
                   HT_BOX_EXIT=EXIT, HT_BOX_DIR=os.path.join(STATE, "sabr"), HT_SABR_IDLE_SEC=os.environ.get("HT_SABR_IDLE_SEC") or "120")
    else:
        sys.stdout.flush()
        pid = os.fork()
        if pid == 0:
            code = 1
            try:
                worker(int(name[1:]), socks, again)
            except BaseException as ex:          # noqa: B036 (this copy must never go on as the program itself)
                print("FAIL " + repr(ex)[:300], flush=True)
            finally:
                os._exit(code)
    running[pid] = name


def tokens_ok():
    try:
        with urllib.request.urlopen("http://127.0.0.1:%d/health" % MAKER, timeout=5) as r:
            return bool(json.load(r).get("minter"))
    except Exception:
        return False


def main():
    os.environ["HT_STATE"] = STATE
    os.makedirs(STATE, exist_ok=True)
    sys.pycache_prefix = os.path.join(STATE, "pyc")          # compiled once for all, also where the code is read-only
    compileall.compile_dir(os.path.join(HERE, "tubehaus"), quiet=2)
    # each script read once by a deno that ends (see sabr_loop)
    subprocess.run([shutil.which("deno") or "/usr/local/bin/deno", "cache", "--quiet", "--no-lock"]
                   + [os.path.join(HERE, "sabr", f) for f in ("sabr.mjs", "box.mjs", "bgproc.mjs")],
                   env=dict(os.environ, DENO_DIR=os.path.join(STATE, "deno")), timeout=300, check=False)
    socks = {}
    for n in ALL:
        s = socket.socket()
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind(("0.0.0.0", port_of(n)))
        s.listen(128)
        s.set_inheritable(True)
        socks[n] = s

    def stop(*_):
        for pid in list(running):
            try:
                os.kill(pid, signal.SIGTERM)
            except OSError:
                pass
        os._exit(0)
    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    gc.collect()
    gc.freeze()                                    # the copies leave these pages alone, so they stay shared
    start("tokens", socks)
    start("streams", socks)
    for n in ALL:
        start("w%d" % n, socks)
        time.sleep(0.15)                           # (one processor: not all at once)
    who = os.environ.get("HT_BOX_ID", "w")
    say("%d workers, %s%d ... %s%d" % (COUNT, who, ALL[0], who, ALL[-1]))
    looked = had = time.time()
    while True:
        time.sleep(0.25)
        now = time.time()
        while running:
            try:
                pid, status = os.waitpid(-1, os.WNOHANG)
            except ChildProcessError:
                break
            if not pid:
                break
            name = running.pop(pid, None)
            if not name:
                continue
            code = os.waitstatus_to_exitcode(status)
            if code == AGAIN:
                start(name, socks, again=True)
                continue
            tries[name] = 0 if now - began[name] > 600 else tries.get(name, 0) + 1
            wait = 0 if not tries[name] else min(300, 2 ** tries[name])
            say("%s ended (%s), again in %d s" % (name, code, wait))
            due[name] = now + wait
        for name in [k for k, t in due.items() if t <= now]:
            del due[name]
            start(name, socks, again=True)
        if now - looked > 30:
            looked = now
            if tokens_ok():
                had = now
            elif now - had > 240:                   # no tokens for four minutes: the maker again, through the next address
                had = now
                for pid in [p for p, k in running.items() if k == "tokens"]:
                    say("no tokens for four minutes: their maker starts again")
                    os.kill(pid, signal.SIGKILL)


if __name__ == "__main__":
    main()
