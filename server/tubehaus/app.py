"""Starting the server: the loops that run beside it, then the requests."""
import os
import sys
import threading

from .core.base import BIND, STATE, YT_PROXY
from .core.logs_caches import log
from .youtube.video import sabr_loop, warp_settle
from .library.feed import feed_load, mem_gc_loop, yt_feed_loop
from .library.saved import saved_info_loop, ytdl_gc_loop
from .library.autosave import autosave_loop
from .core.doctor import doctor
from .accounts.server_settings import setup_init
from .core.limits import stats_loop
from .core.workers import workers_loop
from .web.handler import H, Server

# every module of the server, each after the ones its top imports from. (A module that needs a later one imports it
# inside the function that does.) The tests read this list
MODULES = (
    "core.base", "core.vault", "streams.video_cache", "streams.hls", "core.logs_caches", "captions.translate",
    "captions.ytdlp", "streams.live_pull", "core.warp", "library.library", "library.shared_lists",
    "library.import_export", "recommend.words", "recommend.shorts", "recommend.home", "recommend.topics",
    "youtube.client", "youtube.text", "youtube.video", "youtube.tv_client", "youtube.search_channels",
    "youtube.playlists_comments", "youtube.trending_cache", "streams.googlevideo", "core.images", "music.music",
    "music.lyrics", "youtube.replayed_dearrow", "library.feed", "library.offline_save", "library.saved",
    "library.autosave", "web.tv_party", "captions.live", "core.doctor", "accounts.accounts",
    "accounts.signin_codes", "accounts.invites", "accounts.server_settings", "accounts.oidc", "core.limits",
    "web.link_preview", "core.workers", "web.request", "web.access", "web.account_routes", "web.library_routes",
    "web.media_routes", "web.stream_out", "web.live_out", "web.handler",
)


def main():
    if "--doctor" in sys.argv:
        sys.exit(1 if doctor() else 0)
    os.makedirs(STATE, exist_ok=True)
    setup_init()
    feed_load()
    threading.Thread(target=yt_feed_loop, daemon=True).start()
    threading.Thread(target=sabr_loop, name="sabr", daemon=True).start()
    threading.Thread(target=warp_settle, name="warp-settle", daemon=True).start()
    threading.Thread(target=ytdl_gc_loop, daemon=True).start()
    threading.Thread(target=autosave_loop, name="autosave", daemon=True).start()
    threading.Thread(target=saved_info_loop, name="saved-info", daemon=True).start()
    threading.Thread(target=mem_gc_loop, name="mem-gc", daemon=True).start()
    threading.Thread(target=stats_loop, daemon=True).start()
    threading.Thread(target=workers_loop, name="workers", daemon=True).start()
    log("start", "TubeHaus server on %s:%d, built-in YouTube engine%s" % (BIND[0], BIND[1], ", through " + YT_PROXY if YT_PROXY else ""), every=0)
    Server(BIND, H).serve_forever()
