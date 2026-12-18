# TubeHaus engine: Rust + JavaScript

One engine for every device (Android, Windows, Mac, Linux, iPad, Apple TV, Android TV).

## The split

**JavaScript (`engine.js`, one file shared by every device)** decides what to ask YouTube and how to read the answers:
search, video info, stream formats, comments, channels, playlists, music (home, search, album, artist, radio),
lyrics, captions, storyboards, SponsorBlock, dislikes, DeArrow, cipher (EJS solver), shorts.
These are the parts YouTube breaks most often, so a fixed `engine.js` can be delivered without a new app release
(the iPad app already does this: a daily check, highest `ENGINE_VERSION` wins).

**Rust (`thcore`)** is everything the JavaScript can't or shouldn't do:
- runs `engine.js` in QuickJS (rquickjs, already used by thplay), each call on a worker thread, never on the UI thread
- the network: HTTP with Chrome-like headers, cookies, visitor identity, re-roll, proxy, retries
- the data: library, settings, music, stats, people, playlists, subscriptions. Same JSON files and fields as the Kotlin
  `Store`, so existing data keeps working, and you can switch back
- recommendations (learn, taste, home feed, shorts feed, subscriptions feed)
- SABR and PO tokens (thplay `sabr.rs`, `token.rs`), and the player (thplay)

## How the apps reach it

- C ABI identical to the current Kotlin/Native library (`thn_init`, `thn_call(method, json)`, `thn_free`), so the Rust
  desktop and anything else that loads `tubehaus.dll` / `libtubehaus.so` / `.dylib` switches by swapping the file.
  The Rust engine does its own HTTP, so the host's `http` callback becomes optional.
- Android: JNI wrapper over the same calls (`app.tubehaus.engine.Native.call(method, json)`)
- iPad / Apple TV: the same C header, a static library (`.a`) in an XCFramework

## Steps (each one keeps the app working; stop at any step if it's worse)

1. `thcore` crate: QuickJS host running `engine.js` + HTTP + visitor identity + the C ABI.
   Check: `search`, `details`, `stream` give the same results as the Kotlin engine (comparison script, s12, Korean WARP).
2. Move `engine.js` to `common/engine/engine.js`, bring it up to the Kotlin engine: music, home browse, lyrics,
   sponsor/dislikes/dearrow, captions, storyboard, shorts feed (reel API).
3. Data in Rust (`store.rs`): the same files as Kotlin `Store`, every write call the desktop uses.
4. Recommendations in Rust (`rec.rs`): Learn, taste, home/shorts/subscription feeds.
5. Desktop (Rust) on `thcore` instead of the Kotlin library. Click through every screen yourself before handing it over.
6. Android on `thcore` (JNI), behind a setting first; iPad / Apple TV after that.

## Rules carried over

- No identity tokens, no forged browser headers, no invented input events for BotGuard.
- Tests only from s12 through Korean WARP, few of them; never warp-us; never the home IP in a loop.
- Every user-visible string goes through the shared 17-language strings.
