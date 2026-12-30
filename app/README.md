# TubeHaus for the desktop

One program, all of it Rust: the window and its pages (drawn by [Slint](https://slint.dev), on the graphics card or without one), the video player (FFmpeg inside), and the engine behind them. No browser, no Python, no Deno, no server to run.

The window asks the engine for the same addresses as a TubeHaus server has, on 127.0.0.1 and with a key only it knows. So it can also ask a server of your own instead.

| | |
| --- | --- |
| `window/ui/` | what is seen: the pages, the player's buttons, the settings |
| `window/src/` | what the pages do; `bridge.rs`, `more.rs` and `engine.rs` ask the engine, `keep.rs` keeps the settings, `extra.rs` has saving, rooms, casting, the chat, one's own server and the icon by the clock |
| `window/strings/` | the words, in 18 languages |
| `player/` | the video player |
| `src/` | the engine |

| In `src/` | |
| --- | --- |
| `main.rs`, `serve.rs`, `own.rs` | the start, who may ask, and which part answers |
| `youtube/` | what YouTube says: videos, search, channels, playlists, comments, chat |
| `sabr.rs`, `track.rs`, `live.rs`, `deliver.rs`, `pipe.rs` | the video itself |
| `token.rs`, `youtube/tv.rs` | the scripts YouTube wants run (QuickJS, `js/` and `server/ejs/`) |
| `library/`, `taste/`, `music/` | subscriptions, history, playlists, imports; Home and Shorts; the Music tab |
| `desk.rs`, `net.rs`, `update.rs` | what only an app has: its switches, reminders and news, the proxy, updates |
| `save/`, `say.rs`, `rooms.rs`, `pictures.rs` | saving, translation, watching together and casting, pictures |

## Building

Rust 1.92 or newer, and Node for the last steps. The player needs FFmpeg: `player/build-ffmpeg.sh <folder>` makes the small one the releases have (with nasm, meson and ninja), and `PKG_CONFIG_PATH=<folder>/lib/pkgconfig` says where it is. On Windows that goes with MSYS2's MINGW64 and Rust's `x86_64-pc-windows-gnu`. On Linux also `libasound2-dev`, `libssl-dev`, `libfontconfig1-dev`, `libxkbcommon-dev` and `libwayland-dev`. `.github/workflows/desktop-next.yml` has every step.

    cargo build --release --features static --manifest-path app/Cargo.toml
    node app/pack.mjs pack
    node app/install.mjs pack dist

With `--no-default-features` it builds without FFmpeg, and plays nothing.

The last line makes what people download: a setup and a zip (Windows, with [Inno Setup 6](https://jrsoftware.org/isinfo.php)), a disk image and a zip (Mac), a `.deb` and a `.tar.gz` (Linux). The setup, `TubeHaus.app` and an unpacked `.tar.gz` update themselves from the releases on GitHub, once the person says so and the file's SHA-256 is the one GitHub lists; a `.deb` and the Windows zip only say that there is a new version.

The library is in `%LOCALAPPDATA%\TubeHaus Next`, `~/Library/Application Support/TubeHaus Next` or `~/.local/share/TubeHaus Next`, with a `log.txt` of this run and a `log-before.txt` of the one before it. `TUBEHAUS_DATA` names another folder. Where the graphics driver makes trouble, `SLINT_BACKEND=winit-software` draws without it.

Under Settings, System, "My server" uses a TubeHaus server of your own in this window: its library, its videos, its accounts. Signing in goes with a code that is allowed in a browser; no password is typed into the app. The window remembers the server for the next start, and when it doesn't answer the app opens as usual. Watching together and sending to a TV go through that server, so they are there while it is in use.

With "keep running when the window is closed" on, TubeHaus stays as an icon by the clock. On GNOME that needs the AppIndicator extension; where the icon doesn't show, starting TubeHaus again brings the window back. A save goes on where it was after a pause or a restart, unless YouTube has changed the file in the meantime.

Through a proxy (HTTP or SOCKS5, without a password) goes everything it asks for.

Not there yet: videos with an age limit, asking an AI about a video, TV mode and simple mode.
