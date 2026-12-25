"""The addresses for the library, Home, Shorts, music, casting and saved videos."""
import time
import urllib.parse

from ..core import base
from ..captions.translate import titles_tr
from ..library.library import _yt_load, guest, own_lib, ytlib_get, ytlib_post, ytlib_query
from ..library.import_export import ytlib_export, ytlib_import
from ..recommend.shorts import rec_get, rec_reset, rec_set, rec_signal, shorts_next, shorts_signal
from ..recommend.home import home_next, rec_merge
from ..recommend.topics import topic_page
from ..music.lyrics import music_api, music_img
from ..youtube.replayed_dearrow import dearrow_thumb, heat_page
from ..library.offline_save import ytdl_jobs, ytdl_start, ytdl_status
from ..library.saved import saved_del, saved_file, saved_list, saved_pic
from .tv_party import (
    cast_devices, cast_send, cast_wait, party_create, party_join, party_update, party_wait, screen_state_get,
    screen_state_post
)
from ..core.limits import feed_for
from .request import NEXT


class LibraryRoutes:
    """The addresses for the library, Home, Shorts, music, casting and saved videos."""

    def get_library(self, p):
        """everything under /yt/; NEXT when it is none of these"""
        if (base.PUBLIC_MODE or guest()) and p.endswith("/yt/feed"):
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
        return NEXT

    def post_library(self, p, body):
        """everything under /yt/; NEXT when it is none of these"""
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
        return NEXT
