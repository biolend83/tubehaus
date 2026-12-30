"""Kept-open connections behind a tunnel (HT_YT_FROM): once the tunnel is made anew they are dead without saying so, and
aren't used again. And what a worker changed counts on when it begins again."""
import json
import os
import pathlib
import subprocess
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent
CODE = """
import json, os, sys, time
sys.path.insert(0, %r)
from tubehaus.core import base, warp
from tubehaus.streams import googlevideo as g, live_pull as l
from tubehaus.youtube import client as c
F = os.environ["HT_YT_FROM"]
def tunnel(n):
    with open(F, "w") as fh: fh.write("fd00::7\\n%%d\\n" %% n)
class Sock:
    def settimeout(self, t): pass
    def close(self): pass
def conn():
    x = base.yt_conn("a.googlevideo.com", 5); x.way = base._way(); x.sock = Sock(); return x
tunnel(1)
out = {"from": base.way_from(), "hist": len(warp.rot_hist)}
a, b = conn(), conn()
g._gv_keep("h", a); c._it_idle.put(b)
out["same"] = [g._gv_conn("h", 5)[0] is a, c._it_conn(5)[0] is b]
g._gv_keep("h", a); c._it_idle.put(b); l.GV_POOL.idle["a.googlevideo.com"] = [conn()]
tunnel(2)
x, y = g._gv_conn("h", 5), c._it_conn(5)
out["anew"] = [x[0] is not a and not x[1], y[0] is not b and not y[1], a.sock is None and b.sock is None]
class New(Exception): pass
def made(*_): raise New()
l.yt_conn = made
try: l.GV_POOL.get("https://a.googlevideo.com/x")
except New: out["live"] = True
os.remove(F)
try: base.way_from()
except OSError: out["down"] = True
print(json.dumps(out))
"""


class Pools(unittest.TestCase):
    def test_connections_of_a_tunnel_that_was_made_anew(self):
        with tempfile.TemporaryDirectory(prefix="tubehaus-pools-") as d:
            with open(os.path.join(d, "rotated.json"), "w") as fh:
                json.dump([1.0, 2.0, 3.0], fh)
            env = dict(os.environ, HT_STATE=d, HT_YT_FROM=os.path.join(d, "w1"), HT_WARP_CTL="http://127.0.0.1:9/?x=1", PYTHONUTF8="1")
            r = subprocess.run([sys.executable, "-c", CODE % str(ROOT / "server")], env=env, capture_output=True, text=True, timeout=50)
            self.assertEqual(r.returncode, 0, r.stderr[-2000:])
            o = json.loads(r.stdout.strip().splitlines()[-1])
            self.assertEqual(o, {"from": "fd00::7", "hist": 3, "same": [True, True], "anew": [True, True, True], "live": True, "down": True})


if __name__ == "__main__":
    unittest.main()
