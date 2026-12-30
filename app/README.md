# TubeHaus for the desktop

One program: a window around the web app, with the browser engine the system already has (WebView2, WebKit), and the engine behind it. No Python, no Deno, no server to run.

The pages are `web/`, the same as on a server; what only this app has is in `web/y/desktop.js`. They ask for the same addresses as on a server, and this program answers them, on 127.0.0.1 and for its own window alone.

| In `src/` | |
| --- | --- |
| `main.rs`, `serve.rs`, `own.rs` | the window, who may ask, and which part answers |
| `youtube/` | what YouTube says: videos, search, channels, playlists, comments, chat |
| `sabr.rs`, `track.rs`, `live.rs`, `deliver.rs`, `pipe.rs` | the video itself |
| `token.rs`, `youtube/tv.rs` | the scripts YouTube wants run (QuickJS, `js/` and `server/ejs/`) |
| `library/`, `taste/`, `music/` | subscriptions, history, playlists, imports; Home and Shorts; the Music tab |
| `desk.rs`, `net.rs`, `tray.rs`, `update.rs` | what only an app has: its settings, reminders and notifications, the proxy, the icon by the clock, updates |
| `save/`, `say.rs`, `rooms.rs`, `pictures.rs` | saving, translation, watching together and casting, pictures |

## Building

Rust 1.92 or newer, and Node for the last step. On Linux also `libwebkit2gtk-4.1-dev`, `libgtk-3-dev` and `libssl-dev`; to play, GStreamer's good, bad and libav plugins.

    cargo build --release --manifest-path app/Cargo.toml
    node app/pack.mjs pack
    node app/install.mjs pack dist

The last line makes what people download: a setup and a zip (Windows, with [Inno Setup 6](https://jrsoftware.org/isinfo.php)), a disk image and a zip (Mac), a `.deb` and a `.tar.gz` (Linux). The setup, `TubeHaus.app` and an unpacked `.tar.gz` update themselves from the releases on GitHub, once the person says so and the file's SHA-256 is the one GitHub lists; a `.deb` and the Windows zip only say that there is a new version.

The library is in `%LOCALAPPDATA%\TubeHaus Next`, `~/Library/Application Support/TubeHaus Next` or `~/.local/share/TubeHaus Next`, with a `log.txt` of this run and a `log-before.txt` of the one before it. `TUBEHAUS_DATA` names another folder, `TUBEHAUS_DEV=1` opens the page's developer tools. On Linux a start that never shows a page makes the next one ask less of the graphics driver; `TUBEHAUS_GRAPHICS=0` to `3` picks a step by hand.

Under Settings, App, "My server" opens a TubeHaus server of your own in this window: its library, its videos, its accounts. The window remembers it for the next start, the button with the little computer leads back, and when the server doesn't answer the app opens as usual. A page of the server can only move the window; what is on this computer stays closed to it.

With "keep running when the window is closed" on, TubeHaus stays as an icon by the clock. On Linux that needs `libayatana-appindicator3-1`, and on GNOME the AppIndicator extension; where the icon doesn't show, starting TubeHaus again brings the window back. A save goes on where it was after a pause or a restart, unless YouTube has changed the file in the meantime.

Through a proxy (HTTP or SOCKS5, without a password) goes everything the engine asks for. On a Mac the few things the page asks for itself, SponsorBlock and DeArrow, go straight.

Not there yet: videos with an age limit.
