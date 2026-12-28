"""Playlists shared between the accounts of a server."""
import re
import time

from ..core import base
from ..core.base import STATE
from ..captions.ytdlp import jload, jsave
from .library import _pl_summary, _req, _udir, _yt_load, yt_lock

# ---------- playlists several accounts of this server add to (#668) ----------
# A shared playlist stays in its owner's library, under its own id (HP...), so the owner's apps go on with it as
# before. Who else may open it is in STATE/shared_lists.json: "<owner>/<HP id>" -> {members, invited}. Those see it in
# their library as SH<hex>-<owner>, and every read and change of that id is made in the owner's library.
# Only between accounts, and not on a public instance (anyone could send strangers invitations there).
SHARED = f"{STATE}/shared_lists.json"
SHARED_MAX = 50                   # people in one playlist
NEWS_DAYS, NEWS_MAX = 14, 20      # what the bell tells of them
SHARED_ID = re.compile(r"SH([0-9a-f]{16})-([a-z0-9_]{3,24})")


def shared_on():
    return base.ACCOUNTS and not base.PUBLIC_MODE and bool(_udir(getattr(_req, "user", None)))


def _shared_load():
    d = jload(SHARED, {})
    return d if isinstance(d, dict) else {}


def _shared_find(pid, me):
    """(owner, HP id, entry) of a shared playlist's id as [me] knows it (their own HP..., or SH...-owner); entry is None
    when nobody else is in it. (None, None, None) when it isn't theirs to open"""
    if re.fullmatch(r"HP[0-9a-f]{16}", pid or ""):
        return me, pid, _shared_load().get(f"{me}/{pid}")
    m = SHARED_ID.fullmatch(pid or "")
    if m:
        own, hp = m.group(2), "HP" + m.group(1)
        e = _shared_load().get(f"{own}/{hp}")
        if e and me in e.get("members", []):
            return own, hp, e
    return None, None, None


def _shared_put(key, e):
    d = _shared_load()
    if e and (e["members"] or e["invited"]):
        d[key] = e
    else:
        d.pop(key, None)
    jsave(SHARED, d)


def shared_lib(out):
    """a library's answer with the playlists shared with this account, and its invitations. With yt_lock held"""
    me = _req.user
    invites = []
    for key, e in _shared_load().items():
        own, hp = key.split("/", 1)
        if own == me:
            if hp in out["playlists"]:
                out["playlists"][hp]["shared"] = {"owner": me, "people": len(e["members"])}
            continue
        if me not in e["members"] and me not in e["invited"]:
            continue
        pl = _yt_load(own)["playlists"].get(hp)
        if not pl:                         # its owner deleted it (or their account)
            continue
        sid = f"SH{hp[2:]}-{own}"
        if me in e["members"]:
            out["playlists"][sid] = dict(_pl_summary(pl), shared={"owner": own, "people": len(e["members"])})
        else:
            invites.append({"id": sid, "title": pl.get("title", ""), "owner": own})
    out["playlistInvites"] = invites


def shared_news():
    """for the bell: the invitations waiting for an answer, and what others added to the playlists this account shares
    in the last two weeks, newest first"""
    me, since = _req.user, time.time() - NEWS_DAYS * 86400
    invites, added = [], []
    with yt_lock:
        for key, e in _shared_load().items():
            own, hp = key.split("/", 1)
            if me != own and me not in e["members"] and me not in e["invited"]:
                continue
            pl = _yt_load(own)["playlists"].get(hp)
            if not pl:
                continue
            pid, title = hp if own == me else f"SH{hp[2:]}-{own}", pl.get("title", "")
            if me in e["invited"]:
                invites.append({"id": pid, "title": title, "owner": own})
                continue
            added += [{"list": pid, "title": title, "by": x["by"], "at": x["added"], "id": x["id"], "video": x.get("title", "")}
                      for x in pl["items"] if x.get("by") and x["by"] != me and x.get("added", 0) > since]
    return {"invites": invites, "added": sorted(added, key=lambda x: -x["at"])[:NEWS_MAX]}


def shared_get(pid):
    """a playlist with who is in it, or None when it isn't shared with this account. With yt_lock held"""
    own, hp, e = _shared_find(pid, _req.user)
    pl = _yt_load(own)["playlists"].get(hp) if own else None
    if not pl:
        return None
    e = e or {"members": [], "invited": []}
    out = dict(pl, owner=own, me=_req.user, members=e["members"])
    if own == _req.user:
        out["invited"] = e["invited"]
    return out


def shared_post(path, b):
    """the changes that are about people: /yt/pl/invite {id, user}, /yt/pl/uninvite {id, user} (the owner), and
    /yt/pl/join {id, on} (someone invited says yes or no; on false also leaves). None: not one of these"""
    from ..accounts.accounts import USERNAME, USERS
    what = path.rsplit("/yt/pl/", 1)[-1] if "/yt/pl/" in path else ""
    if what not in ("invite", "uninvite", "join"):
        return None
    if not shared_on():
        return 403, {"error": "Playlists are shared between accounts, and this server has none"}
    me, pid = _req.user, str(b.get("id") or "")
    with yt_lock:
        if what == "join":
            m = SHARED_ID.fullmatch(pid)
            key = f"{m.group(2)}/HP{m.group(1)}" if m else ""
            e = _shared_load().get(key)
            if not e or (me not in e["invited"] and me not in e["members"]):
                return 404, {"error": "Playlist not found"}
            e = {"members": [x for x in e["members"] if x != me], "invited": [x for x in e["invited"] if x != me]}
            if b.get("on") is True:
                e["members"].append(me)
            _shared_put(key, e)
            return 200, {"ok": True}
        who = str(b.get("user") or "").strip().lower()
        if not re.fullmatch(r"HP[0-9a-f]{16}", pid) or pid not in _yt_load()["playlists"]:
            return 404, {"error": "Playlist not found"}
        key = f"{me}/{pid}"
        e = _shared_load().get(key) or {"members": [], "invited": []}
        if what == "invite":
            if who == me or not USERNAME.fullmatch(who) or who not in jload(USERS, {}):
                return 404, {"error": "No account with that name on this server"}
            if len(e["members"]) + len(e["invited"]) >= SHARED_MAX:
                return 400, {"error": "Too many people in this playlist"}
            if who not in e["members"] and who not in e["invited"]:
                e["invited"].append(who)
        else:
            e = {"members": [x for x in e["members"] if x != who], "invited": [x for x in e["invited"] if x != who]}
        _shared_put(key, e)
        return 200, {"ok": True, "members": e["members"], "invited": e["invited"]}


def shared_forget(user):
    """an account that was deleted: out of every playlist, and its own are nobody's any more"""
    with yt_lock:
        d = {k: {"members": [x for x in e["members"] if x != user], "invited": [x for x in e["invited"] if x != user]}
             for k, e in _shared_load().items() if not k.startswith(user + "/")}
        jsave(SHARED, {k: e for k, e in d.items() if e["members"] or e["invited"]})
