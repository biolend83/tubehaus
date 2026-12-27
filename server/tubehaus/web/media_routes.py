"""The addresses for videos, live streams, subtitles, pictures and YouTube's data."""
import json
import re
import threading
import time
import urllib.parse

from ..core import base
from ..core.base import PUBLIC, env
from ..streams.video_cache import (
    VID_FRESH, VID_PREFETCH, VID_STALE, vid_bg, vid_busy, vid_cache, vid_fetch_once, vid_lk
)
from ..core.logs_caches import log
from ..captions.translate import sub_part, sub_vtt
from ..captions.ytdlp import cap_direct
from ..library.library import _req
from ..youtube.client import ENG_POOL, EngError
from ..youtube.video import bot_walled
from ..youtube.tv_client import eng_caption
from ..youtube.trending_cache import eng_api
from ..streams.googlevideo import eng_caption_list
from ..core.images import eng_img
from ..library.offline_save import _clean_vtt
from ..library.saved import saved_pic
from ..captions.live import LIVECC_ENGINES
from ..core.limits import health, rate_ok
from .link_preview import LINK_PREVIEWS, preview_info, preview_page
from ..core.workers import WORKER_ID, cap_formats, worker_forward, worker_json, worker_redirect
from .request import NEXT


class MediaRoutes:
    """The addresses for videos, live streams, subtitles, pictures and YouTube's data."""

    def link_preview(self, p):
        """a shared link's title and picture for Discord, Telegram, ... which can't sign in or run the app"""
        q = self.qs()
        vid = q.get("v", "") if p == "/watch" else p.split("/")[2]
        vid = vid if re.fullmatch(r"[\w-]{11}", vid) else ""
        return self.send_page(preview_page(vid, preview_info(vid) if vid and LINK_PREVIEWS and rate_ok(self.client_ip()) else None,
                                           PUBLIC + ("/watch?v=" if p == "/watch" else "/shorts/") + vid))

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

    def image(self):
        # /vi/<id>/<name>.jpg, /ggpht/..., /sb/i/...: pictures from YouTube's servers, so the viewer's browser talks only to this one
        code, ctype, body = eng_img(self.path)
        m = re.match(r"/(?:vi|vi_webp)/([\w-]{11})/", self.path) if code != 200 else None
        own = saved_pic(m.group(1)) if m else None         # a video kept on this server that YouTube deleted (#555)
        if own:
            code, ctype, body = 200, "image/jpeg", own
        self.picture(code, ctype, body)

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
            if m and code == 200 and not env("HT_LISTS_ELSEWHERE", ""):       # (the desktop app asks for comments itself)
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

    def get_media(self, p):
        """streams, subtitles, pictures and data; NEXT when it is none of these"""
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
                tl = self.qs().get("tl") or base.SUB_LANG     # the viewer's interface language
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
        return NEXT
