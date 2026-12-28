# TubeHaus for the desktop

One program: a window around the web app, with the browser engine the system already has (WebView2, WebKit), and the engine behind it. No Python, no Deno, no server to run.

The pages are `web/`, unchanged. They ask for the same addresses as on a server, and this program answers them, on 127.0.0.1 and for its own window alone.

| In `src/` | |
| --- | --- |
| `main.rs`, `serve.rs`, `own.rs` | the window, who may ask, and which part answers |
| `youtube/` | what YouTube says: videos, search, channels, playlists, comments, chat |
| `sabr.rs`, `track.rs`, `live.rs`, `deliver.rs`, `pipe.rs` | the video itself |
| `token.rs`, `youtube/tv.rs` | the scripts YouTube wants run (QuickJS, `js/` and `server/ejs/`) |
| `library/`, `taste/`, `music/` | subscriptions, history, playlists, imports; Home and Shorts; the Music tab |
| `save/`, `say.rs`, `rooms.rs`, `pictures.rs` | saving, translation, watching together and casting, pictures |

## Building

Rust 1.92 or newer, and Node for the last step. On Linux also `libwebkit2gtk-4.1-dev`, `libgtk-3-dev` and `libssl-dev`; to play, GStreamer's good, bad and libav plugins.

    cargo build --release --manifest-path app/Cargo.toml
    node app/pack.mjs

The library is in `%LOCALAPPDATA%\TubeHaus Next`, `~/Library/Application Support/TubeHaus Next` or `~/.local/share/TubeHaus Next`, with a `log.txt` of the last run. `TUBEHAUS_DATA` names another folder, `TUBEHAUS_DEV=1` opens the page's developer tools.

Not there yet: updating itself, a tray icon, an installer, and videos with an age limit.
