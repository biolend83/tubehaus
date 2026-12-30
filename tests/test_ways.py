"""server/ways.py: a WARP tunnel for each worker, in the kernel. The kernel, Cloudflare and its client are played here."""
import base64
import importlib.util
import json
import os
import pathlib
import re
import shutil
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
import http.server
from unittest import mock

ROOT = pathlib.Path(__file__).resolve().parent.parent


def key(i):
    return base64.b64encode(bytes([i]) * 32).decode()


class World:
    """what the commands of ways.py would find: links, rules, routes; which entries of Cloudflare's answer"""

    def __init__(self, m, tmp):
        self.m, self.links, self.rules, self.tables, self.log = m, {}, {}, {}, []
        self.wg = True
        self.shut, self.net, self.registered, self.given, self.fail = set(), True, 0, 0, None
        self.client = os.path.join(tmp, "client")

    def run(self, *c, timeout=15, feed=None, check=True):
        self.log.append(" ".join(c))
        if self.fail and self.fail in " ".join(c):
            raise RuntimeError(self.fail + " failed")
        c = [x for x in c if x != "-6"]
        if c[0] == "warp-cli":
            return self.cli(c[2:])
        if c[:3] == ["ip", "link", "del"]:
            if self.links.pop(c[3], None) is not None:
                for t in self.tables.values():
                    t.discard(c[3])
        elif c[:3] == ["ip", "link", "add"]:
            assert c[3] not in self.links
            self.links[c[3]] = {}
        elif c[:3] == ["ip", "addr", "add"]:
            self.links[c[5]]["from"] = c[3].split("/")[0]
        elif c[:3] == ["ip", "addr", "show"]:
            if c[4] not in self.links:
                raise RuntimeError("no device")
            return self.links[c[4]].get("from", "")
        elif c[:3] == ["ip", "rule", "del"]:
            if c[4] not in self.rules:
                raise RuntimeError("no rule")
            del self.rules[c[4]]
        elif c[:3] == ["ip", "rule", "add"]:
            self.rules[c[8]] = (c[4], c[6])
        elif c[:3] == ["ip", "route", "replace"]:
            self.tables.setdefault(c[c.index("table") + 1], set()).add("unreachable" if c[3] == "unreachable" else c[5])
        elif c[:2] == ["wg", "set"]:
            assert feed.strip()
            self.links[c[2]].update(peer=c[6], entry=c[8])
        elif c[:2] == ["wg", "show"]:
            if c[2] not in self.links:
                raise RuntimeError("no device")
            x = self.links[c[2]]
            return x.get("peer", "") if c[3] == "peers" else "%s\t%d\n" % (x["peer"], time.time() - (5 if self.good(x) else 999))
        return ""

    def cli(self, a):
        if a[0] == "registration" and not self.net:
            raise RuntimeError("no network")
        if a[:2] == ["registration", "new"]:
            self.registered += 1
            i = self.registered
            self.i = i
            json.dump({"secret_key": "A" * 184}, open(self.client + "/reg.json", "w"))
            json.dump({"public_key": "PEM", "interface": {"v6": "2606:4700:110::%x" % i}, "endpoints": []}, open(self.client + "/conf.json", "w"))
        if a[:2] == ["tunnel", "protocol"]:
            if not os.path.exists(self.client + "/reg.json"):
                raise RuntimeError("Missing registration")
            if self.wg:
                conf = json.load(open(self.client + "/conf.json"))
                json.dump({"secret_key": key(self.i)}, open(self.client + "/reg.json", "w"))
                json.dump(dict(conf, public_key=key(99)), open(self.client + "/conf.json", "w"))
        if a[:2] == ["registration", "delete"]:
            assert os.path.exists(self.client + "/reg.json")
            self.given += 1
        return ""

    def good(self, x):
        return self.net and x.get("entry") not in self.shut

    def trace(self, src, timeout=8):
        # as the kernel would send it: by the rule for this address, to the way in its table
        for frm, table in self.rules.values():
            if frm == src:
                for dev in self.tables.get(table, set()) - {"unreachable"}:
                    if self.links[dev].get("from") == src and self.good(self.links[dev]):
                        return "104.28.0.1 " + self.links[dev]["entry"]
        return None


class Ways(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="tubehaus-ways-")
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.m = self.load()
        self.w = World(self.m, self.tmp)
        self.plug(self.m)
        self.now = 1000.0

    def load(self):
        with mock.patch.dict(os.environ, {"HT_WAYS_DIR": self.tmp + "/ways"}):
            spec = importlib.util.spec_from_file_location("ways_under_test", ROOT / "server" / "ways.py")
            m = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(m)
        os.makedirs(self.tmp + "/ways/from", exist_ok=True)
        return m

    def plug(self, m):
        m.said, m.say = [], lambda *a: m.said.append(" ".join(map(str, a)))
        m.CLIENT, m.run, m.trace = self.w.client, self.w.run, self.w.trace
        m.subprocess = mock.Mock(wraps=m.subprocess, Popen=lambda *a, **k: mock.Mock(poll=lambda: None, wait=lambda *_: 0))
        m.time = mock.Mock(wraps=time, sleep=lambda s: None, monotonic=lambda: self.now)

    def file(self, n):
        try:
            return open(self.tmp + "/ways/from/w%d" % n).read().split()[0]
        except OSError:
            return None

    def number(self, n):
        return int(open(self.tmp + "/ways/from/w%d" % n).read().split()[1])

    def test_first_start_registers_each_once(self):
        ways = self.m.Ways(range(1, 31))
        for w in ways.all.values():
            self.assertEqual(w.look(), self.m.LOOK)
        self.assertEqual((self.w.registered, self.w.given), (30, 0))
        self.assertEqual(len({self.file(n) for n in range(1, 31)}), 30)
        self.assertEqual(ways.state()["up"], list(range(1, 31)))
        self.assertEqual(os.listdir(self.w.client), [])                 # the client leaves nothing lying around

    def test_a_first_start_without_a_network(self):
        ways = self.m.Ways([1, 2])
        self.w.net = False
        asked = lambda: sum("registration new" in x for x in self.w.log)
        with self.assertRaises(RuntimeError):
            ways.all[1].look()
        for _ in range(9):                                              # one was told no: the others don't ask either
            for w in ways.all.values():
                self.assertLessEqual(w.look(), 120)
        self.assertEqual(asked(), 1)
        for i in range(200):                                            # and later each time: 20 h, and few questions
            self.now += 360
            for w in ways.all.values():
                try:
                    w.look()
                except RuntimeError:
                    pass
        self.assertLess(asked(), 50)
        self.w.net = True
        self.now += 1801
        self.assertEqual([w.look() for w in ways.all.values()], [self.m.LOOK] * 2)
        self.assertEqual((self.w.registered, ways.pause), (2, 0))

    def test_registrations_of_no_use_are_given_back_and_few(self):
        w = self.m.Ways([1]).all[1]
        self.w.wg = False                                               # Cloudflare gives keys for something else
        for _ in range(100):
            self.now += 60
            try:
                w.look()
            except RuntimeError as ex:
                self.assertIn("WireGuard", str(ex))
        self.assertLessEqual(self.w.registered, 3)
        self.assertEqual(self.w.given, self.w.registered)

    def test_the_dead_end_comes_before_the_way(self):
        w = self.m.Ways([4]).all[4]
        w.look()
        kinds = [next((k for k in ("unreachable", "rule add", "link add", "addr add", "route replace default") if k in x), None) for x in self.w.log]
        self.assertEqual([k for k in kinds if k], ["unreachable", "rule add", "link add", "addr add", "route replace default"])
        self.assertEqual(self.w.tables["51004"], {"unreachable", "w4"})
        self.w.run("ip", "link", "del", "w4")
        self.assertEqual(self.w.tables["51004"], {"unreachable"})       # gone: nothing goes out another way

    def test_begun_again_it_finds_its_tunnels(self):
        self.m.Ways([1, 2]).all[1].look()
        self.w.log.clear()
        w = self.m.Ways([1, 2]).all[1]
        w.look()
        self.assertEqual(self.w.registered, 1)
        self.assertFalse([x for x in self.w.log if "link" in x], "the tunnel was left alone")
        self.w.links.clear()                                            # a new container: the keys stay
        w = self.m.Ways([1, 2]).all[1]
        self.assertEqual(w.look(), self.m.LOOK)
        self.assertEqual(self.w.registered, 1)

    def test_a_tunnel_that_falls_silent_takes_another_entry(self):
        w = self.m.Ways([1, 2]).all[1]
        w.look()
        self.w.shut.add(w.entry())
        self.assertLess(w.look(), 5)
        self.assertIsNone(self.file(1))                                 # nobody is sent there meanwhile
        w.look()
        self.assertIsNotNone(self.file(1))
        self.assertEqual((self.w.registered, w.bad), (1, 0))

    def test_no_new_registrations_when_the_network_is_down(self):
        ways = self.m.Ways(range(1, 9))
        for w in ways.all.values():
            w.look()
        self.w.net = False
        for _ in range(60):
            self.now += 60
            for w in ways.all.values():
                w.look()
        self.assertEqual((self.w.registered, ways.state()["up"]), (8, []))
        self.w.net = True
        for w in ways.all.values():
            self.assertEqual(w.look(), self.m.LOOK)
        self.assertEqual(self.w.registered, 8)

    def test_one_that_cloudflare_no_longer_knows_registers_anew_but_not_for_ever(self):
        ways = self.m.Ways([1, 2])
        for w in ways.all.values():
            w.look()
        a, first = ways.all[1], self.w.registered
        good = self.w.good
        self.w.good = lambda x: good(x) and x.get("from") == ways.all[2].keys["from"]      # nothing of worker 1 ever works again
        for _ in range(400):
            self.now += 120
            a.look()
        # 400 looks in 13 h: three registrations in 6 h at most
        self.assertLessEqual(self.w.registered - first, 9)
        self.assertGreaterEqual(self.w.registered - first, 3)
        self.assertEqual(self.w.given, self.w.registered - first)       # each old one was given back
        self.assertEqual(ways.state()["up"], [2])

    def test_orders_of_a_worker(self):
        ways = self.m.Ways([1, 2])
        a = ways.all[1]
        self.assertIsNone(a.order("again"))                             # before it has keys
        a.look()
        before, frm, no = a.ip, self.file(1), self.number(1)
        a.look()
        self.assertEqual(self.number(1), no)                            # the same tunnel: its connections are good
        self.assertNotEqual(a.order("again"), before)
        self.assertEqual(self.file(1), frm)                             # the address here stays; that the connections of
        self.assertGreater(self.number(1), no)                          # before are dead shows in the number
        self.now += 1000
        self.assertTrue(a.order("new"))
        self.assertNotEqual(self.file(1), frm)
        n = self.w.registered
        self.assertIsNotNone(a.order("new"))                            # too soon after the last: it stays as it is
        self.assertEqual(self.w.registered, n)

    def test_trouble_is_kept_to_one(self):
        ways = self.m.Ways([1, 2])
        self.w.fail = "wg set w1 "
        waits = []

        class Enough(BaseException):
            pass

        def sleep(s):
            waits.append(s)
            if len(waits) > 6:
                raise Enough
        self.m.time.sleep = lambda s: None
        a = ways.all[1]
        with mock.patch.object(a, "look", side_effect=OSError("x")), self.assertRaises(Enough):
            self.m.time.sleep = sleep
            a.watch()
        self.assertEqual(waits, [10, 20, 40, 80, 160, 300, 300])
        self.m.time.sleep = lambda s: None
        with self.assertRaises(RuntimeError):
            a.look()
        self.assertEqual(ways.all[2].look(), self.m.LOOK)
        self.assertIsNone(a.order("again"))
        self.w.fail = None
        self.assertTrue(a.order("again"))

    def test_only_registrations_for_wireguard(self):
        ok = {"public_key": key(2), "interface": {"v6": "2606:4700:110::1/128"}, "endpoints": [{"v4": "162.159.192.5:2408", "v6": "x"}, {"v4": None}]}
        got = self.m.read_keys({"secret_key": key(1)}, ok)
        self.assertEqual((got["from"], got["entries"]), ("2606:4700:110::1", ["162.159.192.5:2408"]))
        for reg, conf in (({"secret_key": "A" * 184}, ok), ({}, ok), ({"secret_key": key(1)}, {}), ({"secret_key": key(1)}, dict(ok, public_key="PEM")),
                          ({"secret_key": key(1)}, dict(ok, interface={"v6": "nonsense"}))):
            with self.assertRaises(ValueError):
                self.m.read_keys(reg, conf)

    def test_over_http(self):
        ways = self.m.Ways([1])
        ways.all[1].look()
        srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), self.m.handler(ways))
        self.addCleanup(srv.server_close)
        self.addCleanup(srv.shutdown)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        get = lambda p: json.loads(urllib.request.urlopen("http://127.0.0.1:%d%s" % (srv.server_port, p), timeout=5).read())
        self.assertEqual(get("/health")["up"], [1])
        self.assertTrue(re.match("104", get("/again?x=1")["ip"]))
        self.w.net = False
        for path, code in (("/again?x=1", 503), ("/again?x=2", 404), ("/again?x=", 404), ("/", 404)):
            with self.assertRaises(urllib.error.HTTPError) as e:
                get(path)
            self.assertEqual(e.exception.code, code)
            e.exception.close()


if __name__ == "__main__":
    unittest.main()
