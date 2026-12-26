"""the rest of the repository after split.py and entry.py: tests, CI, docs. rest.py <repo>"""
import os, re, shutil, sys
R = sys.argv[1] + "/"
def ed(f, *pairs):
    s = open(R + f, encoding="utf8", newline="").read(); crlf = "\r\n" in s; s = s.replace("\r\n", "\n")
    for a, b in pairs:
        assert a in s, (f, a[:80]); s = s.replace(a, b)
    open(R + f, "w", encoding="utf8", newline="").write(s.replace("\n", "\r\n") if crlf else s)
shutil.copy("facade.py.txt", R + "tests/server_modules.py")
shutil.rmtree(R + "server/parts")
ed(".github/workflows/check.yml", ("python3 -m py_compile server/tubehaus_server.py server/parts/*.py", "python3 -m compileall -q server/tubehaus_server.py server/tubehaus"))
ed(".github/workflows/image.yml", ("server/parts/base.py", "server/tubehaus/core/base.py"), ("python3 -m py_compile /app/server/tubehaus_server.py /app/server/parts/*.py", "python3 -m compileall -q /app/server/tubehaus_server.py /app/server/tubehaus"))
ed("docs/architecture.md", ("""`tubehaus_server.py` is the starting point; the program itself is in `server/parts/`, one file per subject
(`engine_video.py`, `library.py`, `handler.py`, ...). They run in order in one namespace, as one program.
""", """`tubehaus_server.py` is the starting point; the program itself is the package `server/tubehaus/`, one module per
subject. The imports at the top of a module say where each name comes from:

| Package | What is in it |
|---|---|
| `core` | Settings (`base.py`), the log, limits, pictures, WARP, stream workers, `--doctor` |
| `youtube` | The engine: YouTube's own answers read here (`client.py`, `video.py`, `tv_client.py`, search, playlists, comments) |
| `streams` | Videos and live streams on their way to the player (`googlevideo.py`, `hls.py`, `live_pull.py`) |
| `captions` | Subtitles, translated ones, live captions |
| `library` | Subscriptions, history, playlists, the feed, saved videos, import and export |
| `recommend`, `music`, `accounts` | Home and Shorts, the Music tab, accounts and the settings page |
| `web` | `handler.py`: every address the server answers; casting and watching together |

- `app.py` starts the server and lists the modules in order. A module imports from earlier ones at its top; the few
  names it needs from a later one are imported inside the function that uses them.
- A setting that can change while the server runs is read through its module (`base.ACCOUNTS`, never
  `from ..core.base import ACCOUNTS`, which would keep the old value).
- The tests reach every module through one object (`tests/server_modules.py`).

"""), ("Requests are handled at the bottom of the file in `class H`", "Requests are handled in `web/handler.py`, in `class H`"),
 ("Settings come from environment variables at the top (`HT_*`", "Settings come from environment variables, read in `core/base.py` (`HT_*`"))
ed("tests/test_server.py", ("""spec = importlib.util.spec_from_file_location(
    "tubehaus_server", pathlib.Path(__file__).resolve().parent.parent / "server" / "tubehaus_server.py")
ts = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ts)
""", "from server_modules import load      # (after the environment above: the settings are read as it loads)\n\nts = load()\n"))
ed("tests/test_trusted_proxies.py", ("""        spec = importlib.util.spec_from_file_location("tubehaus_server_tp", ROOT / "server" / "tubehaus_server.py")
        cls.ts = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(cls.ts)
""", "        from server_modules import load\n        cls.ts = load(\"tubehaus_tp\")\n"), ("   # the parts share the module's namespace", ""), ("server/parts/base.py", "server/tubehaus/core/base.py"))
ed("tests/test_doctor_proxy.py", ("""DOCTOR = Path(__file__).resolve().parents[1] / "server" / "parts" / "doctor.py"
""", """os.environ.setdefault("HT_STATE", tempfile.mkdtemp(prefix="tubehaus-test-"))
os.environ.setdefault("HT_YT_PROXY", "")
os.environ.setdefault("HT_WARP_ROTATE", "0")
"""), ("            namespace = runpy.run_path(str(DOCTOR), init_globals={\n", "            fakes = {\n"),
 ("""                "os": os,
                "re": re,
                "urllib": urllib,
""", ""), ("""b"x" * 10000)),
            })
            with patch("builtins.print"):
                return namespace["doctor"]()""", """b"x" * 10000)),
            }
            ts = load("tubehaus_doctor")
            for name, fake in fakes.items():
                setattr(ts, name, fake)
            with patch("builtins.print"):
                return ts.doctor()"""), ("from pathlib import Path\nimport re\nimport runpy\n", ""), ("import urllib.error\n", "import urllib.error\n\nfrom server_modules import load\n"))
for f in ("tests/test_server.py", "tests/test_trusted_proxies.py"):
    s = open(R + f, encoding="utf8", newline="").read()
    if not re.search(r"^(?!.*import).*importlib\.util\.", re.sub(r"(?m)^ +.*$", "", s), re.M):
        t = re.sub(r"(?m)^import importlib\.util\r?\n", "", s, count=1)
        if "importlib.util." not in re.sub(r"(?ms)^        import importlib\.util.*?(?=^    def )", "", t): open(R + f, "w", encoding="utf8", newline="").write(t)
