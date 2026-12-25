"""Invites: new accounts only with a code from the server's owner."""
import hashlib
import hmac
import json
import math
import os
import re
import secrets
import time

from ..core import base
from ..core.base import STATE
from ..core.logs_caches import log
from ..captions.ytdlp import jload, jsave
from .accounts import APP_CODE_CHARS, USERS, auth_lk

# ---------- invites: new accounts only with a code from the server's owner (HT_INVITE_ONLY, #265) ----------
# The owner makes an invite on the settings page: 16 characters from the app codes' alphabet (80 bits), shown as
# a code, a link (/signup#invite=...) and a QR code. Kept in STATE/invites.json (written atomically, readable by the
# server alone): looked up by its SHA-256, with the code itself (so the owner can show it again on the settings page,
# and nothing else ever returns it), its last 4 characters, a note, an expiry and how many accounts it may make.
# Invites made by the first build of this have no code stored: they still work and can be revoked, but not shown.
# A sign-up reads users.json strictly (one that can't be read stops it: never taken for no accounts at all), then
# checks the invite before anything else, all under auth_lk: it reserves a use of it in invites.json ("pending": the
# account's name, when, and an id for this sign-up that the account keeps too), only then writes the account, and
# then turns the reservation into a use. invites.json is synced to the disk before the account is written, and
# the account before its use is.
# A reservation counts as a use, so a single-use code can't make two accounts whichever write fails: no reservation
# written, no account; no account written, the reservation is taken back (or dropped later, see below); the last
# step not written, the account stands and its reservation keeps counting. Whenever invites are read under the lock
# a reservation whose account exists (made by that same sign-up) becomes a use, and one without is dropped after
# INVITE_PENDING_SECS; with users.json unreadable none is settled or dropped.
# Used up and expired invites stay on the list, marked so, for INVITE_KEEP_DAYS after they ended; at most
# INVITE_MAX_KEPT are kept in all (the oldest ended ones go first). Only settled uses end an invite for this.
# Every write of invites.json gives it a new revision ("rev"), sent with each list to the owner's page: the page
# draws a list only when it's at least as new as the one it shows (answers can be made, and arrive, out of order).
# The sign-up page asks invite_check (POST /api/p/auth/invite) as soon as it has a code, so a used up or expired one
# is said at once; that answer is the state alone and only a hint, the sign-up checks again.
INVITES = f"{STATE}/invites.json"
INVITE_HOURS = (24, 168, 720, 0)          # a day, a week, 30 days, never
INVITE_MAX_OPEN = 200
INVITE_MAX_KEPT = 500                     # open and ended together
INVITE_KEEP_DAYS = 30                     # an ended invite stays on the owner's list this long
INVITE_PENDING_SECS = 600                 # a reservation whose account never got written is dropped after this
invites_at = {"rev": 0, "read": 0}       # rev: the highest revision read or written in this process, the floor for
                                          # the next write; read: the revision of the invites the last load returned
                                          # (0 for a file that can't be read). Only with auth_lk held


# A server that has accounts but none made yet (HT_ACCOUNTS=1 or TUBEHAUS_AUTH=accounts in the environment, so no
# first-start page) belongs to whoever signs up first, so that sign-up needs a code only the server's log has: it is
# typed in, or linked, as an invite. Turned on when the server starts (server_settings.setup_init).
owner_code = {"armed": False, "code": ""}


def first_code(users):
    """the code the very first account needs, said in the log when it's made; "" when none is needed. users: the
    accounts (None, unreadable: the sign-up itself stops then)"""
    if not (owner_code["armed"] and base.ACCOUNTS) or users or users is None:
        return ""
    if not owner_code["code"]:
        owner_code["code"] = "".join(secrets.choice(APP_CODE_CHARS) for _ in range(16))
        code = _invite_show(owner_code["code"])
        print("=" * 60 + "\n  This TubeHaus server has no account yet. The first one runs the server, so it needs this\n"
              "  code (as the invite): %s\n  or open %s/signup#invite=%s\n" % (code, base.PUBLIC, code) + "=" * 60, flush=True)
    return owner_code["code"]


def first_code_ok(users, code):
    """may this sign-up be the server's first account? (always, when no code is needed)"""
    want = first_code(users)
    return not want or hmac.compare_digest(invite_norm(code), want)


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


def _invite_state(v, now, settled=False):
    """"ok" (it works), "used" (no uses left) or "expired"; None for an entry that isn't an invite.
    settled: by its settled uses alone (what it is once its reservations are dropped)"""
    try:
        if (int(v["used"]) if settled else _invite_taken(v)) >= int(v["max"]):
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


def _invites_valid(d, now):
    """the entries of invites.json that are invites (an edited file may hold anything)"""
    return {k: v for k, v in (d.items() if isinstance(d, dict) else ()) if _invite_state(v, now) is not None}


def _invites_tidy(d, now):
    """the invites worth keeping: the open ones, and ended ones for INVITE_KEEP_DAYS, at most INVITE_MAX_KEPT in all.
    Ended by settled uses or expiry: a reservation not settled yet (users.json unreadable just now) ends none"""
    out, ended = {}, []
    for k, v in (d.items() if isinstance(d, dict) else ()):
        st = _invite_state(v, now, settled=True)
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


def _invites_rev(raw):
    """the revision invites.json was written at, taken out of what was read (0 for a file without one)"""
    r = raw.pop("rev", 0) if isinstance(raw, dict) else 0
    return r if type(r) is int and r > 0 else 0


def _fsync_dir(path):
    """a rename in this folder made to last. Windows can't open a folder for this, and some file systems (network
    shares) refuse it: there it's left to the system"""
    import errno
    if os.name == "nt":
        return
    fd = os.open(path or ".", os.O_RDONLY)
    try:
        os.fsync(fd)
    except OSError as e:
        if e.errno not in (errno.EINVAL, errno.ENOTSUP):
            raise
    finally:
        os.close(fd)


def _fsync_file(path):
    """a file already renamed into place made to last, its folder entry too (opened for writing: Windows can't
    sync a file opened only to read)"""
    fd = os.open(path, os.O_RDWR)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)
    _fsync_dir(os.path.dirname(path))


def _invites_save_locked(d):
    """invites.json written, readable by the server alone, at a new revision. Synced to the disk, the file before
    and its folder after the rename, so a reservation is there for good before the account it's for is written.
    Only with auth_lk held"""
    os.makedirs(STATE, exist_ok=True)
    # (at least the time in milliseconds: a file made anew, or written by an older build, never goes back)
    rev = max(invites_at["rev"] + 1, int(time.time() * 1000))
    tmp = INVITES + ".tmp"
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as fh:
        json.dump({**d, "rev": rev}, fh, ensure_ascii=False)
        fh.flush()
        os.fsync(fh.fileno())
    os.replace(tmp, INVITES)
    invites_at["rev"] = rev
    _fsync_dir(os.path.dirname(INVITES))


def _invites_save_owner_locked(d):
    """_invites_save_locked for the owner's changes: False when invites.json wasn't replaced. Once it is, the change
    stands (every read sees it), so a failed sync of its folder after that is only logged. Only with auth_lk held"""
    rev = invites_at["rev"]
    try:
        _invites_save_locked(d)
    except OSError:
        log("auth", "invites not saved" if invites_at["rev"] == rev else "invites saved but not synced", every=0)
        return invites_at["rev"] != rev
    return True


def _invite_mark_done(v, now):
    """"done" (when it was used up) set or cleared to match its uses"""
    if _invite_taken(v) >= int(v["max"]):
        v.setdefault("done", int(now))
    else:
        v.pop("done", None)


def _invite_settles(p, users):
    """a reservation's account exists, made by the sign-up that reserved it: the same sign-up id in both (neither
    has one when they're from the build before ids, then the name alone)"""
    u = users.get(p["user"])
    return isinstance(u, dict) and u.get("signup") == p.get("signup")


def _invites_reconcile(d, users, now):
    """reservations settled against users (users.json as read: only valid invites in d): one whose account exists
    becomes a use, one without is dropped once it's older than INVITE_PENDING_SECS (or as far ahead: a clock set
    back). True when anything changed"""
    changed = False
    if not isinstance(users, dict):
        return False
    for v in d.values():
        if not isinstance(v, dict) or "pending" not in v:
            continue
        try:
            raw, keep, used = v["pending"], [], int(v["used"])
            for p in (raw if isinstance(raw, list) else ()):
                if not isinstance(p, dict) or not isinstance(p.get("user"), str):
                    continue
                if _invite_settles(p, users):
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


def _users_strict():
    """users.json for making an account or settling invites: {} only when there's none yet. One that can't be read
    or isn't an object raises OSError (jload would read it as no accounts at all: no invite asked for, every account
    overwritten by the new one)"""
    try:
        with open(USERS, encoding="utf-8") as f:
            d = json.load(f)
    except FileNotFoundError:
        return {}
    except ValueError as e:                   # not JSON, or not UTF-8
        raise OSError("users.json can't be read") from e
    if not isinstance(d, dict):
        raise OSError("users.json holds no accounts")
    return d


def _users_or_none():
    """users.json as _users_strict reads it, None when it can't be read"""
    try:
        return _users_strict()
    except OSError:
        return None


def _invites_load_locked(now, users):
    """the invites as they stand: what isn't an invite dropped, reservations settled, then the ended ones pruned
    (written back when that changed anything, as far as it can be: a read never fails over it). users: users.json as
    read, None when it can't be (then no reservation is settled or dropped). Only with auth_lk held (it takes no
    lock itself)"""
    raw = jload(INVITES, None)
    rev = _invites_rev(raw)
    # behind the revision last seen (removed or put back by hand): written back at a new one, never going back.
    # Not one that can't be read or holds no object: a read never writes over that (fixed by hand, it's all there)
    behind = rev < invites_at["rev"] and (isinstance(raw, dict) or not os.path.exists(INVITES))
    invites_at["rev"] = max(rev, invites_at["rev"])
    d = _invites_valid(raw, now)
    changed = users is not None and _invites_reconcile(d, users, now)
    d = _invites_tidy(d, now)
    # the list is labelled with the revision it was read at, not the floor: one read from a file that can't be read,
    # or an older one that couldn't be written back, never stands in for a newer list already on the owner's page
    read = rev
    if behind or changed or (isinstance(raw, dict) and len(d) != len(raw)):
        floor = invites_at["rev"]
        try:
            _invites_save_locked(d)
        except OSError:
            log("auth", "invites not saved")
        if invites_at["rev"] != floor:            # written (perhaps only its folder not synced): it stands at that one
            read = invites_at["rev"]
    invites_at["read"] = read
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


def _invite_unreserve(v, sid, now, used=0):
    """the reservation of sign-up sid taken off invite v, and made a use when used=1"""
    v["pending"] = [p for p in _invite_pending(v) if p.get("signup") != sid]
    if not v["pending"]:
        del v["pending"]
    v["used"] = int(v["used"]) + used
    _invite_mark_done(v, now)


def _account_write_locked(users, user, rec, invite=None):
    """a new account written to users.json; invite: what _invite_ok_locked gave, a use of it reserved before and made
    a use after (the reservation and the account share an id for this sign-up, "signup"). False when the sign-up
    failed: then there's no account (and at most a reservation without one, which _invites_reconcile drops). Once
    users.json is written it's True, whatever fails after. Only with auth_lk held"""
    now, sid = time.time(), secrets.token_hex(8)
    if invite:
        key, d = invite
        v = d[key]
        mine = {"user": user, "t": int(now), "signup": sid}
        v["pending"] = [p for p in _invite_pending(v) if p["user"] != user] + [mine]
        _invite_mark_done(v, now)
        try:
            _invites_save_locked(d)
        except OSError:
            log("auth", "new account not made: its invite couldn't be reserved", every=0)
            return False
        rec["signup"] = sid
    users[user] = rec
    try:
        jsave(USERS, users)
    except OSError:
        users.pop(user, None)
        if invite:
            _invite_unreserve(v, sid, now)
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
        try:
            _fsync_file(USERS)                  # the account on the disk before its use is
        except OSError:
            log("auth", "new account not synced: its invite reservation counts until it's settled", every=0)
            return True
        _invite_unreserve(v, sid, now, used=1)
        try:
            _invites_save_locked(d)
        except OSError:
            log("auth", "invite use not saved: its reservation counts until it's settled", every=0)
    return True


def invite_check(code):
    """for the sign-up page, before the form is filled in: does this code still work? Only a hint, the sign-up
    checks again. {"state": "ok" (with "uses_left"), "used", "expired" or "unknown"}, or "off" when no invite is
    needed (invite-only is off, or there's no account yet). Never anything the owner wrote about the invite"""
    if first_code(_users_or_none()):
        return {"state": "ok", "uses_left": 1} if first_code_ok({}, code) else {"state": "unknown"}
    if not base.INVITE_ONLY:
        return {"state": "off"}
    code, now = invite_norm(code), time.time()
    with auth_lk:
        users = _users_or_none()             # (unreadable: the invite as it stands, nothing settled)
        if users == {}:
            return {"state": "off"}
        v = _invites_load_locked(now, users).get(_invite_key(code)) if code else None
    st = _invite_state(v, now) if v is not None else None
    if st == "ok":
        return {"state": "ok", "uses_left": int(v["max"]) - _invite_taken(v)}
    return {"state": st or "unknown"}


def invites_view():
    """the owner's list of invites and the revision of invites.json it was read at, together:
    {"invites": [...], "invites_rev": n}. Only for the owner"""
    now = time.time()
    with auth_lk:
        d = _invites_load_locked(now, _users_or_none())
        rev = invites_at["read"]
    return {"invites": _invites_rows(d, now), "invites_rev": rev}


def invites_list():
    """the owner's list of invites alone"""
    return invites_view()["invites"]


def _invites_rows(d, now):
    """every invite for the owner's settings page: the open ones, newest first, then the ended ones, last ended first;
    each with its code (None for one made before codes were kept) and its state, never its hash"""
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
    """a new invite from the settings page: {"code", "id", "invites", "invites_rev"}"""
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
        d = _invites_load_locked(now, _users_or_none())
        # open: every invite that works, or works again once its reservations are dropped
        if sum(1 for v in d.values() if _invite_state(v, now, settled=True) == "ok") >= INVITE_MAX_OPEN:
            return 400, {"error": "There are too many open invites. Revoke some first"}
        ids = {v.get("id") for v in d.values()}
        iid = secrets.token_hex(4)
        while iid in ids:
            iid = secrets.token_hex(4)
        d[_invite_key(code)] = {"id": iid, "label": label, "hint": code[-4:], "code": code, "created": int(now),
                                "expires": int(now) + hours * 3600 if hours else 0, "max": uses, "used": 0}
        if not _invites_save_owner_locked(_invites_tidy(d, now)):
            return 500, {"error": "The invite couldn't be saved"}
    log("auth", "invite made", every=0)
    return 200, {"code": _invite_show(code), "id": iid, **invites_view()}


def invite_revoke(b):
    """an invite taken back, or an ended one taken off the list (by its id, not its code); gone already is fine too"""
    iid = str(b.get("id") or "")
    now = time.time()
    gone = None
    with auth_lk:
        d = _invites_load_locked(now, _users_or_none())
        for k, v in list(d.items()):
            if v.get("id") == iid:
                gone = _invite_state(v, now)
                del d[k]
        if gone and not _invites_save_owner_locked(d):
            return 500, {"error": "The invite couldn't be removed"}
    if gone:
        log("auth", "invite revoked" if gone == "ok" else "invite removed", every=0)
    return 200, {"ok": True, **invites_view()}
