# TubeHaus server, part "invites": loaded by tubehaus_server.py into its one namespace, in order
# ---------- invites: new accounts only with a code from the server's owner (HT_INVITE_ONLY, #265) ----------
# The owner makes an invite on the settings page: 16 characters from the app codes' alphabet (80 bits), shown as
# a code, a link (/signup#invite=...) and a QR code. Kept in STATE/invites.json (written atomically, readable by the
# server alone): looked up by its SHA-256, with the code itself (so the owner can show it again on the settings page,
# and nothing else ever returns it), its last 4 characters, a note, an expiry and how many accounts it may make.
# Invites made by the first build of this have no code stored: they still work and can be revoked, but not shown.
# A sign-up checks the invite before anything else, all under auth_lk: it reserves a use of it in invites.json
# ("pending": the account's name and when), only then writes the account, and then turns the reservation into a use.
# A reservation counts as a use, so a single-use code can't make two accounts whichever write fails: no reservation
# written, no account; no account written, the reservation is taken back (or dropped later, see below); the last
# step not written, the account stands and its reservation keeps counting. Whenever invites are read under the lock
# a reservation whose account exists becomes a use, and one without an account is dropped after INVITE_PENDING_SECS.
# Used up and expired invites stay on the list, marked so, for INVITE_KEEP_DAYS after they ended; at most
# INVITE_MAX_KEPT are kept in all (the oldest ended ones go first).
# The sign-up page asks invite_check (POST /api/p/auth/invite) as soon as it has a code, so a used up or expired one
# is said at once; that answer is the state alone and only a hint, the sign-up checks again.
INVITES = f"{STATE}/invites.json"
INVITE_HOURS = (24, 168, 720, 0)          # a day, a week, 30 days, never
INVITE_MAX_OPEN = 200
INVITE_MAX_KEPT = 500                     # open and ended together
INVITE_KEEP_DAYS = 30                     # an ended invite stays on the owner's list this long
INVITE_PENDING_SECS = 600                 # a reservation whose account never got written is dropped after this


class InviteError(ValueError):
    """single sign-on would make a new account without a working invite; back: where the browser was going"""

    def __init__(self, msg, back="/"):
        super().__init__(msg)
        self.back = back


def invite_norm(code):
    """a code as typed or linked: capitals and digits only (dashes and spaces dropped)"""
    return re.sub(r"[^A-Z0-9]", "", str(code or "").upper())[:32]


def _invite_key(code):
    return hashlib.sha256(code.encode()).hexdigest()


def _invite_show(code):
    """a stored code as shown: in groups of four"""
    return "-".join(code[i:i + 4] for i in range(0, len(code), 4))


def _invite_pending(v):
    """the reservations of an invite: sign-ups under way, or whose last write failed (see the top)"""
    p = v.get("pending")
    return [x for x in p if isinstance(x, dict) and isinstance(x.get("user"), str)] if isinstance(p, list) else []


def _invite_taken(v):
    """its uses so far, the reservations counted in"""
    return int(v["used"]) + len(_invite_pending(v))


def _invite_state(v, now):
    """"ok" (it works), "used" (no uses left) or "expired"; None for an entry that isn't an invite"""
    try:
        if _invite_taken(v) >= int(v["max"]):
            return "used"
        if v["expires"] and v["expires"] <= now:
            return "expired"
    except (KeyError, TypeError, ValueError, AttributeError, OverflowError):   # (Infinity in an edited file)
        return None
    return "ok"


def _invite_ended(v, state):
    """when an invite that no longer works stopped working (its last use, or its expiry)"""
    try:
        t = float((v.get("done") or v.get("created") or 0) if state == "used" else v["expires"])
    except (TypeError, ValueError, OverflowError):
        return 0.0
    return t if math.isfinite(t) else 0.0


def _invites_tidy(d, now):
    """the invites worth keeping: the open ones, and ended ones for INVITE_KEEP_DAYS, at most INVITE_MAX_KEPT in all"""
    out, ended = {}, []
    for k, v in (d.items() if isinstance(d, dict) else ()):
        st = _invite_state(v, now)
        if st is None:
            continue
        if st != "ok":
            t = _invite_ended(v, st)
            if now - t > INVITE_KEEP_DAYS * 86400:
                continue
            ended.append((t, k))
        out[k] = v
    for _, k in sorted(ended)[:max(len(out) - INVITE_MAX_KEPT, 0)]:
        del out[k]
    return out


def _invites_save_locked(d):
    """invites.json written, readable by the server alone. Only with auth_lk held"""
    os.makedirs(STATE, exist_ok=True)
    tmp = INVITES + ".tmp"
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as fh:
        json.dump(d, fh, ensure_ascii=False)
    os.replace(tmp, INVITES)


def _invite_mark_done(v, now):
    """"done" (when it was used up) set or cleared to match its uses"""
    if _invite_taken(v) >= int(v["max"]):
        v.setdefault("done", int(now))
    else:
        v.pop("done", None)


def _invites_reconcile(d, users, now):
    """reservations settled: one whose account exists becomes a use, one without an account is dropped once it's
    older than INVITE_PENDING_SECS (or as far ahead: a clock set back). Nothing at all without users: users.json that
    can't be read reads as none, and that mustn't drop the reservations of accounts that exist. True when anything
    changed"""
    changed = False
    if not isinstance(users, dict) or not users:
        return False
    for v in d.values():
        if not isinstance(v, dict) or "pending" not in v:
            continue
        try:
            raw, keep, used = v["pending"], [], int(v["used"])
            for p in (raw if isinstance(raw, list) else ()):
                if not isinstance(p, dict) or not isinstance(p.get("user"), str):
                    continue
                if p["user"] in users:
                    used += 1
                    continue
                try:
                    t = float(p.get("t") or 0)
                except (TypeError, ValueError, OverflowError):
                    t = 0.0
                if abs(now - t) <= INVITE_PENDING_SECS:           # (False for NaN)
                    keep.append(p)
        except (TypeError, ValueError, OverflowError):
            continue                                  # not an invite: _invites_tidy drops it
        if keep == raw and used == v["used"]:
            continue
        v["used"] = used
        if keep:
            v["pending"] = keep
        else:
            v.pop("pending", None)
        _invite_mark_done(v, now)
        changed = True
    return changed


def _invites_load_locked(now, users=None):
    """the invites as they stand, reservations settled (written back when that or tidying changed anything, as far as
    it can be: a read never fails over it). users: users.json as already read. Only with auth_lk held (it takes no
    lock itself)"""
    raw = jload(INVITES, {})
    d = _invites_tidy(raw, now)
    changed = _invites_reconcile(d, jload(USERS, {}) if users is None else users, now)
    if changed:
        d = _invites_tidy(d, now)
    if changed or (isinstance(raw, dict) and len(d) != len(raw)):
        try:
            _invites_save_locked(d)
        except OSError:
            log("auth", "invites not saved")
    return d


def _invite_ok_locked(code, now, users):
    """(stored key, the invites as loaded) for a code that still works, else None. Only with auth_lk held, and it takes
    no lock itself: no _too_many or session_make in here (auth_lk isn't reentrant)"""
    code = invite_norm(code)
    if not code:
        return None
    key, d = _invite_key(code), _invites_load_locked(now, users)
    v = d.get(key)
    return (key, d) if v is not None and _invite_state(v, now) == "ok" else None


def _account_write_locked(users, user, rec, invite=None):
    """a new account written to users.json; invite: what _invite_ok_locked gave, a use of it reserved before and made
    a use after. False when the sign-up failed: then there's no account (and at most a reservation without one, which
    _invites_reconcile drops). Once users.json is written it's True, whatever fails after. Only with auth_lk held"""
    now = time.time()
    if invite:
        key, d = invite
        v = d[key]
        v["pending"] = [p for p in _invite_pending(v) if p["user"] != user] + [{"user": user, "t": int(now)}]
        _invite_mark_done(v, now)
        try:
            _invites_save_locked(d)
        except OSError:
            log("auth", "new account not made: its invite couldn't be reserved", every=0)
            return False
    users[user] = rec
    try:
        jsave(USERS, users)
    except OSError:
        users.pop(user, None)
        if invite:
            v["pending"] = [p for p in _invite_pending(v) if p["user"] != user]
            if not v["pending"]:
                del v["pending"]
            _invite_mark_done(v, now)
            try:
                _invites_save_locked(d)
            except OSError:
                log("auth", "new account not written, and its invite reservation stays for now", every=0)
                return False
        log("auth", "new account not written", every=0)
        return False
    try:
        os.chmod(USERS, 0o600)
    except OSError:
        log("auth", "users.json: mode not set", every=0)
    if invite:
        v["pending"] = [p for p in _invite_pending(v) if p["user"] != user]
        if not v["pending"]:
            del v["pending"]
        v["used"] = int(v["used"]) + 1
        _invite_mark_done(v, now)
        try:
            _invites_save_locked(d)
        except OSError:
            log("auth", "invite use not saved: its reservation counts until it's settled", every=0)
    return True


def invite_check(code):
    """for the sign-up page, before the form is filled in: does this code still work? Only a hint, the sign-up
    checks again. {"state": "ok" (with "uses_left"), "used", "expired" or "unknown"}, or "off" when no invite is
    needed (invite-only is off, or there's no account yet). Never anything the owner wrote about the invite"""
    if not INVITE_ONLY:
        return {"state": "off"}
    code, now = invite_norm(code), time.time()
    with auth_lk:
        users = jload(USERS, {})
        if not users:
            return {"state": "off"}
        v = _invites_load_locked(now, users).get(_invite_key(code)) if code else None
    st = _invite_state(v, now) if v is not None else None
    if st == "ok":
        return {"state": "ok", "uses_left": int(v["max"]) - _invite_taken(v)}
    return {"state": st or "unknown"}


def invites_list():
    """every invite for the owner's settings page: the open ones, newest first, then the ended ones, last ended first;
    each with its code (None for one made before codes were kept) and its state, never its hash. Only for the owner"""
    now = time.time()
    with auth_lk:
        d = _invites_load_locked(now)
    rows = []
    for v in reversed(list(d.values())):        # (made in the same second: the later one first)
        st = _invite_state(v, now)
        r = {k: v.get(k) for k in ("id", "label", "hint", "created", "expires", "max")}
        r["used"] = _invite_taken(v)                # reservations count as uses
        code = v.get("code")
        r.update(state=st, ended=int(_invite_ended(v, st)) if st != "ok" else None,
                 code=_invite_show(code) if isinstance(code, str) and code else None)
        rows.append(r)

    def newest(r):
        t = r["ended"] if r["state"] != "ok" else r["created"]
        return (r["state"] != "ok", -(t if isinstance(t, (int, float)) else 0))
    return sorted(rows, key=newest)


def invite_create(b):
    """a new invite from the settings page: {"code", "id", "invites"}"""
    try:
        hours, uses = int(b.get("hours", 168)), int(b.get("uses", 1))
    except (TypeError, ValueError, OverflowError):   # OverflowError: json.loads reads Infinity and 1e999
        return 400, {"error": "Bad request"}
    if hours not in INVITE_HOURS:
        return 400, {"error": "Bad request"}
    if not 1 <= uses <= 100:
        return 400, {"error": "That number is out of range: 1-100"}
    # a note for the owner's list: no control or direction characters
    label = re.sub(r"[\x00-\x1f\x7f-\x9f\u200b-\u200f\u202a-\u202e\u2066-\u2069]", "", str(b.get("label") or "")).strip()[:60]
    code = "".join(secrets.choice(APP_CODE_CHARS) for _ in range(16))
    now = time.time()
    with auth_lk:
        d = _invites_load_locked(now)
        if sum(1 for v in d.values() if _invite_state(v, now) == "ok") >= INVITE_MAX_OPEN:
            return 400, {"error": "There are too many open invites. Revoke some first"}
        ids = {v.get("id") for v in d.values()}
        iid = secrets.token_hex(4)
        while iid in ids:
            iid = secrets.token_hex(4)
        d[_invite_key(code)] = {"id": iid, "label": label, "hint": code[-4:], "code": code, "created": int(now),
                                "expires": int(now) + hours * 3600 if hours else 0, "max": uses, "used": 0}
        _invites_save_locked(_invites_tidy(d, now))
    log("auth", "invite made", every=0)
    return 200, {"code": _invite_show(code), "id": iid, "invites": invites_list()}


def invite_revoke(b):
    """an invite taken back, or an ended one taken off the list (by its id, not its code); gone already is fine too"""
    iid = str(b.get("id") or "")
    now = time.time()
    gone = None
    with auth_lk:
        d = _invites_load_locked(now)
        for k, v in list(d.items()):
            if v.get("id") == iid:
                gone = _invite_state(v, now)
                del d[k]
        if gone:
            _invites_save_locked(d)
    if gone:
        log("auth", "invite revoked" if gone == "ok" else "invite removed", every=0)
    return 200, {"ok": True, "invites": invites_list()}
