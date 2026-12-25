"""The preview a chat app shows for a shared link."""
import json
import threading
import time
import urllib.parse
import urllib.request

from ..core import base
from ..core.base import PUBLIC, YT, env
from ..core.logs_caches import log
from ..recommend.topics import BROWSER_UA

# ---------- the preview a chat app shows for a shared link (/watch, /shorts) ----------
# Discord, Telegram, Slack, ... fetch a link to read its title and picture. They can't sign in and don't run the app,
# so a server with accounts showed them its sign-in page. Caddy sends them (by User-Agent) here instead: the video's
# own title, channel and picture, which are public on YouTube, and nothing about the server or who shared it.
# HT_LINK_PREVIEWS=0 answers with the name TubeHaus alone.
LINK_PREVIEWS = env("HT_LINK_PREVIEWS", "1") != "0"
preview_mem = {}        # id -> (until when, title and channel, or None when YouTube had none)
preview_lk = threading.Lock()


def preview_info(vid):
    now = time.time()
    with preview_lk:
        hit = preview_mem.get(vid)
        if hit and hit[0] > now:
            return hit[1]
    got, keep = None, 600
    try:
        u = "https://www.youtube.com/oembed?format=json&url=" + urllib.parse.quote("https://www.youtube.com/watch?v=" + vid, safe="")
        with YT.open(urllib.request.Request(u, headers={"User-Agent": BROWSER_UA}), timeout=6) as r:
            d = json.loads(r.read(200000))
        got, keep = {"title": str(d.get("title") or "")[:300], "author": str(d.get("author_name") or "")[:200]}, 86400
    except Exception as ex:
        log("preview", "no title for a shared link: %s" % str(ex)[:100], every=300)
    with preview_lk:
        if len(preview_mem) > 5000:
            preview_mem.clear()
        preview_mem[vid] = (now + keep, got)
    return got


def preview_page(vid, info, url):
    import html
    e = lambda s: html.escape(str(s), quote=True)
    name = env("HT_NAME", "").strip() if base.PUBLIC_MODE else ""
    name = name if name and not name.startswith("{") else "TubeHaus"
    title = (info or {}).get("title") or name
    tags = [("og:site_name", name), ("og:type", "video.other"), ("og:title", title), ("og:url", url if vid else PUBLIC)]
    if info:
        tags += [("og:description", info["author"]), ("og:image", "https://i.ytimg.com/vi/%s/hqdefault.jpg" % vid),
                 ("og:image:width", "480"), ("og:image:height", "360")]
    return ('<!doctype html><html><head><meta charset="utf-8"><title>%s</title><meta name="robots" content="noindex">'
            '<meta name="twitter:card" content="%s">%s</head><body><a href="%s">%s</a></body></html>'
            % (e(title), "summary_large_image" if info else "summary",
               "".join('<meta property="%s" content="%s">' % (k, e(v)) for k, v in tags), e(url if vid else PUBLIC), e(title)))
