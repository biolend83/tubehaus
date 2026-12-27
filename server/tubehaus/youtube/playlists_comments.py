"""Playlists, mixes and comments."""
import base64
import re
import time

from ..core.logs_caches import Cache
from ..recommend.topics import _all, _byline, _dig, _txt
from .client import EngError, VID_RE, _first, it_call
from .text import _athumbs, _https, _imgs, _part_texts, eng_ago, eng_cont, eng_count, eng_items, html_escape
from .search_channels import _paged, eng_pages_lk

# ---- playlists and mixes ----
eng_pl_heads = {}        # (playlist, hl) -> (time, its page 1's header and metadata): what its later pages show on top


def eng_playlist(plid, qs, hl, gl):
    bid = plid if plid.startswith("VL") else "VL" + plid
    plid = bid[2:]
    holder = {}

    def first():
        d = it_call("browse", {"browseId": bid}, hl=hl, gl=gl)
        if not d.get("contents"):
            raise EngError(_txt(_first(d.get("alerts") or {}, "text")) or "This playlist does not exist", 404)
        holder["d"] = d
        with eng_pages_lk:
            eng_pl_heads[(plid, hl)] = (time.time(), {"header": d.get("header"), "metadata": d.get("metadata")})
            if len(eng_pl_heads) > 100:          # ~70 KB each, and only wanted for minutes
                eng_pl_heads.clear()
        root = d.get("contents") or {}
        # the videos' "load more" ends their section; the section list's own one comes after it, last on the page
        holder["next"] = eng_cont(_first(root, "itemSectionRenderer") or root)
        return eng_items(root), holder["next"]

    def more(tok):
        d = it_call("browse", {"continuation": tok}, hl=hl, gl=gl)
        root = d.get("onResponseReceivedActions") or d.get("onResponseReceivedEndpoints") or {}
        holder["next"] = eng_cont(root)
        return eng_items(root), holder["next"]
    try:
        page = max(1, min(50, int(qs.get("page") or 1)))   # as _paged has it, for the index and hasMore below
    except ValueError:
        page = 1
    items = _paged("playlist", (plid, hl), page, first, more, 50)
    videos = [v for v in items if v.get("type") == "video"]
    d = holder.get("d")
    if d is None:                         # a later page: page 1's header as kept (the web app asks for 2, 3, ... right
        with eng_pages_lk:                # after 1); past api_cache's 900 s for a fresh page 1 it is asked for again
            hit = eng_pl_heads.get((plid, hl))
        d = hit[1] if hit and time.time() - hit[0] < 900 else it_call("browse", {"browseId": bid}, hl=hl, gl=gl)
    head = _first(d.get("header") or {}, "pageHeaderViewModel") or {}
    old = _first(d.get("header") or {}, "playlistHeaderRenderer") or {}
    meta = _dig(d, "metadata", "playlistMetadataRenderer") or {}
    parts = _part_texts(head)
    flat = [t for t, c in parts]
    owner = next(((t, c) for t, c in parts if c), ("", ""))
    author, cid = _byline(old.get("ownerText") or {}) if old else ("", "")
    author = author or re.sub(r"^(by|제작자:?)\s+", "", owner[0])
    cid = cid or owner[1]
    count = next((eng_count(x) for x in flat if re.search(r"(?i)video|동영상|개", x)), None) or eng_count(_txt(old.get("numVideosText"))) or len(videos)
    views = next((eng_count(x) for x in flat if re.search(r"(?i)view|조회", x)), None) or 0
    first_vid = videos[0]["videoId"] if videos else ""
    for i, v in enumerate(videos):
        if v.get("index") is None:
            v["index"] = (page - 1) * 100 + i
    return {"type": "playlist", "title": _txt(head.get("title")) or meta.get("title") or _txt(old.get("title")), "playlistId": plid,
            "playlistThumbnail": "https://i.ytimg.com/vi/%s/hqdefault.jpg" % first_vid if first_vid else "",
            "author": author, "authorId": cid, "authorUrl": "/channel/" + cid if cid else "", "subtitle": None,
            "authorThumbnails": _athumbs(_first(head, "avatarViewModel") or {}), "description": meta.get("description") or "",
            "descriptionHtml": html_escape(meta.get("description") or ""), "videoCount": count, "viewCount": views,
            "updated": 0, "isListed": True, "videos": videos,
            # whether YouTube has a next page: videoCount is read from its words for it, known in some languages only
            "hasMore": bool(items) and bool(holder.get("next")) and page < 50}


def eng_mix(mid, hl, gl, seed=""):
    """/api/v1/mixes/<id>?seed=: a mix from the video it starts with: the one in RD<video>, else seed (other mixes,
    RDEM…, RDGMEM…: the related list names it), else the end of the id as a guess (YouTube mostly answers that too)"""
    vid = mid[2:] if len(mid) == 13 and VID_RE.fullmatch(mid[2:]) else seed if VID_RE.fullmatch(seed or "") else mid[-11:]
    body = {"playlistId": mid}
    if VID_RE.fullmatch(vid):
        body["videoId"] = vid
    d = it_call("next", body, hl=hl, gl=gl)
    pl = _dig(d, "contents", "twoColumnWatchNextResults", "playlist", "playlist") or {}
    videos = [v for v in eng_items(pl.get("contents") or []) if v.get("type") == "video"]
    if not videos:
        raise EngError("This mix is empty", 404)
    return {"title": _txt(pl.get("title")), "mixId": mid, "videos": videos}


# ---- comments ----
def _comment_page(d):
    pay = {}
    for m in _dig(d, "frameworkUpdates", "entityBatchUpdate", "mutations") or []:
        p = _dig(m, "payload", "commentEntityPayload")
        cid = _dig(p, "properties", "commentId")
        if cid:
            pay[cid] = p
    items = []
    for e in d.get("onResponseReceivedEndpoints") or []:
        items += _dig(e, "reloadContinuationItemsCommand", "continuationItems") or _dig(e, "appendContinuationItemsAction", "continuationItems") or []
    out = []
    for it in items:
        th = it.get("commentThreadRenderer") if isinstance(it, dict) else None
        vm = _dig(th, "commentViewModel", "commentViewModel") if th else (it.get("commentViewModel") if isinstance(it, dict) else None)
        cid = _dig(vm, "commentId")
        p = pay.get(cid)
        if not p:
            continue
        author = _dig(p, "author") or {}
        tb = _dig(p, "toolbar") or {}
        pub_text = _dig(p, "properties", "publishedTime") or ""
        content = _dig(p, "properties", "content", "content") or ""
        replies_tok = (_all(th.get("replies") or {}, "token") or [None])[0] if th else None
        nrep = eng_count(tb.get("replyCount") or "") or 0
        c = {"authorId": author.get("channelId") or "", "authorUrl": "/channel/" + (author.get("channelId") or ""),
             "author": author.get("displayName") or "", "verified": bool(author.get("isVerified")),
             "authorThumbnail": _https(author.get("avatarThumbnailUrl")), "authorThumbnails": _athumbs(author.get("avatarThumbnailUrl")),
             "authorIsChannelOwner": bool(author.get("isCreator")), "isSponsor": bool(author.get("sponsorBadgeUrl")),
             "likeCount": eng_count(tb.get("likeCountNotliked") or "") or 0, "isPinned": bool(vm.get("pinnedText")),
             "commentId": cid, "content": content, "contentHtml": html_escape(content).replace("\n", "<br>"),
             "isEdited": "(edited)" in pub_text or "수정됨" in pub_text or "(modificato)" in pub_text, "published": eng_ago(pub_text),
             "publishedText": re.sub(r"\s*\((edited|수정됨|modificato)\)", "", pub_text)}
        if tb.get("creatorThumbnailUrl") or tb.get("heartActiveTooltip"):
            c["creatorHeart"] = {"creatorThumbnail": _https(tb.get("creatorThumbnailUrl")), "creatorName": ""}
        if replies_tok and nrep:
            c["replies"] = {"replyCount": nrep, "continuation": replies_tok}
        out.append(c)
    nxt = None
    if items and isinstance(items[-1], dict) and items[-1].get("continuationItemRenderer"):
        nxt = (_all(items[-1]["continuationItemRenderer"], "token") or [None])[0]
    return out, nxt


def _pb_varint(n):
    n &= (1 << 64) - 1
    out = bytearray()
    while True:
        b, n = n & 0x7F, n >> 7
        out.append(b | 0x80 if n else b)
        if not n:
            return bytes(out)


def _pb(fields):
    """a protobuf message from [(field, int | str | bytes | [nested fields])]"""
    out = b""
    for num, v in fields:
        if isinstance(v, int):
            out += _pb_varint(num << 3) + _pb_varint(v)
            continue
        v = _pb(v) if isinstance(v, list) else v.encode() if isinstance(v, str) else v
        out += _pb_varint(num << 3 | 2) + _pb_varint(len(v)) + v
    return out


def _comments_token(vid, newest=False):
    """the token of a video's first comments page, as YouTube's own page builds it, so no "next" call is needed
    to find it (Invidious does the same)"""
    msg = _pb([(2, [(2, vid), (25, 0), (28, 1), (36, [(5, -1), (8, 0)]), (40, [(1, 4), (3, "https://www.youtube.com"), (4, "")])]),
               (3, 6), (6, [(1, ""), (4, [(4, vid), (6, 1 if newest else 0)]), (5, 20)])])
    return base64.urlsafe_b64encode(msg).decode()


# video id -> 1: its watch page had no comments. A 404 isn't kept in api_cache, so the warm after /videos and
# the page's own request each asked YouTube twice, on every visit. 10 minutes, as the comments' API_TTL.
# The key and the entry count: the value is 1 byte, the entry about 400
comments_off = Cache("comments-off", 0.25, 600, count_keys=True)


def eng_chat(token, replay, offset_ms, hl, gl):
    """/api/v1/chat?continuation=&replay=1&t=<ms>: a piece of a live chat (the chatToken of /api/v1/videos/<id>).
    Live: the newest lines and how long to wait before asking again. A replay: the lines around t ms into the video,
    each with its time (offsetMs), to be shown as the video reaches them."""
    if not re.fullmatch(r"[\w%=-]{20,2000}", token or ""):
        raise EngError("No chat token", 400)
    body = {"continuation": token}
    if replay:
        body["currentPlayerState"] = {"playerOffsetMs": str(int(offset_ms)) if str(offset_ms).isdigit() else "0"}
    d = it_call("live_chat/get_live_chat_replay" if replay else "live_chat/get_live_chat", body, hl=hl, gl=gl)
    c = _dig(d, "continuationContents", "liveChatContinuation") or {}

    def line(a, off):
        item = _dig(a, "addChatItemAction", "item") or {}
        r = item.get("liveChatTextMessageRenderer") or item.get("liveChatPaidMessageRenderer")
        if not r:
            return None
        # an ordinary emoji's id is the emoji itself; a channel's or YouTube's own is a picture: its short name
        text = "".join(run.get("text") or (_dig(run, "emoji", "emojiId") if not _dig(run, "emoji", "isCustomEmoji") else "")
                       or (_dig(run, "emoji", "shortcuts") or [""])[0] for run in _dig(r, "message", "runs") or [])
        th = _imgs(r.get("authorPhoto") or {})
        return {"id": r.get("id") or "", "author": _txt(r.get("authorName")), "text": text, "photo": _https(th[-1]["url"]) if th else "",
                "offsetMs": off, "paid": _txt(r.get("purchaseAmountText"))}

    items = []
    for a in c.get("actions") or []:
        rp = a.get("replayChatItemAction")
        if rp:
            off = int(rp.get("videoOffsetTimeMsec") or 0)
            items += [m for m in (line(x, off) for x in rp.get("actions") or []) if m]
        else:
            m = line(a, 0)
            if m:
                items.append(m)
    cont = (c.get("continuations") or [{}])[0]
    data = next((cont[k] for k in ("invalidationContinuationData", "timedContinuationData", "liveChatReplayContinuationData",
                                   "reloadContinuationData") if k in cont), {})
    wait = int(data.get("timeoutMs") or 5000)
    return {"items": items, "next": data.get("continuation"), "waitMs": min(20000, max(1000, wait))}


def eng_comments(vid, qs, hl, gl):
    cont = qs.get("continuation")
    count = None
    if not cont:
        if comments_off.get(vid):
            raise EngError("Comments are turned off", 404)
        newest = (qs.get("sort_by") or "").lower() in ("new", "newest")
        try:
            d = it_call("next", {"continuation": _comments_token(vid, newest)}, hl=hl, gl=gl)
        except EngError:
            d = {}
        comments, nxt = _comment_page(d)
        if comments:
            out = {"videoId": vid, "comments": comments}
            head = next((e for e in d.get("onResponseReceivedEndpoints") or []), {})
            c = eng_count(_txt(_first(head, "countText")))
            if c is not None:
                out["commentCount"] = c
            if nxt:
                out["continuation"] = nxt
            return out
        # no comments that way (turned off, or YouTube changed the token): find the token on the watch page
        n = it_call("next", {"videoId": vid}, hl=hl, gl=gl)
        panel = next((_dig(p, "engagementPanelSectionListRenderer") for p in n.get("engagementPanels") or []
                      if _dig(p, "engagementPanelSectionListRenderer", "panelIdentifier") == "engagement-panel-comments-section"), None)
        cont = (_all(_dig(panel, "content") or {}, "token") or [None])[0] if panel else None
        if not cont:
            sec = next((s for s in _all(_dig(n, "contents", "twoColumnWatchNextResults") or {}, "itemSectionRenderer")
                        if isinstance(s, dict) and s.get("sectionIdentifier") == "comment-item-section"), None)
            cont = (_all(sec or {}, "token") or [None])[0]
        if not cont:
            page = _dig(n, "contents", "twoColumnWatchNextResults")
            # only a whole watch page, not a consent or bot one; and not a stream or premiere with its live
            # chat (conversationBar), whose comments may open when it ends
            if page and not _dig(page, "conversationBar"):
                comments_off.put(vid, 1)
            raise EngError("Comments are turned off", 404)
        d = it_call("next", {"continuation": cont}, hl=hl, gl=gl)
        head = next((e for e in d.get("onResponseReceivedEndpoints") or []), {})
        count = eng_count(_txt(_first(head, "countText")))
        if (qs.get("sort_by") or "").lower() == "new":
            sub = _first(head, "sortFilterSubMenuRenderer") or {}
            items = sub.get("subMenuItems") or []
            tok = (_all(items[1], "token") or [None])[0] if len(items) > 1 else None
            if tok:
                d = it_call("next", {"continuation": tok}, hl=hl, gl=gl)
    else:
        d = it_call("next", {"continuation": cont}, hl=hl, gl=gl)
    comments, nxt = _comment_page(d)
    out = {"videoId": vid, "comments": comments}
    if count is not None:
        out["commentCount"] = count
    if nxt:
        out["continuation"] = nxt
    return out


eng_trend = {}           # (topics, hl, gl) -> (time, videos)
