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
4. Recommendations (Learn, taste, home/shorts/subscription feeds) in `engine.js`, so the iPad and TV share them;
   they read and write the app's files through `store.rs` (host requests "store").
5. Desktop (Rust) on `thcore` instead of the Kotlin library. Click through every screen yourself before handing it over.
6. Android on `thcore` (JNI), behind a setting first; iPad / Apple TV after that.

## Rules carried over

- No identity tokens, no forged browser headers, no invented input events for BotGuard.
- Tests only from s12 through Korean WARP, few of them; never warp-us; never the home IP in a loop.
- Every user-visible string goes through the shared 17-language strings.

## Speed (12-18)
Measured on s12 through WARP: YouTube itself takes 0.65–0.85 s before its first byte; the engine's own work is ~0.1 s
(search) / ~0.03 s (details). So the gains are in not waiting:
- cache.rs: answers kept (10 min pages, 20 min streams, 30–60 min extras), keyed by language+region; a call equal to one
  on its way joins it. "fresh": true skips it (a stream that failed). "forget" empties it.
- "prefetch" {calls:[{method,args}]}: the app names what the user will likely open (hovered video's details+stream,
  first results); answered at once, kept for when the app asks.
- the next page of a search is fetched as soon as a page arrives (one ahead only).
- warm(): on thn_init/open the script loads, the visitor identity is read or made, the TLS connection opens.
- one JSON parse instead of two (the host parses, drops tracking/accessibility keys, the script gets an object).
Not done: MWEB search (0.1 s sooner, a third of the bytes) — different renderers, would drift from the Kotlin pages.
