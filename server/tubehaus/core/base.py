"""What everything else builds on: settings from the environment and config.json, addresses, openers, JSON files."""
import http.client
import json
import os
import re
import socket
import ssl
import threading
import urllib.error
import urllib.parse
import urllib.request

SERVER_DIR = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))      # server/, with sabr/ and ejs/

# glibc gives each thread that allocates its own malloc arena (up to 8 per core) and keeps what is freed in
# one for that arena's later use: with the many short-lived worker threads here, the server's memory grew
# to the sum of every arena's high point (32 arenas, ~450 MB on a NAS). Two are plenty for a server that
# mostly waits on YouTube. Set here, before any thread exists; MALLOC_ARENA_MAX in the environment still
# wins. macOS, Windows and musl have neither call, and there both stay off.
try:
    import ctypes
    _libc = ctypes.CDLL("libc.so.6")
    if "MALLOC_ARENA_MAX" not in os.environ:
        _libc.mallopt(-8, 2)                      # M_ARENA_MAX
    _malloc_trim = _libc.malloc_trim
except (ImportError, OSError, AttributeError):
    _malloc_trim = None


# The settings a server's owner changes on its settings page (/y/server.html), kept in STATE/config.json.
# A value in the environment (.env, docker-compose.yml) wins over the page's and shows there as fixed.
SETTING_KEYS = ("HT_PUBLIC_MODE", "HT_ACCOUNTS", "HT_MAX_ACCOUNTS", "HT_GUESTS", "HT_INVITE_ONLY", "HT_SAVED_MAX_GB",
                "HT_MAX_HEIGHT", "HT_MAX_VIEWERS", "HT_RATE_PER_MIN", "HT_NAME", "HT_LOGO", "HT_LINKS", "HT_CLIENT_DEFAULTS", "HT_SUB_LANG", "HT_WHISPER_LANG",
                "HT_OIDC_ISSUER", "HT_OIDC_CLIENT_ID", "HT_OIDC_CLIENT_SECRET", "HT_OIDC_NAME", "HT_OIDC_ONLY")
_CFG = {}


def env(key, default=""):
    v = os.environ.get(key)
    if key in SETTING_KEYS and (v is None or not v.strip()):
        c = _CFG.get(key)
        return default if c is None or str(c) == "" else str(c)
    return default if v is None else v


def env_fixed(key):
    """set in the environment, so the settings page can't change it"""
    if key == "HT_ACCOUNTS" and (os.environ.get("TUBEHAUS_AUTH") or "").strip():
        return True
    return bool((os.environ.get(key) or "").strip())


BIND = (env("HT_BIND", "127.0.0.1"), int(env("HT_PORT", "3010")))
HIST_MAX = 20000                                          # videos the watch history keeps
STATE = env("HT_STATE", "./state")                       # library, subtitle cache
CONFIG = os.path.join(STATE, "config.json")


def _cfg_read():
    try:
        with open(CONFIG, encoding="utf-8") as fh:
            d = json.load(fh)
        return d if isinstance(d, dict) else {}
    except (OSError, ValueError):
        return {}


_CFG = _cfg_read()


def _public_urls():
    """where browsers open TubeHaus, the main address first: HT_PUBLIC_URL (more than one with commas between them),
    then the site addresses Caddy serves (TUBEHAUS_SITE)"""
    out = [u.strip().rstrip("/") for u in env("HT_PUBLIC_URL", "").split(",") if u.strip()]
    for site in env("HT_SITE", "").split(","):
        site = site.strip().rstrip("/")
        if site.startswith(("http://", "https://")):
            out.append(site)
        elif site and not site.startswith((":", "localhost", "*")):
            out.append("https://" + site)
    return list(dict.fromkeys(out)) or ["http://localhost:8080"]


PUBLICS = _public_urls()
PUBLIC = PUBLICS[0]
# YouTube refuses most cloud/VPS addresses ("Sign in to confirm you're not a bot").
# Sending YouTube traffic out through Cloudflare WARP (warp-cli in proxy mode,
# which listens on 127.0.0.1:40000 and speaks HTTP CONNECT) is what makes this work.
YT_PROXY = env("HT_YT_PROXY", "127.0.0.1:40000")        # "" = connect to YouTube directly
# a stream worker of a box (server/box.py) has a tunnel of its own instead (server/ways.py): this file holds the address to
# connect from, and is there only while the tunnel works
YT_FROM = env("HT_YT_FROM", "")
YT_WAY = bool(YT_PROXY or YT_FROM)                      # YouTube is reached through WARP (or a proxy), not directly
WARP_ROTATE = env("HT_WARP_ROTATE", "1") == "1"         # get a new WARP address when YouTube blocks us
SABR = env("HT_SABR", "1")                               # "1": SABR when no other client plays a video, "first": before them, "only": SABR for every video but live and age-restricted ones, "0": never
SABR_PORT = int(env("HT_SABR_PORT", "3033"))             # the SABR helper (server/sabr/sabr.mjs, run by deno), on 127.0.0.1
YTDLP = env("HT_YTDLP", "yt-dlp")
LT = env("HT_LIBRETRANSLATE", "")                        # optional LibreTranslate URL (translation fallback)
WHISPER_BIN = env("HT_WHISPER_BIN", "")                  # whisper.cpp "whisper-cli"; empty = no live captions
WHISPER_MODEL = env("HT_WHISPER_MODEL", "")              # e.g. ggml-base-q5_1.bin


def whisper_needs_base(cpuinfo="/proc/cpuinfo"):
    """Does Linux report missing x86 instructions needed by the image's fast whisper-cli (#479)?
    Keep the current binary when the flags are unknown."""
    try:
        with open(cpuinfo, encoding="utf-8", errors="replace") as f:
            flags = next((ln.split(":", 1)[1].split() for ln in f if ln.startswith("flags")), None)
    except OSError:
        return False
    # Match the options disabled for whisper-cli-base in the Dockerfile. VMs can mask individual flags.
    return flags is not None and not {"avx", "avx2", "fma", "f16c", "bmi2"}.issubset(flags)


# the image carries a second whisper-cli next to it, "<name>-base", built for SSE4.2 only: the one this processor can run
if WHISPER_BIN and os.path.exists(WHISPER_BIN + "-base") and whisper_needs_base():
    WHISPER_BIN += "-base"
# more live-caption engines to choose from in the player, as "name=/path/to/cli,...": each takes whisper-cli's
# arguments (-m -f -l ...) and prints its "[00:00:01.000 --> 00:00:03.000]  text" lines
LIVECC_ALT = env("HT_LIVECC_ALT", "")
YTDL_DIR = env("HT_DOWNLOAD_DIR", "/var/tmp/tubehaus-dl")
# Load limits, so a crowd can't take the server (or your YouTube access) down. 0 = no limit.
def env_int(key, default):
    """An empty or unset variable means the default (docker compose passes unset ones as "")."""
    try:
        return int(env(key, "").strip() or default)
    except ValueError:
        return default


MAX_CONN = env_int("HT_MAX_CONNECTIONS", 256)            # requests handled at the same time
# the key for the usage page (/y/admin.html, public instances); empty = no such page
ADMIN_TOKEN = env("HT_ADMIN_TOKEN", "")
# The visitor's address comes from X-Forwarded-For only when the request came from this machine or a
# private network (a reverse proxy), and it's read from the end, past the proxies' own private
# addresses: the start of that header is whatever the visitor wrote. Proxies with public addresses in
# front (Cloudflare's orange cloud) can't be told from visitors, so say how many there are.
PUBLIC_PROXIES = max(0, env_int("HT_PUBLIC_PROXIES", 0))
MAX_BODY = env_int("HT_MAX_BODY_MB", 64) * 1024 * 1024     # largest request body (a big YouTube history import fits)
def _names(v, n):
    """a name, or one per language as {"ko": "홈튜브", "en": "HomeTube"} (the page picks the visitor's language)"""
    if isinstance(v, dict):
        d = {str(k).strip()[:8]: str(s).strip()[:n] for k, s in v.items() if str(s or "").strip()}
        return d or None
    return str(v or "").strip()[:n] or None


def _name(raw):
    raw = raw.strip()
    if raw.startswith("{"):
        try:
            return _names(json.loads(raw), 40)
        except ValueError:
            print("HT_NAME looks like JSON but is not, used as it is", flush=True)
    return raw[:40] or None


VERSION = "3.1.2"   # this server's release: health() tells it, the web app shows it at the end of its menu


def _links(raw):
    """HT_LINKS: extra menu links, as JSON [{"name": "Home hub", "url": "https://..."}] (or /path on this site);
    a name may be one per language, {"ko": "우리집 허브", "en": "Home hub"}"""
    try:
        items = json.loads(raw) if raw.strip() else []
    except ValueError:
        print("HT_LINKS is not JSON, ignored", flush=True)
        return []
    out = []
    for x in items if isinstance(items, list) else []:
        if not isinstance(x, dict):
            continue
        name, url = _names(x.get("name"), 60), str(x.get("url") or "").strip()[:500]
        if name and re.match(r"(?i)^(https?://|/(?!/))", url):
            out.append({"name": name, "url": url})
    return out[:12]


def _logo(v):
    v = str(v or "").strip()
    return v[:500] if re.match(r"(?i)^(https?://\S+|/(?!/)\S*)$", v) else ""


def _client_defaults(v):
    """the settings a browser opening this server for the first time starts with (#245): {"theme": "dark", ...},
    only plain values under short names"""
    try:
        d = json.loads(v) if isinstance(v, str) else v
    except ValueError:
        return {}
    if not isinstance(d, dict):
        return {}
    out = {}
    for k, x in list(d.items())[:150]:
        if not re.fullmatch(r"[A-Za-z][A-Za-z0-9]{0,39}", str(k)):
            continue
        if x is None or isinstance(x, (bool, int, float)) or isinstance(x, str) and len(x) <= 200:
            out[k] = x
    return out


def _read_settings():
    """the settings (environment, else the settings page's config.json, else the default)"""
    global SUB_LANG, WHISPER_LANG, SAVED_MAX_GB, PUBLIC_MODE, MAX_VIEWERS, RATE_PER_MIN, MAX_HEIGHT, ACCOUNTS, \
        MAX_ACCOUNTS, GUESTS, INVITE_ONLY, NAME, LOGO, LINKS, CLIENT_DEFAULTS
    SUB_LANG = env("HT_SUB_LANG", "en")         # default target of translated subtitles (the app asks for its own language)
    WHISPER_LANG = env("HT_WHISPER_LANG", "auto")
    # videos kept on the server (#126): saved once, they play from here on every device; at most HT_SAVED_MAX_GB
    SAVED_MAX_GB = env_int("HT_SAVED_MAX_GB", 50)
    # Public instance: every visitor keeps their own library in their browser, and the server
    # keeps none. Anything that would be shared between strangers (library, send to TV,
    # server downloads) is switched off.
    PUBLIC_MODE = env("HT_PUBLIC_MODE", "0") == "1"
    MAX_VIEWERS = env_int("HT_MAX_VIEWERS", 0)               # people watching at once (by IP, 3 min window)
    RATE_PER_MIN = env_int("HT_RATE_PER_MIN", 120 if PUBLIC_MODE else 0)   # API requests per IP per minute
    MAX_HEIGHT = env_int("HT_MAX_HEIGHT", 0)                 # highest quality offered to players, e.g. 1080
    # Sign-in required: username + password only, no e-mail. The reverse proxy asks GET /api/p/auth/check
    # before letting anyone in (deploy/Caddyfile.docker does for every request).
    # On a public instance libraries stay in each visitor's browser; on a household server every
    # account has a library of its own on the server. TUBEHAUS_AUTH=none or basic in .env keeps them off.
    auth = (os.environ.get("TUBEHAUS_AUTH") or "").strip()
    ACCOUNTS = auth == "accounts" or (auth not in ("none", "basic") and env("HT_ACCOUNTS", "0") == "1")
    MAX_ACCOUNTS = env_int("HT_MAX_ACCOUNTS", 1000)
    # HT_GUESTS=1 (with accounts, not public): anyone may watch without an account, as on a public instance
    # (their subscriptions and history stay in their browser); signing in gives them their library on the server
    GUESTS = ACCOUNTS and env("HT_GUESTS", "0") == "1" and not PUBLIC_MODE
    # HT_INVITE_ONLY=1 (with accounts): a new account needs an invite from the owner (Settings -> Server settings),
    # by password or single sign-on; the first account, the owner's, never does
    INVITE_ONLY = ACCOUNTS and env("HT_INVITE_ONLY", "0") == "1"
    # The instance's own name in the page title and menu (empty = TubeHaus, in the visitor's language)
    NAME = _name(env("HT_NAME", ""))
    # the instance's own logo in the header instead of the house: an image address (https://... or /path)
    LOGO = _logo(env("HT_LOGO", ""))
    CLIENT_DEFAULTS = _client_defaults(env("HT_CLIENT_DEFAULTS", ""))
    LINKS = _links(env("HT_LINKS", ""))


_read_settings()

lock = threading.Lock()
LIVE_CACHE = {}
GOOGLE_HOSTS = ("youtube.com", "youtu.be", "googlevideo.com", "ytimg.com", "ggpht.com", "googleusercontent.com",
                "google.com", "googleapis.com", "gstatic.com", "cloudflare.com")


def google_host(url):
    """True for an https address on YouTube's or Google's servers (or Cloudflare's, for the WARP check)"""
    u = urllib.parse.urlsplit(url)
    h = (u.hostname or "").lower().rstrip(".")
    return u.scheme == "https" and any(h == d or h.endswith("." + d) for d in GOOGLE_HOSTS)


class _GoogleOnly(urllib.request.HTTPRedirectHandler):
    """The addresses fetched for a visitor (streams, pictures, captions) are YouTube's and Google's. A redirect may
    send one on to another of their servers, never anywhere else: not to this machine, its network or a cloud's
    metadata address."""
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if not google_host(newurl):
            raise urllib.error.HTTPError(req.full_url, code, "redirect to another site refused", headers, fp)
        return super().redirect_request(req, fp, code, msg, headers, newurl)


# One TLS context for https to YouTube and Google through YT, PIC and the kept-open connections: otherwise each request
# or connection builds its own, reads the system's certificates again (~20 ms of CPU on the image's Python 3.11)
# and keeps ~0.8 MB while it stays open. Same checks (certificate, host name); http.client only sets ALPN on
# contexts it makes itself. Not changed after this.
TLS = ssl.create_default_context()
TLS.set_alpn_protocols(["http/1.1"])



def _way():
    """[the address of this worker's tunnel, a number that is another one each time the tunnel is made]; [] while it has none"""
    try:
        with open(YT_FROM) as fh:
            return fh.read().split()
    except OSError:
        return []


def way_from():
    """the address of this worker's tunnel; OSError while it has none"""
    a = _way()
    if not a:
        raise OSError("no way out just now")
    return a[0]


def way_gone(c):
    """was this kept-open connection made through a tunnel that has been made anew since? Then it is dead, and only a
    timeout would say so"""
    return bool(YT_FROM) and getattr(c, "way", None) != _way()


def _connect_from(address, timeout=None, source_address=None):
    """socket.create_connection from the tunnel's address, and from nowhere else: only addresses of its own kind are
    tried, and a tunnel that is gone is an error"""
    src, err = way_from(), None
    fam = socket.AF_INET6 if ":" in src else socket.AF_INET
    for *_, to in socket.getaddrinfo(address[0], address[1], fam, socket.SOCK_STREAM)[:3]:
        s = socket.socket(fam, socket.SOCK_STREAM)
        try:
            s.settimeout(min(timeout, 10) if isinstance(timeout, (int, float)) else 10)      # (no answer in 10 s: the next one)
            s.bind((src, 0))
            s.connect(to)
            s.settimeout(timeout if isinstance(timeout, (int, float)) else None)
            return s
        except OSError as ex:
            err = ex
            s.close()
    raise err or OSError("no address for " + address[0])


class _FromWay(http.client.HTTPSConnection):
    def __init__(self, *a, **kw):
        super().__init__(*a, **kw)
        self._create_connection = _connect_from

    def connect(self):
        self.way = _way()                    # (before it: should the tunnel change meanwhile, it counts as gone)
        super().connect()


class _WayHandler(urllib.request.HTTPSHandler):
    def https_open(self, req):
        return self.do_open(_FromWay, req, context=TLS)


def yt_conn(host, timeout):
    """a new https connection to one of YouTube's servers (not open yet), the way everything to YouTube goes: from the
    worker's tunnel, through YT_PROXY, or straight"""
    if YT_FROM:
        return _FromWay(host, 443, timeout=timeout, context=TLS)
    if YT_PROXY:
        ph, _, pp = YT_PROXY.rpartition(":")
        c = http.client.HTTPSConnection(ph, int(pp), timeout=timeout, context=TLS)
        c.set_tunnel(host, 443)
        return c
    return http.client.HTTPSConnection(host, 443, timeout=timeout, context=TLS)


def ytdlp_way():
    """yt-dlp's options for the same way"""
    if YT_FROM:
        return ["--source-address", way_from()]
    return ["--proxy", "http://" + YT_PROXY] if YT_PROXY else []


# every request to YouTube itself goes that way
YT = urllib.request.build_opener(urllib.request.ProxyHandler(
    {"http": "http://" + YT_PROXY, "https": "http://" + YT_PROXY} if YT_PROXY and not YT_FROM else {}), _GoogleOnly(),
    _WayHandler(context=TLS) if YT_FROM else urllib.request.HTTPSHandler(context=TLS))
# YouTube's pictures and get()'s pages, straight (not through YT_PROXY), with the same rule for redirects
PIC = urllib.request.build_opener(_GoogleOnly(), urllib.request.HTTPSHandler(context=TLS))
# inside live playlists the addresses start at the root: players resolve them against the address they asked,
# so live still plays when HT_PUBLIC_URL doesn't match the address people open (it was absolute, and a server
# reached by another name or left at the default http://localhost:8080 loaded forever)
LIVE_ORIGIN = ""
LIVE_BASE = LIVE_ORIGIN + "/api/p/live/s/"   # + base64url(segment url) + ".ts"; proxies re-decode %-escapes
