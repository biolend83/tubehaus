"""The first-start page and the settings page."""
import hashlib
import hmac
import json
import os
import re
import secrets
import time

from ..core import base, vault
from ..core.base import (
    ADMIN_TOKEN, CONFIG, SETTING_KEYS, STATE, VERSION, _cfg_read, _client_defaults, _links, _logo, _names,
    _read_settings, env, env_fixed
)
from ..core.logs_caches import log
from ..captions.ytdlp import jload, jsave
from ..library.library import YTLIB, _udir, lib_set_aside
from ..library.shared_lists import shared_forget
from ..recommend.shorts import SHORTS
from .accounts import (
    SIGNINS, USERNAME, USERS, _pw_hash, _take_shared_library, _too_many, app_lock, app_pairs, auth_end_all, auth_lk,
    auth_tries, library_key, security_list, security_note, session_make
)
from .invites import (
    _account_write_locked, _invite_ok_locked, _users_or_none, _users_strict, first_code, first_code_ok, invite_norm,
    invites_view, owner_code
)

# ---------- first start and the server settings page (/y/server.html) ----------
# A new server (no config.json, nothing set in .env, no library or accounts yet) asks how it will be used
# before anything else: alone, a family with accounts, anyone (public) or no sign-in at all. Whoever opens
# it first types the setup code from the server's log, so a stranger who finds the address can't take it.
setup = {"needed": False, "code": ""}
SETUP_CODE_FILE = os.path.join(STATE, "setup-code.txt")
SETTING_INTS = {"HT_MAX_ACCOUNTS": (1, 100000), "HT_SAVED_MAX_GB": (0, 1000000), "HT_MAX_HEIGHT": (0, 4320),
                "HT_MAX_VIEWERS": (0, 1000000), "HT_RATE_PER_MIN": (0, 1000000)}
SETTING_BOOLS = ("HT_PUBLIC_MODE", "HT_ACCOUNTS", "HT_GUESTS", "HT_INVITE_ONLY", "HT_OIDC_ONLY")
SETTING_SECRETS = ("HT_OIDC_CLIENT_SECRET",)


def _installed_before():
    if any((os.environ.get(k) or "").strip() for k in SETTING_KEYS + ("TUBEHAUS_AUTH",)):
        return True
    return any(os.path.exists(x) for x in (USERS, YTLIB, SHORTS))


def setup_init():
    """at start: a new server makes its setup code and says it in the log"""
    owner_code["armed"] = True
    first_code(_users_or_none())            # (accounts on in the environment and none made: its own code)
    if os.path.exists(CONFIG) or _installed_before():
        setup.update(needed=False, code="")
        return
    code = "".join(secrets.choice("0123456789") for _ in range(6))
    setup.update(needed=True, code=code)
    try:
        os.makedirs(STATE, exist_ok=True)
        fd = os.open(SETUP_CODE_FILE, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as fh:
            fh.write(code + "\n")
    except OSError:
        pass
    print("=" * 60 + "\n  TubeHaus setup code: %s\n  Open TubeHaus in a browser and type it to set the server up.\n" % code
          + "=" * 60, flush=True)


def _cfg_save(d):
    os.makedirs(STATE, exist_ok=True)
    tmp = CONFIG + ".tmp"
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as fh:
        json.dump(d, fh, ensure_ascii=False, indent=1)
    os.replace(tmp, CONFIG)
    base._CFG = d


def apply_settings():
    """config.json read again: every setting takes effect for the next request"""
    from .oidc import _read_oidc
    base._CFG = _cfg_read()
    _read_settings()
    _read_oidc()


def settings_owner():
    """with accounts, the account that runs the server: the one set up first (or the one config.json names)"""
    users = jload(USERS, {})
    o = base._CFG.get("owner")
    if o in users:
        return o
    return min(users, key=lambda u: (int(users[u].get("created") or 0), u)) if users else None


def _admin_hash(pw, salt_hex):
    return _pw_hash(pw, bytes.fromhex(salt_hex))


def _token_opens():
    """HT_ADMIN_TOKEN opens the settings of a public server without a password, if it can: the page sends at most
    200 characters"""
    return 0 < len(ADMIN_TOKEN) <= 200


def settings_access(user, password, ip):
    """who may open the settings page: "ok", or why not ("sign-in", "owner", "password", "wrong", "busy")"""
    if setup["needed"]:
        return "setup"
    if base.ACCOUNTS:
        if not user:
            return "sign-in"
        return "ok" if user == settings_owner() else "owner"
    h, salt = base._CFG.get("admin_hash"), base._CFG.get("admin_salt")
    if h and salt:
        if not password:
            return "password"
        if _too_many("admin:" + ip, 10, 600):
            return "busy"
        return "ok" if hmac.compare_digest(_admin_hash(password, salt), h) else "wrong"
    if base.PUBLIC_MODE:
        if password and _too_many("admin:" + ip, 10, 600):
            return "busy"
        if _token_opens() and password and hmac.compare_digest(password.encode(), ADMIN_TOKEN.encode()):
            return "ok"
        return "password"
    return "ok"           # no sign-in at all: whoever can open the server runs it, as before


def settings_view():
    vals = {}
    for k in SETTING_KEYS:
        v = env(k, "")
        vals[k] = "" if k in SETTING_SECRETS else v
    auth = (os.environ.get("TUBEHAUS_AUTH") or "").strip()
    if auth:                      # TUBEHAUS_AUTH decides accounts (env_fixed): show what it decided
        vals["HT_ACCOUNTS"] = "1" if auth == "accounts" else "0"
    return {"values": vals, "secrets": {k: bool(env(k, "")) for k in SETTING_SECRETS},
            "fixed": [k for k in SETTING_KEYS if env_fixed(k)], "owner": settings_owner() if base.ACCOUNTS else None,
            "admin_password": bool(base._CFG.get("admin_hash")), "admin_token": _token_opens(), "accounts": len(jload(USERS, {})), "version": VERSION,
            **(invites_view() if base.ACCOUNTS else {"invites": None, "invites_rev": None})}


def _setting_value(k, v):
    """a value from the page checked and in the form config.json keeps; ValueError with what's wrong"""
    v = "" if v is None else v
    if k in SETTING_BOOLS:
        return "1" if v in (True, "1", 1, "true") else "0"
    if k in SETTING_INTS:
        lo, hi = SETTING_INTS[k]
        s2 = str(v).strip()
        if s2 == "":
            return ""
        if not s2.isdigit() or not lo <= int(s2) <= hi:
            raise ValueError("That number is out of range: %d-%d" % (lo, hi))
        return s2
    if k == "HT_NAME":
        if isinstance(v, dict):
            v = json.dumps(_names(v, 40) or {}, ensure_ascii=False)
        return str(v).strip()[:600]
    if k == "HT_LINKS":
        if isinstance(v, list):
            v = json.dumps(v, ensure_ascii=False)
        v = str(v).strip()
        if v and not _links(v) and v != "[]":
            raise ValueError("The menu links aren't readable")
        return v[:6000]
    if k == "HT_CLIENT_DEFAULTS":
        if isinstance(v, str):
            v = v.strip()
        if v in ("", {}, None):
            return ""
        d = _client_defaults(v)
        if not d:
            raise ValueError("The default settings aren't readable")
        return json.dumps(d, ensure_ascii=False)[:20000]
    if k == "HT_LOGO":
        v = str(v).strip()
        if v and not _logo(v):
            raise ValueError("The logo is a picture's address, https://... or /path")
        return v[:500]
    if k in ("HT_SUB_LANG", "HT_WHISPER_LANG"):
        v = str(v).strip()
        if v and not re.fullmatch(r"[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})?|auto", v):
            raise ValueError("A language is a code like en or ko")
        return v
    if k == "HT_OIDC_ISSUER":
        v = str(v).strip().rstrip("/")
        if v and not re.fullmatch(r"https://[^\s]+|http://(localhost|127\.0\.0\.1)(:\d+)?(/[^\s]*)?", v):
            raise ValueError("The provider's address starts with https://")
        return v[:500]
    return str(v).strip()[:500]


def _make_account(user, pw):
    """an account made by the server's owner (setup, settings): the checks of a sign-up, not its limits"""
    user = str(user or "").strip().lower()
    pw = str(pw or "")
    if not USERNAME.fullmatch(user):
        raise ValueError("Use 3-24 letters, numbers or _ for the user name")
    if len(pw) < 8 or len(pw) > 200:
        raise ValueError("The password needs at least 8 characters")
    if pw.lower() == user or pw in ("password", "12345678", "123456789", "qwertyui", "11111111"):
        raise ValueError("Please choose a less guessable password")
    salt = secrets.token_bytes(16)
    h = _pw_hash(pw, salt)
    with auth_lk:
        try:
            users = _users_strict()
        except OSError:
            log("auth", "account not made: users.json can't be read", every=0)
            raise ValueError("Could not create the account")
        if user in users:
            raise ValueError("That user name is taken")
        first = not users
        users[user] = {"salt": salt.hex(), "hash": h, "gen": 1, "created": int(time.time())}
        jsave(USERS, users)
        os.chmod(USERS, 0o600)
    if first:
        _take_shared_library(user)
    return user


def settings_save(b):
    """the settings page saved: config.json written, everything applied at once"""
    vals = b.get("values") if isinstance(b.get("values"), dict) else {}
    d = dict(base._CFG)
    try:
        for k, v in vals.items():
            if k not in SETTING_KEYS or env_fixed(k):
                continue
            if k in SETTING_SECRETS and (v is None or v == ""):
                continue           # left empty: the one saved before stays
            d[k] = _setting_value(k, v)
        if "admin_password" in b:
            pw = str(b.get("admin_password") or "")
            if pw and len(pw) < 8:
                raise ValueError("The password needs at least 8 characters")
            if pw:
                d["admin_salt"] = secrets.token_hex(16)
                d["admin_hash"] = _admin_hash(pw, d["admin_salt"])
            else:
                d.pop("admin_salt", None)
                d.pop("admin_hash", None)
        # public without accounts opens the settings only with the password (or HT_ADMIN_TOKEN): saved without
        # one, nobody gets back in (#551). The environment's values win over the page's, as when they're read.
        now = lambda k: os.environ[k] if (os.environ.get(k) or "").strip() else str(d.get(k) or "")
        auth = (os.environ.get("TUBEHAUS_AUTH") or "").strip()
        accounts = auth == "accounts" or (auth not in ("none", "basic") and now("HT_ACCOUNTS") == "1")
        if not accounts and now("HT_PUBLIC_MODE") == "1" and not (d.get("admin_hash") and d.get("admin_salt")) \
                and not _token_opens():
            raise ValueError("A public server needs a settings password")
        accounts_on = auth == "accounts" or (
            not env_fixed("HT_ACCOUNTS") and d.get("HT_ACCOUNTS") == "1")
        made = None
        # accounts turned on with none there yet: the owner's account comes with it (else a stranger could be first)
        if accounts_on and not jload(USERS, {}):
            o = b.get("owner") if isinstance(b.get("owner"), dict) else {}
            if not o.get("username"):
                raise ValueError("Make your own account first")
            made = _make_account(o.get("username"), o.get("password"))
            d["owner"] = made
    except ValueError as e:
        return 400, {"error": str(e)}
    _cfg_save(d)
    apply_settings()
    log("settings", "saved: " + ",".join(sorted(k for k in vals if k in SETTING_KEYS))[:200], every=0)
    out = settings_view()
    if made:
        out["cookie"] = session_make(made, 1)
    return 200, out


SETUP_MODES = {
    "solo": {"HT_ACCOUNTS": "1", "HT_MAX_ACCOUNTS": "1", "HT_GUESTS": "0", "HT_PUBLIC_MODE": "0"},
    "family": {"HT_ACCOUNTS": "1", "HT_GUESTS": "0", "HT_PUBLIC_MODE": "0"},
    "public": {"HT_ACCOUNTS": "0", "HT_GUESTS": "0", "HT_PUBLIC_MODE": "1"},
    "open": {"HT_ACCOUNTS": "0", "HT_GUESTS": "0", "HT_PUBLIC_MODE": "0"},
}


def setup_finish(b, ip):
    """the first-start page: the code, how the server will be used, the owner's account or the settings password"""
    if not setup["needed"]:
        return 409, {"error": "This server is already set up"}
    if _too_many("setup:" + ip, 10, 600) or _too_many("setup", 60, 600):
        return 429, {"error": "Too many attempts. Please wait a few minutes"}
    if not hmac.compare_digest(re.sub(r"\D", "", str(b.get("code") or "")), setup["code"]):
        return 403, {"error": "That isn't the setup code. It's in the server's log"}
    mode = str(b.get("mode") or "")
    if mode not in SETUP_MODES:
        return 400, {"error": "Bad request"}
    d = dict(SETUP_MODES[mode])
    try:
        if mode == "family":
            d["HT_MAX_ACCOUNTS"] = _setting_value("HT_MAX_ACCOUNTS", b.get("max_accounts") or "10")
            d["HT_GUESTS"] = _setting_value("HT_GUESTS", b.get("guests"))
        if b.get("name"):
            d["HT_NAME"] = _setting_value("HT_NAME", b.get("name"))
        pw = str(b.get("admin_password") or "")
        if mode == "public" and len(pw) < 8:
            raise ValueError("The password needs at least 8 characters")
        if mode in ("public", "open") and pw:
            if len(pw) < 8:
                raise ValueError("The password needs at least 8 characters")
            d["admin_salt"] = secrets.token_hex(16)
            d["admin_hash"] = _admin_hash(pw, d["admin_salt"])
        made = None
        if mode in ("solo", "family"):
            made = _make_account(b.get("username"), b.get("password"))
            d["owner"] = made
    except ValueError as e:
        return 400, {"error": str(e)}
    d["setup"] = {"mode": mode, "at": int(time.time())}
    _cfg_save(d)
    setup.update(needed=False, code="")
    try:
        os.remove(SETUP_CODE_FILE)
    except OSError:
        pass
    apply_settings()
    log("settings", "set up as " + mode, every=0)
    out = {"ok": True, "mode": mode}
    if made:
        out["cookie"] = session_make(made, 1)
    return 200, out


def auth_signup(b, ip):
    from ..core.limits import stat
    user = str(b.get("username", "")).strip().lower()
    pw = str(b.get("password", ""))
    if b.get("website"):                      # honeypot field real people never fill in
        return 400, {"error": "Could not create the account"}
    if not USERNAME.fullmatch(user):
        return 400, {"error": "Use 3-24 letters, numbers or _ for the user name"}
    if len(pw) < 8 or len(pw) > 200:
        return 400, {"error": "The password needs at least 8 characters"}
    if pw.lower() == user or pw in ("password", "12345678", "123456789", "qwertyui", "11111111"):
        return 400, {"error": "Please choose a less guessable password"}
    # invite-only: no code at all is refused before the slow hash below (the code itself is checked under the lock)
    if base.INVITE_ONLY and not invite_norm(b.get("invite")) and _users_or_none():
        return 403, {"error": "You need an invite to make an account here"}
    if not invite_norm(b.get("invite")) and first_code(_users_or_none()):
        return 403, {"error": "You need an invite to make an account here"}
    if _too_many("signup:" + ip, 3, 3600):
        return 429, {"error": "Too many new accounts from your network. Please try again later"}
    salt = secrets.token_bytes(16)
    h = _pw_hash(pw, salt)
    key = vault.new_key() if vault.on() else None
    locked = vault.lock_key(user, pw, key) if key else {}
    with auth_lk:
        try:
            users = _users_strict()          # one that can't be read isn't "no accounts yet": nothing written
        except OSError:
            log("auth", "new account not made: users.json can't be read", every=0)
            return 500, {"error": "Could not create the account"}
        first = not users
        inv = None
        if first and not first_code_ok(users, b.get("invite")):
            return 403, {"error": "That invite doesn't work. It may have expired or been used up"}
        # the invite first, so nobody without one learns which names are taken or whether the server is full;
        # unknown, expired and used up all get the same answer
        if base.INVITE_ONLY and not first:
            inv = _invite_ok_locked(b.get("invite"), time.time(), users)
            if not inv:
                return 403, {"error": "That invite doesn't work. It may have expired or been used up"
                             if invite_norm(b.get("invite")) else "You need an invite to make an account here"}
        if user in users:
            return 409, {"error": "That user name is taken"}
        if len(users) >= base.MAX_ACCOUNTS:
            return 403, {"error": "This server is not taking new accounts right now"}
        # with an invite: a use of it reserved first, so no failed write leaves it open for another account
        rec = {"salt": salt.hex(), "hash": h, "gen": 1, "created": int(time.time()), **locked}
        if not _account_write_locked(users, user, rec, inv):
            return 500, {"error": "Could not create the account"}
    if first:
        _take_shared_library(user)
    log("auth", "new account (invite)" if inv else "new account", every=0)
    security_note("new-account", user)
    stat("signups")
    return 200, {"ok": True, "user": user, "cookie": session_make(user, 1, key)}


def auth_password(b, user, ip):
    """A new password for the signed-in account; every other device is signed out."""
    if not user:
        return 401, {"error": "Please sign in"}
    old, new = str(b.get("old", "")), str(b.get("new", ""))
    if _too_many("pw:" + user, 5, 600) or _too_many("pwip:" + ip, 10, 600):
        return 429, {"error": "Too many attempts. Please wait a few minutes"}
    if len(new) < 8 or len(new) > 200:
        return 400, {"error": "The password needs at least 8 characters"}
    if new.lower() == user or new in ("password", "12345678", "123456789", "qwertyui", "11111111"):
        return 400, {"error": "Please choose a less guessable password"}
    u = jload(USERS, {}).get(user)
    if not u or not hmac.compare_digest(_pw_hash(old, bytes.fromhex(u["salt"])), u["hash"]):
        return 403, {"error": "The current password is wrong"}
    salt = secrets.token_bytes(16)
    h = _pw_hash(new, salt)
    key = library_key(user, old)                 # the library's key stays, locked with the new password from now on
    locked = vault.lock_key(user, new, key) if key else {}
    with auth_lk:
        users = jload(USERS, {})
        if user not in users:
            return 401, {"error": "Please sign in"}
        if users[user].get("hash") != u["hash"]:     # changed somewhere else meanwhile: that key belongs to another password
            return 403, {"error": "The current password is wrong"}
        gen = int(users[user].get("gen", 1)) + 1
        users[user].update(salt=salt.hex(), hash=h, gen=gen, **locked)
        jsave(USERS, users)
        os.chmod(USERS, 0o600)
        basic_keys.clear()
    log("auth", "password changed", every=0)
    security_note("password", user)
    return 200, {"ok": True, "key": key}         # (key: for the route's session token, never sent)


def auth_delete(b, user, ip):
    """A public instance's account deletes itself, with its password: the account, its library and its sign-in
    history go at once, and every device signed in to it is signed out (the name is free again)."""
    if not user:
        return 401, {"error": "Please sign in"}
    if not base.PUBLIC_MODE:
        return 403, {"error": "Ask the server's owner"}
    if _too_many("pw:" + user, 5, 600) or _too_many("pwip:" + ip, 10, 600):
        return 429, {"error": "Too many attempts. Please wait a few minutes"}
    u = jload(USERS, {}).get(user)
    if not u or not u.get("hash") or not hmac.compare_digest(_pw_hash(str(b.get("password", "")), bytes.fromhex(u["salt"])), u["hash"]):
        return 403, {"error": "The current password is wrong"}
    account_remove(user)
    security_note("deleted", user)
    return 200, {"ok": True}


def account_remove(user):
    """the account gone with its library, its sign-in history and every device signed in to it"""
    with auth_lk:
        users = jload(USERS, {})
        users.pop(user, None)
        jsave(USERS, users)
        os.chmod(USERS, 0o600)
        basic_ok.clear()
        basic_keys.clear()
    with app_lock:
        for k in [k for k, v in app_pairs.items() if v.get("user") == user]:
            del app_pairs[k]
    d = _udir(user)
    if d and os.path.isdir(d):
        import shutil
        shutil.rmtree(d, ignore_errors=True)
    shared_forget(user)
    with auth_lk:
        s = jload(SIGNINS, {})
        if isinstance(s, dict) and s.pop(user, None) is not None:
            jsave(SIGNINS, s)
    log("auth", "account deleted", every=0)


# ---------- the people on the server and its security log (the settings page, for the owner) ----------
def users_view():
    users, seen = jload(USERS, {}), jload(SIGNINS, {})
    seen = seen if isinstance(seen, dict) else {}
    owner, out = settings_owner(), []
    for name, u in users.items():
        last = next((x for x in seen.get(name) or [] if isinstance(x, dict) and x.get("how") != "everywhere"), {})
        out.append({"name": name, "created": int(u.get("created") or 0), "last": int(last.get("t") or 0),
                    "how": last.get("how"), "sso": bool(u.get("oidc")), "password": bool(u.get("hash")), "owner": name == owner})
    out.sort(key=lambda x: (not x["owner"], -max(x["last"], x["created"]), x["name"]))
    return {"users": out[:500], "total": len(out), "log": security_list(), "locked": vault.on()}


def users_act(b):
    """what the owner does to someone else's account: sign it out everywhere, a new password, or delete it"""
    user, act = str(b.get("user") or ""), b.get("act")
    if user not in jload(USERS, {}):
        return 404, {"error": "That account is gone"}
    if user == settings_owner():
        return 400, {"error": "Change your own account in Settings"}
    d = {}
    if act == "signout":
        auth_end_all(user)
        security_note("signed-out", user)
    elif act == "password":
        # made here and shown once: the owner passes it on, and it is changed in Settings
        pw = "-".join("".join(secrets.choice("abcdefghjkmnpqrstuvwxyz23456789") for _ in range(4)) for _ in range(4))
        salt = secrets.token_bytes(16)
        h = _pw_hash(pw, salt)
        with auth_lk:
            users = jload(USERS, {})
            if user not in users:
                return 404, {"error": "That account is gone"}
            users[user].update(salt=salt.hex(), hash=h, gen=int(users[user].get("gen", 1)) + 1)
            shut = users[user].pop("kb", None)       # its key was locked with the forgotten password
            users[user].pop("ks", None)
            jsave(USERS, users)
            os.chmod(USERS, 0o600)
            auth_tries.pop("user:" + user, None)
        if shut:
            lib_set_aside(user)
            d["library_lost"] = True
        security_note("new-password", user)
        d["password"] = pw
    elif act == "delete":
        account_remove(user)
        security_note("deleted", user)
    else:
        return 400, {"error": "bad act"}
    return 200, {"ok": True, **d, **users_view()}


def auth_login(b, ip):
    from ..core.limits import stat
    user = str(b.get("username", "")).strip().lower()
    pw = str(b.get("password", ""))
    if _too_many("login:" + ip, 10, 600) or _too_many("user:" + user, 10, 600):
        security_note("held-off", user if user in jload(USERS, {}) else None)
        return 429, {"error": "Too many attempts. Please wait a few minutes"}
    u = jload(USERS, {}).get(user) if USERNAME.fullmatch(user) else None
    # same work whether or not the user exists, so timing doesn't reveal names
    salt = bytes.fromhex(u["salt"]) if u else b"\0" * 16
    ok = hmac.compare_digest(_pw_hash(pw, salt), u["hash"]) if u else (_pw_hash(pw, salt) and False)
    if not ok:
        security_note("wrong-password", user if u else None)
        return 401, {"error": "Wrong user name or password"}
    stat("logins")
    return 200, {"ok": True, "user": user, "cookie": session_make(user, u.get("gen", 1), library_key(user, pw))}


basic_no = {}      # the same for ones that were wrong: an app left with an old password asks again and again
basic_ok = {}      # sha256(user:password:gen) -> until when: the hash is slow, the apps send it with every request
basic_keys = {}    # the same -> the key of the account's library, in memory for as long


def _basic_id(user, pw, u):
    return hashlib.sha256(f"{user}:{pw}:{u.get('gen', 1) if u else ''}".encode()).hexdigest()


def basic_library_key(user, pw):
    """what opens the library of an account basic_account has just let in, or None when it isn't locked"""
    with auth_lk:
        return basic_keys.get(_basic_id(user, pw, jload(USERS, {}).get(user)))


def basic_account(user, pw, ip):
    """the account a name and password from an app belong to, or None (same limits as the sign-in page);
    "" when there were too many tries and nothing was checked"""
    user = user.strip().lower()
    u = jload(USERS, {}).get(user) if USERNAME.fullmatch(user) else None
    key = _basic_id(user, pw, u)
    now = time.time()
    with auth_lk:
        if u and basic_ok.get(key, 0) > now and (key in basic_keys or not u.get("kb")):
            return user
        # the very same wrong password again says nothing new and isn't a guess: counted once, or one forgotten TV
        # would hold off the whole account, the right password on every other device too
        if basic_no.get(key, 0) > now:
            return None
    if _too_many("login:" + ip, 10, 600) or _too_many("user:" + user, 10, 600):
        security_note("held-off", user if u else None)
        return ""
    salt = bytes.fromhex(u["salt"]) if u else b"\0" * 16
    ok = hmac.compare_digest(_pw_hash(pw, salt), u["hash"]) if u else (_pw_hash(pw, salt) and False)
    if not ok:
        with auth_lk:
            if len(basic_no) > 1000:
                basic_no.clear()
            basic_no[key] = now + 3600
        security_note("wrong-password", user if u else None)
        return None
    lib = library_key(user, pw)
    with auth_lk:
        if len(basic_ok) > 1000:
            basic_ok.clear()
        for k in [k for k in basic_keys if basic_ok.get(k, 0) <= now]:
            del basic_keys[k]
        basic_ok[key] = now + 600
        if lib:
            basic_keys[key] = lib
        # a right password isn't a try against the limit
        for k in ("login:" + ip, "user:" + user):
            if auth_tries.get(k):
                auth_tries[k].pop()
    return user
