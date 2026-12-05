# TubeHaus server, part "accounts": loaded by tubehaus_server.py into its one namespace, in order
# ---------- accounts: sign-up required on a public instance ----------
# Users live in STATE/users.json as PBKDF2-SHA256 hashes (600k rounds, random salt). A session
# is an HMAC-signed cookie (user, expiry, password generation); the key never leaves the server.
import hashlib
import hmac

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


def session_make(user, gen):
    exp = int(time.time()) + SESSION_DAYS * 86400
    msg = f"{user}.{exp}.{gen}"
    sig = hmac.new(_session_key(), msg.encode(), hashlib.sha256).hexdigest()
    return f"{msg}.{sig}"


def session_user(token):
    """The user name a session cookie belongs to, or None (bad signature, expired, user gone)."""
    try:
        user, exp, gen, sig = str(token).split(".")
    except ValueError:
        return None
    msg = f"{user}.{exp}.{gen}"
    good = hmac.new(_session_key(), msg.encode(), hashlib.sha256).hexdigest()
    if not hmac.compare_digest(good, sig) or not exp.isdigit() or int(exp) < time.time():
        return None
    u = jload(USERS, {}).get(user)
    return user if u and str(u.get("gen", 0)) == gen else None


# Signing an app in through the browser, for single sign-on (Authentik, ...) or when typing a
# password on a TV is a pain: the app asks for a code and opens this server's page with it; who is
# signed in there (or signs in) presses Allow; the app, asking every few seconds, then gets a session
# token of its own (Authorization: Bearer), which "Sign out everywhere" ends like any other.
app_pairs = {}
app_lock = threading.Lock()
APP_CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"


def app_pair_start(name, ip=None):
    """a new code, or None when 2000 are waiting: never cleared, so a flood can't end the ones people are typing"""
    now = time.time()
    with app_lock:
        for k in [k for k, v in app_pairs.items() if v["exp"] < now]:
            del app_pairs[k]
        if len(app_pairs) >= 2000:
            return None
        code = "".join(secrets.choice(APP_CODE_CHARS) for _ in range(8))
        while code in app_pairs or code in sign_codes:      # (signin_codes: /activate looks in both)
            code = "".join(secrets.choice(APP_CODE_CHARS) for _ in range(8))
        app_pairs[code] = {"exp": now + 600, "t0": now, "ip": ip, "user": None, "gen": None,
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
        app_pairs.pop(c, None)
    log("auth", "app signed in through the browser", every=0)
    return 200, {"token": session_make(v["user"], v["gen"]), "user": v["user"]}


def app_pair_page(c, user, done=False):
    """the page the app opens: who, which app, Allow"""
    import html as _h
    c, v = _app_code(c)
    if not v:
        msg, form = "This code has expired. Start again in the app.", ""
    elif v["user"] and v["user"] != user:
        msg, form = "This code has already been used.", ""
    elif done or v["user"] == user:
        msg, form = "Done: the app is signed in. You can close this page.", ""
    else:
        msg = f"Sign in TubeHaus on <b>{_h.escape(v['name'])}</b> as <b>{_h.escape(user)}</b>?"
        form = (f'<form method="post" action="/api/p/auth/app/allow"><input type="hidden" name="c" value="{c}">'
                f'<p>Code <b>{c[:4]}-{c[4:]}</b>: check that the app shows the same.</p>'
                '<button>Allow</button></form>')
    return ('<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">'
            '<title>TubeHaus</title><style>body{font:16px system-ui,sans-serif;max-width:420px;margin:15vh auto;padding:0 16px;'
            'color:#111;background:#fff}@media(prefers-color-scheme:dark){body{color:#eee;background:#111}}'
            'button{font:inherit;padding:10px 28px;border:0;border-radius:20px;background:#3ea6ff;color:#000;cursor:pointer}</style>'
            f'<h2>TubeHaus</h2><p>{msg}</p>{form}')


def app_pair_allow(c, user):
    """the first Allow stands: nobody can take over a code someone else allowed (and pull the app into their account)"""
    c, v = _app_code(c)
    if not v:
        return False
    gen = int(jload(USERS, {}).get(user, {}).get("gen", 1))
    with app_lock:
        if v["user"]:
            return v["user"] == user
        v.update(user=user, gen=gen)
    return True


def _take_shared_library(user):
    """switching a server that was used without accounts: its library becomes the first account's"""
    if PUBLIC_MODE:
        return
    for src, dst in ((YTLIB, _ytlib_file(user)), (SHORTS, _shorts_file(user))):
        if os.path.exists(src) and not os.path.exists(dst):
            with yt_lock:
                jsave(dst, jload(src, {}))
    log("auth", "first account: took over the shared library", every=0)
