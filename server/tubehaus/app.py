"""Starting the server: the loops that run beside it, then the requests."""
import os
import socket
import sys
import threading
import time

from .core.base import BIND, STATE, YT_FROM, YT_PROXY
from .core.logs_caches import log
from .youtube.video import sabr_loop, warp_settle
from .library.feed import feed_load, mem_gc_loop, yt_feed_loop
from .library.saved import saved_info_loop, ytdl_gc_loop
from .library.autosave import autosave_loop
from .core.doctor import doctor
from .accounts.server_settings import setup_init
from .core.limits import stats_loop
from .core.workers import WORKER_ID, workers_loop
from .web.handler import H, Server

# every module of the server, each after the ones its top imports from. (A module that needs a later one imports it
# inside the function that does.) The tests read this list
MODULES = (
    "core.base", "core.vault", "streams.video_cache", "streams.hls", "core.logs_caches", "captions.translate",
    "captions.ytdlp", "streams.live_pull", "core.warp", "library.library", "library.shared_lists",
    "library.import_export", "recommend.words", "recommend.shorts", "recommend.home", "recommend.topics",
    "youtube.client", "youtube.text", "youtube.video", "youtube.tv_client", "youtube.search_channels",
    "youtube.playlists_comments", "youtube.trending_cache", "streams.googlevideo", "streams.sabr_file", "core.images", "music.music",
    "music.lyrics", "youtube.replayed_dearrow", "library.feed", "library.offline_save", "library.saved",
    "library.autosave", "web.tv_party", "captions.live", "core.doctor", "accounts.accounts",
    "accounts.signin_codes", "accounts.invites", "accounts.server_settings", "accounts.oidc", "core.limits",
    "web.link_preview", "core.workers", "web.request", "web.access", "web.account_routes", "web.library_routes",
    "web.media_routes", "web.stream_out", "web.live_out", "web.handler",
)


AGAIN = 75             # server/box.py starts a worker that ended with this again at once


def _own_mb():
    """memory only this process holds, in MB (what it shares with the program it is a copy of doesn't count)"""
    try:
        with open("/proc/self/smaps_rollup") as fh:
            return sum(int(x.split()[1]) for x in fh if x.startswith(("Private_Dirty:", "Swap:"))) // 1024
    except (OSError, ValueError, IndexError):
        return 0


def serve(srv):
    t = threading.Thread(target=srv.serve_forever, name="serve", daemon=True)
    t.start()
    return t


def leave_loop(srv, idle, t):
    """a box's worker (server/box.py) whose viewers have left ends and begins anew: its memory is the shared copy's
    again. The box holds the listening socket, so whoever comes in that moment waits a little and is served"""
    time.sleep(60)
    start = _own_mb()
    while True:
        time.sleep(10)
        if not t.is_alive():                 # it stopped taking connections (no file left to open, ...): the box begins it again
            log("start", "no longer listening: begun again", every=0)
            os._exit(1)
        if srv.busy or not srv.last or time.time() - srv.last < idle or _own_mb() < start + 8:
            continue
        srv.shutdown()                       # takes no new connection
        for _ in range(10):
            time.sleep(0.05)
            with srv.busy_lk:                # (nothing can begin while this is held)
                if not srv.busy:
                    os._exit(AGAIN)
        t = serve(srv)                       # somebody came after all, on a connection that was open: another time


def main():
    if "--doctor" in sys.argv:
        sys.exit(1 if doctor() else 0)
    os.makedirs(STATE, exist_ok=True)
    setup_init()
    if not WORKER_ID:                # a stream worker has no library, feed or saved videos to look after
        feed_load()
        for loop in (yt_feed_loop, ytdl_gc_loop, autosave_loop, saved_info_loop):
            threading.Thread(target=loop, name=loop.__name__, daemon=True).start()
    threading.Thread(target=sabr_loop, name="sabr", daemon=True).start()
    if not os.environ.get("HT_AGAIN"):       # (a box's worker begun anew: its address was looked at the first time)
        threading.Thread(target=warp_settle, name="warp-settle", daemon=True).start()
    threading.Thread(target=mem_gc_loop, name="mem-gc", daemon=True).start()
    threading.Thread(target=stats_loop, daemon=True).start()
    threading.Thread(target=workers_loop, name="workers", daemon=True).start()
    log("start", "TubeHaus server on %s:%d, built-in YouTube engine%s" % (BIND[0], BIND[1], ", through its own tunnel" if YT_FROM else ", through " + YT_PROXY if YT_PROXY else ""), every=0)
    fd = os.environ.get("HT_LISTEN_FD")
    if not fd:
        return Server(BIND, H).serve_forever()
    srv = Server(BIND, H, bind_and_activate=False)
    srv.socket.close()
    srv.socket = socket.socket(fileno=int(fd))
    srv.server_name, srv.server_port = "box", BIND[1]
    leave_loop(srv, int(os.environ.get("HT_SABR_IDLE_SEC") or 120), serve(srv))
