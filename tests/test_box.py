"""server/box.py and server/sabr/box.mjs: every stream worker of a machine in one program. What may go wrong with one part
(it ends, hangs, can't begin) is done to it here, and the others must not notice."""
import importlib.util
import io
import json
import os
import pathlib
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from unittest import mock

ROOT = pathlib.Path(__file__).resolve().parent.parent


def load(**env):
    with mock.patch.dict(os.environ, {k: str(v) for k, v in env.items()}):
        spec = importlib.util.spec_from_file_location("box_under_test", ROOT / "server" / "box.py")
        m = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(m)
    m.said = []
    m.say = lambda *a: m.said.append(" ".join(map(str, a)))
    return m


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class Proc:
    """a process that does what the test says"""
    def __init__(self):
        self.code, self.killed, self.pid = None, 0, 0

    def poll(self):
        return self.code

    def kill(self):
        self.killed += 1
        self.code = -9

    terminate = kill


class Supervisor(unittest.TestCase):
    def setUp(self):
        self.m = load(HT_BOX_WORKERS=2, HT_BOX_WARP=0)

        class P(self.m.Part):
            def __init__(self, name, port=1):
                super().__init__(name, port)
                self.procs, self.fail, self.agains = [], None, []

            def begin(self, again):
                self.agains.append(again)
                if self.fail:
                    raise self.fail
                self.procs.append(Proc())
                return self.procs[-1]
        self.P = P

    def test_a_part_that_ends_begins_again_later_each_time(self):
        a, b = self.P("a"), self.P("b")
        box = self.m.Box([a, b])
        now = 1000.0
        box.step(now)
        a.next = b.next = 1e9                              # (no checks here)
        waits = []
        for _ in range(9):
            a.procs[-1].code = 1
            box.step(now)
            n, t0 = len(a.procs), now
            while len(a.procs) == n:
                now += 0.25
                box.step(now)
            a.next = 1e9
            waits.append(round(now - t0))
        self.assertEqual(waits[:5], [0, 2, 4, 8, 16])
        self.assertEqual(max(waits), 60)
        self.assertEqual(len(b.procs), 1)
        # after ten good minutes it counts as new
        now += 700
        a.procs[-1].code = 1
        box.step(now)
        box.step(now + 0.25)
        self.assertIsNone(a.procs[-1].code)
        self.assertEqual(a.agains[0], False)
        self.assertEqual(set(a.agains[1:]), {True})

    def test_giving_memory_back_is_no_failure(self):
        a = self.P("a")
        box = self.m.Box([a])
        for i in range(20):
            box.step(100.0 + i)
            a.procs[-1].code = self.m.AGAIN
        box.step(200.0)
        self.assertEqual((len(a.procs), a.fails), (21, 0))

    def test_one_that_cannot_begin_leaves_the_others_alone(self):
        a, b = self.P("a"), self.P("b")
        a.fail = OSError("no memory")
        box = self.m.Box([a, b])
        now = 0.0
        for _ in range(400):
            now += 0.25
            b.next = now + 9
            box.step(now)
        self.assertEqual(len(b.procs), 1)
        self.assertLess(len(a.agains), 10)
        a.fail = None
        box.step(now + 61)
        self.assertEqual(len(a.procs), 1)

    def test_a_strange_error_in_one_part_is_its_own(self):
        a, b = self.P("a"), self.P("b")
        box = self.m.Box([a, b])
        box.step(1.0)
        a.procs[0].poll = mock.Mock(side_effect=RuntimeError("odd"))
        b.procs[0].code = 1
        box.step(2.0)
        box.step(3.0)
        self.assertEqual(len(b.procs), 2)

    def serve(self, answer):
        """a port that answers a check with this, or takes the connection and says nothing (None)"""
        s = socket.socket()
        s.bind(("127.0.0.1", 0))
        s.listen(16)
        self.addCleanup(s.close)

        def go():
            held = []
            while True:
                try:
                    c = s.accept()[0]
                except OSError:
                    return
                held.append(c)
                if answer is not None:
                    c.recv(4096)
                    c.sendall(answer)
                    c.close()
        threading.Thread(target=go, daemon=True).start()
        return s.getsockname()[1]

    def watch(self, port, rounds):
        """rounds checks of a part on this port, with a clock of its own"""
        a = self.P("a", port)
        box = self.m.Box([a])
        now = 10.0
        box.step(now)
        while rounds:
            now = a.next
            box.step(now)
            self.assertIsNotNone(a.ask)
            until = time.time() + 0.5
            while a.ask and time.time() < until:       # a real answer comes in no time
                box.step(now)
                time.sleep(0.005)
            if a.ask:                                  # none: its ten seconds go by
                now += self.m.ANSWER + 1
                box.step(now)
            rounds -= 1
        return a

    def test_one_that_hangs_is_ended(self):
        a = self.watch(self.serve(None), 2)
        self.assertEqual((a.misses, a.procs[0].killed), (2, 0))
        a = self.watch(self.serve(None), 3)
        self.assertEqual(a.procs[0].killed, 1)

    def test_one_that_answers_goes_on_even_when_it_is_busy(self):
        a = self.watch(self.serve(b"HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\n\r\n"), 5)
        self.assertEqual((a.misses, a.procs[0].killed), (0, 0))

    def test_a_closed_port_counts_as_silence(self):
        a = self.watch(free_port(), 3)
        self.assertEqual(a.procs[0].killed, 1)

    def test_a_maker_without_a_token_begins_again_through_another_address(self):
        with tempfile.TemporaryDirectory() as d:
            m = load(HT_BOX_WORKERS=3, HT_STATE=d)
            made = []
            m.deno = lambda script, **e: (made.append(e), Proc())[1]
            k = m.Maker(0)
            self.assertIsNone(k.begin(False))              # no tunnel yet
            os.makedirs(os.path.join(d, "ways", "from"))
            for n in (1, 3):
                open(m.way(n), "w").close()
            ways = []
            for _ in range(3):
                k.proc = k.begin(True)
                ways.append(made[-1]["HT_YT_FROM"])
            self.assertEqual(ways, [m.way(1), m.way(3), m.way(1)])
            yes, no = (b"HTTP/1.1 200 OK\r\n\r\n" + json.dumps({"minter": x}).encode() for x in (True, False))
            t = time.monotonic()
            k.answered(yes, t + 200)
            k.answered(no, t + 430)
            self.assertEqual(k.proc.killed, 0)
            k.answered(no, t + 441)
            self.assertEqual(k.proc.killed, 1)

    def test_only_the_tunnels_may_change_the_network(self):
        m = load(HT_BOX_WORKERS=2, HT_STATE="/data")
        with mock.patch.object(m.subprocess, "Popen") as p:
            m.Tunnels().begin(False)
            self.assertIsNone(p.call_args.kwargs["preexec_fn"])
            for part in (m.Streams(0), m.Maker(0)):
                with mock.patch.object(m.os.path, "exists", return_value=True):
                    part.begin(False)
                self.assertIs(p.call_args.kwargs["preexec_fn"], m.powerless)
        with mock.patch.object(m.ctypes, "CDLL") as c, mock.patch.object(m.ctypes, "get_errno", return_value=1):
            c.return_value.capset.return_value = -1                # refused: then the part doesn't begin at all
            with self.assertRaises(OSError):
                m.powerless()

    def test_all_are_ended_at_the_end(self):
        a, b = self.P("a"), self.P("b")
        b_kill = []
        box = self.m.Box([a, b])
        box.step(1.0)
        b.procs[0].terminate = lambda: None                # one that doesn't listen
        b.procs[0].kill = lambda: b_kill.append(1)
        box.stop()
        box.step(2.0)
        box.end(patience=0.2)
        self.assertEqual((a.procs[0].killed, b_kill), (1, [1]))

    def test_settings_out_of_range(self):
        m = load(HT_BOX_WORKERS="many", HT_BOX_FROM=0)
        self.assertEqual((m.COUNT, list(m.ALL)), (4, [1, 2, 3, 4]))
        m = load(HT_BOX_WORKERS=30, HT_BOX_FROM=90)
        self.assertEqual((m.ALL[0], m.ALL[-1], m.GROUPS, m.MAKERS), (70, 99, 3, 2))
        ports = [m.port_of(n) for n in m.ALL] + [m.streams_port(g) for g in range(99)] \
            + [f(i) for f in (m.maker_port, m.share_port) for i in range(2)] + [m.ways_port()]
        self.assertEqual(len(ports), len(set(ports)))

    def test_lines_of_many_threads_stay_whole(self):
        out = io.StringIO()
        w = self.m.Tagged(out, "w3 ")

        def go(i):
            for _ in range(200):
                print("line", i, "x" * 20, file=w)
        ts = [threading.Thread(target=go, args=(i,)) for i in range(8)]
        [t.start() for t in ts]
        [t.join() for t in ts]
        lines = out.getvalue().splitlines()
        self.assertEqual(len(lines), 1600)
        self.assertEqual({len(x) for x in lines}, {len("w3 line 1 " + "x" * 20)})
        broken = self.m.Tagged(mock.Mock(write=mock.Mock(side_effect=BrokenPipeError)), "w1 ")
        self.assertEqual(broken.write("a\n"), 2)


class CopyOfAProcess(unittest.TestCase):
    """the part that needs Linux, with its calls played here"""
    def setUp(self):
        self.m = load(HT_BOX_WORKERS=2, HT_STATE="/data")

    def test_ending_is_seen_once_and_never_signals_a_strangers_pid(self):
        m = self.m
        with mock.patch.object(m.os, "fork", create=True, return_value=4242), \
                mock.patch.object(m.os, "WNOHANG", 1, create=True), \
                mock.patch.object(m.os, "waitstatus_to_exitcode", lambda s: s >> 8, create=True), \
                mock.patch.object(m.os, "waitpid", create=True) as wait, mock.patch.object(m.os, "kill") as kill:
            wait.return_value = (0, 0)
            c = m.Copy(1, {}, False)
            self.assertIsNone(c.poll())
            c.terminate()
            kill.assert_called_once_with(4242, signal.SIGTERM)
            wait.return_value = (4242, 75 << 8)
            self.assertEqual(c.poll(), 75)
            wait.side_effect = AssertionError("asked again")
            self.assertEqual(c.poll(), 75)
            c.terminate()
            self.assertEqual(kill.call_count, 1)
            wait.side_effect = ChildProcessError
            self.assertEqual(m.Copy(1, {}, False).poll(), 1)

    def test_the_copy_never_goes_on_as_the_program(self):
        m = self.m

        class Left(BaseException):
            pass
        mine, other = mock.Mock(fileno=lambda: 7), mock.Mock()
        env = {}
        for how in (RuntimeError("x"), SystemExit(0), KeyboardInterrupt()):
            with mock.patch.object(m.os, "fork", create=True, return_value=0), mock.patch.object(m.signal, "signal"), \
                    mock.patch.object(m, "powerless") as rights, mock.patch.object(m.ctypes, "CDLL"), mock.patch.dict(os.environ, {"HT_BOX_ID": "kb", "HT_BOX_URL": "https://b.example/"}), \
                    mock.patch.object(m, "serve_worker", side_effect=how), mock.patch.object(m.sys, "stdout", io.StringIO()), \
                    mock.patch.object(m.os, "_exit", side_effect=Left) as out:
                with self.assertRaises(Left):
                    m.Copy(2, {1: other, 2: mine}, True)
                env = dict(os.environ)
            out.assert_called_with(1)
            self.assertTrue(rights.called)                 # a worker can't change the network
        self.assertEqual({k: env[k] for k in ("HT_WORKER_ID", "HT_WORKER_URL", "HT_LISTEN_FD", "HT_AGAIN", "HT_YT_PROXY", "HT_WARP_CTL", "HT_PORT")},
                         {"HT_WORKER_ID": "kb2", "HT_WORKER_URL": "https://b.example/w2", "HT_LISTEN_FD": "7", "HT_AGAIN": "1",
                          "HT_YT_PROXY": "", "HT_WARP_CTL": "http://127.0.0.1:3520/?x=2", "HT_PORT": "3102"})
        self.assertTrue(other.close.called)
        self.assertFalse(mine.close.called)


FAKE = """
const S = JSON.parse(self.name), n = +S.tag.slice(1), mark = Deno.env.get("FAKE_DIR") + "/" + n;
let times = 0; try { times = +Deno.readTextFileSync(mark); } catch {}
Deno.writeTextFileSync(mark, String(times + 1));
let disk = 0;
self.onmessage = (e) => { disk = e.data.disk; };
if (n === 2 && times === 0) throw new Error("bad start");
if (n === 3) await new Promise(() => {});                       // never comes up
const alive = setInterval(() => postMessage("alive"), 100);
Deno.serve({ hostname: "127.0.0.1", port: 0, onListen: ({ port }) => postMessage({ up: port }) }, (r) => {
  const p = new URL(r.url).pathname;
  if (p === "/spin") { setTimeout(() => { for (;;); }, 10); return new Response("spinning"); }
  if (p === "/throw") { setTimeout(() => { throw new Error("late"); }, 10); return new Response("throwing"); }
  if (p === "/reject") { setTimeout(() => { Promise.reject(new Error("nobody waits")); }, 10); return new Response("rejecting"); }
  if (p === "/leave") { postMessage("left"); return new Response("leaving"); }
  return Response.json({ times, disk });
});
"""


@unittest.skipUnless(shutil.which("deno"), "no deno here")
class StreamThreads(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.mkdtemp(prefix="tubehaus-box-")
        fake = pathlib.Path(cls.tmp) / "fake.mjs"
        fake.write_text(FAKE)
        cls.port, cls.ports = free_port(), {}
        cls.p = subprocess.Popen(["deno", "run", "--allow-all", "--quiet", "--no-lock", "--v8-flags=--expose-gc",
                                  str(ROOT / "server" / "sabr" / "box.mjs")], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                 env=dict(os.environ, HT_BOX_PORT=str(cls.port), FAKE_DIR=cls.tmp,
                                          HT_BOX_DIR=cls.tmp + "/sabr", HT_BOX_SCRIPT=fake.as_uri(), HT_BOX_START_MS="1500",
                                          HT_BOX_SILENT_MS="1500", HT_BOX_DISK_MB="900"))
        for _ in range(100):
            try:
                cls.up()
                return
            except OSError:
                time.sleep(0.1)
        raise AssertionError("box.mjs didn't come up")

    @classmethod
    def tearDownClass(cls):
        cls.p.kill()
        cls.p.wait()
        shutil.rmtree(cls.tmp, ignore_errors=True)

    @classmethod
    def get(cls, port, path):
        with urllib.request.urlopen("http://127.0.0.1:%d%s" % (port, path), timeout=8) as r:
            return r.read()

    @classmethod
    def up(cls):
        return json.loads(cls.get(cls.port, "/health"))["up"]

    def begin(self, n):
        self.ports[n] = int(self.get(self.port, "/start?x=%d" % n))

    def at(self, n, path="/"):
        return self.get(self.ports[n], path)

    def gone(self, n, s=6):
        until = time.time() + s
        while n in self.up():
            self.assertLess(time.time(), until, "still there")
            time.sleep(0.05)

    def test_threads_fail_alone(self):
        self.begin(1)
        # many at once make one thread
        ts = [threading.Thread(target=self.begin, args=(4,)) for _ in range(12)]
        [t.start() for t in ts]
        [t.join() for t in ts]
        self.assertEqual(json.loads(self.at(4))["times"], 0)
        self.begin(2)                                      # fails the first time: begun again before anyone hears of it
        self.assertEqual(json.loads(self.at(2))["times"], 1)
        self.assertEqual(json.loads(self.at(1))["disk"], 300)      # three of them share 900 MB
        for how in ("/throw", "/reject", "/spin", "/leave"):
            self.at(4, how)
            self.gone(4)
            self.assertEqual(json.loads(self.at(1))["times"], 0, how)     # the others never stopped
            self.begin(4)
            self.at(4)
        with self.assertRaises(urllib.error.HTTPError) as e:      # one that never comes up: said, not waited for
            self.begin(3)
        self.assertEqual(e.exception.code, 503)
        e.exception.close()
        self.assertNotIn(3, self.up())
        self.assertIsNone(self.p.poll())
        for bad in ("/start?x=0", "/start?x=100", "/start?x=a", "/start"):
            with self.assertRaises(urllib.error.HTTPError) as e:
                self.get(self.port, bad)
            e.exception.close()


if __name__ == "__main__":
    unittest.main()
