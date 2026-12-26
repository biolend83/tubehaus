"""Pictures: YouTube's thumbnails and channel pictures, through this server."""
import http.client
import re
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

from .base import PIC, TLS, YT, YT_PROXY, google_host
from ..recommend.topics import BROWSER_UA

_IMG_CACHE = {}        # url -> (ts, ctype, bytes); insertion order = LRU
_IMG_CACHE_BYTES = 0
_IMG_CACHE_MAX = 512
_IMG_CACHE_MAX_BYTES = 32 * 1024 * 1024
_IMG_CACHE_TTL = 24 * 3600
_IMG_CACHE_LK = threading.Lock()
_IMG_CONNS = {}        # host -> [HTTPSConnection, ...]
_IMG_CONN_LK = threading.Lock()
_IMG_NO_WAY = {}       # host -> until when it goes through YT_PROXY: this server couldn't connect to it directly (#684)


def _img_proxied(host):
    """True when the environment sends https to this host through a proxy (HTTPS_PROXY, minus NO_PROXY)"""
    try:
        return bool(urllib.request.getproxies().get("https")) and not urllib.request.proxy_bypass(host)
    except Exception:
        return False


def _img_fetch_ka(url, timeout=15):
    """Fetch a Google/YouTube image; where this server can't reach the picture servers directly, through YT_PROXY (#684)"""
    host = urllib.parse.urlsplit(url).hostname or ""
    if YT_PROXY and google_host(url) and _IMG_NO_WAY.get(host, 0) > time.time():
        return _img_open(YT, url, timeout)
    try:
        return _img_direct(url, timeout)
    except urllib.error.HTTPError:
        raise                      # an answer, only not a picture
    except OSError:
        if not YT_PROXY:
            raise
        got = _img_open(YT, url, timeout)
        _IMG_NO_WAY[host] = time.time() + 600
        return got


def _img_open(opener, url, timeout):
    r = opener.open(urllib.request.Request(url, headers={"User-Agent": BROWSER_UA}), timeout=timeout)
    return 200, r.headers.get("Content-Type") or "image/jpeg", r.read()


def _img_direct(url, timeout, ua=BROWSER_UA, again=True):
    """Fetch a Google/YouTube image over a kept-alive HTTPS connection per host (avoids a full TCP+TLS handshake
    on every thumbnail). Redirects fall back to PIC so _GoogleOnly() enforces host safety.
    again=False: a new connection that fails isn't tried once more over PIC."""
    if not google_host(url):
        raise ValueError("non-google image host")
    u = urllib.parse.urlsplit(url)
    host = u.hostname or ""
    # a server that reaches the internet only through HTTPS_PROXY: PIC honors it, a bare connection would not
    if _img_proxied(host):
        return _img_open(PIC, url, timeout)
    path = u.path + ("?" + u.query if u.query else "")
    hdrs = {"User-Agent": ua, "Connection": "keep-alive"}
    for attempt in range(2):
        conn = None
        reused = False
        with _IMG_CONN_LK:
            pool = _IMG_CONNS.get(host)
            if pool:
                conn = pool.pop()
                reused = True
        if conn is None:
            conn = http.client.HTTPSConnection(host, timeout=timeout, context=TLS)
        try:
            conn.request("GET", path, headers=hdrs)
            r = conn.getresponse()
            body = r.read()
            status = r.status
            ctype = r.getheader("Content-Type") or "image/jpeg"
            if status in (301, 302, 303, 307, 308):
                conn.close()
                return _img_open(PIC, url, timeout)
            if (r.getheader("Connection") or "").lower() != "close":
                with _IMG_CONN_LK:
                    pool = _IMG_CONNS.setdefault(host, [])
                    if len(pool) < 12:
                        pool.append(conn)
                    else:
                        conn.close()
            else:
                conn.close()
            return status, ctype, body
        except Exception:
            try:
                conn.close()
            except Exception:
                pass
            if reused and attempt == 0:
                with _IMG_CONN_LK:                  # closed by the other side meanwhile: so are the others kept as long
                    old = _IMG_CONNS.pop(host, [])
                for c in old:
                    c.close()
                continue
            if not again:
                raise
            return _img_open(PIC, url, timeout)
    return 502, "text/plain", b""


def _img_cache_get(url, now):
    global _IMG_CACHE_BYTES
    with _IMG_CACHE_LK:
        hit = _IMG_CACHE.get(url)
        if not hit:
            return None
        if now - hit[0] >= _IMG_CACHE_TTL:
            _IMG_CACHE.pop(url, None)
            _IMG_CACHE_BYTES -= len(hit[2])
            return None
        _IMG_CACHE.pop(url, None)
        _IMG_CACHE[url] = hit
        return hit[1], hit[2]


def _img_cache_put(url, now, ctype, body):
    global _IMG_CACHE_BYTES
    if not body or len(body) > 2 * 1024 * 1024:
        return
    with _IMG_CACHE_LK:
        old = _IMG_CACHE.pop(url, None)
        if old:
            _IMG_CACHE_BYTES -= len(old[2])
        _IMG_CACHE[url] = (now, ctype, body)
        _IMG_CACHE_BYTES += len(body)
        while len(_IMG_CACHE) > _IMG_CACHE_MAX or _IMG_CACHE_BYTES > _IMG_CACHE_MAX_BYTES:
            ev = _IMG_CACHE.pop(next(iter(_IMG_CACHE)))
            _IMG_CACHE_BYTES -= len(ev[2])


_IMG_TYPES = {t: t for t in ("image/jpeg", "image/webp", "image/png", "image/gif", "image/avif", "text/plain")}


def eng_img(path):
    """/vi/<id>/<name>.jpg, /vi_webp/..., /ggpht/..., /sb/<i, i9...>/... -> (status, content type, bytes, from YouTube's picture servers"""
    m = re.fullmatch(r"/(vi|vi_webp)/([\w-]{11})/(\w+)\.(jpg|webp)", path.split("?")[0])
    if m:
        name = {"maxres": "maxresdefault"}.get(m.group(3), m.group(3))
        url = "https://i.ytimg.com/%s/%s/%s.%s" % (m.group(1), m.group(2), name, m.group(4))
    elif path.startswith("/ggpht/"):
        url = "https://yt3.ggpht.com/" + path[len("/ggpht/"):]
    else:
        m = re.fullmatch(r"/sb/(i\d?)/(.+)", path.split("?")[0])
        if not m:
            return 404, "text/plain", b"not found"
        url = "https://%s.ytimg.com/sb/%s" % (m.group(1), path.split("/", 3)[3])
    now = time.time()
    cached = _img_cache_get(url, now)
    if cached:
        return 200, cached[0], cached[1]
    try:
        status, ctype, body = _img_fetch_ka(url, timeout=20)
        if status == 200:
            _img_cache_put(url, now, ctype, body)
            return 200, ctype, body
        return status, "text/plain", b""
    except urllib.error.HTTPError as e:
        return e.code, "text/plain", b""
    except Exception:
        return 502, "text/plain", b""
