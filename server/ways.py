#!/usr/bin/env python3
"""The workers' ways out (server/box.py): for each worker a WARP tunnel of its own, carried by the Linux kernel.

Cloudflare's client in proxy mode is a program per address, 60 to 470 MB each, that takes every connection apart and puts
it together again: more processor time than all else a stream worker does. Here the client only registers: it runs for a
few seconds, one at a time, and leaves a WireGuard key. The kernel's own WireGuard carries the traffic: no program in the
way, no memory to speak of, and nothing that could crash. The tunnels go on also while this program begins again.

A worker chooses its tunnel by the address it connects from (HT_YT_FROM names the file that holds it; the number below it
changes when the tunnel is made anew: the address stays, but the connections of before are dead then):

    worker 3 --from 2606:4700:...--> rule 1003 --> table 51003 --> w3 --> Cloudflare

A tunnel that is gone leaves its table with "unreachable": nothing ever goes out another way. The file is there only while
the tunnel works, and what a worker does goes by that.

    HT_WAYS=1-30                 the workers
    HT_WAYS_PORT=3520            here (127.0.0.1): /health, /again?x=3 (another way in to Cloudflare), /new?x=3 (a new registration)
    HT_WAYS_DIR=/data/ways       the keys; stay when the container goes, so that nothing registers anew at a start
"""
import base64
import http.client
import http.server
import ipaddress
import json
import os
import re
import shutil
import socket
import ssl
import subprocess
import threading
import time
import urllib.parse

DIR = os.environ.get("HT_WAYS_DIR") or "/data/ways"
CLIENT = "/var/lib/cloudflare-warp"                # where Cloudflare's client keeps its registration
PORT = int(os.environ.get("HT_WAYS_PORT") or 3520)
# where Cloudflare's WireGuard listens: the client's own list when it gives one, else these. Each try takes the next
ENTRIES = ["%s:%d" % (h, p) for p in (2408, 500, 1701, 4500) for h in ("162.159.192.1", "162.159.193.1")]
MTU = 1280
# For a connection that chose no address the kernel would take a tunnel's, any one's, and so its way. The tunnels' addresses
# are "deprecated" to it and this one isn't: it takes this one, which has no way out, and the connection goes over IPv4 as it should
NOBODY = "fd74:6862::1"
LOOK = 15                                          # seconds between two looks at a tunnel
SILENT = 200                                       # WireGuard shakes hands every two minutes: later than this, it is dead
TRACE = 300                                        # and this often a real request goes through it
NEW_GAP, NEW_MOST = 900, 3                         # a worker registers anew at most every 15 min and three times in 6 h,
ALL_MOST = 10                                      # all of them together ten times in an hour


def say(*a):
    try:
        print("[ways]", *a, flush=True)
    except (OSError, ValueError):
        pass


def run(*cmd, timeout=15, feed=None, check=True):
    r = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout, input=feed, stdin=None if feed is not None else subprocess.DEVNULL)
    if check and r.returncode:
        raise RuntimeError("%s: %s" % (" ".join(cmd[:4]), (r.stderr or r.stdout).strip()[:160]))
    return r.stdout


# ---------------------------------------------------------------- the registration
def read_keys(reg, conf):
    """what a tunnel needs, from the two files of Cloudflare's client; ValueError when they aren't for WireGuard"""
    def key(s, what):
        try:
            if len(base64.b64decode(s, validate=True)) == 32:
                return s
        except (ValueError, TypeError):
            pass
        raise ValueError("no WireGuard %s in the registration" % what)
    try:
        v6 = str(ipaddress.IPv6Address(conf["interface"]["v6"].split("/")[0]))
        entries = [e["v4"] for e in conf.get("endpoints") or [] if re.fullmatch(r"[\d.]+:\d+", str(e.get("v4")))]
    except (KeyError, TypeError, AttributeError, ValueError):
        raise ValueError("no address in the registration") from None
    return {"key": key(reg.get("secret_key"), "key"), "peer": key(conf.get("public_key"), "peer"), "from": v6, "entries": entries}


class Client:
    """Cloudflare's own client, for as long as it takes to register or to give a registration back"""
    lk = threading.Lock()

    def __enter__(self):
        self.lk.acquire()
        self.p = None
        return self

    def __exit__(self, *_):
        try:
            self.stop()
            self.empty()
        finally:
            self.lk.release()

    def empty(self):
        os.makedirs(CLIENT, exist_ok=True)
        for f in os.listdir(CLIENT):
            p = os.path.join(CLIENT, f)
            shutil.rmtree(p, ignore_errors=True) if os.path.isdir(p) and not os.path.islink(p) else os.remove(p)

    def stop(self):
        if self.p:
            self.p.terminate()
            try:
                self.p.wait(5)
            except subprocess.TimeoutExpired:
                self.p.kill()
                self.p.wait(5)
            self.p = None

    def cli(self, *a, check=True):
        return run("warp-cli", "--accept-tos", *a, timeout=25, check=check)

    def start(self, files=None):
        """with a registration it had before (a folder), or with none"""
        self.stop()
        self.empty()
        for f in os.listdir(files) if files else ():
            if f.endswith(".json"):
                shutil.copy2(os.path.join(files, f), CLIENT)
        self.p = subprocess.Popen(["warp-svc"], stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                  env=dict(os.environ, MALLOC_ARENA_MAX="2"))
        for _ in range(40):
            try:
                self.cli("status")
                return
            except (RuntimeError, subprocess.TimeoutExpired):
                if self.p.poll() is not None:
                    break
                time.sleep(0.5)
        raise RuntimeError("Cloudflare's client doesn't start")

    def register(self, to, count):
        """a new registration for WireGuard, into the folder to; never connected here. count(): Cloudflare has made one"""
        self.start()
        self.cli("registration", "new")              # (its key is for MASQUE; the client has another made for WireGuard)
        count()
        self.cli("tunnel", "protocol", "set", "WireGuard")
        err = None
        for _ in range(30):
            try:
                keys = self.keys(CLIENT)
                break
            except (OSError, ValueError) as ex:      # (the new key comes a moment after the command is over)
                err = ex
                time.sleep(0.5)
        else:
            self.cli("registration", "delete", check=False)      # of no use here: not left behind
            raise RuntimeError(str(err)[:160])
        self.stop()                                  # its files are complete once it has ended
        os.makedirs(to + ".new", mode=0o700, exist_ok=True)
        for f in ("reg.json", "conf.json", "settings.json", "consumer-settings.json"):
            if os.path.exists(os.path.join(CLIENT, f)):
                shutil.copy2(os.path.join(CLIENT, f), to + ".new")
        shutil.rmtree(to, ignore_errors=True)
        os.replace(to + ".new", to)
        return keys

    def give_back(self, files):
        self.start(files)
        self.cli("registration", "delete")

    @staticmethod
    def keys(d):
        with open(os.path.join(d, "reg.json")) as a, open(os.path.join(d, "conf.json")) as b:
            return read_keys(json.load(a), json.load(b))


# ---------------------------------------------------------------- one tunnel
TLS = ssl.create_default_context()


def trace(src, timeout=8):
    """the address the world sees for what comes from src, or None when nothing goes through (or not through WARP)"""
    try:
        to = socket.getaddrinfo("www.cloudflare.com", 443, socket.AF_INET6, socket.SOCK_STREAM)[0][4]
        with socket.socket(socket.AF_INET6, socket.SOCK_STREAM) as s:
            s.settimeout(timeout)
            s.bind((src, 0))
            s.connect(to)
            c = http.client.HTTPSConnection("www.cloudflare.com", timeout=timeout)
            c.sock = TLS.wrap_socket(s, server_hostname="www.cloudflare.com")
            c.request("GET", "/cdn-cgi/trace")
            t = c.getresponse().read(4000).decode("utf8", "replace")
            c.close()
        ip = re.search(r"^ip=(\S+)$", t, re.M)
        return ip.group(1) if ip and re.search(r"^warp=(on|plus)$", t, re.M) else None
    except (OSError, http.client.HTTPException, IndexError):
        return None


class Way:
    """worker n's tunnel: brought up, looked at, repaired. One thread looks after it, and orders come from the worker:
    never two at once (lk)"""

    def __init__(self, n, ways):
        self.n, self.ways, self.dev = n, ways, "w%d" % n
        self.files, self.file = os.path.join(DIR, "w%d" % n), os.path.join(DIR, "from", "w%d" % n)
        self.lk, self.keys, self.ip = threading.Lock(), None, None
        self.turn, self.bad, self.traced, self.made = n, 0, 0.0, []
        self.no = 0                                  # another one each time the tunnel is made

    # -- what the workers see
    def tell(self, ip):
        """ip: what works now; None: nothing does"""
        self.ip = ip
        if ip is None:
            try:
                os.remove(self.file)
            except OSError:
                pass
            return
        self.write()

    def write(self):
        with open(self.file + ".new", "w") as fh:
            fh.write("%s\n%d\n" % (self.keys["from"], self.no))
        os.replace(self.file + ".new", self.file)

    # -- the kernel's side
    def entry(self):
        all_ = self.keys["entries"] or ENTRIES
        return all_[self.turn % len(all_)]

    def up(self):
        """the tunnel, made anew. Whatever was there under its name goes first"""
        self.down()
        src, table, pref = self.keys["from"], str(51000 + self.n), str(1000 + self.n)
        # first the rule and the dead end, then the way itself: at no moment another way out
        run("ip", "-6", "route", "replace", "unreachable", "default", "metric", "9999", "table", table)
        while True:
            try:
                run("ip", "-6", "rule", "del", "pref", pref)
            except RuntimeError:
                break
        run("ip", "-6", "rule", "add", "from", src, "lookup", table, "pref", pref)
        run("ip", "link", "add", self.dev, "type", "wireguard")
        run("wg", "set", self.dev, "private-key", "/dev/stdin", "peer", self.keys["peer"], "endpoint", self.entry(),
            "persistent-keepalive", "25", "allowed-ips", "::/0", feed=self.keys["key"] + "\n")
        run("ip", "link", "set", self.dev, "mtu", str(MTU), "up")
        run("ip", "-6", "addr", "add", src + "/128", "dev", self.dev, "nodad", "preferred_lft", "0")      # (only for who asks for it: NOBODY)
        run("ip", "-6", "route", "replace", "default", "dev", self.dev, "metric", "10", "table", table)
        self.no = max(self.no + 1, int(time.time()))
        if os.path.exists(self.file):                # who uses it lets go of the old connections at once
            self.write()

    def down(self):
        run("ip", "link", "del", self.dev, check=False)

    def there(self):
        """a tunnel of this name with these keys: from before this program began again"""
        try:
            return self.keys["peer"] in run("wg", "show", self.dev, "peers") and \
                self.keys["from"] in run("ip", "-6", "addr", "show", "dev", self.dev)
        except RuntimeError:
            return False

    def silent(self):
        """seconds since the last handshake"""
        try:
            at = int(run("wg", "show", self.dev, "latest-handshakes").split()[-1])
        except (RuntimeError, ValueError, IndexError):
            return float("inf")
        return time.time() - at if at else float("inf")

    def works(self, tries=3):
        for i in range(tries):
            ip = trace(self.keys["from"], 4 + 2 * i)
            if ip:
                self.traced = time.monotonic()
                self.tell(ip)
                return True
            time.sleep(0.5)
        return False

    # -- the registration
    def may_register(self):
        now = time.monotonic()
        self.made = [t for t in self.made if now - t < 6 * 3600]
        return now >= self.ways.closed and (not self.made or now - self.made[-1] > NEW_GAP) and len(self.made) < NEW_MOST and \
            (self.keys is None or self.ways.may_register(now))

    def register(self):
        """new keys (one worker at a time asks for them); the old registration is given back, so that none is left behind at Cloudflare"""
        first = self.keys is None

        def count():
            self.made.append(time.monotonic())
            if not first:
                self.ways.made.append(time.monotonic())
        with Client() as c:
            if os.path.exists(os.path.join(self.files, "reg.json")):
                try:
                    c.give_back(self.files)
                except (RuntimeError, OSError, subprocess.TimeoutExpired) as ex:
                    say("w%d: the old registration stays: %s" % (self.n, str(ex)[:120]))
            made = len(self.made)
            try:
                self.keys = c.register(self.files, count)
                self.ways.pause = 0
            except Exception:
                if len(self.made) == made:           # Cloudflare made none (it takes a few at a time from one machine)
                    self.ways.refused()
                raise

    # -- the steps
    def begin(self):
        """at the start: the tunnel that is there, else one with the keys kept, else new keys"""
        if self.keys is None:
            try:
                self.keys = Client.keys(self.files)
            except (OSError, ValueError):
                if not self.may_register():
                    return False
                self.tell(None)
                self.register()
        if self.there() and self.works(1):
            return True
        return self.again()

    def again(self):
        """the tunnel anew, through another of Cloudflare's entries: often another address"""
        self.turn += 1
        self.up()
        ok = self.works()
        if not ok:
            self.tell(None)
        return ok

    def new(self):
        if not self.may_register():
            say("w%d: no new registration, there were enough" % self.n)
            return False
        self.tell(None)
        self.register()
        return self.again()

    def look(self):
        """every LOOK seconds; returns the seconds until the next time"""
        with self.lk:
            if self.ip is None:
                ok = self.begin()
            else:
                late = time.monotonic() - self.traced > TRACE
                ok = self.silent() < SILENT and (not late or self.works(2))
            if ok:
                if self.bad:
                    say("w%d works again" % self.n)
                self.bad = 0
                return LOOK
            self.bad += 1
            if self.ip is not None:
                say("w%d: nothing goes through" % self.n)
                self.tell(None)
            # a registration is given up only after all the entries were tried, and only when others work: with none of
            # them working it is this machine's network, and new registrations would change nothing
            if self.bad % 8 == 0 and self.ways.others_work(self) and self.new():
                self.bad = 0
                return LOOK
            return min(120, 2 ** min(self.bad, 7))

    def watch(self):
        while True:
            try:
                wait = self.look()
            except Exception as ex:                # one tunnel's trouble stays its own
                self.bad += 1
                self.tell(None)
                wait = min(300, 5 * 2 ** min(self.bad, 6))
                say("w%d: %s; again in %d s" % (self.n, str(ex)[:200], wait))
            time.sleep(wait)

    def order(self, what):
        """from the worker: YouTube refuses this address"""
        with self.lk:
            if self.keys is None:
                return None
            try:
                (self.new if what == "new" else self.again)()
            except Exception as ex:
                self.tell(None)
                say("w%d: %s: %s" % (self.n, what, str(ex)[:200]))
            return self.ip


class Ways:
    def __init__(self, ns):
        self.made, self.pause, self.closed = [], 0, 0.0      # closed: no registration before then, for none of them
        self.all = {n: Way(n, self) for n in ns}
        self.threads = {}

    def may_register(self, now):
        # (what each needs at its first start doesn't count)
        self.made = [t for t in self.made if now - t < 3600]
        return len(self.made) < ALL_MOST

    def refused(self):
        """Cloudflare doesn't register any more just now: all of them wait, longer each time"""
        self.pause = min(1800, max(60, self.pause * 2))
        self.closed = time.monotonic() + self.pause
        say("no registrations for %d s" % self.pause)

    def others_work(self, me):
        return len(self.all) == 1 or any(w.ip for w in self.all.values() if w is not me)

    def keep(self):
        """a thread for each, begun again should one ever end"""
        for n, w in self.all.items():
            t = self.threads.get(n)
            if not t or not t.is_alive():
                self.threads[n] = t = threading.Thread(target=w.watch, name="w%d" % n, daemon=True)
                t.start()

    def state(self):
        return {"ok": True, "up": [n for n, w in self.all.items() if w.ip], "ip": {str(n): w.ip for n, w in self.all.items() if w.ip}}


def handler(ways):
    class H(http.server.BaseHTTPRequestHandler):
        timeout = 30

        def do_GET(self):
            u = urllib.parse.urlsplit(self.path)
            x = urllib.parse.parse_qs(u.query).get("x", [""])[0]
            w = ways.all.get(int(x)) if x.isdigit() else None
            if u.path == "/health":
                code, body = 200, ways.state()
            elif u.path in ("/again", "/new") and w:
                ip = w.order(u.path[1:])
                code, body = (200, {"ip": ip}) if ip else (503, {"ip": None})
            else:
                code, body = 404, {}
            b = json.dumps(body).encode()
            self.send_response(code)
            self.send_header("Content-Length", str(len(b)))
            self.end_headers()
            self.wfile.write(b)

        def log_message(self, *_):
            pass
    return H


def main():
    a, _, b = (os.environ.get("HT_WAYS") or "1").partition("-")
    ns = range(int(a), int(b or a) + 1)
    os.makedirs(os.path.join(DIR, "from"), mode=0o755, exist_ok=True)
    os.chmod(DIR, 0o711)                           # (the workers read from/ and nothing else)
    os.umask(0o022)
    run("ip", "-6", "addr", "replace", NOBODY + "/128", "dev", "lo")
    ways = Ways(ns)
    # what a container before this one said is no longer true; the tunnels this program itself left behind are
    for w in ways.all.values():
        try:
            w.keys = Client.keys(w.files)
        except (OSError, ValueError):
            pass
        if not w.keys or not w.there():
            w.tell(None)
    srv = http.server.ThreadingHTTPServer(("127.0.0.1", PORT), handler(ways))
    srv.daemon_threads = True
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    say("%d tunnels, %s ... w%d" % (len(ns), "w%d" % ns[0], ns[-1]))
    while True:
        ways.keep()
        time.sleep(5)


if __name__ == "__main__":
    main()
