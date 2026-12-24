#!/usr/bin/env python3
"""TubeHaus server - the API behind the TubeHaus web app.

It asks YouTube itself (the built-in engine below, which answers in Invidious' API shapes, so
the web app and the apps' server mode read it as they read Invidious) and adds:
  * one shared library (subscriptions, history, resume points, playlists, likes)
    so every device sees the same state;
  * YouTube live streams as HLS, with segments pulled ahead of the player;
  * live captions transcribed on the fly with whisper.cpp;
  * machine-translated subtitles for videos that have none in your language;
  * "send to TV": a phone starts playback on another open TubeHaus screen;
  * high-quality offline save (separate video + audio merged with ffmpeg);
  * a cache in front of /api/v1/videos so clicks answer instantly.

Configuration comes from environment variables - see .env.example.
Python standard library only; ffmpeg, yt-dlp and whisper.cpp are optional.
"""
import os as _os

# The server is one program split into files by subject (server/parts/). They run in this order, all in this
# module's namespace, exactly as when they were one file: a later part uses what an earlier one defined, and a
# test replacing ts.something replaces it for every part.
PARTS = (
    "base", "video_cache", "hls", "logs_caches", "translate", "captions_ytdlp",
    "live_pull", "warp", "library", "shared_lists", "import_export", "rec_words", "shorts_rec", "home_rec", "topics",
    "engine", "engine_text", "engine_video", "engine_tv", "engine_search_channels", "engine_playlists_comments",
    "engine_trending_cache", "googlevideo", "images", "music", "lyrics", "replayed_dearrow",
    "feed", "offline_save", "saved", "autosave", "tv_party", "live_captions", "doctor",
    "accounts", "signin_codes", "invites", "server_settings", "oidc", "limits", "link_preview", "workers", "handler",
)
for _part in PARTS:
    _file = _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), "parts", _part + ".py")
    with open(_file, encoding="utf-8") as _fh:
        exec(compile(_fh.read(), _file, "exec"), globals())
del _part, _file, _fh


if __name__ == "__main__":
    import sys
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
