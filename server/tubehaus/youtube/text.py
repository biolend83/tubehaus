"""Numbers and times in YouTube's texts, in the languages it writes them in."""
import json
import re
import time
import urllib.parse

from ..core.base import PUBLIC
from ..recommend.topics import ITEM_KINDS, _all, _byline, _dig, _secs, _thumbs, _txt, topic_item
from .client import UC_RE, VID_RE, _first

# ---- numbers and times in YouTube's texts, in the languages it writes them in ----
_MULT = {"k": 1e3, "m": 1e6, "b": 1e9, "천": 1e3, "만": 1e4, "억": 1e8, "千": 1e3, "万": 1e4, "萬": 1e4, "亿": 1e8, "億": 1e8,
         "mil": 1e3, "mio": 1e6, "mln": 1e6, "mrd": 1e9, "tys": 1e3, "тыс": 1e3, "тис": 1e3, "млн": 1e6, "млрд": 1e9, "lakh": 1e5, "crore": 1e7,
         "mi": 1e6, "bi": 1e9, "jt": 1e6, "rb": 1e3, "bin": 1e3, "mn": 1e6, "md": 1e9,
         "ألف": 1e3, "آلاف": 1e3, "مليون": 1e6, "ملايين": 1e6, "مليار": 1e9, "مليارات": 1e9}
# "mi" is a million in Portuguese, but Italian likes read "1.234 Mi piace"
_NUM = re.compile(r"(\d+(?:[.,  ]\d+)*)\s*(lakh|crore|mil|mio|mln|mrd|tys|тыс|тис|млн|млрд|mi\b(?!\s+piace|[\u0300-\u036f])|bi\b(?![\u0300-\u036f])|jt|rb|bin|mn|md|ألف|آلاف|مليون|ملايين|مليارات|مليار|[kmb천만억千万萬亿億])?(?![a-z])", re.I)

# hl=ar writes "25 مليون مشاهدة" (25M views), "717 ألف مشترك" (717K subscribers); some regions in Arabic-Indic digits
# with their own decimal and thousands marks ("١٫٢ ألف")
_AR_DIGITS = str.maketrans("٠١٢٣٤٥٦٧٨٩٫٬", "0123456789.,")


def eng_count(text):
    """'1.2M views' / '조회수 79만회' / '1,234 views' / '12万回視聴' -> a number; None when there is none"""
    if not isinstance(text, str) or not text.strip():
        return None
    m = _NUM.search(text.replace(" ", " ").translate(_AR_DIGITS))
    if not m:
        return 0 if re.search(r"(?i)\bno\b|없음", text) else None
    num, suf = m.group(1), (m.group(2) or "").lower()
    if suf:
        num = num.replace(",", ".") if re.fullmatch(r"\d+,\d{1,2}", num) else num.replace(",", "")
        num = re.sub(r"[  ]", "", num)
        try:
            # Scale before truncating: float("1.15") * 100000 falls just below 115000.
            whole, _, fraction = num.partition(".")
            return int(whole + fraction) * int(_MULT.get(suf, 1)) // 10 ** len(fraction)
        except ValueError:
            return None
    return int(re.sub(r"\D", "", num) or 0)


_AGO_UNITS = [(r"second|sec|초|秒|segundo|seconde|sekunde|секунд|detik|saniye|सेकंड|সেকেন্ড|giây|sekund|ثاني|ثوان", 1),
              (r"minute|min(?!ggu)|분|分|minuto|минут|хв|menit|dakika|मिनट|মিনিট|phút|دقيق|دقائق", 60),
              (r"hour|시간|時間|小时|小時|hora|heure|stunde|час|годин|jam|saat|घंट|ঘণ্টা|giờ|godz|ساع|or[ae]$|h$", 3600),
              (r"day|일|日|天|día|dia|jour|tag|день|дня|дней|дні|дн|hari|gün|दिन|দিন|ngày|dzie|dni|giorn[oi]|يوم|أيام|ايام|gg?$", 86400),
              (r"week|주|週|周|semana|semaine|woche|недел|тиж|minggu|hafta|सप्ताह|हफ़्त|সপ্তাহ|tuần|tydz|tygod|settiman|أسبوع|أسابيع|اسبوع|اسابيع|sett$", 7 * 86400),
              (r"month|개월|달|か月|ヶ月|个月|個月|mes|mês|mois|monat|месяц|міс|bulan|ay|माह|महीन|মাস|tháng|miesi|شهر|أشهر|اشهر", 30 * 86400),
              (r"year|년|年|año|ano|an|jahr|год|лет|рік|рок|р\b|tahun|yıl|वर्ष|साल|বছর|năm|rok|lat|سن|عام|أعوام|اعوام", 365 * 86400)]
# YouTube's short English ages, next to a video since December 2026: "13d ago", "2w ago", "3mo ago", "1y ago".
# Only with the "ago": "1D" alone can be a channel's name. Other languages have them too,
# each only with its own "ago": "3 нед. назад", "hace 2 sem.", "il y a 4 m." (months); "hace 3 a 5" is a range, not years
_SHORT_AGO = re.compile(r"(\d+)\s*(d|w|mo|y)\s+ago\b"
                        r"|(\d+)\s*((?:tyg|mies)(?=\.?\s+temu)|(?:мин|ч|нед|мес|г|л)(?=\.?\s+назад)|(?:mnt|mgg|bln|thn)(?=\.?\s+lalu)"
                        r"|(?:dk|sa|hf)(?=\.?\s+önce)|(?:मि॰|घं॰)(?=\s+पहले))"
                        r"|\b(?:hace\s+(\d+)\s*(sem|[dma])|il y a\s+(\d+)\s*(sem|[jma])|há\s+(\d+)\s*(sem)|vor\s+(\d+)\s*(std))\b"
                        r"(?!\.?\s+\d)", re.I)
_SHORT_UNITS = {"d": 86400, "w": 7 * 86400, "mo": 30 * 86400, "y": 365 * 86400,
                "мин": 60, "mnt": 60, "dk": 60, "मि॰": 60, "std": 3600, "ч": 3600, "sa": 3600, "घं॰": 3600, "j": 86400,
                "sem": 7 * 86400, "tyg": 7 * 86400, "нед": 7 * 86400, "mgg": 7 * 86400, "hf": 7 * 86400,
                "m": 30 * 86400, "mies": 30 * 86400, "мес": 30 * 86400, "bln": 30 * 86400,
                "a": 365 * 86400, "г": 365 * 86400, "л": 365 * 86400, "thn": 365 * 86400}
# Arabic writes one and two without a digit: "قبل ساعة واحدة" (an hour ago), "منذ يومين" (two days ago)
_AR_AGO = re.compile(r"(?:قبل|منذ)\s+(\S+)")


def eng_ago(text, now=None):
    """'3 days ago' / '3일 전' / 'Streamed 2 weeks ago' -> the epoch second it means; 0 when it can't be read"""
    if not isinstance(text, str):
        return 0
    m = _SHORT_AGO.search(text)
    if m:
        n, unit = (g for g in m.groups() if g)
        return int((now or time.time()) - int(n) * _SHORT_UNITS[unit.lower()])
    m = re.search(r"(\d+)\s*([^\d\s,.]+)", text)
    if m:
        n, word = int(m.group(1)), m.group(2).lower()
    else:
        m = _AR_AGO.search(text)
        if not m:
            return 0
        word = m.group(1)
        n = 2 if re.search(r"(?:ين|ان)$", word) else 1     # the dual: يومين, ساعتين, شهرين
    if word == "год" and "тому" in text:  # Ukrainian "5 год тому" is hours; Russian "1 год назад" a year
        return int((now or time.time()) - n * 3600)
    for pat, sec in _AGO_UNITS:
        if re.match(pat, word):
            return int((now or time.time()) - n * sec)
    return 0


def _https(u):
    return ("https:" + u) if isinstance(u, str) and u.startswith("//") else (u or "")


def _vthumbs(vid):
    """the picture list Invidious gives for a video (through this server's /vi/)"""
    q = [("maxres", "maxres", 1280, 720), ("maxresdefault", "maxresdefault", 1280, 720), ("sddefault", "sddefault", 640, 480),
         ("high", "hqdefault", 480, 360), ("medium", "mqdefault", 320, 180), ("default", "default", 120, 90),
         ("start", "1", 120, 90), ("middle", "2", 120, 90), ("end", "3", 120, 90)]
    return [{"quality": a, "url": "%s/vi/%s/%s.jpg" % (PUBLIC, vid, b), "width": w, "height": h} for a, b, w, h in q]


def _imgs(o):
    """the sizes of the first picture anywhere below o (YouTube nests them deeper on newer pages)"""
    th = _thumbs(o) if isinstance(o, dict) else []
    if th:
        return th
    for k in ("sources", "thumbnails"):
        for arr in _all(o or {}, k):
            th = _thumbs({k: arr})
            if th:
                return th
    return []


def _athumbs(src):
    """a channel picture in Invidious' six sizes; src is a URL or YouTube's thumbnails object"""
    if not isinstance(src, str):
        th = _imgs(src or {})
        src = th[-1]["url"] if th else ""
    src = _https(src)
    if not src:
        return []
    if not re.search(r"=s\d+", src):
        return [{"url": src, "width": 176, "height": 176}]
    return [{"url": re.sub(r"=s\d+", "=s%d" % s, src), "width": s, "height": s} for s in (32, 48, 76, 100, 176, 512)]


def eng_vitem(v, author="", author_id=""):
    """an item from topic_item() (or alike) as a full Invidious video entry"""
    vid = v.get("videoId")
    views_text = v.get("viewCountText") or ""
    pub_text = v.get("publishedText") or ""
    views = v.get("viewCount")
    if views is None:
        views = eng_count(views_text) if views_text else None
    return {"type": "video", "title": v.get("title") or "", "videoId": vid, "author": v.get("author") or author,
            "authorId": v.get("authorId") or author_id, "authorUrl": "/channel/" + (v.get("authorId") or author_id),
            "authorVerified": bool(v.get("authorVerified")), "authorThumbnails": v.get("authorThumbnails") or [],
            "videoThumbnails": _vthumbs(vid), "description": v.get("description") or "", "descriptionHtml": "",
            "viewCount": views if views is not None else 0, "viewCountText": views_text,
            "published": v.get("published") or eng_ago(pub_text), "publishedText": pub_text,
            "lengthSeconds": v.get("lengthSeconds") or 0, "liveNow": bool(v.get("liveNow")), "premium": False,
            "isUpcoming": bool(v.get("isUpcoming")), "premiereTimestamp": 0, "isNew": False, "is4k": False, "is8k": False,
            "isVr180": False, "isVr360": False, "is3d": False, "hasCaptions": False,
            **({"short": True} if v.get("short") else {})}


def _plvideo(v):
    """playlistVideoRenderer / playlistPanelVideoRenderer"""
    vid = v.get("videoId")
    if not isinstance(vid, str) or not VID_RE.fullmatch(vid):
        return None
    author, cid = _byline(v.get("shortBylineText") or v.get("longBylineText") or {})
    length = int(v.get("lengthSeconds") or 0) or _secs(_txt(v.get("lengthText")))
    idx = re.sub(r"\D", "", _txt(v.get("index")) or "")
    info = _txt(v.get("videoInfo"))
    return {"videoId": vid, "title": _txt(v.get("title")), "author": author, "authorId": cid, "lengthSeconds": length,
            "index": int(idx) - 1 if idx else None, "viewCountText": info.split("•")[0].strip() if info else "",
            "publishedText": info.split("•")[1].strip() if "•" in info else ""}


def eng_items(root, author="", author_id="", lists=False, sections=False):
    """every video, channel and playlist below root, in Invidious' shapes, each once (lists: see topic_item).
    sections (search, #409): a video in one of YouTube's titled shelves of its own suggestions ("People also
    watched"...) carries that title as "section"; a shelf of Shorts doesn't count"""
    out, seen = [], set()
    shelf = [""]

    def add(key, it):
        if key and key not in seen:
            seen.add(key)
            if shelf[-1] and it.get("type") == "video" and not it.get("short"):
                it = dict(it, section=shelf[-1])
            out.append(it)

    def walk(e):
        if isinstance(e, list):
            for x in e:
                walk(x)
            return
        if not isinstance(e, dict):
            return
        for k, v in e.items():
            if not isinstance(v, dict) or k in ("continuationItemRenderer", "menu", "menuRenderer"):
                if k not in ("continuationItemRenderer", "menu", "menuRenderer"):
                    walk(v)
                continue
            try:
                if k in ITEM_KINDS:
                    it = topic_item(k, v, lists)
                    if it and it.get("type") == "video" and k == "lockupViewModel":
                        it = _lockup_fix(it, v)
                    if it and it.get("type") == "video":
                        add(it["videoId"], eng_vitem(it, author, author_id))
                    elif it and it.get("type") == "playlist":
                        add(it["playlistId"], eng_plitem(it))
                elif k in ("playlistVideoRenderer", "playlistPanelVideoRenderer"):
                    it = _plvideo(v)
                    if it:
                        add(it["videoId"], dict(eng_vitem(it, author, author_id), index=it["index"]))
                elif k == "channelRenderer":
                    ch = eng_chitem(v)
                    if ch:
                        add(ch["authorId"], ch)
                elif sections and k == "shelfRenderer":
                    title = _txt(v.get("title")).strip()
                    shorts = '"reelItemRenderer"' in json.dumps(v) or '"shortsLockupViewModel"' in json.dumps(v)
                    shelf.append(title if title and not shorts else shelf[-1])
                    try:
                        walk(v)
                    finally:
                        shelf.pop()
                elif k in ("playlistRenderer", "gridPlaylistRenderer"):
                    pid = v.get("playlistId")
                    if isinstance(pid, str):
                        name, cid = _byline(v.get("shortBylineText") or v.get("longBylineText") or {})
                        th = _thumbs((v.get("thumbnails") or [{}])[0] if isinstance(v.get("thumbnails"), list) else v.get("thumbnail") or {})
                        count = eng_count(_txt(v.get("videoCountText")) or str(v.get("videoCount") or ""))
                        add(pid, eng_plitem({"playlistId": pid, "title": _txt(v.get("title")), "author": name, "authorId": cid,
                                             "videoCount": count, "playlistThumbnail": th[-1]["url"] if th else ""}))
                else:
                    walk(v)
            except Exception:
                pass                # one odd item must never sink the whole list
    walk(root)
    return out


def _part_texts(meta):
    """[(text, the channel it links to or "")] of every metadata part below meta, in order"""
    out = []
    for row in _dig(meta, "metadata", "contentMetadataViewModel", "metadataRows") or []:
        for p in row.get("metadataParts") or [] if isinstance(row, dict) else []:
            if not isinstance(p, dict):
                continue
            t = _txt(p.get("text")) or _txt(_first(p, "text"))
            ids = [i for i in _all(p, "browseId") if isinstance(i, str) and UC_RE.fullmatch(i)]
            if t:
                out.append((t, ids[0] if ids else ""))
    return out


def _lockup_fix(it, v):
    """a video lockup's channel, views and age by what each text is, not where it is (rows differ by page)"""
    parts = _part_texts(_dig(v, "metadata", "lockupMetadataViewModel") or {})
    if not parts:
        return it
    owner = next(((t, c) for t, c in parts if c), None)
    plain = [t for t, c in parts if not c]
    if not owner and (len(parts) >= 3 or it.get("author") == parts[0][0]):
        # next to a video the channel is not linked any more (December 2026): its name comes first, and one with a
        # number in it ("Q36BN", "14F") is not the views; looked at last, for a page that starts with the views
        plain = plain[1:] + plain[:1]
    ago = next((t for t in plain if eng_ago(t)), "")
    views = next((t for t in plain if t != ago and re.search(r"\d", t) and eng_count(t) is not None), "")
    if owner:
        it["author"], it["authorId"] = owner
    elif len(parts) >= 3 and not it.get("author"):
        it["author"] = parts[0][0]
    it["viewCountText"], it["publishedText"] = views, ago
    return it


def eng_plitem(p):
    return {"type": "playlist", "title": p.get("title") or "", "playlistId": p["playlistId"],
            "playlistThumbnail": _https(p.get("playlistThumbnail") or ""), "author": p.get("author") or "",
            "authorId": p.get("authorId") or "", "authorUrl": "/channel/" + (p.get("authorId") or ""),
            "authorVerified": False, "videoCount": p.get("videoCount") or 0, "videos": [],
            **{k: p[k] for k in ("kind", "seed") if p.get(k)}}


def eng_chitem(v):
    cid = v.get("channelId")
    if not isinstance(cid, str):
        return None
    # since 2024 "subscriberCountText" holds the @handle and "videoCountText" the subscribers
    a, b = _txt(v.get("subscriberCountText")), _txt(v.get("videoCountText"))
    handle = next((x for x in (a, b) if x.startswith("@")), "")
    subs = next((x for x in (a, b) if x and not x.startswith("@")), "")
    return {"type": "channel", "author": _txt(v.get("title")), "authorId": cid, "authorUrl": "/channel/" + cid,
            "authorVerified": "VERIFIED" in json.dumps(v.get("ownerBadges") or []), "authorThumbnails": _athumbs(v.get("thumbnail")),
            "autoGenerated": False, "subCount": eng_count(subs) or 0, "videoCount": 0, "channelHandle": handle,
            "description": _txt(v.get("descriptionSnippet")), "descriptionHtml": html_escape(_txt(v.get("descriptionSnippet")))}


def html_escape(s):
    return (s or "").replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace('"', "&quot;")


def eng_cont(root):
    """the last "load more" token below root (the one that continues this list)"""
    toks = {"continuationItemRenderer": [], "continuationItemViewModel": []}

    def walk(e, kinds):     # one walk for both kinds; inside one, still looking for the other (as _all would)
        if isinstance(e, list):
            for x in e:
                walk(x, kinds)
        elif isinstance(e, dict):
            for k, v in e.items():
                if k in kinds:
                    t = _first(v, "token")
                    if isinstance(t, str):
                        toks[k].append(t)
                    if len(kinds) > 1:
                        walk(v, kinds - {k})
                else:
                    walk(v, kinds)
    walk(root, frozenset(toks))
    t = toks["continuationItemViewModel"] or toks["continuationItemRenderer"]
    return t[-1] if t else None


def eng_text_html(desc):
    """an attributedDescription (text + where its links are) as Invidious' descriptionHtml"""
    if not isinstance(desc, dict) or not isinstance(desc.get("content"), str):
        return None
    text, runs = desc["content"], sorted((r for r in desc.get("commandRuns") or [] if isinstance(r, dict)),
                                         key=lambda r: r.get("startIndex", 0))
    out, pos = [], 0
    # YouTube counts in UTF-16 units
    u16 = text.encode("utf-16-le")
    sub = lambda a, b: u16[a * 2:b * 2].decode("utf-16-le", "replace")
    for r in runs:
        a, n = int(r.get("startIndex") or 0), int(r.get("length") or 0)
        if a < pos or n <= 0:
            continue
        out.append(html_escape(sub(pos, a)))
        label = sub(a, a + n)
        cmd = _dig(r, "onTap", "innertubeCommand") or {}
        href = None
        u = _dig(cmd, "urlEndpoint", "url")
        if isinstance(u, str):
            q = re.search(r"[?&]q=([^&]+)", u)
            href = urllib.parse.unquote(q.group(1)) if q and "youtube.com/redirect" in u else u
        elif _dig(cmd, "watchEndpoint", "videoId"):
            w = cmd["watchEndpoint"]
            href = "/watch?v=%s%s" % (w["videoId"], "&t=%ds" % w["startTimeSeconds"] if w.get("startTimeSeconds") else "")
        elif _dig(cmd, "browseEndpoint", "browseId"):
            bid = cmd["browseEndpoint"]["browseId"]
            href = "/channel/" + bid if bid.startswith("UC") else _dig(cmd, "commandMetadata", "webCommandMetadata", "url")
        out.append('<a href="%s">%s</a>' % (html_escape(href), html_escape(label)) if href else html_escape(label))
        pos = a + n
    out.append(html_escape(sub(pos, len(u16) // 2)))
    return "".join(out)
