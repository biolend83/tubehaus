"""Subscriptions, history, resume points, playlists and likes."""
import json
import os
import re
import secrets
import threading
import time
import zlib

from ..core import base, vault
from ..core.base import HIST_MAX, STATE, env_int
from ..captions.ytdlp import jload, jsave

# ---------- library: subscriptions / history / resume points / playlists ----------
# Without accounts every device shares this one file (put TubeHaus behind a login). With
# accounts (HT_ACCOUNTS=1), everyone who signs in has a library of their own in STATE/users/<name>/:
# subscriptions, history, playlists, Shorts and the TVs they can cast to; on a public instance too,
# where visitors without an account keep theirs in the browser. The subscription feed is gathered
# from YouTube RSS every 15 min (on a public instance per visitor, feed_for).
YTLIB = f"{STATE}/ytlib.json"
yt_lock = threading.Lock()
yt_feed = {"items": {}, "updated": 0, "running": False}   # cid -> [entries]
_req = threading.local()          # .user: the account signed in on the request this thread answers
_ME = object()                    # "whoever this request belongs to"


def guest():
    """this request comes from someone watching without an account on a server that lets them (HT_GUESTS)"""
    return base.GUESTS and not getattr(_req, "user", None)


def _uid():
    """The account whose library this request uses; None = the one shared library (never on a public instance:
    public_blocked keeps its visitors without an account away from the library calls)."""
    return getattr(_req, "user", None) if base.ACCOUNTS else None


def own_lib():
    """this request has a library on the server: an account's, or the shared one on a server without accounts.
    Guests and public visitors without an account keep theirs in the browser (the shared file may be what the first
    account took over); a public instance's accounts have theirs here."""
    if base.PUBLIC_MODE:
        return base.ACCOUNTS and bool(_udir(getattr(_req, "user", None)))
    return not base.ACCOUNTS or bool(_udir(getattr(_req, "user", None)))


def _udir(u):
    """STATE/users/<name>, only for a valid account name and only ever inside STATE/users."""
    if not (u and re.fullmatch(r"[a-z0-9_]{3,24}", u)):
        return None
    base = os.path.abspath(os.path.join(STATE, "users"))
    d = os.path.normpath(os.path.join(base, u))
    return d if d.startswith(base + os.sep) else None


def _ytlib_file(u=_ME):
    d = _udir(_uid() if u is _ME else u)
    return f"{d}/ytlib.json" if d else YTLIB


def _shorts_file(u=_ME):
    from ..recommend.shorts import SHORTS
    d = _udir(_uid() if u is _ME else u)
    return f"{d}/shorts.json" if d else SHORTS


def _lib_owners():
    """Every library on this server: None (the shared one) and each account's."""
    owners = [None]
    if base.ACCOUNTS and not base.PUBLIC_MODE:
        try:
            owners += sorted(n for n in os.listdir(f"{STATE}/users") if _udir(n))
        except OSError:
            pass
    return owners


def _lib_key(u=_ME):
    """the key of this library: only the request's own account has one (vault)"""
    owner = _uid() if u is _ME else u
    return getattr(_req, "key", None) if owner and owner == getattr(_req, "user", None) else None


def _sealed(path):
    """the locked file that takes the place of an account's ytlib.json or shorts.json, and what it says it is"""
    d, name = os.path.split(path)
    return os.path.join(d, name[:-5] + ".enc"), "%s/%s" % (os.path.basename(d), name[:-5])


def lib_load(path, u=_ME):
    """a library file's content, {} when there is none. A locked one that doesn't open raises: it must never look
    empty, or the next change would be written over it"""
    s, about = _sealed(path)
    if os.path.exists(s):
        key = _lib_key(u)
        if not key:
            raise vault.Locked(about)
        return json.loads(_unseal_file(s, about, key))
    return jload(path, {})


def lib_save(path, d, u=_ME):
    s, about = _sealed(path)
    key = _lib_key(u)
    if not key:
        if os.path.exists(s):
            raise vault.Locked(about)
        return jsave(path, d)
    _seal_file(s, about, key, json.dumps(d, ensure_ascii=False).encode("utf-8", "surrogatepass"))
    if os.path.exists(path):
        os.remove(path)


def _unseal_file(s, about, key):
    with open(s, "rb") as f:
        return zlib.decompress(vault.unseal(key, f.read(), about))


def _seal_file(s, about, key, data):
    """(packed first: a seventh of the size, and less to lock)"""
    os.makedirs(os.path.dirname(s), exist_ok=True)
    with open(s + ".tmp", "wb") as f:
        f.write(vault.seal(key, zlib.compress(data, 1), about))
        f.flush()
        os.fsync(f.fileno())
    os.replace(s + ".tmp", s)


def lib_lock_files(user, key):
    """an account's library as it was, locked: each file is read back from its locked copy before it goes"""
    from ..recommend.shorts import sh_lock
    for path, lk in ((_ytlib_file(user), yt_lock), (_shorts_file(user), sh_lock)):
        with lk:
            s, about = _sealed(path)
            if not os.path.exists(path) or os.path.exists(s):
                continue
            with open(path, "rb") as f:
                data = f.read()
            json.loads(data)                       # one that is broken stays as it is
            _seal_file(s, about, key, data)
            if _unseal_file(s, about, key) != data:
                os.remove(s)
                raise OSError("the locked copy isn't the same")
            os.remove(path)


def lib_set_aside(user):
    """a new password from the server's owner: what the old one locked can't be opened any more. It is kept under
    another name, and the account starts with an empty library"""
    from ..recommend.shorts import sh_lock
    for path, lk in ((_ytlib_file(user), yt_lock), (_shorts_file(user), sh_lock)):
        with lk:
            s = _sealed(path)[0]
            if os.path.exists(s):
                os.replace(s, "%s.old-%d" % (s, time.time()))


def _yt_load(u=_ME):
    d = lib_load(_ytlib_file(u), u)
    for k, v in (("subs", {}), ("hist", []), ("pos", {}), ("wl", []), ("likes", []), ("dislikes", []), ("playlists", {}), ("groups", []), ("blocked", {}), ("hidden", [])):
        d.setdefault(k, v)
    return d


def _yt_groups(raw):
    """Subscription groups as the apps keep them (#171): [{name, channels}], names unique, at most 100,
    channels only real channel IDs"""
    out, seen = [], set()
    for g in raw if isinstance(raw, list) else []:
        if not isinstance(g, dict):
            continue
        name = str(g.get("name") or "").strip()[:100]
        if not name or name in seen:
            continue
        seen.add(name)
        chans = g.get("channels") if isinstance(g.get("channels"), list) else []
        out.append({"name": name, "channels": list(dict.fromkeys(c for c in chans if isinstance(c, str) and re.fullmatch(r"UC[\w-]{22}", c)))[:5000]})
        if len(out) >= 100:
            break
    return out


def _yt_meta(v):
    v = v or {}
    out = {"id": str(v.get("id", ""))[:11]}
    for k in ("title", "author", "authorId"):
        out[k] = str(v.get(k) or "")[:300]
    for k in ("len", "published", "views"):
        try:
            out[k] = int(v.get(k) or 0)
        except Exception:
            out[k] = 0
    if v.get("live"):
        out["live"] = True
    return out if re.fullmatch(r"[\w-]{11}", out["id"]) else None


def _yt_del_hist(d, vid):
    d["hist"] = [x for x in d["hist"] if x["id"] != vid]
    d["pos"].pop(vid, None)


def _yt_merge_meta(old, meta, vid, now):
    h = dict(old or {})
    for k, v in (meta or {}).items():
        if k in ("title", "author", "authorId"):
            if v or not h.get(k):
                h[k] = v
        elif k in ("len", "published", "views"):
            if (v or 0) > 0 or not h.get(k):
                h[k] = v
        elif k == "live":
            if v:
                h["live"] = True
        else:
            h[k] = v
    h["id"] = vid
    h["at"] = now
    return h


def _yt_trim_pos(d):
    if len(d["pos"]) > 5000:
        for k in sorted(d["pos"], key=lambda k: d["pos"][k][2])[:len(d["pos"]) - 5000]:
            del d["pos"][k]


def _pl_summary(pl):
    items = pl.get("items", [])
    return {"title": pl.get("title", ""), "count": len(items), "first": items[0]["id"] if items else None,
            "updated": pl.get("updated", 0), "ids": [x["id"] for x in items], **({"music": True} if pl.get("music") else {})}


# The music tab's memory (songs played, liked songs, albums and artists opened, searches), kept with
# the library so the web and the apps share it. Newest first, each list capped.
# liked songs: 5,000 by default, more with HT_MUSIC_LIKES_MAX (#463)
MUSIC_LISTS = {"recent": 200, "likes": max(100, env_int("HT_MUSIC_LIKES_MAX", 5000)), "opened": 40, "searches": 30}


def _music_item(k, x):
    if not isinstance(x, dict):
        return None
    i = str(x.get("id") or "")[:200].strip()
    if not i or (k in ("recent", "likes") and not re.fullmatch(r"[\w-]{11}", i)):
        return None
    out = {"id": i}
    if k == "searches":
        return out
    keys = ("title", "sub", "art", "kind") if k == "opened" else ("title", "artist", "artistId", "album", "albumId", "art")
    for f in keys:
        out[f] = str(x.get(f) or "")[:500]
    if k != "opened":
        try:
            out["len"] = int(x.get("len") or 0)
        except Exception:
            out["len"] = 0
    return out


def music_state_post(d, b):
    """{k, item} puts an item first in list k; {k, drop: id} takes it out; {lists: {k: [...]}} merges whole
    lists (a device's first sync): what the server has stays first, the device's are added after"""
    m = d.setdefault("music", {})
    if isinstance(b.get("lists"), dict):
        for k, cap in MUSIC_LISTS.items():
            have = m.get(k, [])
            ids = {x["id"] for x in have}
            add = [y for y in (_music_item(k, x) for x in (b["lists"].get(k) or [])[:cap]) if y and y["id"] not in ids]
            m[k] = (have + add)[:cap]
        return True
    k = b.get("k")
    if k not in MUSIC_LISTS:
        return False
    l = m.get(k, [])
    if b.get("drop") is not None:
        m[k] = [x for x in l if x["id"] != str(b["drop"])]
        return True
    it = _music_item(k, b.get("item"))
    if not it:
        return False
    m[k] = ([it] + [x for x in l if x["id"] != it["id"]])[:MUSIC_LISTS[k]]
    return True


HIDDEN_MAX = 5000      # videos marked "Not interested" a library keeps; past it the oldest go (#622)
HIDE_ID = re.compile(r"[A-Za-z0-9_-]{11}")      # a YouTube video id, ASCII only


def _hide(have, ids, on=True):
    """The hidden videos, oldest first, with [ids] added at the end (those there already stay where they are) or taken out"""
    have = [x for x in have if isinstance(x, str)] if isinstance(have, list) else []
    if not on:
        drop = set(ids)
        return [x for x in have if x not in drop]
    return list(dict.fromkeys(have + ids))[-HIDDEN_MAX:]


def _hidden_ids(v):
    """The video ids of a hidden list from outside (a backup, a public visitor's browser), anything else left out"""
    return [x for x in v if isinstance(x, str) and HIDE_ID.fullmatch(x)] if isinstance(v, list) else []


def ytlib_get():
    from .shared_lists import shared_lib, shared_on
    from ..recommend.shorts import _sh_load, sh_lock
    with yt_lock:
        d = _yt_load()
    out = {"subs": d["subs"], "wl": d["wl"], "likes": d["likes"], "dislikes": d["dislikes"],
           "playlists": {k: _pl_summary(v) for k, v in d["playlists"].items()}, "groups": d["groups"],
           "blocked": d["blocked"], "hidden": d["hidden"]}
    if own_lib():          # the recommendation switches of this library (shorts_rec)
        with sh_lock:
            s = _sh_load()
        out["rec"] = {"learn": bool(s["learn"]), "home": bool(s["home"])}
    if shared_on():
        with yt_lock:
            shared_lib(out)
    return out


def ytlib_post(path, b):
    from ..youtube import replayed_dearrow
    from . import feed
    from .shared_lists import SHARED_ID, _shared_find, _shared_put, shared_on, shared_post
    from .feed import live_forget, live_gens, yt_feed_refresh
    now = int(time.time())
    people = shared_post(path, b)
    if people:
        return people
    with yt_lock:
        # a playlist someone shared with this account (#668): the change is made in its owner's library
        owner, by = _ME, None
        what = "list" if path.endswith("/yt/list") else "id" if path.endswith(("/yt/pl/move", "/yt/pl/rename", "/yt/pl/del")) else ""
        if what and shared_on():
            pid = str(b.get(what) or "")
            if SHARED_ID.fullmatch(pid):
                own, hp, _ = _shared_find(pid, _req.user)
                if not own:
                    return 404, {"error": "Playlist not found"}
                if path.endswith(("/yt/pl/rename", "/yt/pl/del")):
                    return 403, {"error": "Only the playlist's owner can do that"}
                owner, by, b = own, _req.user, dict(b, **{what: hp})
            elif _shared_find(pid, _req.user)[2]:
                by = _req.user
        d = _yt_load(owner)
        res = {"ok": True}
        if path.endswith("/yt/mstate"):
            if not music_state_post(d, b):
                return 400, {"error": "bad music item"}
            lib_save(_ytlib_file(), d)
            return 200, {k: d["music"].get(k, []) for k in MUSIC_LISTS}
        if path.endswith("/yt/pos"):
            vid = str(b.get("id", ""))
            if not re.fullmatch(r"[\w-]{11}", vid):
                return 400, {"error": "bad id"}
            t, ln = int(b.get("t") or 0), int(b.get("len") or 0)
            d["pos"][vid] = [t, ln, now]
            _yt_trim_pos(d)
            meta = _yt_meta(b.get("meta")) if b.get("meta") else None
            old = next((h for h in d["hist"] if h["id"] == vid), None)
            if meta or old:
                h = dict(old or {}, **(meta or {}))
                h["at"], h["id"] = now, vid
                d["hist"] = [h] + [x for x in d["hist"] if x["id"] != vid]
                d["hist"] = d["hist"][:HIST_MAX]
        elif path.endswith("/yt/sub"):
            cid = str(b.get("id", ""))
            if not re.fullmatch(r"UC[\w-]{22}", cid):
                return 400, {"error": "bad channel"}
            if b.get("on"):
                d["subs"][cid] = {"name": str(b.get("name") or cid)[:200], "thumb": str(b.get("thumb") or "")[:500], "at": now}
                gen = live_gens([cid])[cid]
                threading.Thread(target=lambda: (replayed_dearrow.yt_feed_one(cid), feed.yt_feed_live(cid, gen)), daemon=True).start()
            else:
                d["subs"].pop(cid, None)
                # the feed is shared: what is known of the channel goes only with its last subscriber
                mine = _ytlib_file()
                if not base.PUBLIC_MODE and not any(cid in _yt_load(u)["subs"] for u in _lib_owners() if _ytlib_file(u) != mine):
                    yt_feed["items"].pop(cid, None)
                    live_forget(cid)
        elif path.endswith("/yt/groups"):         # the whole set of subscription groups, as the page has it now
            d["groups"] = _yt_groups(b.get("groups"))
            res["groups"] = d["groups"]
        elif path.endswith("/yt/subs/import"):
            added = 0
            for x in (b.get("list") or [])[:2000]:
                cid = str(x.get("id", ""))
                if re.fullmatch(r"UC[\w-]{22}", cid) and cid not in d["subs"]:
                    d["subs"][cid] = {"name": str(x.get("name") or cid)[:200], "thumb": str(x.get("thumb") or "")[:500], "at": now}
                    added += 1
            res["added"] = added
            if added:
                threading.Thread(target=yt_feed_refresh, daemon=True).start()
        elif path.endswith("/yt/list"):
            lst, on, meta = str(b.get("list", "")), bool(b.get("on")), _yt_meta(b.get("video"))
            if not meta:
                return 400, {"error": "bad video"}
            if lst in ("wl", "likes"):
                d[lst] = [x for x in d[lst] if x["id"] != meta["id"]]
                if on:
                    d[lst].insert(0, meta)
                d[lst] = d[lst][:5000]
            elif lst == "dislikes":
                d["dislikes"] = [x for x in d["dislikes"] if x != meta["id"]] + ([meta["id"]] if on else [])
            elif lst in d["playlists"]:
                pl = d["playlists"][lst]
                pl["items"] = [x for x in pl["items"] if x["id"] != meta["id"]]
                if on:
                    if by:
                        meta["by"] = by           # who added it, in a shared playlist, and when (the bell: shared_news)
                        meta["added"] = now
                    pl["items"].append(meta)
                pl["updated"] = now
                res["playlist"] = _pl_summary(pl)
            else:
                return 404, {"error": "Playlist not found"}
        elif path.endswith("/yt/pl/new"):
            title = str(b.get("title") or "").strip()[:150]
            if not title:
                return 400, {"error": "Please enter a name"}
            # the apps make the ID themselves (so a playlist made offline keeps it); the web lets the server choose
            pid = str(b.get("id") or "")
            if not re.fullmatch(r"HP[0-9a-f]{16}", pid) or pid in d["playlists"]:
                pid = "HP" + secrets.token_hex(8)
            meta = _yt_meta(b.get("video")) if b.get("video") else None
            d["playlists"][pid] = {"title": title, "items": [meta] if meta else [], "updated": now}
            if b.get("music") is True:            # made in an app's Music tab: listed there, and in the web's (#463)
                d["playlists"][pid]["music"] = True
            res.update(id=pid, playlist=_pl_summary(d["playlists"][pid]))
        elif path.endswith("/yt/pl/del"):
            d["playlists"].pop(str(b.get("id")), None)
            if by:
                _shared_put(f"{by}/{b.get('id')}", None)
        elif path.endswith("/yt/pl/move"):          # the apps reorder a playlist one video at a time
            # Watch later is put in order the same way
            pl = {"items": d["wl"]} if b.get("id") == "wl" else d["playlists"].get(str(b.get("id")))
            if not pl:
                return 404, {"error": "Playlist not found"}
            try:
                i, j = int(b.get("from")), int(b.get("to"))
            except (TypeError, ValueError):
                return 400, {"error": "bad position"}
            if not (0 <= i < len(pl["items"]) and 0 <= j < len(pl["items"])):
                return 400, {"error": "bad position"}
            pl["items"].insert(j, pl["items"].pop(i))
            if b.get("id") != "wl":
                pl["updated"] = now
                res["playlist"] = _pl_summary(pl)
        elif path.endswith("/yt/pl/rename"):
            pl = d["playlists"].get(str(b.get("id")))
            if not pl:
                return 404, {"error": "Playlist not found"}
            pl["title"] = str(b.get("title") or pl["title"]).strip()[:150]
            pl["updated"] = now
            res["playlist"] = _pl_summary(pl)
        elif path.endswith("/yt/hist/del"):
            if b.get("all"):
                d["hist"], d["pos"] = [], {}
            else:
                _yt_del_hist(d, str(b.get("id", "")))
        elif path.endswith("/yt/block"):            # channels hidden on every device (#253): id -> name
            cid = str(b.get("id") or "")
            if not re.fullmatch(r"UC[\w-]{22}", cid):
                return 400, {"error": "bad channel"}
            if b.get("on", True):
                if cid not in d["blocked"] and len(d["blocked"]) >= 5000:
                    return 400, {"error": "too many"}
                d["blocked"][cid] = str(b.get("name") or cid)[:200]
            else:
                d["blocked"].pop(cid, None)
            res["blocked"] = d["blocked"]
        elif path.endswith("/yt/hide"):             # videos marked "Not interested", hidden on every device (#622)
            if "ids" in b:
                ids = b["ids"] if isinstance(b["ids"], list) else []
                ids = [x for x in ids[:HIDDEN_MAX] if isinstance(x, str) and HIDE_ID.fullmatch(x)]
            else:
                ids = [str(b.get("id") or "")]
                if not HIDE_ID.fullmatch(ids[0]):
                    return 400, {"error": "bad video"}
            d["hidden"] = _hide(d["hidden"], ids, b.get("on", True))
            res["hidden"] = len(d["hidden"])      # only the count: the list can be 5,000 long
        elif path.endswith("/yt/pos/del"):          # resume points only (Home's "Resume playback"): the history stays
            if b.get("all"):
                d["pos"] = {}
            else:
                ids = b.get("ids")
                if not isinstance(ids, list):
                    return 400, {"error": "bad ids"}
                for vid in ids:
                    d["pos"].pop(str(vid), None)
        elif path.endswith("/yt/watched"):
            vid = str(b.get("id") or "")
            if not re.fullmatch(r"[\w-]{11}", vid):
                return 400, {"error": "bad id"}
            on = b.get("watched")
            if not isinstance(on, bool):
                return 400, {"error": "bad watched"}
            if on:
                raw_meta = b.get("meta")
                meta = _yt_meta({**raw_meta, "id": vid}) if isinstance(raw_meta, dict) else None
                old_hist = next((h for h in d["hist"] if h["id"] == vid), None)
                old_pos = d["pos"].get(vid)
                old_pos_len = int(old_pos[1] or 0) if isinstance(old_pos, list) and len(old_pos) >= 2 else 0
                ln = (meta["len"] if meta and meta["len"] > 0
                      else int(old_hist.get("len") or 0) if old_hist and int(old_hist.get("len") or 0) > 0
                      else old_pos_len if old_pos_len > 1
                      else 0)
                pos_len = ln if ln > 0 else 1
                d["pos"][vid] = [pos_len, pos_len, now]
                _yt_trim_pos(d)
                base_meta = meta or {"id": vid, "title": "", "author": "", "authorId": "", "len": ln, "published": 0, "views": 0}
                h = _yt_merge_meta(old_hist, base_meta, vid, now)
                if ln > 0 and not h.get("len"):
                    h["len"] = ln
                d["hist"] = ([h] + [x for x in d["hist"] if x["id"] != vid])[:HIST_MAX]
                res.update(watched=True, pos=[pos_len, pos_len])
            else:
                _yt_del_hist(d, vid)
                res.update(watched=False, pos=None)
        else:
            return 404, {"error": "not found"}
        lib_save(_ytlib_file(owner), d, owner)
    return 200, res


def ytlib_query(path, qs):
    from .shared_lists import shared_get, shared_news, shared_on
    from .feed import with_live, yt_feed_refresh
    if path.endswith("/yt/pl/news"):
        return shared_news() if shared_on() else {"invites": [], "added": []}
    with yt_lock:
        d = _yt_load()
        if path.endswith("/yt/pl") and shared_on():
            pl = shared_get(qs.get("id", ""))
            if pl:
                return pl
    if path.endswith("/yt/mstate"):
        m = d.get("music") or {}
        return {k: m.get(k, []) for k in MUSIC_LISTS}
    if path.endswith("/yt/pos"):
        ids = [i for i in qs.get("ids", "").split(",") if re.fullmatch(r"[\w-]{11}", i)][:200]
        return {i: d["pos"][i][:2] for i in ids if i in d["pos"]}
    if path.endswith("/yt/hist"):
        n, o, q = min(int(qs.get("n") or 40), 200), int(qs.get("o") or 0), (qs.get("q") or "").strip().lower()
        h = [x for x in d["hist"] if not q or q in (x.get("title", "") + " " + x.get("author", "")).lower()]
        return {"items": h[o:o + n], "total": len(h)}
    if path.endswith("/yt/pl"):
        pl = d["playlists"].get(qs.get("id", ""))
        return pl or {"error": "Playlist not found"}
    if path.endswith("/yt/feed"):
        subs = d["subs"]
        if time.time() - yt_feed["updated"] > 900 and not yt_feed["running"]:
            threading.Thread(target=yt_feed_refresh, daemon=True).start()
        items = [e for cid, es in list(yt_feed["items"].items()) if cid in subs for e in es]
        items.sort(key=lambda e: e["published"], reverse=True)
        return {"items": with_live(items, subs)[:400], "updated": yt_feed["updated"],
                "updating": yt_feed["running"] or bool(subs and not yt_feed["items"])}
    return {"error": "not found"}
