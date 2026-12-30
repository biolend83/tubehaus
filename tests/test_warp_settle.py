"""A box's worker whose address YouTube refuses takes one new address for each look, and looks later each time; it is
ready as soon as one works (warp_settle)."""
import os
import pathlib
import subprocess
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent
CODE = """
import sys
sys.path.insert(0, %r)
from tubehaus.youtube import video as v
class Done(Exception): pass
does, answers = [], [True, True, True, False]
v.address_refused = lambda: (does.append("look"), answers.pop(0))[1]
v.warp_rotate = lambda *a, **k: (does.append("change"), True)[1]
v.time = type("T", (), {"sleep": staticmethod(lambda s: does.append("wait")), "time": staticmethod(lambda: 0.0)})
v.warp_settle()
assert does == ["look", "change", "wait"] * 3 + ["look"], does
assert v.settled["ok"] is True
print("ok")
"""


class Settle(unittest.TestCase):
    def test_one_change_for_each_look(self):
        with tempfile.TemporaryDirectory(prefix="tubehaus-settle-") as d:
            f = os.path.join(d, "w1")
            with open(f, "w") as fh:
                fh.write("fd00::7\n1\n")
            env = dict(os.environ, HT_STATE=d, HT_YT_FROM=f, HT_WARP_CTL="http://127.0.0.1:9/?x=1", HT_WARP_ROTATE="1", PYTHONUTF8="1")
            r = subprocess.run([sys.executable, "-c", CODE % str(ROOT / "server")], env=env, capture_output=True, text=True, timeout=50)
            self.assertEqual((r.returncode, r.stdout.strip().splitlines()[-1:]), (0, ["ok"]), r.stderr[-1500:])


if __name__ == "__main__":
    unittest.main()
