# TubeHaus server, part "handler": loaded by tubehaus_server.py into its one namespace, in order
class H(BaseHTTPRequestHandler):
    # Invidious re-dialled TCP for every companion call under HTTP/1.0; 1.1 keeps
    # the socket. Every reply below either sends a real Content-Length or sets
    # close_connection, so the framing stays honest. Bodies are unchanged.
    protocol_version = "HTTP/1.1"
    # a connection that says nothing for this long is dropped, so idle or deliberately slow
    # clients can't sit on the request slots (kept-alive sockets wait for their next request the same way)
    timeout = 30
    # head and body are two writes: with Nagle a small body on a kept-alive socket
    # waits ~40 ms for the client's delayed ACK
    disable_nagle_algorithm = True

    def handle_one_request(self):
        # Handler exceptions used to escape into a socketserver traceback nobody reads.
        t0 = time.time()
        try:
            return BaseHTTPRequestHandler.handle_one_request(self)
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True
        except Exception as ex:
            self.close_connection = True
            log("http", "%s %s unhandled %s: %s" % (getattr(self, "command", "?"),
                str(getattr(self, "path", "?"))[:60], type(ex).__name__, str(ex)[:120]), t0, every=0)

    def send_file_range(self, path, ctype):
        """a file on disk, with Range (the player seeks in it)"""
        size = os.path.getsize(path)
        start, end = 0, size - 1
        m = re.fullmatch(r"bytes=(\d*)-(\d*)", (self.headers.get("Range") or "").strip())
        partial = bool(m and (m.group(1) or m.group(2)))
        if partial:
            if m.group(1):
                start = int(m.group(1))
                end = min(int(m.group(2)), size - 1) if m.group(2) else size - 1
            else:
                start = max(0, size - int(m.group(2)))
            if start > end or start >= size:
                self.send_response(416)
                self.send_header("Content-Range", f"bytes */{size}")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
        self.send_response(206 if partial else 200)
        self.send_header("Content-Type", ctype)
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Cache-Control", "private, max-age=3600")
        if partial:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.send_header("Content-Length", str(end - start + 1))
        self.end_headers()
        if self.command == "HEAD":
            return
        try:
            with open(path, "rb") as f:
                f.seek(start)
                left = end - start + 1
                while left > 0:
                    chunk = f.read(min(1 << 20, left))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    left -= len(chunk)
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True

    def send_page(self, page):
        b = page.encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'")
        self.send_header("X-Frame-Options", "DENY")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def send(self, code, obj, also=()):
        b = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        for c in also:                         # more cookies (signin_codes)
            self.send_header("Set-Cookie", c)
        if not personal(self.path):
            self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def do_OPTIONS(self):
        self.send_response(204)
        if personal(self.path):                # no permission for other web sites: the browser stops there
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type, Range")
        self.send_header("Access-Control-Max-Age", "86400")
        self.send_header("Content-Length", "0")
        self.end_headers()


    def qs(self):
        return {k: v[0] for k, v in urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query).items()}

    def client_ip(self):
        # a proxy adds the address it saw to the end of X-Forwarded-For; what comes before that is
        # whatever the visitor wrote, so it's read from the end, and only from a proxy we can trust
        peer = self.client_address[0]
        hops = [h.strip() for h in (self.headers.get("X-Forwarded-For") or "").split(",") if h.strip()]
        if not hops or not _private_peer(peer):
            return peer
        skip = PUBLIC_PROXIES
        for h in reversed(hops):
            if _private_peer(h):           # another proxy of ours (or a visitor on the home network)
                continue
            if skip:
                skip -= 1
                continue
            return h
        return hops[0]                     # all private: someone at home, as the first proxy saw them

    def basic_guard(self, p):
        """TUBEHAUS_AUTH=basic: Caddy's basic_auth has no limit on wrong passwords, so Caddy asks here first
        (/api/p/auth/basic-gate, only for requests that carry a password) and tells us each one it refused
        (/api/p/auth/basic-fail, from its handle_errors). 10 wrong in 10 minutes from one address: "too many"
        until the oldest of them is 10 minutes old. True when the request was one of these two and has been answered."""
        if not p.endswith(("/api/p/auth/basic-gate", "/api/p/auth/basic-fail")):
            return False
        ip, now = self.client_ip(), time.time()
        with auth_lk:
            fails = basic_fails[ip] = [t for t in basic_fails.get(ip, []) if now - t < 900]
            if p.endswith("/basic-fail") and self.headers.get("Authorization"):
                fails.append(now)
                if len(fails) == 10:
                    log("auth", "10 wrong passwords from one address: held off for 10 minutes", every=0)
            if not fails:
                basic_fails.pop(ip, None)
            if len(basic_fails) > 20000:
                basic_fails.clear()
            blocked = len([t for t in fails if now - t < 600]) >= 10
        if p.endswith("/basic-gate") and not blocked:
            self.send_response(204)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return True
        body = (b"Too many wrong passwords from your network. Please try again in 10 minutes.\n" if blocked
                else b"Please sign in.\n")
        self.send_response(429 if blocked else 401)
        if blocked:
            self.send_header("Retry-After", "600")
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)
        return True

    def needs_sign_in(self, p):
        """True, with a 401 sent, for a household library call from someone not signed in."""
        if not (ACCOUNTS and not PUBLIC_MODE) or _req.user or not personal(p) or _only(p, "/api/p/auth/") or _only(p, "/api/p/admin/"):
            return False
        # guests use what a public instance's visitors use (the library itself is in their browser)
        if GUESTS and _only(p, "/api/p/yt/") and not public_blocked(self.command, p):
            return False
        H.ask_sign_in(self)
        return True

    def top_page(self):
        """a page the browser opens itself (an address typed, a link, a redirect), not a fetch or a frame"""
        mode = (self.headers.get("Sec-Fetch-Mode") or "navigate").lower()
        dest = (self.headers.get("Sec-Fetch-Dest") or "document").lower()
        return mode == "navigate" and dest == "document"

    def link_preview(self, p):
        """a shared link's title and picture for Discord, Telegram, ... which can't sign in or run the app"""
        q = self.qs()
        vid = q.get("v", "") if p == "/watch" else p.split("/")[2]
        vid = vid if re.fullmatch(r"[\w-]{11}", vid) else ""
        return self.send_page(preview_page(vid, preview_info(vid) if vid and LINK_PREVIEWS and rate_ok(self.client_ip()) else None,
                                           PUBLIC + ("/watch?v=" if p == "/watch" else "/shorts/") + vid))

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

    def cross_site(self, p):
        """True, with a 403 sent, when another web site's page asks for a personal part.
        Browsers say where a request comes from (Sec-Fetch-Site, Origin) and pages can't change that."""
        if not personal(p):
            return False
        site = (self.headers.get("Sec-Fetch-Site") or "").lower()
        origin = self.headers.get("Origin")
        bad = site == "cross-site"
        if not bad and origin is not None and site != "same-origin":
            host = (self.headers.get("X-Forwarded-Host") or self.headers.get("Host") or "").split(",")[0].strip().lower()
            bad = urllib.parse.urlsplit(origin).netloc.lower() != host
        if bad:
            log("http", "refused a request from another site to %s (%s)" % (p[:40], (origin or site)[:60]), every=60)
            self.close_connection = True
            self.send(403, {"error": "Not allowed from another web site"})
        return bad

    def over_limit(self, p):
        """429 when one visitor sends too much, 503 when the server is full of viewers."""
        if p.startswith("/companion") or p.endswith("/api/p/health") or re.match(r"/(vi|vi_webp|ggpht|sb)/", p):
            return False
        ip = self.client_ip()
        stat("visitors", ip)
        if not rate_ok(ip):
            self.send(429, {"error": "Too many requests. Please slow down a little"})
            return True
        if ("/api/v1/videos/" in p or "/live/" in p) and not viewer_admit(ip):
            self.send(503, {"error": "This server is busy right now. Please try again in a few minutes"})
            return True
        return False

    def secure(self):
        """ " Secure" unless the page was opened over plain http (http://<server>:8080 at home, as the app
        stores set it up): browsers throw a Secure cookie from an http page away, and signing in just reloads"""
        proto = (self.headers.get("X-Forwarded-Proto") or "").split(",")[0].strip().lower()
        return not (proto == "http" or (not proto and PUBLIC.startswith("http://")))

    def admin_password(self):
        """the settings password the page sends (X-Admin-Password, percent-encoded so any letters pass)"""
        return urllib.parse.unquote(self.headers.get("X-Admin-Password") or "")[:200] or None

    def cookie_value(self, name):
        for part in (self.headers.get("Cookie") or "").split(";"):
            k, _, v = part.strip().partition("=")
            if k == name:
                return v
        return ""

    def cookie_user(self):
        """the account this request is signed in to, or None; self._gen: the session generation it signed in with"""
        self._gen = None
        for part in (self.headers.get("Cookie") or "").split(";"):
            k, _, v = part.strip().partition("=")
            if k == COOKIE:
                return self._session_user(v)
        a = self.headers.get("Authorization") or ""
        if a[:7].lower() == "bearer ":          # an app signed in through the browser (app_pair_*)
            return self._session_user(a[7:].strip())
        user = self.basic_user()
        self._gen = self._basic_gen if user else None
        return user

    def _session_user(self, token):
        user = session_user(token)
        if user:
            self._gen = token.split(".")[2]       # the one session_user has just found current
        return user

    def basic_user(self):
        """The apps sign in with the account's name and password on every request (Authorization: Basic)"""
        a = self.headers.get("Authorization") or ""
        if not (ACCOUNTS and not OIDC_ONLY and a[:6].lower() == "basic "):
            return None
        try:
            user, _, pw = base64.b64decode(a[6:].strip()).decode().partition(":")
        except Exception:
            return None
        if not hasattr(self, "_basic"):           # asked several times a request: one try against the limit
            # the generation read before the password is checked: a change in between makes it old, never new
            self._basic_gen = str((jload(USERS, {}).get(user.strip().lower()) or {}).get("gen", 1))
            got = basic_account(user, pw, self.client_ip())
            self._held_off = got == ""
            self._basic = got or None
        return self._basic

    def ask_sign_in(self):
        """401, or 429 when the app's password wasn't even looked at: "wrong password" would be untrue then"""
        if getattr(self, "_held_off", False):
            return self.send(429, {"error": "Too many attempts. Please wait a few minutes"})
        return self.send(401, {"error": "Please sign in"})

    def send_cookie(self, code, obj, value, max_age, also=()):
        # session tokens are user.expiry.generation.hex-signature; anything else is never sent
        if not (isinstance(value, str) and re.fullmatch(r"[a-z0-9_]{3,24}\.\d+\.\d+\.[0-9a-f]{64}", value)):
            value = ""
        value = "".join(c for c in value if c in "abcdefghijklmnopqrstuvwxyz0123456789_.")
        flags = "HttpOnly; Secure; SameSite=Lax" if self.secure() else "HttpOnly; SameSite=Lax"
        b = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Set-Cookie", f"{COOKIE}={value}; Path=/; Max-Age={int(max_age)}; {flags}")
        for c in also:
            self.send_header("Set-Cookie", c)
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def do_GET(self):
        self.__dict__.pop("_basic", None)
        self.__dict__.pop("_held_off", None)
        _req.user = self.cookie_user() if ACCOUNTS else None
        _req.gen = self._gen if _req.user else None
        p = self.path.split("?")[0].rstrip("/")
        if worker_gate(self, p):
            return
        if self.basic_guard(p):
            return
        if p.endswith("/api/p/auth/check"):         # asked by the reverse proxy for every request
            if not ACCOUNTS or GUESTS or _req.user:
                stat("visitors", self.client_ip())
                self.send_response(204)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            return self.ask_sign_in()
        # single sign-on: before the other-site check, since the provider's page sends the browser back here
        if OIDC and (p.endswith("/api/p/auth/oidc") or p.endswith("/api/p/auth/oidc/callback")):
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
        if ACCOUNTS and p.endswith("/api/p/auth/app") and self.top_page():
            return self.app_page()
        if ACCOUNTS and p == "/activate":           # the address on a TV's sign-in code: allowing it (signin_codes)
            return code_activate(self)
        # Caddy sends only the link readers of chat apps here for these two; a browser gets the app
        if p == "/watch" or p.startswith("/shorts/"):
            return self.link_preview(p)
        if self.cross_site(p) or self.needs_sign_in(p):
            return
        if ACCOUNTS and p.endswith("/api/p/auth/app/poll"):
            return self.send(*app_pair_poll(self.qs().get("c", "")))
        if ACCOUNTS and p.endswith("/api/p/auth/app"):
            return self.app_page()
        if p.endswith("/api/p/auth/me"):
            who = _req.user
            # the settings page: "ok" (the owner, or a server without sign-in), "password" (it asks one), else no
            acc = settings_access(who, None, self.client_ip()) if not setup["needed"] else "setup"
            linked = bool(who and OIDC and (jload(USERS, {}).get(who) or {}).get("oidc"))
            return self.send(200, {"accounts": ACCOUNTS, "user": who, "guests": GUESTS, "sso_linked": linked,
                                   "sso": OIDC_NAME if OIDC else None, "passwords": not OIDC_ONLY, "invite_only": INVITE_ONLY,
                                   "code_sign_in": ACCOUNTS, "library_on_server": PUBLIC_MODE and ACCOUNTS, "settings": acc if acc in ("ok", "password", "setup") else None})
        if ACCOUNTS and p.endswith("/api/p/auth/signins"):     # the account's own recent sign-ins (Settings)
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
            if acc != "ok" or not ACCOUNTS:
                return self.send(429 if acc == "busy" else 403, {"error": "Only the server's owner can change its settings", "need": acc})
            return self.send(200, users_view())
        if self.over_limit(p):
            return
        if p.endswith("/api/p/admin/stats"):
            # the key, not the account, opens it; after 10 wrong keys in 10 minutes nothing is checked
            if not (PUBLIC_MODE and ADMIN_TOKEN):
                return self.send(404, {"error": "not found"})
            ip, now = self.client_ip(), time.time()
            with auth_lk:
                fails = admin_fails[ip] = [t for t in admin_fails.get(ip, []) if now - t < 600]
            if len(fails) >= 10:
                return self.send(429, {"error": "Too many wrong keys. Please wait a few minutes"})
            if not hmac.compare_digest(self.headers.get("X-Admin-Token", "").encode(), ADMIN_TOKEN.encode()):
                with auth_lk:
                    admin_fails.setdefault(ip, []).append(now)
                return self.send(403, {"error": "Wrong key"})
            return self.send(200, admin_stats())
        # (a /latest_version without a title is the music player's audio, a redirect to the stream: open)
        if public_blocked("GET", p) and not (p == "/latest_version" and not self.qs().get("title")):
            return self.send(403, {"error": "Not available on public instances"})
        if (PUBLIC_MODE or guest()) and p.endswith("/yt/feed"):
            # an account on a public instance: its own subscriptions, fetched as a visitor's are
            chs = list(_yt_load()["subs"]) if own_lib() else self.qs().get("ch", "").split(",")
            return self.send(200, feed_for(chs))
        if p.endswith("/yt/party/wait"):
            return self.send(*party_wait(self.qs()))
        if "/yt/cast/" in p:
            if p.endswith("/cast/devices"):
                return self.send(200, cast_devices())
            if p.endswith("/cast/state"):
                return self.send(*screen_state_get(self.qs()))
            if p.endswith("/cast/wait"):
                d = cast_wait(self.qs())
                return self.send(400 if d.get("error") else 200, d)
        if p.endswith("/yt/saved"):
            return self.send(200, saved_list())
        if p.endswith("/yt/saved/avatar"):
            pic = saved_pic(self.qs().get("id", ""), "ch.jpg")
            return self.picture(200 if pic else 404, "image/jpeg", pic or b"")
        if p.endswith("/yt/saved/file"):
            got = saved_file(self.qs().get("id", ""))
            if not got:
                return self.send(404, {"error": "Not kept on the server"})
            return self.send_file_range(*got)
        if p.endswith("/yt/dl") or p.endswith("/yt/dl/file"):
            jid = self.qs().get("job", "")
            if p.endswith("/yt/dl"):
                return self.send(200, ytdl_status(jid))
            j = ytdl_jobs.get(jid)
            if not j or j["status"] != "done":
                return self.send(404, {"error": "Not ready yet"})
            self.send_response(200)
            self.send_header("Content-Type", "video/webm" if j["path"].endswith(".webm") else "audio/mp4" if j["path"].endswith(".m4a") else "video/mp4")
            self.send_header("Content-Length", str(j["size"]))
            self.send_header("Content-Disposition", "attachment; filename*=UTF-8''" + urllib.parse.quote(j["name"]))
            self.end_headers()
            try:
                with open(j["path"], "rb") as f:
                    while chunk := f.read(1 << 20):
                        self.wfile.write(chunk)
            except (BrokenPipeError, ConnectionResetError):
                self.close_connection = True
            j["done_at"] = time.time()
            return
        if p.endswith("/yt/export"):
            name, ctype, data = ytlib_export(self.qs().get("format", ""))
            self.send_response(200)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Disposition", f'attachment; filename="{name}"')
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            return
        if p.endswith("/yt/shorts/next"):
            return self.send(200, shorts_next(self.qs()))
        if p.endswith("/yt/home"):                   # Home ordered by the account's own scores (opt-in, home_rec)
            return self.send(*home_next(self.qs()))
        if p.endswith("/yt/rec"):
            return self.send(*rec_get())
        if p.endswith("/yt/heat"):
            d = heat_page(self.qs())
            return self.send(400 if d.get("error") else 200, d)
        if p.endswith("/yt/dathumb"):
            code, ctype, body = dearrow_thumb(self.qs())
            self.send_response(code)
            self.send_header("Content-Type", ctype)
            self.send_header("Cache-Control", "public, max-age=604800" if code == 200 else "public, max-age=600")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if "/yt/music/" in p and "/api/p/" in p:
            if p.endswith("/yt/music/img"):
                code, ctype, body = music_img(self.qs())
                self.send_response(code)
                self.send_header("Content-Type", ctype)
                self.send_header("Cache-Control", "public, max-age=604800" if code == 200 else "public, max-age=600")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            return self.send(*music_api(p, self.qs()))
        if p.endswith("/yt/topic"):
            d = topic_page(self.qs())
            return self.send(404 if d.get("error") == "unknown topic" else 502 if d.get("error") else 200, d)
        if "/yt/" in p and "/api/p/" in p:
            if p.endswith("/yt/lib"):
                return self.send(200, ytlib_get())
            d = ytlib_query(p, self.qs())
            return self.send(404 if d.get("error") else 200, d)
        if "/hls/" in p:
            return self.hls(p)
        if "/dash/" in p:          # /api/p/dash/<id>.mpd, or Invidious' /api/manifest/dash/id/<id>
            return self.dash(p if p.endswith(".mpd") else "/dash/%s.mpd" % p[-11:])
        if "/live/" in p:
            if p.endswith("/cc.json") and not LIVECC_ENGINES:
                return self.send(200, {"status": "off", "lag": None, "cues": {}})
            return self.live(p)
        if p.startswith("/cap/") or "/api/p/cap/" in self.path.split("?")[0]:
            vid = p.rsplit("/", 1)[-1].replace(".vtt", "")
            q = self.qs()
            try:
                data = cap_direct(vid, q.get("lang") or "en", q.get("auto") == "1")
            except Exception as ex:
                return self.send(502, {"error": str(ex)})
            self.send_response(200)
            self.send_header("Content-Type", "text/vtt; charset=utf-8")
            self.send_header("Cache-Control", "private, max-age=86400")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            return
        if "/sub/" in p:
            vid = p.rsplit("/", 1)[-1].replace(".vtt", "")
            if not re.fullmatch(r"[\w-]{11}", vid):
                return self.send(400, {"error": "Invalid video ID"})
            try:
                tl = self.qs().get("tl") or SUB_LANG     # the viewer's interface language
                if not re.fullmatch(r"[a-z]{2}(-[A-Za-z]{2,4})?", tl):
                    return self.send(400, {"error": "bad language"})
                done = True
                if self.qs().get("part") == "1":
                    # ?part=1: what is translated so far, untranslated lines in the original; X-Sub-Done says
                    # whether to ask again. The translation goes on in the background meanwhile
                    fut = ENG_POOL.submit(sub_vtt, vid, tl)
                    t1 = time.time()
                    while not fut.done() and (vid, tl) not in sub_part and time.time() - t1 < 20:
                        time.sleep(0.1)
                    part = None if fut.done() else sub_part.get((vid, tl))
                    if part is None:
                        data = fut.result(timeout=300)
                    else:
                        data, done = part, False
                else:
                    data = sub_vtt(vid, tl)
            except Exception as ex:
                log("sub", "%s FAIL %s" % (vid, repr(ex)[:100]))
                return self.send(502, {"error": str(ex)})
            self.send_response(200)
            self.send_header("Content-Type", "text/vtt; charset=utf-8")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("X-Sub-Done", "1" if done else "0")
            self.send_header("Access-Control-Expose-Headers", "X-Sub-Done")
            self.send_header("Cache-Control", "public, max-age=86400" if done else "no-store")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            return
        if p.endswith("/api/p/health"):
            return self.send(200, health())
        if p.endswith("/plog"):
            # the player is the only place that sees a playback failure; without this
            # beacon a video that dies mid-playback leaves no trace on the server
            log("player", " ".join("%s=%s" % (re.sub(r"[\x00-\x1f\x7f]", " ", k[:30]), re.sub(r"[\x00-\x1f\x7f]", " ", v[:120]))
                                     for k, v in sorted(self.qs().items())[:20]) or "?", every=0)   # no line breaks: one beacon, one log line
            self.send_response(204)
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        if re.fullmatch(r"(/companion)?/api/v1/captions/[\w-]{11}", p):
            return self.captions_clean()
        if p in ("/companion/videoplayback", "/videoplayback", "/companion/sabr") and worker_redirect(self):
            return
        if p in ("/companion/videoplayback", "/videoplayback"):
            return self.stream()
        if p == "/companion/sabr":
            return self.sabr_stream()
        if "/api/v1/videos/" in p and not p.endswith("/related"):
            return self.videos_api()
        if p.endswith("/latest_version"):
            return self.download()
        if p.startswith("/api/v1/"):
            return self.send(*eng_api(p, self.qs(), warm=True))
        if re.match(r"/(vi|vi_webp|ggpht|sb)/", p):
            return self.image()
        self.send(404, {"error": "not found"})

    def do_POST(self):
        self.__dict__.pop("_basic", None)
        self.__dict__.pop("_held_off", None)
        _req.user = self.cookie_user() if ACCOUNTS else None
        _req.gen = self._gen if _req.user else None    # what an Allow checks again once the body is in (signin_codes)
        p = self.path.split("?")[0].rstrip("/")
        if WORKER_ID:                              # a worker takes nothing sent to it
            self.close_connection = True
            return self.send(404, {"error": "not found"})
        if self.basic_guard(p):
            return
        try:
            n = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            n = -1
        if n < 0 or n > MAX_BODY:        # never wait for, or keep, more than that in memory
            self.close_connection = True
            return self.send(413, {"error": "That is too much to send at once"})
        if self.cross_site(p) or self.needs_sign_in(p):
            self.close_connection = True
            return
        body_bytes = self.rfile.read(n)
        try:
            body = json.loads(body_bytes or b"{}")
        except Exception:
            body = {}
        body = body if isinstance(body, dict) else {}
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
            if acc != "ok" or not ACCOUNTS:
                return self.send(429 if acc == "busy" else 403, {"error": "Only the server's owner can change its settings", "need": acc})
            return self.send(*users_act(body))
        if p.endswith("/api/p/server/invites") or p.endswith("/api/p/server/invites/revoke"):
            acc = settings_access(_req.user, self.admin_password(), self.client_ip())
            if acc != "ok":
                return self.send(429 if acc == "busy" else 403, {"error": "Only the server's owner can change its settings", "need": acc})
            if not ACCOUNTS:
                return self.send(400, {"error": "Accounts are off on this server"})
            return self.send(*(invite_revoke(body) if p.endswith("/revoke") else invite_create(body)))
        if ACCOUNTS and _only(p, "/api/p/auth/code/"):       # signing a TV in with a code (signin_codes)
            return code_route(self, p, body)
        if ACCOUNTS and p.endswith("/api/p/auth/app/start"):
            if _too_many("app:" + self.client_ip(), 20, 600):
                return self.send(429, {"error": "Too many attempts. Please wait a few minutes"})
            c = app_pair_start(body.get("name"), self.client_ip())
            if not c:
                return self.send(503, {"error": CODE_BUSY})
            return self.send(200, {"code": c, "path": "/api/p/auth/app?c=" + c})
        if ACCOUNTS and p.endswith("/api/p/auth/app/allow"):
            # the old page's one-click form (a page still open from before): allowing happens at /activate now
            c = (urllib.parse.parse_qs(body_bytes.decode("utf-8", "replace")).get("c") or [""])[0]
            self.send_response(303)
            self.send_header("Location", "/activate?c=" + re.sub(r"[^A-Za-z0-9]", "", c)[:8])
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        if ACCOUNTS and p.endswith("/api/p/auth/logout"):
            if body.get("all") is True:                  # Sign out everywhere (this device too)
                code, d = auth_end_all(_req.user)
                if code != 200:
                    return self.send(code, d)
            return self.send_cookie(200, {"ok": True}, "", 0)
        if ACCOUNTS and p.endswith("/api/p/auth/delete"):
            code, d = auth_delete(body, _req.user, self.client_ip())
            if code != 200:
                return self.send(code, d)
            return self.send_cookie(200, d, "", 0)
        if ACCOUNTS and p.endswith("/api/p/auth/password"):
            code, d = auth_password(body, _req.user, self.client_ip())
            if code != 200:
                return self.send(code, d)
            gen = int(jload(USERS, {}).get(_req.user, {}).get("gen", 1))     # the one the change just made
            return self.send_cookie(200, d, session_make(_req.user, gen), SESSION_DAYS * 86400)
        if ACCOUNTS and (p.endswith("/api/p/auth/signup") or p.endswith("/api/p/auth/login")):
            if OIDC_ONLY:
                return self.send(403, {"error": "Passwords are turned off on this server"})
            fn = auth_signup if p.endswith("/signup") else auth_login
            code, d = fn(body, self.client_ip())
            if code != 200:
                return self.send(code, d)
            cookie = d.pop("cookie")
            signin_note(d.get("user"), "sign-up" if fn is auth_signup else "password", dev=_device_of(self.headers.get("User-Agent")))
            return self.send_cookie(200, d, cookie, SESSION_DAYS * 86400)
        if ACCOUNTS and p.endswith("/api/p/auth/invite"):
            # the sign-up page asks whether an invite still works as soon as it has one (from the link or typed
            # in), so nobody fills in the form for nothing; the sign-up checks it again
            if INVITE_ONLY and _too_many("invite:" + self.client_ip(), 30, 600):
                return self.send(429, {"error": "Too many attempts. Please wait a few minutes"})
            return self.send(200, invite_check(body.get("invite")))
        if self.over_limit(p):
            return
        if p.endswith("/api/p/stat/play"):           # the player started a video (public instances count it)
            stat("plays")
            return self.send(200, {"ok": True})
        if public_blocked("POST", p):
            return self.send(403, {"error": "Not available on public instances"})
        if p.endswith("/yt/export"):
            name, ctype, data = ytlib_export(str(body.get("format", "")), (body.get("lib") if isinstance(body.get("lib"), dict) else {})
                                             if not own_lib() or isinstance(body.get("lib"), dict) else None)
            self.send_response(200)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Disposition", f'attachment; filename="{name}"')
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            return
        if p.endswith("/yt/cast/send"):
            return self.send(*cast_send(body))
        if p.endswith("/yt/cast/state"):
            return self.send(*screen_state_post(body))
        if p.endswith("/yt/party/create"):
            return self.send(*party_create(body))
        if p.endswith("/yt/party/join"):
            return self.send(*party_join(body))
        if p.endswith("/yt/party/update"):
            return self.send(*party_update(body))
        if p.endswith("/yt/dl"):
            return self.send(*ytdl_start(body))
        if p.endswith("/yt/saved/del"):
            return self.send(*saved_del(body))
        if p.endswith("/yt/import"):
            return self.send(*ytlib_import(body))
        if p.endswith("/yt/shorts/sig"):
            return self.send(*shorts_signal(body))
        if p.endswith("/yt/rec/sig"):
            return self.send(*rec_signal(body))
        if p.endswith("/yt/rec/reset"):
            return self.send(*rec_reset())
        if p.endswith("/yt/rec/merge"):                # what an app learned before it synced (opt-in, home_rec)
            return self.send(*rec_merge(body))
        if p.endswith("/yt/rec"):
            return self.send(*rec_set(body))
        if p.endswith("/yt/shorts/reset"):
            return self.send(*rec_reset())
        if p.endswith("/yt/tr"):                     # titles in the viewer's language (Settings -> Translate titles)
            return self.send(*titles_tr(body))
        if "/yt/" in p and "/api/p/" in p:
            return self.send(*ytlib_post(p, body))
        self.send(404, {"error": "not found"})


    def _pipe_resume(self, req, resp, code, hdrs, t0):
        """Copy an upstream body to the client, resuming with Range when the
        connection is cut short. Nothing is buffered, so length does not matter."""
        want = hdrs.get("Content-Length")
        want = int(want) if want and want.isdigit() else None
        self.send_response(code)
        for h in ("Content-Type", "Content-Range", "Accept-Ranges", "Content-Disposition"):
            if hdrs.get(h):
                self.send_header(h, hdrs[h])
        if want is not None:
            self.send_header("Content-Length", str(want))
        else:
            self.send_header("Connection", "close")
            self.close_connection = True
        self.end_headers()
        sent, resumes = 0, 0
        # bytes go on to the player as they arrive (whole 1 MB reads left it with nothing for 10 s and more on a slow
        # connection, and it gave up: error 1003), and a connection YouTube has slowed to a trickle is left for a new
        # one from where it got to. Only time spent waiting for YouTube counts, so a slow player never looks like a
        # slow YouTube (#286)
        wait_s, wait_b, slow = 0.0, 0, 0
        slow_bps = gv_slow_bps(req.full_url)
        # a resume asks for the rest of what the first answer held, not "bytes=<sent>-" from the file's start: where
        # that starts is in its Content-Range (a suffix range, "bytes=-N", doesn't say), and a 200 is the whole file.
        # With neither, or with the range in the address (range=, where a Range header doesn't apply), there is
        # nothing to resume from (base None)
        m = re.match(r"bytes (\d+)-(\d+)/", hdrs.get("Content-Range") or "")
        base, last = (0, "") if code == 200 else (int(m.group(1)), m.group(2)) if m else (None, "")
        if "range" in urllib.parse.parse_qs(urllib.parse.urlsplit(req.full_url).query):
            base = None
        elif base is not None and last and want is not None and int(last) - base + 1 != want:
            base = None                         # Content-Range and Content-Length disagree: which is right isn't known
        while True:
            try:
                a = time.time()
                chunk = (getattr(resp, "read1", None) or resp.read)(1 << 20)
                wait_s += time.time() - a
                wait_b += len(chunk)
            except Exception as ex:
                log("stream", "cut %s at %dB (%s)" % (
                    self.path.split("?")[0][:40], sent, repr(ex)[:50]), t0)
                getattr(resp, "close", lambda: None)()
                chunk = b""
            if want is not None and len(chunk) > want - sent:
                chunk = chunk[:want - sent]             # never more than the Content-Length the player was promised
            if chunk:
                try:
                    self.wfile.write(chunk)
                except Exception:
                    getattr(resp, "close", lambda: None)()
                    return          # client went away mid-download
                sent += len(chunk)
                if want is not None and sent >= want:
                    # all the player was promised: an answer read to its end is back in the pool already, and anything
                    # more (a replacement longer than asked for) isn't the player's, so it isn't waited for
                    getattr(resp, "close", lambda: None)()
                    break
                if wait_s < GV_SLOW_S:
                    continue
                if wait_b >= slow_bps * wait_s or want is None or base is None or want - sent < GV_SLOW_LEFT or resumes >= 8:
                    wait_s, wait_b = 0.0, 0
                    continue
                slow += 1
                getattr(resp, "close", lambda: None)()
            if want is None or base is None or sent >= want or resumes >= 8:
                break
            wait_s, wait_b = 0.0, 0
            resumes += 1
            r2 = urllib.request.Request(req.full_url, method="GET")
            for k, v in req.header_items():
                if k.lower() != "range":
                    r2.add_header(k, v)
            r2.add_header("Range", "bytes=%d-%s" % (base + sent, last))
            try:
                # WARP sometimes refuses a new tunnel (502 on CONNECT): try again twice before giving up
                for i in range(3):
                    try:
                        resp = gv_fetch(r2.full_url, dict(r2.header_items()), 120)
                        break
                    except urllib.error.HTTPError:
                        raise
                    except Exception:
                        if i == 2:
                            raise
                        time.sleep(0.3 * (i + 1))
                # only an answer that starts where the player's bytes stopped goes on (a 200 is the file from its start)
                if resp.status != 206 or not (resp.headers.get("Content-Range") or "").startswith("bytes %d-" % (base + sent)):
                    getattr(resp, "close", lambda: None)()
                    raise ValueError("answered %s, not bytes from %d" % (resp.status, base + sent))
            except Exception as ex:
                log("stream", "resume FAIL %dB %s" % (sent, repr(ex)[:60]), t0)
                if isinstance(ex, urllib.error.HTTPError) and ex.code == 403:
                    gv_cut_off(r2.full_url, "bytes=%d-" % (base + sent))
                break
        if want is not None and sent < want:
            self.close_connection = True        # cut short: the player sees it end and asks again, rather than wait
        if resumes:
            log("stream", "%dB with %d resume(s)%s %s" % (
                sent, resumes, " (%d for a slow connection)" % slow if slow else "", self.path.split("?")[0][:40]), t0, every=0)
        return

    def captions_clean(self):
        # /companion/api/v1/captions/<id>: the list of tracks (JSON), or with ?label= (or ?lang=, and ?tlang= for
        # YouTube's machine translation) one track as plain WebVTT: YouTube's automatic captions have a timestamp
        # before every word, which Apple's player (the iPad/iPhone app) shows as text
        vid, q = self.path.split("?")[0].rstrip("/")[-11:], self.qs()
        try:
            if not q.get("label") and not q.get("lang"):
                return self.send(200, {"captions": eng_caption_list(vid)})
            raw = eng_caption(vid, q.get("label", ""), q.get("lang", ""), q.get("tlang", ""))
        except EngError as e:
            return self.send(e.code, {"error": str(e)})
        except Exception as ex:
            log("captions", "FAIL %s" % repr(ex)[:80], every=60)
            return self.send(502, {"error": "Couldn't get the captions"})
        body = _clean_vtt(raw.decode("utf-8", "replace")).encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/vtt; charset=utf-8")
        self.send_header("Cache-Control", "private, max-age=3600")
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def stream(self):
        # /companion/videoplayback?<YouTube's query>&host=<its server>: a video or audio stream, through YT_PROXY
        # (a stream only plays from the address it was given to). Ranges pass through; a cut connection resumes.
        url = gv_url(self.path)
        if not url:
            return self.send(400, {"error": "Not a stream address"})
        if not self_stream_ok(self):
            return
        h = {"User-Agent": VIS_UA, "Origin": "https://www.youtube.com", "Referer": "https://www.youtube.com/"}
        if self.headers.get("Range"):
            h["Range"] = self.headers["Range"]
        self._ra_started = False                 # set by ra_serve once its answer has begun
        try:
            if ra_serve(self, url):              # from the read-ahead (HT_READAHEAD), when it's a segment-sized range
                return
        except Exception as ex:
            log("readahead", "ERROR %s" % repr(ex)[:80], every=0)
            if self._ra_started:                  # the answer had begun: the player sees it cut short and asks again
                self.close_connection = True
                return
        if RA_AHEAD_S > 0:
            url = gv_current(url)                # the read-ahead's fresh address after a 403, when there is one
        req = urllib.request.Request(url, headers=h)
        t0 = time.time()
        try:
            r = gv_fetch(url, h, 60)
        except urllib.error.HTTPError as e:
            log("stream", "%d %s" % (e.code, url.split("?")[0][:60]), t0)
            if e.code == 403:
                gv_cut_off(url, h.get("Range"))
            return self.send(e.code, {"error": "YouTube answered %d for the stream" % e.code})
        except Exception as ex:
            log("stream", "FAIL %s" % repr(ex)[:80], t0)
            return self.send(502, {"error": "No connection to YouTube"})
        return self._pipe_resume(req, r, r.status, r.headers, t0)

    def sabr_stream(self):
        # /companion/sabr?v=<id>&itag=<n>[&xtags=]: a format YouTube gives only over SABR, from the helper (ranges pass through)
        if not self_stream_ok(self):
            return
        t0 = time.time()
        try:
            # (without a worker's thw/tht, which are the stream server's and not the helper's)
            q = "&".join(x for x in self.path.split("?", 1)[-1].split("&") if not x.startswith(("thw=", "tht=")))
            r = sabr_get("/track?" + q, self.headers.get("Range"), 90)
        except urllib.error.HTTPError as e:
            log("stream", "SABR %d" % e.code, t0, every=0)
            return self.send(e.code if e.code in (400, 404, 416) else 502, {"error": "No SABR stream"})
        except Exception as ex:
            log("stream", "SABR FAIL %s" % repr(ex)[:80], t0, every=0)
            return self.send(502, {"error": "No SABR stream"})
        self.send_response(r.status)
        for h in ("Content-Type", "Content-Range", "Accept-Ranges", "Content-Length"):
            if r.headers.get(h):
                self.send_header(h, r.headers[h])
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        try:
            while True:
                b = r.read(256 * 1024)
                if not b:
                    break
                self.wfile.write(b)
        except (BrokenPipeError, ConnectionResetError):
            pass
        finally:
            r.close()

    def image(self):
        # /vi/<id>/<name>.jpg, /ggpht/..., /sb/i/...: pictures from YouTube's servers, so the viewer's browser talks only to this one
        code, ctype, body = eng_img(self.path)
        m = re.match(r"/(?:vi|vi_webp)/([\w-]{11})/", self.path) if code != 200 else None
        own = saved_pic(m.group(1)) if m else None         # a video kept on this server that YouTube deleted (#555)
        if own:
            code, ctype, body = 200, "image/jpeg", own
        self.picture(code, ctype, body)

    def picture(self, code, ctype, body):
        ctype = _IMG_TYPES.get((ctype or "").split(";")[0].strip().lower(), "application/octet-stream")   # a known picture type, never YouTube's header text
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Cache-Control", "public, max-age=86400" if code == 200 else "public, max-age=300")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def videos_api(self):
        # The engine's answer, with hlsUrl pointing at our own live proxy for live streams,
        # from the cache above when we can, because otherwise every click waits on YouTube.
        if worker_forward(self, self.path.split("?")[0].rstrip("/")):
            return
        t0 = time.time()
        key = self.path
        if key.endswith(("?fast=1", "&fast=1")):        # "?fast=1" or "?hl=it&fast=1"
            # the quick answer is asked for when the full one isn't at hand: if it is (prefetched), that one
            with vid_lk:
                if key[:-7] in vid_cache:
                    key = key[:-7]
        with vid_lk:
            hit = vid_cache.get(key)
        if hit and time.time() - hit[0] < VID_STALE:
            age = time.time() - hit[0]
            code, body = hit[1], hit[2]
            if age > VID_FRESH:
                with vid_lk:
                    stale = key not in vid_busy
                    if stale:
                        vid_busy.add(key)
                if stale:
                    threading.Thread(target=vid_bg, args=(key,), name="vid-" + key[-11:], daemon=True).start()
            log("videos", "cache %ds %s" % (age, key.split("/")[-1][:20]), t0, every=300)
        else:
            code, body = vid_fetch_once(key)
            d = None
            try:
                if code == 200:
                    d = json.loads(body)
            except Exception as ex:
                log("videos", "parse FAIL %d %s" % (code, repr(ex)[:100]), t0)
            hl = dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(key).query)).get("hl", "")   # as vid_fetch reads it: the last one
            if VID_PREFETCH and not bot_walled() and isinstance(d, dict) and d.get("recommendedVideos"):
                threading.Thread(target=vid_bg, args=(None, d, hl), name="vid-warm", daemon=True).start()
            m = re.match(r"/api/v1/videos/([\w-]{11})", key)
            if m and code == 200:
                # the comments are YouTube's slowest answer (~0.8 s): asked for now, they're ready when the page scrolls there
                threading.Thread(target=eng_api, args=("/api/v1/comments/" + m.group(1), dict({"sort_by": "top"}, **({"hl": hl} if hl else {}))),
                                 name="comments-warm", daemon=True).start()
        if code == 200 and (WORKER_ID or getattr(_req, "cap", 0)):
            try:                                   # a worker's streams marked as its own; this server's capped
                body = worker_json(json.dumps(cap_formats(json.loads(body), getattr(_req, "cap", 0)), ensure_ascii=False).encode())
            except Exception:
                pass
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def end_headers(self):
        if WORKER_ID and self.path.startswith("/companion/") and \
                b"access-control-allow-origin" not in b"".join(getattr(self, "_headers_buffer", [])).lower():
            # streams for the main server's pages (once: a second copy of the header and the browser refuses it)
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Access-Control-Expose-Headers", "Content-Length, Content-Range")
        if "/live/" in self.path:
            self.send_header("Access-Control-Allow-Origin", "*")
        super().end_headers()

    def do_HEAD(self):
        # Shaka guesses the manifest type from a HEAD's Content-Type
        p = self.path.split("?")[0]
        if self.basic_guard(p.rstrip("/")):
            return
        self.send_response(200)
        self.send_header("Connection", "close")   # nothing to frame a HEAD reply with
        if "/live/" in p:
            self.send_header("Content-Type", "video/mp2t" if "/live/s/" in p or "/live/q/" in p else "application/vnd.apple.mpegurl")
        self.end_headers()

    def download(self):
        # Browsers fetch a download in one un-ranged request, which YouTube
        # throttles to a crawl for adaptive formats; pull it in 10 MB ranges instead.
        qs = {k: v[0] for k, v in urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query).items()}
        vid, itag = qs.get("id", ""), qs.get("itag", "")
        if not re.fullmatch(r"[\w-]{11}", vid) or not itag.isdigit():
            return self.send(400, {"error": "bad id/itag"})
        t0 = time.time()
        try:
            url = eng_format_url(vid, itag)
            if not qs.get("title"):
                self.send_response(302)
                self.send_header("Location", _companion_url(url))
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            size = eng_format_size(vid, itag, url)
        except Exception as ex:
            log("download", f"latest_version {vid}/{itag} FAIL 502 {repr(ex)[:120]}", t0, every=0)
            return self.send(502, {"error": f"Couldn't get the video URL: {ex}"})
        log("download", f"latest_version {vid}/{itag} ok clen={size}", t0, every=0)
        name = qs.get("title") or f"{vid}.{itag}"
        if size is None:
            # muxed formats (e.g. itag 18) carry no clen but are ratebypass: pass the single stream through
            try:
                up = gv_open(url, timeout=60)
            except Exception as ex:
                log("download", f"open {vid}/{itag} FAIL 502 {repr(ex)[:120]}", t0, every=0)
                return self.send(502, {"error": f"Download failed: {ex}"})
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            if up.headers.get("Content-Length"):
                self.send_header("Content-Length", up.headers["Content-Length"])
            else:
                self.send_header("Connection", "close")   # unknown length frames by close
            self.send_header("Content-Disposition", "attachment; filename*=UTF-8''" + urllib.parse.quote(name))
            self.end_headers()
            try:
                while chunk := up.read(1 << 16):
                    self.wfile.write(chunk)
            except (BrokenPipeError, ConnectionResetError):
                self.close_connection = True
            except Exception as ex:
                self.close_connection = True
                log("download", f"passthrough {vid}/{itag} FAIL {repr(ex)[:120]}", t0, every=0)
            return
        self.send_response(200)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(size))
        self.send_header("Content-Disposition", "attachment; filename*=UTF-8''" + urllib.parse.quote(name))
        self.end_headers()
        pos, step = 0, 10_000_000
        try:
            while pos < size:
                end = min(pos + step, size) - 1
                for attempt in range(3):
                    try:
                        chunk = gv_open(f"{url}&range={pos}-{end}", timeout=60).read()
                        break
                    except (BrokenPipeError, ConnectionResetError):
                        raise
                    except Exception:
                        if attempt == 2:
                            raise
                self.wfile.write(chunk)
                pos = end + 1
            log("download", f"sent {vid}/{itag} {size}B", t0, every=0)
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True
        except Exception as ex:
            self.close_connection = True
            log("download", f"stream {vid}/{itag} FAIL at {pos}/{size} {repr(ex)[:120]}", t0, every=0)
        if pos < size:
            self.close_connection = True   # short body: the socket must not be reused

    def dash(self, p):
        # /api/p/dash/<id>.mpd: every quality for the web player (dash_mpd)
        if worker_forward(self, self.path.split("?")[0].rstrip("/")):
            return
        m = re.search(r"/dash/([\w-]{11})\.mpd$", p)
        if not m:
            return self.send(404, {"error": "not found"})
        t0 = time.time()
        try:
            text = dash_mpd(m.group(1))
        except Exception as ex:
            log("dash", "%s FAIL %s" % (m.group(1), repr(ex)[:120]), t0)
            return self.send(502, {"error": "Couldn't make the stream list: %s" % ex})
        b = text.encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/dash+xml")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def hls(self, p):
        # /api/p/hls/<id>.m3u8 (the list of qualities), /api/p/hls/<id>/<itag>.m3u8 (one of them)
        if worker_forward(self, self.path.split("?")[0].rstrip("/")):
            return
        m = re.search(r"/hls/([\w-]{11})(?:/(\d+(?:-[A-Za-z]{2,3}(?:-[A-Za-z0-9]{1,8})*)?))?\.m3u8$", p)
        if not m:
            return self.send(404, {"error": "not found"})
        t0 = time.time()
        try:
            try:
                h = max(0, min(4320, int(self.qs().get("h") or 0)))
            except ValueError:
                h = 0
            text = hls_media(m.group(1), m.group(2)) if m.group(2) else hls_master(m.group(1), h)
        except Exception as ex:
            log("hls", "%s FAIL %s" % (p.rsplit("/hls/", 1)[-1][:24], repr(ex)[:120]), t0)
            return self.send(502, {"error": "Couldn't make the stream list: %s" % ex})
        b = text.encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/vnd.apple.mpegurl")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def sabr_live(self, part, t0, vid=None):
        """/api/p/live/sabr/<master.m3u8|media.m3u8|seg>?v=..: the SABR helper's live HLS, its relative
        addresses kept relative (they resolve under /api/p/live/sabr/)"""
        q = urllib.parse.urlsplit(self.path).query if vid is None else urllib.parse.urlencode({"v": vid})
        try:
            r = sabr_get("/live/%s?%s" % (part, q), None, 40)
            b = r.read()
        except urllib.error.HTTPError as e:
            log("live", "SABR %s %d" % (part, e.code), t0, every=0)
            return self.send(e.code if e.code in (400, 404) else 502, {"error": "No live SABR stream"})
        except Exception as ex:
            log("live", "SABR %s FAIL %s" % (part, repr(ex)[:80]), t0, every=0)
            return self.send(502, {"error": "No live SABR stream"})
        if vid is not None:                            # the master, asked at /api/p/live/<id>.m3u8: addresses from the root
            b = re.sub(rb"(?m)^(media\.m3u8\?)", ("%s/api/p/live/sabr/" % LIVE_ORIGIN).encode() + rb"\1", b)
            b = b.replace(b'URI="media.m3u8?', ('URI="%s/api/p/live/sabr/media.m3u8?' % LIVE_ORIGIN).encode())
        self.send_response(200)
        self.send_header("Content-Type", r.headers.get("Content-Type") or "application/octet-stream")
        self.send_header("Cache-Control", r.headers.get("Cache-Control") or "no-cache")
        self.send_header("Content-Length", str(len(b)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        self.wfile.write(b)

    def live(self, p):
        qs = urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query)
        t0 = time.time()
        try:
            ms = re.search(r"/live/sabr/(master\.m3u8|media\.m3u8|seg\.mp4)$", p)
            if ms:                                     # a live stream over SABR (the helper's HLS)
                return self.sabr_live(ms.group(1), t0)
            mq = re.search(r"/live/q/([\w-]{11})/(\d+)/(\d+)\.ts$", p)
            if "/live/s/" in p or mq:                  # media segment
                if mq:                                 # an older one by number (live_back_lines): the newest's address with it
                    vid, itag, sq = mq.group(1), mq.group(2), int(mq.group(3))
                    pl = live_pull(vid, itag, create=False)
                    tmpl = pl.tmpl if pl else None
                    if not tmpl:
                        text = YT.open(live_entry(vid)["variants"][itag][1], timeout=20).read().decode()
                        tmpl = [l for l in text.splitlines() if l.startswith("https://")][-1]
                    m0 = re.search(r"/sq/(\d+)/", tmpl)
                    if not m0:
                        return self.send(404, {"error": "segment"})
                    u = tmpl.replace(m0.group(0), "/sq/%d/" % sq, 1)
                else:
                    b = p.rsplit("/", 1)[1].removesuffix(".ts")
                    u = base64.urlsafe_b64decode(b + "=" * (-len(b) % 4)).decode()
                if not re.match(r"^https://[\w.-]+\.googlevideo\.com/videoplayback/", u):
                    return self.send(400, {"error": "bad url"})
                mk = re.search(r"/id/([\w-]{11})[^/]*/itag/(\d+)/.*?/sq/(\d+)/", u)
                pl = live_pull(mk.group(1), mk.group(2), create=False) if mk else None
                got = pl.segment(int(mk.group(3))) if pl else None
                if got:
                    self.send_response(200)
                    self.send_header("Content-Type", got[0])
                    self.send_header("Content-Length", str(len(got[1])))
                    self.send_header("Cache-Control", "no-store")
                    self.end_headers()
                    self.wfile.write(got[1])
                    return
                try:
                    r = YT.open(urllib.request.Request(u), timeout=30)
                except urllib.error.HTTPError as he:
                    m2 = re.search(r"/id/([\w-]{11})", u)
                    if he.code == 403 and m2 and m2.group(1) in LIVE_CACHE:
                        LIVE_CACHE[m2.group(1)]["at"] = 0
                        log("live", f"segment 403 {m2.group(1)} -> forcing re-resolve", t0, every=0)
                    else:
                        log("live", f"segment {he.code}", t0)
                    # rebuild the same segment from a fresh playlist instead of failing the player
                    r = live_segment_retry(u, he.code)
                    if r is None:
                        raise
                self.send_response(200)
                self.send_header("Content-Type", r.headers.get("Content-Type") or "video/mp2t")
                if r.headers.get("Content-Length"):
                    self.send_header("Content-Length", r.headers["Content-Length"])
                else:
                    self.send_header("Connection", "close")   # unknown length frames by close
                self.end_headers()
                while True:
                    chunk = r.read(65536)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                return
            mc = re.search(r"/live/([\w-]{11})/cc\.json$", p)
            if mc:                                     # live captions
                q = {k: v[0] for k, v in qs.items()}
                try:
                    lo, hi = int(q.get("from", "0")), int(q.get("to", "0"))
                except ValueError:
                    return self.send(400, {"error": "bad range"})
                c = live_cc(mc.group(1), q.get("engine"))
                return self.send(200, {"status": c.status, "lag": c.lag, "cues": c.get(lo, min(hi, lo + 40))})
            m = re.search(r"/live/([\w-]{11})(?:\.m3u8)?(?:/(\d+)(?:\.m3u8)?)?$", p)
            if not m:
                return self.send(400, {"error": "video id"})
            vid, itag = m.group(1), m.group(2)
            if itag is None and sabr_live_first(vid):
                return self.sabr_live("master.m3u8", t0, vid)
            try:
                e = live_entry(vid)
            except Exception as ex:
                # no HLS from the usual clients: SABR, the way youtube.com itself plays it
                if itag is None and SABR != "0":
                    log("live", "%s no HLS (%s) -> SABR" % (vid, repr(ex)[:80]), t0, every=0)
                    return self.sabr_live("master.m3u8", t0, vid)
                raise
            if itag is None:                           # master playlist
                lines = ["#EXTM3U", "#EXT-X-INDEPENDENT-SEGMENTS"]
                for t, (inf, _) in sorted(e["variants"].items(), key=lambda kv: int(kv[0])):
                    inf = re.sub(r',SUBTITLES="[^"]*"', "", inf)
                    lines += [inf, f"{LIVE_ORIGIN}/api/p/live/{vid}/{t}.m3u8"]
                body = ("\n".join(lines) + "\n").encode()
            else:                                      # media playlist
                pl = live_pull(vid, itag) if itag in e["variants"] else None
                text = pl.playlist() if pl else None
                # Apple's own player (AVPlayer: the Apple apps, Safari on iPhone and iPad) stops following a live
                # playlist with the hour of history in front (#466): it gets the plain live window
                back = "AppleCoreMedia" not in (self.headers.get("User-Agent") or "")
                win = pl.window(back) if text else None
                if win:
                    body = win.encode()
                elif text:
                    body = live_window(text, vid, itag, back).encode()
                else:
                  try:
                    text = YT.open(e["variants"][itag][1], timeout=20).read().decode()
                  except Exception as ex:
                    log("live", f"playlist {vid}/{itag} stale ({repr(ex)[:80]}) -> re-resolve", t0, every=0)
                    e = live_entry(vid, force=True)
                    text = YT.open(e["variants"][itag][1], timeout=20).read().decode()
                  body = live_window(text, vid, itag, back).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/vnd.apple.mpegurl")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True
        except Exception as ex:
            log("live", f"502 {p[:60]} {type(ex).__name__}: {str(ex)[:120]}", t0, every=0)
            self.close_connection = True   # headers may already be out
            try:
                self.send(502, {"error": str(ex)[:300]})
            except Exception:
                pass

    def log_message(self, *a):
        pass


class Server(ThreadingHTTPServer):
    """At most MAX_CONN requests at once; beyond that answer 503 right away instead of piling up threads."""
    daemon_threads = True
    # listen(5) overflowed on bursts of new connections (Caddy refilling its idle pool, clients on :3010):
    # ~0.2 s extra behind Caddy, 1-7 s SYN retries for direct clients; the kernel still caps this at somaxconn
    request_queue_size = 128
    slots = threading.BoundedSemaphore(MAX_CONN) if MAX_CONN else None
    BUSY = b'{"error": "This server is busy right now. Try again soon"}'

    def process_request(self, request, client_address):
        if self.slots and not self.slots.acquire(timeout=0.2):   # short: never stall the accept loop
            try:
                request.sendall(b"HTTP/1.1 503 Service Unavailable\r\nContent-Type: application/json\r\n"
                                b"Retry-After: 10\r\nConnection: close\r\nContent-Length: %d\r\n\r\n" % len(self.BUSY) + self.BUSY)
            except OSError:
                pass
            self.shutdown_request(request)
            return
        super().process_request(request, client_address)

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            if self.slots:
                self.slots.release()
