# TubeHaus desktop in Rust — full rewrite plan (2026-12-17)

Goal: the Rust desktop app is TubeHaus — same screens, same look, same features as the Kotlin desktop app
(common/src/app/tubehaus/ui, ~23k lines without Strings.kt), and it plays. Nothing is handed over until it was used for real.

## Architecture

- **Kotlin/Native core (native/, libtubehaus)** does everything that isn't drawing: it already compiles engine/, data/, rec/.
  New: `native/src/Core.kt` — one `Core` object holding Store, Feed, Recommender, ServerSync, Music, and the calls the
  screens need. Same data folder as the Kotlin app (%APPDATA%/TubeHaus), so library/subs/history/settings carry over.
  Changes are told to Rust by a counter (`changes`): Rust polls it and re-reads what it shows.
- **Rust (desktop-rs)** draws (Slint) and plays (thplay). No app logic that already exists in Kotlin is written twice,
  except the play queue/autoplay (Playback.kt is Compose state) — that is small and lives in `src/queue.rs`.
- **Playback**: engine `stream` → thplay with the formats' URLs; when YouTube refuses them (403) → SABR (thplay sabr.rs)
  → fresh stream. Chosen quality/HDR/speed/volume from Settings.

## Look (from Theme.kt / DeskUi.kt / Layout.kt / Cards.kt)

Dark theme by default, accent teal, round cards (12dp thumbs, 24dp groups), left rail (Home, Shorts, Subscriptions,
Music, Library), top bar with search + suggestions, person avatar. Same icons (Material Symbols Rounded, Symbols.kt).
Same strings through `tr` (all languages).

## Build / test loop

- PC has 2 GB free on C:, no Rust: compile checks on s12 (`~/.cargo/bin/cargo check`, linux arm64; no engine there —
  Kotlin/Native has no arm64-linux host), Windows builds in CI (thplay.yml windows-x64 job builds engine + app + MSI).
- Real use on this PC, a few plays only (home IP: no repeated automated tests).

## Phases / progress

- [ ] P0 CI: one Windows job → tubehaus.exe (player) + tubehaus.dll (engine, same commit) + MSI artifact; FFmpeg cached
- [ ] P1 Core.kt: init(dataDir), library/settings/music/taste reads + every mutation, home/discover/shorts/subs feed,
      music calls, extras (SponsorBlock, DeArrow, dislikes, storyboard, captions, lyrics, chapters), sync, persons
- [ ] P2 Playback works: formats → thplay (headers/UA), 403 → SABR → fresh; position saved to history; resume
- [ ] P3 Shell: theme, rail, top bar, search suggestions, back/forward stack, toasts, dialogs, keyboard
- [ ] P4 Screens: Home (+topics), Shorts, Subscriptions, Search (+filters), Watch (desc, chapters, comments+replies,
      related, actions: like/dislike/save/playlist/share/download), Channel (all tabs), Playlist, Library (History,
      Watch later, Liked, Playlists, Downloads), Music (home, search, album, artist, now playing, lyrics, queue),
      Activity/notifications, Settings (every category), People, Stats
- [ ] P5 Player: controls, seek bar + storyboard preview, chapters, SponsorBlock skip, captions, quality/speed/audio
      track sheet, fullscreen, mini player, theater, keyboard shortcuts, autoplay/queue, sleep timer
- [ ] P6 Parity pass screen by screen against the Kotlin app; MSI; hand over
