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
from tubehaus.app import main

if __name__ == "__main__":
    main()
