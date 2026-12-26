"""The addresses for signing in, accounts and the server's settings."""
import re
import urllib.parse

from ..accounts import oidc
from ..core import base, vault
from ..core.logs_caches import log
from ..captions.ytdlp import jload
from ..library.library import _req
from ..accounts.accounts import (
    COOKIE, OIDC_COOKIE, SESSION_DAYS, USERS, _too_many, app_pair_poll, app_pair_start, auth_end_all, session_make,
    signin_list, signin_note
)
from ..accounts.signin_codes import CODE_BUSY, _device_of, code_activate, code_route
from ..accounts.invites import InviteError, _users_or_none, first_code, invite_check, invite_create, invite_revoke
from ..accounts.server_settings import (
    auth_delete, auth_login, auth_password, auth_signup, settings_access, settings_save, settings_view, setup,
    setup_finish, users_act, users_view
)
from ..accounts.oidc import _safe_back, oidc_finish, oidc_start
from ..core.limits import _only, stat
from .request import NEXT


class AccountRoutes:
    """The addresses for signing in, accounts and the server's settings."""

    def app_page(self):
        """the app's sign-in page: who, which app, Allow (signing in first when nobody is)"""
        c = self.qs().get("c", "")
        user = _req.user
        if not user:      # sign in first (single sign-on or password), then back here
            c = re.sub(r"[^A-Za-z0-9]", "", c)[:8]
            self.send_response(302)
            self.send_header("Location", "/login?r=" + urllib.parse.quote("/api/p/auth/app?c=" + c, safe=""))
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        # signed in: the same page that allows a TV's code (what is asking, from which network, Allow armed only after
        # a moment in front), never a one-click form of its own
        self.send_response(302)
        self.send_header("Location", "/activate?c=" + re.sub(r"[^A-Za-z0-9]", "", c)[:8])
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", "0")
        self.end_headers()

    def get_sign_in(self, p):
        """before the check for other sites: pages a browser is sent to while it signs in; NEXT when it is none of these"""
        if p.endswith("/api/p/auth/check"):         # asked by the reverse proxy for every request
            if not base.ACCOUNTS or base.GUESTS or _req.user:
                stat("visitors", self.client_ip())
                self.send_response(204)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            return self.ask_sign_in()
        # single sign-on: before the other-site check, since the provider's page sends the browser back here
        if oidc.OIDC and (p.endswith("/api/p/auth/oidc") or p.endswith("/api/p/auth/oidc/callback")):
            q = urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query)
            cookie, started = None, None
            try:
                if p.endswith("/oidc"):
                    if _too_many("oidc:" + self.client_ip(), 30, 600):
                        return self.send(429, {"error": "Too many attempts. Please wait a few minutes"})
                    link = None
                    if (q.get("link") or [""])[0] == "1":
                        link = _req.user
                        if not link:
                            raise ValueError("sign in first to link single sign-on")
                    to, started = oidc_start((q.get("r") or ["/"])[0], link, (q.get("invite") or [""])[0],
                                              self.headers.get("X-Forwarded-Host") or self.headers.get("Host") or "")
                else:
                    user, gen, to = oidc_finish(q, self.cookie_value(OIDC_COOKIE))
                    cookie = session_make(user, gen)
                    signin_note(user, "sso", dev=_device_of(self.headers.get("User-Agent")))
            except Exception as ex:
                log("auth", "single sign-on failed: %s" % str(ex)[:200], every=0)
                if isinstance(ex, InviteError):
                    # a new account without a working invite: back to sign-up (the code can be typed there),
                    # still going where the browser set out for
                    to = "/signup?sso=invite&r=" + urllib.parse.quote(_safe_back(ex.back), safe="")
                else:
                    back = (q.get("r") or ["/"])[0] if p.endswith("/oidc") else "/"
                    to = "/login?sso=fail&r=" + urllib.parse.quote(_safe_back(back), safe="")
            # never a line break in a header, whatever the address was made from
            to = to.replace("\r", "").replace("\n", "")
            self.send_response(302)
            self.send_header("Location", to)
            self.send_header("Cache-Control", "no-store")
            flags = "HttpOnly; Secure; SameSite=Lax" if self.secure() else "HttpOnly; SameSite=Lax"
            if cookie:
                self.send_header("Set-Cookie", f"{COOKIE}={cookie}; Path=/; Max-Age={SESSION_DAYS * 86400}; {flags}")
            if started or p.endswith("/callback"):
                # the round trip's state, kept by this browser alone (Lax still comes back on the provider's redirect)
                self.send_header("Set-Cookie", f"{OIDC_COOKIE}={started or ''}; Path=/; Max-Age={600 if started else 0}; {flags}")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        # the page that lets an app sign in: opened by hand in the browser, and at the end of a single sign-on round
        # trip (provider → callback → here), which browsers call cross-site. It only shows who and an Allow button
        # (no frames, the button's form posts from this same site), so a page opened in the browser is let through
        if base.ACCOUNTS and p.endswith("/api/p/auth/app") and self.top_page():
            return self.app_page()
        if base.ACCOUNTS and p == "/activate":           # the address on a TV's sign-in code: allowing it (signin_codes)
            return code_activate(self)
        return NEXT

    def get_account(self, p):
        """the account and the server's settings; NEXT when it is none of these"""
        if base.ACCOUNTS and p.endswith("/api/p/auth/app/poll"):
            return self.send(*app_pair_poll(self.qs().get("c", "")))
        if base.ACCOUNTS and p.endswith("/api/p/auth/app"):
            return self.app_page()
        if p.endswith("/api/p/auth/me"):
            who = _req.user
            # the settings page: "ok" (the owner, or a server without sign-in), "password" (it asks one), else no
            acc = settings_access(who, None, self.client_ip()) if not setup["needed"] else "setup"
            linked = bool(who and oidc.OIDC and (jload(USERS, {}).get(who) or {}).get("oidc"))
            return self.send(200, {"accounts": base.ACCOUNTS, "user": who, "guests": base.GUESTS, "sso_linked": linked,
                                   "sso": oidc.OIDC_NAME if oidc.OIDC else None, "passwords": not oidc.OIDC_ONLY, "invite_only": base.INVITE_ONLY or bool(first_code(_users_or_none())),
                                   "code_sign_in": base.ACCOUNTS, "library_on_server": base.PUBLIC_MODE and base.ACCOUNTS, "library_locked": vault.on(), "settings": acc if acc in ("ok", "password", "setup") else None})
        if base.ACCOUNTS and p.endswith("/api/p/auth/signins"):     # the account's own recent sign-ins (Settings)
            who = _req.user
            if not who:
                return self.send(401, {"error": "Please sign in"})
            return self.send(200, {"user": who, "signins": signin_list(who)})
        if p.endswith("/api/p/server/settings"):
            acc = settings_access(_req.user, self.admin_password(), self.client_ip())
            if acc != "ok":
                return self.send(429 if acc == "busy" else 403, {"error": "Only the server's owner can change its settings", "need": acc})
            return self.send(200, settings_view())
        if p.endswith("/api/p/server/users"):
            acc = settings_access(_req.user, self.admin_password(), self.client_ip())
            if acc != "ok" or not base.ACCOUNTS:
                return self.send(429 if acc == "busy" else 403, {"error": "Only the server's owner can change its settings", "need": acc})
            return self.send(200, users_view())
        return NEXT

    def post_account(self, p, body, body_bytes):
        """signing in, accounts and the server's settings; NEXT when it is none of these"""
        if p.endswith("/api/p/server/setup"):
            code, d = setup_finish(body, self.client_ip())
            cookie = d.pop("cookie", None)
            return self.send_cookie(code, d, cookie, SESSION_DAYS * 86400) if cookie else self.send(code, d)
        if p.endswith("/api/p/server/settings"):
            acc = settings_access(_req.user, self.admin_password(), self.client_ip())
            if acc != "ok":
                return self.send(429 if acc == "busy" else 403, {"error": "Only the server's owner can change its settings", "need": acc})
            code, d = settings_save(body)
            cookie = d.pop("cookie", None)
            return self.send_cookie(code, d, cookie, SESSION_DAYS * 86400) if cookie else self.send(code, d)
        if p.endswith("/api/p/server/users"):
            acc = settings_access(_req.user, self.admin_password(), self.client_ip())
            if acc != "ok" or not base.ACCOUNTS:
                return self.send(429 if acc == "busy" else 403, {"error": "Only the server's owner can change its settings", "need": acc})
            return self.send(*users_act(body))
        if p.endswith("/api/p/server/invites") or p.endswith("/api/p/server/invites/revoke"):
            acc = settings_access(_req.user, self.admin_password(), self.client_ip())
            if acc != "ok":
                return self.send(429 if acc == "busy" else 403, {"error": "Only the server's owner can change its settings", "need": acc})
            if not base.ACCOUNTS:
                return self.send(400, {"error": "Accounts are off on this server"})
            return self.send(*(invite_revoke(body) if p.endswith("/revoke") else invite_create(body)))
        if base.ACCOUNTS and _only(p, "/api/p/auth/code/"):       # signing a TV in with a code (signin_codes)
            return code_route(self, p, body)
        if base.ACCOUNTS and p.endswith("/api/p/auth/app/start"):
            if _too_many("app:" + self.client_ip(), 20, 600):
                return self.send(429, {"error": "Too many attempts. Please wait a few minutes"})
            c = app_pair_start(body.get("name"), self.client_ip())
            if not c:
                return self.send(503, {"error": CODE_BUSY})
            return self.send(200, {"code": c, "path": "/api/p/auth/app?c=" + c})
        if base.ACCOUNTS and p.endswith("/api/p/auth/app/allow"):
            # the old page's one-click form (a page still open from before): allowing happens at /activate now
            c = (urllib.parse.parse_qs(body_bytes.decode("utf-8", "replace")).get("c") or [""])[0]
            self.send_response(303)
            self.send_header("Location", "/activate?c=" + re.sub(r"[^A-Za-z0-9]", "", c)[:8])
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        if base.ACCOUNTS and p.endswith("/api/p/auth/logout"):
            if body.get("all") is True:                  # Sign out everywhere (this device too)
                code, d = auth_end_all(_req.user)
                if code != 200:
                    return self.send(code, d)
            return self.send_cookie(200, {"ok": True}, "", 0)
        if base.ACCOUNTS and p.endswith("/api/p/auth/delete"):
            code, d = auth_delete(body, _req.user, self.client_ip())
            if code != 200:
                return self.send(code, d)
            return self.send_cookie(200, d, "", 0)
        if base.ACCOUNTS and p.endswith("/api/p/auth/password"):
            code, d = auth_password(body, _req.user, self.client_ip())
            if code != 200:
                return self.send(code, d)
            key = d.pop("key")
            gen = int(jload(USERS, {}).get(_req.user, {}).get("gen", 1))     # the one the change just made
            return self.send_cookie(200, d, session_make(_req.user, gen, key), SESSION_DAYS * 86400)
        if base.ACCOUNTS and (p.endswith("/api/p/auth/signup") or p.endswith("/api/p/auth/login")):
            if oidc.OIDC_ONLY:
                return self.send(403, {"error": "Passwords are turned off on this server"})
            fn = auth_signup if p.endswith("/signup") else auth_login
            code, d = fn(body, self.client_ip())
            if code != 200:
                return self.send(code, d)
            cookie = d.pop("cookie")
            signin_note(d.get("user"), "sign-up" if fn is auth_signup else "password", dev=_device_of(self.headers.get("User-Agent")))
            return self.send_cookie(200, d, cookie, SESSION_DAYS * 86400)
        if base.ACCOUNTS and p.endswith("/api/p/auth/invite"):
            # the sign-up page asks whether an invite still works as soon as it has one (from the link or typed
            # in), so nobody fills in the form for nothing; the sign-up checks it again
            if (base.INVITE_ONLY or first_code(_users_or_none())) and _too_many("invite:" + self.client_ip(), 30, 600):
                return self.send(429, {"error": "Too many attempts. Please wait a few minutes"})
            return self.send(200, invite_check(body.get("invite")))
        return NEXT
