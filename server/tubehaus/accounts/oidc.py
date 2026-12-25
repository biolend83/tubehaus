"""Single sign-on (OpenID Connect)."""
import base64
import hashlib
import hmac
import json
import os
import re
import secrets
import time
import urllib.error
import urllib.parse
import urllib.request

from ..core import base
from ..core.base import PUBLIC, PUBLICS, VERSION, env
from ..core.logs_caches import log
from ..captions.ytdlp import jsave
from .accounts import USERS, _take_shared_library, auth_lk, security_note
from .invites import InviteError, _account_write_locked, _invite_ok_locked, _users_strict, first_code_ok, invite_norm

# ---------- single sign-on (OpenID Connect) ----------
# Signing in through your own identity provider (Authentik, Authelia, Keycloak, Pocket ID, Google, ...)
# next to, or instead of, passwords. The provider's client gets the redirect URI
# <HT_PUBLIC_URL>/api/p/auth/oidc/callback (one for each address when the server has several). It's the code flow with PKCE, and who signed in is read
# from the provider's userinfo endpoint over HTTPS, so no token signature needs checking here.
# A first sign-in makes an account named after the provider's user name, tied to the provider's
# "sub": never to a password account that happens to have the same name.
oidc_meta = {}


def _read_oidc():
    global OIDC_ISSUER, OIDC_ID, OIDC_SECRET, OIDC_NAME, OIDC_CLAIM, OIDC_SCOPES, OIDC, OIDC_ONLY
    OIDC_ISSUER = env("HT_OIDC_ISSUER", "").strip().rstrip("/")
    OIDC_ID = env("HT_OIDC_CLIENT_ID", "").strip()
    OIDC_SECRET = env("HT_OIDC_CLIENT_SECRET", "").strip()
    OIDC_NAME = env("HT_OIDC_NAME", "").strip()[:40] or "SSO"           # on the button: "Continue with ..."
    OIDC_CLAIM = env("HT_OIDC_USER_CLAIM", "").strip() or "preferred_username"
    OIDC_SCOPES = env("HT_OIDC_SCOPES", "").strip() or "openid profile email"
    OIDC = bool(base.ACCOUNTS and OIDC_ISSUER and OIDC_ID)
    OIDC_ONLY = OIDC and env("HT_OIDC_ONLY", "0") == "1"     # no passwords at all: only the provider signs people in
    oidc_meta.clear()


_read_oidc()
oidc_pending = {}          # state -> (PKCE verifier, where to go back to, expiry, account to link, invite code, redirect URI)


OIDC_UA = {"User-Agent": "TubeHaus/%s (+https://github.com/biolend83/tubehaus)" % VERSION}


def _oidc_conf():
    if not oidc_meta.get("at") or time.time() - oidc_meta["at"] > 3600:
        # a User-Agent of our own: Cloudflare in front of a provider refuses Python's default one (#183)
        with urllib.request.urlopen(urllib.request.Request(OIDC_ISSUER + "/.well-known/openid-configuration", headers=OIDC_UA), timeout=10) as r:
            d = json.loads(r.read())
        for k in ("authorization_endpoint", "token_endpoint", "userinfo_endpoint"):
            if not str(d.get(k, "")).startswith(("https://", "http://")):
                raise ValueError("the provider's configuration has no " + k)
        oidc_meta.update(d=d, at=time.time())
    return oidc_meta["d"]


def _oidc_return(host=""):
    """the provider sends the browser back to the address it set out from: the state cookie is only there. Only
    one of the server's own addresses, never whatever a request says its host is"""
    host = str(host or "").split(",")[0].strip().lower()
    base = next((u for u in PUBLICS if urllib.parse.urlsplit(u).netloc.lower() == host), PUBLIC)
    return base + "/api/p/auth/oidc/callback"


def _safe_back(back):
    """a path on this site to go back to after signing in; anything else goes to the start page"""
    back = str(back or "/")
    if not back.startswith("/") or back.startswith("//") or chr(92) in back or len(back) >= 1000:
        return "/"
    # it ends up in a Location header: line breaks and other control or non-ASCII characters are
    # %-escaped, so nothing can start a header of its own
    return urllib.parse.quote(back, safe="/?&=%#:@!$'()*+,;~-._")


def oidc_start(back, link=None, invite="", host=""):
    """the provider's sign-in address to send the browser to; link: a signed-in account that the provider's
    account is to sign in to from now on (#182), instead of an account of its own; invite: the code a new
    account needs on an invite-only server, checked on the way back (only then is it known the account is new);
    host: the address the browser has open"""
    conf = _oidc_conf()
    state, verifier = secrets.token_urlsafe(24), secrets.token_urlsafe(48)
    now, ret = time.time(), _oidc_return(host)
    with auth_lk:
        for k in [k for k, v in oidc_pending.items() if v[2] < now]:
            del oidc_pending[k]
        if len(oidc_pending) > 5000:
            oidc_pending.clear()
        oidc_pending[state] = (verifier, _safe_back(back), now + 600, link, invite_norm(invite), ret)
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
    q = urllib.parse.urlencode({"response_type": "code", "client_id": OIDC_ID, "redirect_uri": ret,
                                "scope": OIDC_SCOPES, "state": state, "nonce": secrets.token_urlsafe(16),
                                "code_challenge": challenge, "code_challenge_method": "S256"})
    ep = conf["authorization_endpoint"]
    return ep + ("&" if "?" in ep else "?") + q, state


def _oidc_username(claims, sub, users):
    raw = claims.get(OIDC_CLAIM) or claims.get("preferred_username") or str(claims.get("email") or "").split("@")[0]
    base = re.sub(r"_+", "_", re.sub(r"[^a-z0-9_]", "_", str(raw or "").lower())).strip("_")[:20]
    if len(base) < 3:
        base = "user_" + hashlib.sha256(sub.encode()).hexdigest()[:6]
    name, n = base, 2
    while name in users:
        name, n = f"{base}_{n}", n + 1
    return name


def oidc_finish(q, bound=""):
    """(user, session generation, where to go back to) for the provider's answer; ValueError when it failed.
    bound: the state this browser was given when it set out, so a sign-in someone else started can't be finished here"""
    from ..core.limits import stat
    st = (q.get("state") or [""])[0]
    if not st or not hmac.compare_digest(st, bound or ""):
        raise ValueError("this sign-in wasn't started in this browser")
    with auth_lk:
        pend = oidc_pending.pop(st, None)
    if not pend or pend[2] < time.time():
        raise ValueError("unknown or expired sign-in")
    if q.get("error"):
        raise ValueError("the provider said " + q["error"][0][:80])
    conf = _oidc_conf()
    form = {"grant_type": "authorization_code", "code": (q.get("code") or [""])[0], "redirect_uri": pend[5] if len(pend) > 5 else _oidc_return(),
            "client_id": OIDC_ID, "code_verifier": pend[0]}
    head = {"Content-Type": "application/x-www-form-urlencoded", "Accept": "application/json", **OIDC_UA}
    if OIDC_SECRET:
        # one way of sending the secret, the one the provider takes (client_secret_basic when it doesn't say)
        if "client_secret_basic" in conf.get("token_endpoint_auth_methods_supported", ["client_secret_basic"]):
            pair = urllib.parse.quote(OIDC_ID, safe="") + ":" + urllib.parse.quote(OIDC_SECRET, safe="")
            head["Authorization"] = "Basic " + base64.b64encode(pair.encode()).decode()
        else:
            form["client_secret"] = OIDC_SECRET
    req = urllib.request.Request(conf["token_endpoint"], urllib.parse.urlencode(form).encode(), head)
    try:
        with urllib.request.urlopen(req, timeout=15) as r:
            tok = json.loads(r.read())
    except urllib.error.HTTPError as ex:
        raise ValueError(f"the provider refused the code (HTTP {ex.code})")
    if not tok.get("access_token"):
        raise ValueError("no access token from the provider")
    req = urllib.request.Request(conf["userinfo_endpoint"], headers={"Authorization": "Bearer " + tok["access_token"], "Accept": "application/json", **OIDC_UA})
    with urllib.request.urlopen(req, timeout=15) as r:
        claims = json.loads(r.read())
    sub = str(claims.get("sub") or "")
    if not sub:
        raise ValueError("the provider didn't say who signed in")
    key = OIDC_ISSUER + "|" + sub
    made = False
    link = pend[3] if len(pend) > 3 else None
    invite = pend[4] if len(pend) > 4 else ""
    with auth_lk:
        try:
            users = _users_strict()          # one that can't be read mustn't make a new account over all the others
        except OSError:
            raise ValueError("the accounts can't be read just now")
        user = next((u for u, v in users.items() if v.get("oidc") == key), None)
        if link:
            # the signed-in account takes the provider's account (an account made by it before keeps its library)
            if link not in users:
                raise ValueError("the account to link is gone")
            if user and user != link:
                raise ValueError("that single sign-on account already signs in to " + user)
            users[link]["oidc"] = key
            jsave(USERS, users)
            os.chmod(USERS, 0o600)
            log("auth", "single sign-on linked to an account", every=0)
            return link, users[link].get("gen", 1), pend[1]
        first = not users
        if not user:
            # as for a sign-up with a password: the invite first, a use of it reserved before the account is written
            inv = None
            if first and not first_code_ok(users, invite):
                raise InviteError("the first account needs the code in the server's log", pend[1])
            if base.INVITE_ONLY and not first:
                inv = _invite_ok_locked(invite, time.time(), users)
                if not inv:
                    raise InviteError("an invite is needed for a new account", pend[1])
            if len(users) >= base.MAX_ACCOUNTS:
                raise ValueError("no new accounts are taken")
            user = _oidc_username(claims, sub, users)
            # no password: this account signs in only through the provider
            rec = {"salt": "", "hash": "", "gen": 1, "created": int(time.time()), "oidc": key}
            if not _account_write_locked(users, user, rec, inv):
                raise ValueError("the new account couldn't be made")
            made = True
        gen = users[user].get("gen", 1)
    if made:
        if first:
            _take_shared_library(user)
        log("auth", "new account (single sign-on)", every=0)
        security_note("new-account", user)
        stat("signups")
    stat("logins")
    return user, gen, pend[1]
