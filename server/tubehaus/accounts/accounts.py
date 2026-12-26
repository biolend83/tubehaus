"""Accounts: sign-up, sign-in and sessions."""
import hashlib
import hmac
import os
import re
import secrets
import threading
import time

from ..core import base, vault
from ..core.base import STATE
from ..core.logs_caches import log
from ..captions.ytdlp import jload, jsave
from ..library.library import YTLIB, _shorts_file, _ytlib_file, lib_lock_files, yt_lock
from ..recommend.shorts import SHORTS, sh_lock

# ---------- accounts: sign-up required on a public instance ----------
# Users live in STATE/users.json as PBKDF2-SHA256 hashes (600k rounds, random salt). A session
# is an HMAC-signed cookie (user, expiry, password generation); the key never leaves the server.

USERS = f"{STATE}/users.json"
SESSION_KEY = f"{STATE}/session.key"
SESSION_DAYS = 30
COOKIE = "th_session"
OIDC_COOKIE = "th_oidc"
auth_lk = threading.Lock()
auth_tries = {}      # key -> [timestamps] for sign-up / login rate limits
basic_fails = {}     # address -> times Caddy's basic_auth refused a password from it (TUBEHAUS_AUTH=basic)
USERNAME = re.compile(r"[a-z0-9_]{3,24}")


def _session_key():
    with auth_lk:
        try:
            with open(SESSION_KEY, "rb") as f:
                k = f.read()
            if len(k) >= 32:
                return k
        except OSError:
            pass
        k = secrets.token_bytes(32)
        os.makedirs(STATE, exist_ok=True)
        fd = os.open(SESSION_KEY, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "wb") as f:
            f.write(k)
        return k


def _pw_hash(password, salt):
    return hashlib.pbkdf2_hmac("sha256", password.encode(), salt, 600_000).hex()


def _too_many(key, limit, window):
    now = time.time()
    with auth_lk:
        hits = [t for t in auth_tries.get(key, []) if now - t < window]
        if len(auth_tries) > 50000:
            # forget only the old entries: clearing everything would let a flood of made-up
            # names wipe the counts of someone who is guessing passwords right now
            for k in [k for k, v in auth_tries.items() if not v or now - v[-1] > 3600]:
                del auth_tries[k]
            if len(auth_tries) > 50000:
                auth_tries.clear()
        if len(hits) >= limit:
            auth_tries[key] = hits
            return True
        hits.append(now)
        auth_tries[key] = hits
        return False


def _token_key():
    return hmac.new(_session_key(), b"library keys in session tokens", hashlib.sha256).digest()


def session_make(user, gen, key=None):
    """key: what opens the account's library (vault); the token carries it, locked with the server's own key"""
    exp = int(time.time()) + SESSION_DAYS * 86400
    msg = f"{user}.{exp}.{gen}"
    if key:
        msg += "." + vault.text(vault.seal(_token_key(), key, msg))
    sig = hmac.new(_session_key(), msg.encode(), hashlib.sha256).hexdigest()
    return f"{msg}.{sig}"


def session_user(token):
    """The user name a session cookie belongs to, or None (bad signature, expired, user gone)."""
    return session_open(token)[0]


def session_open(token):
    """(the user name a session token belongs to, the key of its library), (None, None) for one that isn't good.
    An account whose library is locked since the token was made has to sign in again: this token can't open it"""
    parts = str(token).split(".")
    if len(parts) not in (4, 5):
        return None, None
    user, exp, gen = parts[:3]
    msg = ".".join(parts[:-1])
    good = hmac.new(_session_key(), msg.encode(), hashlib.sha256).hexdigest()
    if not hmac.compare_digest(good.encode(), parts[-1].encode()) or not exp.isdigit() or int(exp) < time.time():
        return None, None
    u = jload(USERS, {}).get(user)
    if not u or str(u.get("gen", 0)) != gen:
        return None, None
    if not u.get("kb"):
        return user, None
    try:
        return user, vault.unseal(_token_key(), vault.blob(parts[3]), ".".join(parts[:3]))
    except Exception:
        return None, None


def library_key(user, pw):
    """the key of the account's library, after its password was found right. The first time (HT_ENCRYPT was just
    switched on) one is made and the library, a plain file until now, is locked with it; the account's other devices
    sign in once more then. None: this account's library isn't locked"""
    u = jload(USERS, {}).get(user) or {}
    if u.get("kb"):
        return vault.open_key(user, pw, u)
    if not vault.on():
        return None
    key = vault.new_key()
    rec = vault.lock_key(user, pw, key)
    with auth_lk:
        users = jload(USERS, {})
        if user not in users:
            return None
        now = dict(users[user])
        if not now.get("kb"):
            users[user].update(rec)
            jsave(USERS, users)
            os.chmod(USERS, 0o600)
    if now.get("kb"):                            # another sign-in was first: its key is the one
        return vault.open_key(user, pw, now)
    try:
        lib_lock_files(user, key)
        log("auth", "a library is locked with its password now", every=0)
    except Exception as ex:                      # it stays a plain file, read as before; its next change locks it
        log("auth", "library not locked yet: %s" % type(ex).__name__, every=0)
    return key


SIGNINS = f"{STATE}/signins.json"
signin_lk = threading.Lock()
SIGNIN_HOW = ("password", "sign-up", "sso", "code", "app", "everywhere")


def signin_note(user, how, dev=None, app=None):
    """one line in the account's own sign-in history (Settings shows the last 20): when, how and what the device said
    it was, from the fixed lists in signin_codes or an app's own name; no addresses, so nothing about where anyone is"""
    if how not in SIGNIN_HOW or not user:
        return
    rec = {"t": int(time.time()), "how": how}
    if dev and any(dev):
        rec["dev"] = [x if isinstance(x, str) else None for x in list(dev)[:3]]
    if app:
        rec["app"] = re.sub(r"[^\w .()'-]", "", str(app))[:40]
    try:
        with signin_lk:
            d = jload(SIGNINS, {})
            d = d if isinstance(d, dict) else {}
            old = d.get(user) if isinstance(d.get(user), list) else []
            d[user] = [rec] + [x for x in old if isinstance(x, dict)][:19]
            known = set(jload(USERS, {}))
            for k in [k for k in d if k not in known and k != user]:
                del d[k]                         # accounts that are gone take their history with them
            jsave(SIGNINS, d)
            os.chmod(SIGNINS, 0o600)
    except Exception as ex:                      # a history that can't be written never stops a sign-in
        log("auth", "sign-in history not saved: %s" % str(ex)[:120], every=60)


SECURITY = f"{STATE}/security.json"
security_lk = threading.Lock()


def security_note(what, user=None):
    """one line for the owner's security log (server settings): a wrong password, too many tries, an account made,
    changed or deleted. The account's name when it is one of the server's, never what else was typed and no address.
    The same thing again within an hour adds to its count, so a flood of guesses stays one line"""
    try:
        with security_lk:
            d = jload(SECURITY, [])
            d = [x for x in d if isinstance(x, dict)] if isinstance(d, list) else []
            now = int(time.time())
            for x in d[:20]:
                if x.get("what") == what and x.get("user") == user and now - int(x.get("t") or 0) < 3600:
                    if now - int(x["t"]) < 5 and int(x.get("n") or 1) > 100:
                        return                          # (not a write to the disk for every one of them)
                    x.update(t=now, n=int(x.get("n") or 1) + 1)
                    d.remove(x)
                    d.insert(0, x)
                    break
            else:
                d.insert(0, {"t": now, "what": what, "user": user, "n": 1})
            jsave(SECURITY, d[:200])
            os.chmod(SECURITY, 0o600)
    except Exception as ex:                             # never in the way of a sign-in
        log("auth", "security log not saved: %s" % str(ex)[:120], every=60)


def security_list():
    d = jload(SECURITY, [])
    return [x for x in d if isinstance(x, dict)][:200] if isinstance(d, list) else []


def signin_list(user):
    d = jload(SIGNINS, {})
    v = d.get(user) if isinstance(d, dict) else None
    return [x for x in v if isinstance(x, dict)][:20] if isinstance(v, list) else []


def auth_end_all(user):
    """Sign out everywhere: a new session generation ends every cookie, app token, code-signed TV and remembered app
    password of the account at once, and sign-ins that were allowed but not yet collected with them"""
    if not user:
        return 401, {"error": "Please sign in"}
    with auth_lk:
        users = jload(USERS, {})
        if user not in users:
            return 401, {"error": "Please sign in"}
        users[user]["gen"] = int(users[user].get("gen", 1)) + 1
        jsave(USERS, users)
        os.chmod(USERS, 0o600)
    with app_lock:
        for k in [k for k, v in app_pairs.items() if v.get("user") == user]:
            del app_pairs[k]
    log("auth", "signed out everywhere", every=0)
    signin_note(user, "everywhere")
    return 200, {"ok": True}


# Signing an app in through the browser, for single sign-on (Authentik, ...) or when typing a
# password on a TV is a pain: the app asks for a code and opens this server's page with it; who is
# signed in there (or signs in) presses Allow; the app, asking every few seconds, then gets a session
# token of its own (Authorization: Bearer), which "Sign out everywhere" ends like any other.
app_pairs = {}
app_lock = threading.Lock()
APP_CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"


def app_pair_start(name, ip=None):
    """a new code, or None when 2000 are waiting: never cleared, so a flood can't end the ones people are typing"""
    from .signin_codes import sign_codes
    now = time.time()
    with app_lock:
        for k in [k for k, v in app_pairs.items() if v["exp"] < now]:
            del app_pairs[k]
        if len(app_pairs) >= 2000:
            return None
        code = "".join(secrets.choice(APP_CODE_CHARS) for _ in range(8))
        while code in app_pairs or code in sign_codes:      # (signin_codes: /activate looks in both)
            code = "".join(secrets.choice(APP_CODE_CHARS) for _ in range(8))
        app_pairs[code] = {"exp": now + 600, "t0": now, "ip": ip, "user": None, "gen": None, "key": None,
                           "name": re.sub(r"[^\w .()'-]", "", str(name or ""))[:40] or "an app"}
    return code


def _app_code(c):
    c = re.sub(r"[^A-Z0-9]", "", str(c or "").upper())[:8]
    with app_lock:
        v = app_pairs.get(c)
        return (c, v) if v and v["exp"] >= time.time() else (c, None)


def app_pair_poll(c):
    c, v = _app_code(c)
    if not v:
        return 404, {"error": "expired"}
    if not v["user"]:
        return 200, {"waiting": True}
    with app_lock:
        if app_pairs.pop(c, None) is not v:          # collected by another poll meanwhile: once only
            return 404, {"error": "expired"}
    tok = session_make(v["user"], v["gen"], v.get("key"))
    if session_user(tok) != v["user"]:               # signed out everywhere or a new password since it was allowed
        return 404, {"error": "expired"}
    log("auth", "app signed in through the browser", every=0)
    signin_note(v["user"], "app", app=v.get("name"))
    return 200, {"token": tok, "user": v["user"]}


def app_pair_allow(c, user, key=None):
    """the first Allow stands: nobody can take over a code someone else allowed (and pull the app into their account)"""
    c, v = _app_code(c)
    if not v:
        return False
    gen = int(jload(USERS, {}).get(user, {}).get("gen", 1))
    with app_lock:
        if v["user"]:
            return v["user"] == user
        v.update(user=user, gen=gen, key=key)
    return True


def _take_shared_library(user):
    """switching a server that was used without accounts: its library becomes the first account's"""
    if base.PUBLIC_MODE:
        return
    for src, dst, lk in ((YTLIB, _ytlib_file(user), yt_lock), (SHORTS, _shorts_file(user), sh_lock)):
        with lk:
            if os.path.exists(src) and not os.path.exists(dst):
                jsave(dst, jload(src, {}))
    log("auth", "first account: took over the shared library", every=0)
