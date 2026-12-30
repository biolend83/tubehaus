"""Send to TV, and watching together."""
import re
import secrets
import threading
import time

from ..core.logs_caches import log
from ..library.library import _uid, guest

# ---------- "send to TV": open screens long-poll for commands, a phone posts them ----------
cast_cond = threading.Condition()
cast_devs = {}     # device id -> {"name", "tv", "seen"}
cast_q = []        # [{"seq", "to", "cmd", "from", "at"}]
cast_state = {"seq": 0}
CAST_TYPES = ("play", "toggle", "seek", "stop", "pause", "resume")


def _cast_id(v):
    v = str(v or "")
    return v if re.fullmatch(r"[\w-]{8,64}", v) else None


def _cast_reach(d, me):
    """may account [me] send to screen [d]: its own screens, and the screens open to every account (cast_wait's
    open=1). Guests have no account, so only a server without accounts lets them in (me == None == d's)."""
    return d.get("u") == me or (d.get("open") and me is not None)


def cast_devices():
    now = time.time()
    me = _uid()
    with cast_cond:
        return {"devices": [{"id": k, "name": d["name"], "tv": d["tv"], "mine": d.get("u") == me, "remote": bool(d.get("remote"))}
                            for k, d in cast_devs.items() if now - d["seen"] < 75 and _cast_reach(d, me)]}


def cast_send(b):
    to = _cast_id(b.get("to"))
    cmd = b.get("cmd") if isinstance(b.get("cmd"), dict) else {}
    typ = cmd.get("type")
    if not to or typ not in CAST_TYPES:
        return 400, {"error": "Bad request"}
    clean = {"type": typ}
    if typ == "play":
        if not re.fullmatch(r"[\w-]{11}", str(cmd.get("id", ""))):
            return 400, {"error": "Invalid video ID"}
        clean["id"] = cmd["id"]
        try:
            clean["t"] = max(0, min(86400, int(cmd.get("t") or 0)))
        except (TypeError, ValueError, OverflowError):
            return 400, {"error": "Bad request"}
        if cmd.get("list") and re.fullmatch(r"[\w-]{2,64}", str(cmd["list"])):
            clean["list"] = cmd["list"]
    if typ == "seek":
        try:
            if cmd.get("to") is not None:          # to a moment (s), from a phone driving the TV's player
                clean["to"] = max(0, min(86400, int(cmd.get("to") or 0)))
            else:
                clean["d"] = max(-3600, min(3600, int(cmd.get("d") or 0)))
        except (TypeError, ValueError, OverflowError):
            return 400, {"error": "Bad request"}
    me = _uid()
    sender = str(b.get("from") or "")[:40]
    with cast_cond:
        if to not in cast_devs or time.time() - cast_devs[to]["seen"] > 75 or not _cast_reach(cast_devs[to], me):
            return 404, {"error": "That device is off"}
        if cast_devs[to].get("u") != me and me:
            sender = (sender + " (" + me + ")") if sender else me   # from another account: say whose
        cast_state["seq"] += 1
        cast_q.append({"seq": cast_state["seq"], "to": to, "cmd": clean,
                       "from": sender, "at": time.time()})
        del cast_q[:-50]
        cast_cond.notify_all()
    log("cast", f"{typ} -> {cast_devs[to]['name']}", every=0)
    return 200, {"ok": True}


def screen_state_post(b):
    """A receiving screen says what it plays (every few seconds), so the phone driving it can show it:
    the video, where it is and its length (ms), playing or not. Only its own account may say it."""
    did = _cast_id(b.get("id"))
    v = str(b.get("v") or "")
    now = None
    if v:
        if not re.fullmatch(r"[\w-]{11}", v):
            return 400, {"error": "Invalid video ID"}
        try:
            pos, length = max(0, int(b.get("pos") or 0)), max(0, int(b.get("len") or 0))
        except (TypeError, ValueError, OverflowError):
            return 400, {"error": "Bad request"}
        now = {"v": v, "pos": min(pos, 86400000), "len": min(length, 86400000),
               "playing": bool(b.get("playing")), "ended": bool(b.get("ended")), "title": str(b.get("title") or "")[:200]}
    with cast_cond:
        d = cast_devs.get(did) if did else None
        if not d or d.get("u") != _uid():
            return 404, {"error": "That device is off"}
        d["now"], d["now_at"] = now, time.time()
    return 200, {"ok": True}


def screen_state_get(qs):
    """What a screen this account may reach plays now; "age" (ms) is how old that report is."""
    did = _cast_id(qs.get("id"))
    t = time.time()
    with cast_cond:
        d = cast_devs.get(did) if did else None
        if not d or t - d["seen"] > 75 or not _cast_reach(d, _uid()):
            return 404, {"error": "That device is off"}
        return 200, {"now": d.get("now"), "age": int((t - d.get("now_at", t)) * 1000)}


def cast_wait(qs):
    """Long poll (up to 25 s) from a receiving screen; while it waits it is listed as online."""
    did = _cast_id(qs.get("id"))
    if not did:
        return {"error": "bad id"}
    name = str(qs.get("name") or "Device")[:40]
    tv = qs.get("tv") == "1"
    # open=1: every account on this server may send here (the apps' TV setting "Videos from every account"),
    # anything else: only this account's devices
    opened = qs.get("open") == "1"
    # remote=1: it obeys pause / resume / seek "to" and reports cast/state, so a phone can drive it (the apps)
    remote = qs.get("remote") == "1"
    try:
        since = int(qs.get("since", "-1"))
    except ValueError:
        since = -1
    deadline = time.time() + 25
    with cast_cond:
        if did in cast_devs and cast_devs[did].get("u") != _uid() and time.time() - cast_devs[did]["seen"] < 75:   # someone else's screen, still on
            return {"error": "bad id"}
        old = cast_devs.get(did) or {}
        cast_devs[did] = {"name": name, "tv": tv, "seen": time.time(), "u": _uid(), "open": opened, "remote": remote}
        if old.get("u") == _uid() and "now" in old:   # a renewed poll keeps what the screen last said it plays
            cast_devs[did]["now"], cast_devs[did]["now_at"] = old["now"], old.get("now_at", time.time())
        if since < 0:   # first connection: do not replay old commands
            return {"seq": cast_state["seq"], "cmds": []}
        while True:
            mine = [c for c in cast_q if c["seq"] > since and c["to"] == did and time.time() - c["at"] < 60]
            left = deadline - time.time()
            if mine or left <= 0:
                cast_devs[did]["seen"] = time.time()
                return {"seq": cast_state["seq"], "cmds": [{"cmd": c["cmd"], "from": c["from"]} for c in mine]}
            cast_cond.wait(left)
            cast_devs[did]["seen"] = time.time()


# ---------- watch together: a room that keeps everyone's player on the same video and moment ----------
# One person opens a room and gets a six-letter code (and a link); others join with it. Whoever plays,
# pauses, seeks or picks another video moves everyone. A short chat sits beside it. Rooms live in memory
# only and close 30 minutes after the last member left; nothing about them is written anywhere.
# A room opened from the music player ("listen together") shares its list of songs too, so that when a song
# ends everyone goes on to the same next one.
party_cond = threading.Condition()
parties = {}       # code -> {"seq", "state": {"v", "t", "playing", "at", "by"}, "members": {mid: {"name", "seen"}}, "chat": [...]}
PARTY_CODE = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
PARTY_SONGS = 200      # at most this many songs of a room's list
PARTY_REACTS = ("❤️", "😂", "😮", "👏", "🔥")


def _party_gc():
    now = time.time()
    for code in [c for c, r in parties.items() if not any(now - m["seen"] < 1800 for m in r["members"].values())]:
        del parties[code]


def _party_name(v):
    return re.sub(r"[\x00-\x1f<>]", "", str(v or "")).strip()[:30] or "Guest"


def _party_state(b, old=None):
    v = str(b.get("v") or (old or {}).get("v") or "")
    if not re.fullmatch(r"[\w-]{11}", v):
        return None
    try:
        t = max(0.0, min(float(b.get("t") or 0), 86400.0))
    except (TypeError, ValueError, OverflowError):
        t = 0.0
    st = {"v": v, "t": t, "playing": bool(b.get("playing")), "at": time.time()}
    if type(b.get("i")) is int and 0 <= b["i"] < PARTY_SONGS:      # which one of a listening room's songs
        st["i"] = b["i"]
    return st


def _party_song(x):
    if not isinstance(x, dict) or not re.fullmatch(r"[\w-]{11}", str(x.get("id") or "")):
        return None
    try:
        length = max(0, min(int(x.get("len") or 0), 86400))
    except (TypeError, ValueError, OverflowError):
        length = 0
    art = str(x.get("art") or "")
    song = {"id": x["id"], "len": length, "art": art if re.fullmatch(r"https://[^\s\"'<>\\]{1,500}", art) else ""}
    for k in ("title", "artist", "album"):
        song[k] = re.sub(r"[\x00-\x1f]", " ", str(x.get(k) or "")).strip()[:200]
    for k in ("artistId", "albumId"):
        v = str(x.get(k) or "")
        song[k] = v if re.fullmatch(r"[\w-]{1,64}", v) else ""
    if x.get("auto"):
        song["auto"] = True
    return song


def _party_queue(b, mid):
    """a listening room's songs, as the member who changed them has them; None when there are none in [b]"""
    q = b.get("queue")
    if not isinstance(q, dict) or not isinstance(q.get("songs"), list):
        return None
    songs = [x for x in map(_party_song, q["songs"][:PARTY_SONGS]) if x]
    return {"songs": songs, "rep": q.get("rep") if q.get("rep") in ("all", "one") else "off", "from": mid} if songs else None


def _party_lead(r):
    """who adds songs when the list runs out: whoever moved the room last, or, once they're gone, the first one here"""
    now = time.time()
    here = [k for k, m in r["members"].items() if now - m["seen"] < 60]
    return r["state"].get("from") if r["state"].get("from") in here else here[0] if here else None


def _party_view(r, mid, since=0):
    """what one member sees. A member's id is all it takes to act as them, so nobody gets another's: only "mine" """
    now = time.time()
    own = lambda d: {**{k: v for k, v in d.items() if k != "from"}, "mine": d.get("from") == mid}
    # the songs only when they changed since: a chat message needn't carry them
    songs = {"queue": own(r["queue"])} if r.get("queue") and r["queue_at"] > since else {}
    return {"seq": r["seq"], "state": own(r["state"]), "me": mid, "now": now, **songs,
            "kind": r.get("kind", "video"), "lead": _party_lead(r) == mid,
            "members": [m["name"] for k, m in r["members"].items() if now - m["seen"] < 60],
            "chat": r["chat"][-50:],
            "reacts": [own(x) for x in r.get("reacts", []) if now - x["at"] < 10]}


def party_create(b):
    st = _party_state(b)
    if not st:
        return 400, {"error": "Invalid video ID"}
    with party_cond:
        _party_gc()
        if len(parties) >= 200:
            return 503, {"error": "Too many rooms are open. Please try again later"}
        code = "".join(secrets.choice(PARTY_CODE) for _ in range(6))
        while code in parties:
            code = "".join(secrets.choice(PARTY_CODE) for _ in range(6))
        mid = secrets.token_hex(8)
        st["by"], st["from"] = _party_name(b.get("name")), mid
        r = parties[code] = {"seq": 1, "state": st, "members": {mid: {"name": st["by"], "seen": time.time()}}, "chat": []}
        if b.get("kind") == "music":
            r.update(kind="music", queue=_party_queue(b, mid), queue_at=1)
        log("party", f"open {code}", every=0)
        return 200, {"code": code, **_party_view(parties[code], mid)}


def party_join(b):
    code = str(b.get("code") or "").upper().strip()
    with party_cond:
        r = parties.get(code)
        if not r:
            return 404, {"error": "That room is closed"}
        now = time.time()
        me = str(b.get("me") or "")
        for k in [k for k, m in r["members"].items() if k != me and now - m["seen"] >= 1800]:
            del r["members"][k]
        active = sum(1 for k, m in r["members"].items() if k != me and now - m["seen"] < 60)
        if active >= 20 and me not in r["members"]:
            return 403, {"error": "That room is full"}
        mid = me if me in r["members"] else secrets.token_hex(8)
        r["members"][mid] = {"name": _party_name(b.get("name")), "seen": now}
        r["seq"] += 1
        party_cond.notify_all()
        return 200, {"code": code, **_party_view(r, mid)}


def party_update(b):
    """A member played, paused, seeked, picked a video, said something or left."""
    code = str(b.get("code") or "").upper().strip()
    mid = str(b.get("me") or "")
    with party_cond:
        r = parties.get(code)
        if not r or mid not in r["members"]:
            return 404, {"error": "That room is closed"}
        m = r["members"][mid]
        m["seen"] = time.time()
        if b.get("leave"):
            del r["members"][mid]
        elif b.get("say"):
            text = re.sub(r"[\x00-\x1f]", " ", str(b["say"])).strip()[:300]
            if text:
                r["chat"].append({"name": m["name"], "text": text, "at": time.time()})
                del r["chat"][:-50]
        elif b.get("react") in PARTY_REACTS:
            r.setdefault("reacts", []).append({"e": b["react"], "from": mid, "at": time.time()})
            del r["reacts"][:-20]
        elif guest():
            return 403, {"error": "You'll need to sign in to participate in room"}
        else:
            st = _party_state(b, r["state"])
            if not st:
                return 400, {"error": "Invalid video ID"}
            st["by"] = m["name"]
            st["from"] = mid
            r["state"] = st
            songs = _party_queue(b, mid) if r.get("kind") == "music" else None
            if songs:
                r["queue"], r["queue_at"] = songs, r["seq"] + 1
        r["seq"] += 1
        party_cond.notify_all()
        return 200, {"ok": True, "seq": r["seq"]}


def party_wait(qs):
    """Long poll (up to 25 s): what changed in the room after `since`; while waiting the member counts as here."""
    code = str(qs.get("code") or "").upper().strip()
    mid = str(qs.get("me") or "")
    try:
        since = int(qs.get("since", "0"))
    except ValueError:
        since = 0
    deadline = time.time() + 25
    with party_cond:
        while True:
            r = parties.get(code)
            if not r or mid not in r["members"]:
                return 404, {"error": "That room is closed"}
            r["members"][mid]["seen"] = time.time()
            left = deadline - time.time()
            if r["seq"] > since or left <= 0:
                return 200, _party_view(r, mid, since)
            party_cond.wait(left)
