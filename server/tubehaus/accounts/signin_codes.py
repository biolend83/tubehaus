"""Signing in a TV or another device with a code."""
import hashlib
import hmac
import ipaddress
import re
import secrets
import threading
import time

from ..core.logs_caches import log
from ..captions.ytdlp import jload
from ..library.library import _req
from .accounts import (
    APP_CODE_CHARS, SESSION_DAYS, USERS, _too_many, app_lock, app_pairs, auth_lk, auth_tries, session_make,
    session_user, signin_note
)

# ---------- signing a device in with a code (a TV, a shared computer), allowed from a phone ----------
# The waiting device asks for a code and shows it with a QR code of <server>/activate?c=CODE. Someone signed in
# opens that on a phone or computer, sees what is asking and presses Allow; the waiting device, asking every few
# seconds, then gets the normal session cookie. The code is only an address: collecting the session takes a
# secret that only the browser that started it has (an HttpOnly cookie), like RFC 8628's device code and user
# code. Web codes live here, not in app_pairs, so the apps' code-only poll can never hand one out.

CODE_COOKIE = "th_code"
CODE_PATH = "/api/p/auth/code"
CODE_TTL, CODE_MAX, CODE_INTERVAL, CODE_GAP = 600, 2000, 3, 1.0
CODE_KEEP = 30          # seconds an Allow can still be collected: allowed at the very end, and after its first ok
sign_codes = {}         # code -> {"secret": its SHA-256, "exp", "t0", "ip", "dev", "state", "user", "gen", "last", "took"}
code_lock = threading.Lock()
_CGNAT = ipaddress.ip_network("100.64.0.0/10")      # Tailscale / Headscale addresses: a home network too
CODE_BUSY = "Too many people are signing in right now. Please try again in a few minutes"
CODE_WRONG = "This code is wrong or has expired"
CODE_USED = "This code has already been used"
CODE_TOO_MANY = "Too many attempts. Please wait a few minutes"

# what a device says it is, only ever from these lists (nothing the requester wrote reaches the page)
_DEV_SYSTEMS = (
    (r"Tizen", "tv", "Samsung TV"), (r"Web0S|webOS|NetCast", "tv", "LG TV"), (r"AFT[A-Z]", "tv", "Fire TV"),
    (r"CrKey", "tv", "Chromecast"), (r"Android ?TV|Google ?TV|BRAVIA|TubeHausTV|HomeTubeTV", "tv", "Android TV"),
    (r"SMART-TV|SmartTV|HbbTV", "tv", "Smart TV"), (r"iPhone|iPod", "phone", "iPhone"), (r"iPad", "tablet", "iPad"),
    (r"Android.*Mobile", "phone", "Android"), (r"Android", "tablet", "Android"), (r"Windows", "computer", "Windows"),
    (r"CrOS", "computer", "ChromeOS"), (r"Macintosh|Mac OS X", "computer", "macOS"), (r"Linux|X11", "computer", "Linux"),
)
_DEV_BROWSERS = (
    (r"TubeHaus|HomeTube", "TubeHaus"), (r"Edg(e|A|iOS)?/", "Edge"), (r"SamsungBrowser", "Samsung Internet"),
    (r"OPR/|Opera|OPiOS", "Opera"), (r"Firefox/|FxiOS", "Firefox"), (r"Chrome/|CriOS|Chromium", "Chrome"),
    (r"Safari/", "Safari"),
)


def _device_of(ua):
    """[kind, system, browser] from a User-Agent, each from the lists above or None"""
    ua = str(ua or "")[:300]
    kind = system = browser = None
    for rx, k, s in _DEV_SYSTEMS:
        if re.search(rx, ua, re.I):
            kind, system = k, s
            break
    for rx, b in _DEV_BROWSERS:
        if re.search(rx, ua, re.I):
            browser = b
            break
    return [kind, system, browser]


def _ip(a):
    try:
        a = ipaddress.ip_address(str(a or "").split("%")[0])
    except ValueError:
        return None
    return getattr(a, "ipv4_mapped", None) or a


def _near(a, b):
    """whether two addresses look like the same network (a hint, never a lock); None when one can't be read"""
    x, y = _ip(a), _ip(b)
    if x is None or y is None:
        return None
    home = lambda i: i.is_private or i.is_loopback or i.is_link_local or (i.version == 4 and i in _CGNAT)
    if x == y:
        # one home address for both is what a proxy in front that hides the visitors looks like (nginx -> Caddy
        # without trusted_proxies): every visitor, a phisher abroad too, would be "the same network". No hint then
        return None if home(x) else True
    if home(x) and home(y):
        return True
    if x.version != y.version:
        return False
    bits = 24 if x.version == 4 else 64
    return ipaddress.ip_network(f"{x}/{bits}", strict=False) == ipaddress.ip_network(f"{y}/{bits}", strict=False)


def _net_key(ip):
    """an IPv4 address as it is, an IPv6 one as its /64 (one home connection has a whole /64 of them)"""
    a = _ip(ip)
    if a is None:
        return str(ip or "")[:64]
    if a.version == 6:
        return str(ipaddress.ip_network(f"{a}/64", strict=False))
    return str(a)


def _tries_over(key, limit, window):
    """_too_many's question without counting this one"""
    now = time.time()
    with auth_lk:
        return len([t for t in auth_tries.get(key, []) if now - t < window]) >= limit


def _code_norm(c):
    return re.sub(r"[^A-Z0-9]", "", str(c or "").upper())[:8]


def _code_tidy(now):
    for k in [k for k, v in sign_codes.items() if v["exp"] < now]:
        del sign_codes[k]


def _code_mine(cookie, now):
    """(code, entry) for this browser's th_code cookie, or (None, None); under code_lock"""
    m = re.fullmatch(r"([A-Z2-9]{8})\.([A-Za-z0-9_-]{43})", str(cookie or ""))
    if not m:
        return None, None
    v = sign_codes.get(m[1])
    if not v or not hmac.compare_digest(hashlib.sha256(m[2].encode()).hexdigest(), v["secret"]):
        return None, None
    if v["exp"] < now:
        del sign_codes[m[1]]
        return None, None
    return m[1], v


def code_start(cookie, new, ip, ua):
    """(status, answer, cookie): the same code again for this browser while it has one, else a new one"""
    now = time.time()
    with code_lock:
        code, v = _code_mine(cookie, now)
        # allowed or denied but not yet collected (a reload, a second tab, a TV relaunching the page) counts too: the
        # next poll hands that answer over instead of a new code throwing it away
        if v and not new:
            return 200, {"code": code, "expires_in": round(v["exp"] - now), "interval": CODE_INTERVAL}, None
    if _too_many("code:" + _net_key(ip), 20, 600):
        return 429, {"error": CODE_TOO_MANY}, None
    secret = secrets.token_urlsafe(32)
    with code_lock:
        if code:
            sign_codes.pop(code, None)
        _code_tidy(now)
        if len(sign_codes) >= CODE_MAX:      # never cleared: the codes people are typing right now stay
            return 503, {"error": CODE_BUSY}, None
        code = "".join(secrets.choice(APP_CODE_CHARS) for _ in range(8))
        while code in sign_codes or code in app_pairs:
            code = "".join(secrets.choice(APP_CODE_CHARS) for _ in range(8))
        sign_codes[code] = {"secret": hashlib.sha256(secret.encode()).hexdigest(), "exp": now + CODE_TTL, "t0": now,
                            "ip": ip, "dev": _device_of(ua), "state": "waiting", "user": None, "gen": None, "key": None, "last": 0.0,
                            "took": False}
    # the cookie outlives the code by twice CODE_KEEP: an Allow in its last second is collected with it, and asked for
    # again if that answer got lost
    return 200, {"code": code, "expires_in": CODE_TTL, "interval": CODE_INTERVAL}, (f"{code}.{secret}", CODE_TTL + 2 * CODE_KEEP)


def code_poll(cookie):
    """(status, answer, cookie); answer["cookie"] is the session for the waiting browser once it was allowed"""
    now = time.time()
    with code_lock:
        code, v = _code_mine(cookie, now)
        if not v:
            # no Set-Cookie: this may answer a poll another tab sent before it asked for a new code, and clearing would
            # take that new code's cookie (one name and path per browser). A dead cookie does no harm
            return 404, {"error": "expired"}, None
        if now - v["last"] < CODE_GAP:
            return 429, {"error": "slow down"}, None
        v["last"] = now
        if v["state"] == "waiting":
            return 200, {"state": "waiting", "code": code, "expires_in": round(v["exp"] - now)}, None
        if v["state"] == "denied":
            del sign_codes[code]             # told once
        elif not v["took"]:
            # allowed: asking again with the secret gets it again for CODE_KEEP after this first ok, in case this
            # answer is lost on the way; asking more never stretches that. The answer clears th_code, so once it
            # arrives nothing can ask with it
            v.update(exp=now + CODE_KEEP, took=True)
        user, gen, key = v["user"], v["gen"], v.get("key")
    if v["state"] == "denied":
        return 200, {"state": "denied"}, ("", 0)
    tok = session_make(user, gen, key)
    if session_user(tok) != user:            # the password changed or the account went since it was allowed
        with code_lock:
            sign_codes.pop(code, None)
        return 404, {"error": "expired"}, ("", 0)
    log("auth", "a device signed in with a code", every=0)
    signin_note(user, "code", dev=v.get("dev"))
    return 200, {"state": "ok", "user": user, "cookie": tok}, ("", 0)


def code_cancel(cookie):
    with code_lock:
        code, v = _code_mine(cookie, time.time())
        if v:
            del sign_codes[code]
    return 200, {"ok": True}, ("", 0)


def _code_miss(user, ip):
    _too_many("codemiss:" + user, 20, 600)
    _too_many("codemissip:" + _net_key(ip), 40, 600)


def code_decide(what, c, user, ip, gen=None, shown=None, key=None):
    """look / allow / deny for a code typed or scanned on a signed-in device: (status, answer). gen: the session
    generation the request signed in with; shown: the account the confirm page showed, which Allow must match; key: what
    opens the account's library, which the new device gets too (kept in memory until it has it)"""
    if not user:
        return 401, {"error": "Please sign in"}
    # Allow approves only the account the page showed: another tab may have signed this browser in to another one since
    if what == "allow" and shown != user:
        return 409, {"error": "You are signed in to another account now", "user": user}
    # only wrong codes count: allowing several TVs, or reloading after single sign-on, never locks anyone out. A full
    # budget for the network stops only accounts that missed themselves (a guesser does), so someone typing a right
    # code is never held back by others on the same connection
    if _tries_over("codemiss:" + user, 20, 600) or (_tries_over("codemissip:" + _net_key(ip), 40, 600)
                                                    and _tries_over("codemiss:" + user, 1, 600)):
        return 429, {"error": CODE_TOO_MANY}
    c, now = _code_norm(c), time.time()
    if what == "allow":
        # the session was checked before the body was read: a password change meanwhile ("sign out everywhere") wins
        u = jload(USERS, {}).get(user)
        if not u or gen is None or str(u.get("gen", 1)) != str(gen):
            return 401, {"error": "Please sign in"}
        gen = int(gen)
    with code_lock:
        v = sign_codes.get(c)
        if v and v["exp"] >= now:
            if v["state"] != "waiting":      # the first decision stands
                return 409, {"error": CODE_USED}
            if what == "look":
                return 200, {"code": c, "kind": "browser", "device": v["dev"], "app_name": None, "near": _near(v["ip"], ip),
                             "age": int(now - v["t0"]), "expires_in": round(v["exp"] - now), "user": user}
            if what == "allow":         # (allowed in its last seconds, the device can still collect it)
                v.update(state="allowed", user=user, gen=gen, key=key, exp=max(v["exp"], now + CODE_KEEP))
                log("auth", "sign-in code allowed", every=0)
            else:
                v["state"] = "denied"
            return 200, {"ok": True, "kind": "browser"}
    with app_lock:
        a = app_pairs.get(c)
        if a and a["exp"] >= now:
            if a["user"]:
                return 409, {"error": CODE_USED}
            if what == "look":
                t0 = a.get("t0", a["exp"] - 600)
                return 200, {"code": c, "kind": "app", "device": None, "app_name": a["name"], "near": _near(a.get("ip"), ip),
                             "age": int(now - t0), "expires_in": round(a["exp"] - now), "user": user}
            if what == "allow":
                a.update(user=user, gen=gen, key=key, exp=max(a["exp"], now + CODE_KEEP))  # collected through app/poll as before
                log("auth", "sign-in code allowed", every=0)
            else:
                del app_pairs[c]              # apps know no "denied": to them it has expired
            return 200, {"ok": True, "kind": "app"}
    _code_miss(user, ip)
    return 404, {"error": CODE_WRONG}


def code_route(h, p, body):
    """POST /api/p/auth/code/<start|poll|cancel|look|allow|deny> for the handler h"""
    what = p.rsplit("/", 1)[-1]
    if what not in ("start", "poll", "cancel", "look", "allow", "deny"):
        return h.send(404, {"error": "not found"})
    # JSON only: another site's form can't send it, and a script there needs a preflight personal paths never pass
    if (h.headers.get("Content-Type") or "").split(";")[0].strip().lower() != "application/json":
        return h.send(415, {"error": "Send JSON"})
    mine = h.cookie_value(CODE_COOKIE)
    if what == "start":
        st, d, ck = code_start(mine, body.get("new") is True, h.client_ip(), h.headers.get("User-Agent"))
    elif what == "poll":
        st, d, ck = code_poll(mine)
    elif what == "cancel":
        st, d, ck = code_cancel(mine)
    else:
        st, d = code_decide(what, body.get("code"), _req.user, h.client_ip(), _req.gen, body.get("user"),
                            getattr(_req, "key", None))
        return h.send(st, d)
    also = ()
    if ck is not None:
        flags = "HttpOnly; Secure; SameSite=Strict" if h.secure() else "HttpOnly; SameSite=Strict"
        value = re.sub(r"[^A-Za-z0-9_.-]", "", ck[0])
        also = (f"{CODE_COOKIE}={value}; Path={CODE_PATH}; Max-Age={int(ck[1])}; {flags}",)
    session = d.pop("cookie", None)
    if session:
        return h.send_cookie(st, d, session, SESSION_DAYS * 86400, also=also)
    return h.send(st, d, also=also)


def code_activate(h):
    """GET /activate[?c=CODE]: the page that allows a code (the reverse proxy has made sure someone is signed in)"""
    c = re.sub(r"[^A-Za-z0-9]", "", h.qs().get("c", ""))[:8]
    h.send_response(302)
    h.send_header("Location", "/y/activate.html" + ("?c=" + c if c else ""))
    h.send_header("Cache-Control", "no-store")
    h.send_header("Content-Length", "0")
    h.end_headers()
