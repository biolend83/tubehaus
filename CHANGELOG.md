# Changelog

## v3.1.2 — 2027-01-02

### Added
- **Listen together:** the same songs at the same moment for everyone in a room, and guests can join a watch or listening room (#750)
- **TV mode:** the menu, Home and every page work with the remote (#780), and the player has a bar for it (#759)
- **Shared playlists in the bell:** invitations to answer, and what others added (#668)
- **Libraries locked with the member's password** on public instances (`HT_ENCRYPT`, off unless you turn it on)
- Related videos past the first 20, how many watch a live stream now, and emoji in live chat

### Fixed
- **Videos that stayed at 0:00** play, and videos start faster; 4K arrives at full speed
- **A video cut off by a dropped connection** goes on from where it stopped
- **"YouTube is blocking this address":** the built-in WARP gets a new address and the video is tried again (#734)
- **Making YouTube's token** no longer takes over 1.5 GB of memory (#744)
- **Live streams** start sooner, and ones that have just ended play
- **Older TV browsers:** the playback engine loads again; LG's Magic Remote scrolls (#578)
- **Shorts:** YouTube's next ones pass what you hid too, and one topic doesn't go on (#576)
- **Automatic saving** takes a live stream once it has become a video (#700)
- **Watch rooms:** members no longer get each other's ids, and are counted right (#735)
- Videos from an imported history count as watched (#464), hidden channels come back from a backup (#765), a removed video leaves no empty row in a playlist (#747)
- Dates, lengths and counts that were missing or wrong in some languages (#729, #756, #766, #777, #778)
- Links that lead to another site by a trick in their address are refused (#762)

## v3.1.1 — 2026-12-25

### Fixed
- **Memory filled up while videos played over SABR (3.1.0):** everything a download had read stayed in memory until it ended. Update from 3.1.0 as soon as you can. Thanks to @DrSkyfaR for finding it

### Security
- **Servers with accounts:** videos and captions could be played without an account through addresses under `/api/p/auth/`; only the sign-in API answers there now (GHSA-4hpm-prrr-pwhw)
- **New servers with accounts set in the environment:** the first account, which runs the server, needs the code in the server's log (GHSA-x6r3-3pjj-fj83)

## v3.1.0 — 2026-12-25

### Added
- **"Not interested"** hides a video on every device connected to the server (#622), and exports and imports carry the list (#667)
- **Shared playlists** between accounts of a server: invite people, everyone adds and removes (#668)
- **Videos kept on the server** open with their title, description and pictures when YouTube no longer has them (#555)
- **Mini player:** a setting to keep watching in it while you browse (#688); SponsorBlock's skip button works there (#706)
- **Quality up to the screen's**, no higher (#561); **pinch in full screen** to fill it
- **Recommendations in the languages you pick** (#699)
- **Music:** the queue stays across reloads (#491), "Music in this video" plays in the music player (#520), a volume slider (#536), a radio goes on from the song that plays (#687)
- **Captions read aloud** (voice-over); **Ctrl + left or right** goes by chapters; add to a group from the Subscribed button (#709)
- **Older TV browsers** (LG webOS 5 and 6, other Chromium before 85) can open the web app (#578)
- **Server settings** list the people on the server and a security log; single sign-on on several addresses; link previews in chats
- **Guests can make an account** from the account menu, and their subscriptions, history, playlists and music lists move into it
- **Public instances:** accounts keep their library on the server and can delete themselves; **stream workers** spread the video traffic over several servers, with a choice of place in Settings
- `HT_READAHEAD` reads streams ahead of the player on slow lines (#505)

### Faster
- **The first page:** scripts are asked for at once instead of one after another, the web image's files are a quarter smaller, and fonts and the playback engine stay in the browser for 30 days
- **Less memory:** the token helper is loaded only where tokens are made, and kept answers have a size limit
- **Short rewinds** stay in the buffer on high-bitrate videos (#683)

### Fixed
- **LG TVs** use their own player and start again when a stream stands still (#684); **Samsung's 2026 TVs** too when they refuse a video; the player's buttons go away on a TV (#723)
- **Downloads that went on after everyone had left:** a video read over SABR could keep downloading for hours when YouTube sent nothing the player could use; it stops now
- **A new WARP address** when YouTube, search or browse refuses the current one (#708, #513)
- **Shorts:** hidden channels stay out (#679), and what the feed learned filters every source (#576)
- **Sound-only streams** seek far without loading all the sound before (#530)
- **Live chat** shows when a live stream is first opened (#554); Hide comments hides it (#553)
- **Members-only videos** stay out of Home and channel pages (#720)
- **An old password in one app** no longer locks the account for everyone else; a public server can't be saved without a settings password (#551)
- **Phones:** the page no longer slides sideways (#693); the sign-up page works in every sign-in mode (#643)
- **x86 processors without AVX2**, or a virtual machine that hides one of the flags, can run live captions (#479, #718)

### For developers
- **The server's code is real Python modules now** (`server/tubehaus/`, by subject, with imports) instead of parts that shared one namespace. `server/tubehaus_server.py` still starts it, and nothing about running it changes

## v2.10.0 — 2026-12-14

### Added
- **Web:** Hide comments, and choose per SponsorBlock category: skip by itself, show a button, or don't show (#460)
- **Web Subscriptions:** an Ungrouped tab with the channels in no group (#468)
- **Web Shorts:** the next Short starts loading while this one plays (#459)
- **Music:** `HT_MUSIC_LIKES_MAX` for more than 5,000 liked songs; music playlists made in the apps show in the web's Music tab (#463)
- **`HT_AUTO_SAVE=1`** keeps new videos of your subscriptions on the server, removed after a week (#496)
- **Docker:** `TUBEHAUS_TRUSTED_PROXIES`, so visitors keep their own address behind another reverse proxy (#494)
- **Import:** a plain list of video links becomes a playlist named after the file (#492, #493); a video is kept once per playlist, and a playlist with the same name gets the new videos (#499, #497)
- **Live chat** and chat replay on the web; removed videos stop early; Shorts views

### Fixed
- **A video paused for hours** (its stream address expired) plays again on resume instead of being moved to SABR; a failed watch page waits 30 s before it is asked again (#513)
- **Live captions** keep the spoken text between sound tags (#515)
- **Web TV:** Back on the first screen closes the app on Tizen again (#510)
- **Live on iPhone, iPad, Apple TV and Safari:** Apple's player gets the live window without the hour of history it couldn't follow (#466)
- **The server reports its real version**, and the image takes the release's number (#507)
- **Web import:** picking the same file again imports it again (#501); bare video IDs get their titles (#500)
- **Subtitle translation** uses the track's own language and keeps chunk addresses short (#504)
- **Lighter:** API answers kept as bytes in at most 64 MB (#485); later playlist pages reuse page 1's header (#486); cache sizes counted per entry (#488); lyrics kept per title, artist and length (#489)
- **SABR:** one player request instead of the watch page, the token from the first request, a new visitor identity when streams are cut off; server saves get a new address on 403

## v2.9.0 — 2026-12-12

### Added
- **Web Shorts:** pick the audio track, the original or a dub (#480)
- **Music:** keep up to 5,000 liked songs (#463)

### Fixed
- **Playlists** with more than 100 videos load past the first 100 (#469)
- **Web quality** by the shorter side, so a portrait Short gets 1080 x 1920 at 1080p (#458)
- **SABR helper:** BotGuard sees a Chrome page in JSDOM and follows `HT_HL` / `HT_REGION`; three runs at once, the first trusted one mints; `HT_SABR_WANT` waits a little for a smaller integrity token
- **Server engine:** retries on dropped connections and 5xx; a request that finds a closed connection retries on a new one (#445); a burst of new connections waits instead of being dropped (#444); small replies on a kept-alive connection no longer wait 40 ms (#443); one TLS context for YouTube and Google (#446)
- **Less work per request:** less CPU per video and list page (#470); the session checked once per request (#476); library and other JSON files saved about twice as fast (#475); a channel tab keeps only its sort chips (#474); Home's and Shorts' own searches no longer pre-load videos (#473); a video with comments off and a gone channel's picture aren't asked again for a while (#471, #472); the heatmap comes from the watch page already fetched (#448); topics, the heat line and music answers on kept-open, gzip'd connections (#453)
- **Caddy** compresses HLS and DASH playlists too (#447); the **Docker** health check uses curl instead of starting Python every 30 s (#477)
- **Web music:** menu over the bar, right song length, liked songs page, like a whole album; Back exits on the first screen; no Korean before the page is translated

## v2.8.0 — 2026-12-10

### Added
- **Incognito:** watch without adding to history or recommendations; **live time shift** to rewind a live stream; a **frame-rate choice** in the player
- **Search suggestions** as full rows; **Play all** on a channel
- **Web in Arabic**, right to left with the player left to right (#398); the web app opens in the browser's language without the Korean shell first (#393)
- **Default speed** setting; a speed picked while watching is for that video only (#367)
- **Watch later** can be reordered from the apps
- **LXC and Proxmox** install scripts (#238); docs for the full-server backup, the apps' server playback, and the home Compose doctor through the server's proxy (#419)

### Fixed
- **Shorts start sooner**, and video chunks reuse connections (#394); YouTube's answers are freed once a video's full answer is cached (#405); the web app does no work while idle (#403)
- **Video titles** in the asked language, as YouTube shows them (#384)
- **HLS/DASH** falls back to DRC audio when there is no other copy (#357)
- **TV web:** the remote reaches every setting (#381)
- **Web player:** an interrupted play() no longer starts muted (#366); full titles on up to three lines (#396)
- **Takeout import:** Arabic file names (#363); the manifest loads behind basic auth (#406)
- The Termux script's quoting; no menu on hold for 2x

## v2.7.0 — 2026-12-06

### Added
- **Invite-only sign-ups:** invite links, codes and QR codes (#265, #287, #291, #292)
- **Sign in with a code** on TVs and other devices: a QR code and `/activate` (#293, #296)
- **Sign-in security:** sign out everywhere, a list of recent sign-ins, and a link opened from another network needs the typed code
- **Send to TV** opens screens to every account and can be driven from a phone (#273)
- **Italian** interface (#269); Google Takeout from an Italian account (#271)
- **Run the server on a spare Android phone** with Termux (see the README)
- `HT_MAX_IMPORT_CHARS` for large history imports (#301); `TUBEHAUS_MOUNT_LABEL` for SELinux bind mounts (#266); `docker-compose.override.yml` for your own changes
- **Ko-fi:** the web page asks once for support (again after 2 days with *Later*, a month after *Support*; *Don't show again* ends it)
- The web sidebar's version links to its release notes (#272); `HT_LOGO` is the tab's icon too (#277); the app's own confirmation dialog instead of the browser's (#276)

### Fixed
- **SABR seeks far into a video** no longer fail: a fetch that starts past the first minute is not dropped when YouTube first asks for a token
- **SABR addresses:** `n` is solved with the page's own player first (yt-dlp's EJS 0.9.0, which solves the main web player again), and a refused address gets a fresh watch page solved with the next player
- **SABR** starts without a token like YouTube's own player, so the first second of a video doesn't wait for one
- **Plain streams** reach the player as they arrive, slow connections are switched, and resumes keep the asked range (#286)
- **Captions** are translated on the server when YouTube refuses to; hold for 2x in the web player
- **YouTube answers in the interface language**, not always English (#270); regions YouTube doesn't serve (e.g. Myanmar) use US instead of empty pages
- **Shorts:** guests no longer get Shorts from the owner's library; blocked channels and disliked Shorts are left out (#300)
- **Guest home** comes in a new order each visit; the logo on Home loads it again with a loading bar (#275)
- **iPhone:** no long-press menu over the video in the web player
- **Android VR** is never used to play (its streams stop about a minute in); it only lends captions

## v2.6.1 — 2026-12-04

### Fixed
- **SABR playback for new visitors** no longer stops after about 70 seconds: the server's token is made the way YouTube's own page makes it and is made again until YouTube trusts it, without a browser, on every server (x86 and ARM, Docker included)
- **The first video after a restart** starts at once: the token is ready when the server starts and is renewed in the background before it runs out
- A headless Chrome or Chromium on the server, if there is one, is used for the token instead

## v2.6.0 — 2026-12-03

### Added
- **Mark as watched / Mark as not watched** on the web (#232); the server keeps up to 20000 videos in watch history
- **Subscriptions:** what is live now comes first, from each channel's Live tab (#237); **subscription groups** with a tab each (#171)
- **The server's name in the header logo**, and its version at the bottom of Settings (#239)
- **Single sign-on** can be linked to an account that is already signed in (#182), and sends its own User-Agent (#183)
- **Ukrainian** interface (#216), a **Vietnamese** README (#235), and more natural Turkish (#169)

### Fixed
- **SABR playback** (#218): one fetch at a time per format, a pause before trying again after failures, streaming data reloaded on request with the newest request leading, and a far seek starts at the right piece from the file's own index instead of guessing
- **Home and topic chips** are ordered by relevance, not views, so they follow the region (#204)
- **Resume bars** come back on cards whose position batch failed (#221)
- **Safari** no longer starts in a dubbed audio track: only the original audio is auto-selected in the server's HLS list (#233)
- **After a bot check on every client** the server stops pre-loading for a while instead of retrying in a storm (#184)
- **Security:** links in descriptions and comments allow only http(s), mailto, paths and anchors; the server settings password stays in page memory, not sessionStorage; saved channel pictures must be picture URLs; the image relay passes known picture types only; saved files stay in their folder; single sign-on finishes only in the browser that started it and admin token tries are limited; SABR errors no longer show internal error text

## v2.2.0 — 2026-11-30

### Added
- **Hide Shorts** everywhere on the web with one switch in Settings, apart from Calm mode, so recommendations stay (#157)
- **Hide channels:** a channel you hide stays out of the home page, search and recommendations (#139)
- **Play next** puts a video right after the one playing, ahead of the rest of the queue (#146); the queue keeps only what's still to come, and Back brings a video back (#145)
- **Shorts:** a volume slider and mute button on each Short (#147), and YouTube's own next Shorts after the ones you watch
- **Clear Resume playback** on the home page, one video or all; the watch history stays (#148)
- **Server downloads** show their progress in a small bar at the bottom once the dialog is closed (#126)
- **Discord:** a community server, linked from the README

### Fixed
- **Faster home page and thumbnails:** picture fetches keep their connection open and a small cache answers repeats; a video's HLS playlists are fetched as it opens (#160). Servers that reach the internet only through `HTTPS_PROXY` keep working
- **Videos that stop partway** (googlevideo 403) go on over SABR, and `HT_SABR=only` no longer serves another client (#141)
- **Playlists and the queue** skip a video that can't play (age-restricted, removed, private) after 4 seconds; an age-restricted video on its own gets "Watch on YouTube" (#138)
- **A quality the device can't decode** (4K AV1 on some GPUs that say they can) gives way to another after 8 seconds instead of a black picture, and a video that keeps failing stops reloading after two tries
- **The DASH fallback** loads as DASH instead of failing with error 4000 (#162); **Firefox** checks fewer decoders before videos with many dubbed tracks (#163)
- **iPhone home screen app:** the bottom bar sits above the home indicator (#159)
- **The quality picked in the player** is kept for the next videos (#150); no spinner left once a video has ended (#144)
- **SponsorBlock and DeArrow over plain HTTP** (no Web Crypto there) (#149)
- **Saving a video on the server** works on Windows and asks for 2 GB free instead of 10
- **Signatures:** a 6-digit timestamp is cut to 5, as yt-dlp does
- **Server memory:** the subscription feed no longer keeps YouTube's whole channel pages (~1.8 MB each in memory, ~180 MB for 100 subscriptions, kept for good), entries too old to be served are dropped every 5 minutes, and freed memory goes back to the system (two malloc arenas, `malloc_trim`). A server with 104 subscriptions went from 363 to 107 MB in a 25-minute side-by-side run
- **Restarting the server** no longer re-reads every subscribed channel: the subscription feed, with each video's length, is kept in `feed.json` next to the library and read back at startup, so the feed shows at once and only channels with new videos are asked again (a saved feed older than 7 days is ignored)

## v2.1.0 — 2026-11-27

### Added
- **Set up and change the server in the browser, not in `.env`:** a new server asks how it will be used (just me, family, anyone, no sign-in) and makes your account, after a setup code from its log. Afterwards **Settings → Server settings** changes accounts, guests, the name, menu links, quality and load limits and single sign-on, at once. `.env` needs only `TUBEHAUS_SITE`; a value written there still works and wins over the page. Existing servers aren't asked anything
- **Keep a video on the server** (#126): "Keep on the server" when saving a video offline (web) or "Keep on the server instead" (app, with a server connected). Every device then plays that file; the videos are listed under You → Kept on the server, where they can be deleted. Room for them: `TUBEHAUS_SAVED_MAX_GB` / the settings page (50 GB)
- **Watching without an account** on a server with accounts (#132): "Let people look around without an account"; their subscriptions and history stay in their browser, and signing in gives them their library on the server
- **Home key** goes back to the top of the page in the desktop app (#128)
- **Video lengths** on subscription-feed thumbnails in the app (#131)
- **Loudness matching:** a loud video or song is turned down to YouTube's level, from the loudness YouTube gives for each one (on by default; Settings → Sound)
- **Equalizer and effects** (web, Android, desktop): 12 presets and a 10-band equalizer, stereo width (down to mono), balance and a night mode, for music and, if you like, videos. The web's music player also gets a speed with or without keeping the pitch, a fade between songs and a sleep timer

### Fixed
- **App sign-in after single sign-on** (Authelia, Authentik, ...): the page that lets the app in no longer refuses the browser coming back from the provider (#122)
- **Android Auto:** the picture plays again while the app is open on the phone with a car connected, and no longer stays off after the car is gone (#129)
- **Theater mode (app):** the player's buttons answer over their whole area, thanks to @onedge (#130)

## v2.0.2 — 2026-11-26

### Fixed
- **Audio track menu on iPhone and iPad (web app):** with the device's own player the menu now lists the video's tracks (original first) and switches between them; a language picked before is chosen again (#125)

### Added
- Docker images carry an SBOM attestation (list of what is inside), thanks to @sweepies

## v2.0.1 — 2026-11-25

### Fixed
- **SABR on the server stopped working on 2026-11-25:** YouTube's main web player (`player_ias`) can no longer be run outside a browser to solve `n` ("a.addOnDisposeCallback is not a function"). The SABR helper now solves it with the TV player first, then the es6 build, then the page's own

### Added
- The video answer carries YouTube's `latencyClass` for live streams, so the apps can play low-latency streams closer to live

## v2.0.0 — 2026-11-25

### Added
- **iOS Studio client** (`IOS_PRODUCER`) between VISIONOS and ANDROID_VR: whole videos in H.264/AAC up to 1080p when the first one refuses
- **A lighter web look:** rounded, raised buttons, chips and search field, a frosted top bar, and frosted player menus with smoother motion and switches; the colours stay as they were
- Older TV browsers (Chromium 85, 2022 Samsung TVs): the stylesheets are rewritten on the fly where they use `color-mix()`, `:is()`, `aspect-ratio` or `dvh`, so pages look right there too (#106)

### Changed
- The `n` and signature are solved with YouTube's TV player first: the main player's solver broke this week
- The browser tab's title follows the page (search, channel, playlist), instead of keeping the last video's

### Fixed
- **Original audio:** a dub that YouTube marks as the default (the one in the request's language, Korean for a Korean interface) no longer counts as the original; SABR formats read the track from the format's own tags. Web playback and downloads start in the original language
- SponsorBlock: jumping into a segment shows the Skip button instead of skipping it at once (#118)
- Replay turns the play button back to pause; seeking back after the end and pressing play continues there instead of starting over
- Music in the iPhone/iPad home-screen app: the next song plays with the screen off, and the time no longer runs past the song's length
- Downloads take the original audio track; the version shows at the end of the menu

## v1.8.0 — 2026-11-23

### Added
- **Music synced with the library:** the Music tab's recent songs, liked songs, opened albums and artists, and searches are kept on the server (`/api/p/yt/mstate`), so the web and the apps share them. A browser's or device's own lists go up the first time; a public instance keeps them in the browser as before
- **Live streams over SABR:** when the usual live HLS playlist can't be had, the server plays the stream over SABR (picture and sound in one conversation near the live edge) and serves it as its own live HLS playlist (fMP4), so every player plays it unchanged. `HT_SABR_LIVE=first` tries it before the usual HLS

### Fixed
- The web app starts on older TV browsers (Chromium 85, 2022 Samsung TVs): no top-level `await`, small fallbacks for `Array.prototype.at` and `Object.hasOwn`, `inset` written out (#106)
- Speed keys work on any keyboard layout: Shift + the comma and period keys by their position, and `<` / `>` typed with AltGr (#107)
- A large Google Takeout watch history imports: the browser sends only the entries that name a video, the newest 20,000 (#110)

## v1.7.1 — 2026-11-21

### Added
- **Polish interface** (Polski): every string translated (`web/y/lang/pl.js`), and trending and search default to Poland
- `HT_SABR=only`: SABR for every video except live streams and age-restricted ones. With it, only the next recommended video is prefetched instead of four, since each one is a watch page fetched
- Translated captions show as they are translated: the original lines first, swapped for the translation as it lands (`?part=1`, `X-Sub-Done`)

### Changed
- SABR comes before the TV client when the usual clients refuse a video: it opens in 2-3 s, the TV client's links wait behind its start ad
- The TV client's links are handed over as soon as YouTube opens them (asked for one byte every half second) instead of after the whole ad wait: about 4 s instead of up to 8
- Captions are translated six chunks at a time, and once per video when several ask at once: a long video in about 10 s instead of a minute and a half

### Fixed
- WARP: when a reconnect keeps the same address, a new registration gets a new one; Google's "sorry" check on the watch page (which SABR reads) now counts as blocked too, and requests made while the address changes wait for it instead of failing
- A deleted or closed channel in the subscriptions is asked again in a day, not every 15 minutes

## v1.7.0 — 2026-11-20

### Added
- **SABR**: videos YouTube now plays only in its own web player (no stream address for any other client) play again. The server speaks SABR itself with its own proof-of-origin token (no account, no cookies) and serves each format as an ordinary file with byte ranges, so the web player, the apps and TVs need nothing new; seeking far ahead starts there instead of waiting for everything before it. Captions of those videos come through it too

### Fixed
- Videos made for kids: YouTube Kids' client is asked first, so they play the first time
- Web: kept answers expire and stay under 200, and a thumbnail's hover preview starts once, so a long session no longer grows the page's memory

## v1.6.5 — 2026-11-19

### Added
- **Apps sign in through the browser** (single sign-on with Authentik and others, or just to type no password on a TV): the app shows a code and opens `/api/p/auth/app`; whoever is signed in there presses Allow and the app gets a session of its own (sent as `Authorization: Bearer`), which "Sign out everywhere" ends like any other. Needs `TUBEHAUS_AUTH=accounts`; the health answer says `app_sign_in` ([#95](https://github.com/biolend83/tubehaus/discussions/95))
- Video lengths on the subscription feed's thumbnails, also for channels whose RSS feed is down ([#95](https://github.com/biolend83/tubehaus/discussions/95))

### Fixed
- Calm mode leaves no empty column next to a video that has no playlist or related videos ([#95](https://github.com/biolend83/tubehaus/discussions/95))

### Security
- The sign-in cookie header is built from fixed parts only (code scanning)

## v1.6.4 — 2026-11-18

### Fixed
- The Android, Windows and iPad apps can sign in to a server with accounts (`TUBEHAUS_AUTH=accounts`, the app stores' default): the server now takes the account's name and password from the app, with the same wrong-password limit as the sign-in page ([#92](https://github.com/biolend83/tubehaus/issues/92))
- Signing in on a server opened over plain http (`http://<server>:8080`, as the app stores set it up) no longer just reloads the page: the sign-in cookie is marked Secure only over https

### Added
- **Vietnamese interface** (Tiếng Việt): every string translated (`web/y/lang/vi.js`), and trending and search default to Vietnam

### Changed
- Lyrics: the line being sung fills from left to right as it is sung, and stays in the middle of the lyrics; the timing bar is gone
- Music search: the songs fill the top of the page (no separate top result)
- Music search puts the songs as they are on their albums first (the plain recording, not the music video) and leaves out music videos and lyric uploads of those songs; live versions and covers come last. YouTube Music's own Songs search needs Premium in some countries, so the songs come from the matching albums by the searched artist. A song's name alone finds it too ("i am" finds IVE's I AM), with the artist matched word by word

## v1.6.3 — 2026-11-17

### Faster
- A video starts on a quick answer (the streams) and fills in the title, description and related videos when they come: playback starts in about a seventh of the time
- Search, comments, channels, playlists and trending are kept for a while and refreshed in the background; the first search results and the video under the pointer are fetched early
- Streams reuse kept-open connections to YouTube's video servers instead of a new tunnel and TLS handshake for every range

### Fixed
- Ended live recordings play on the web (#86)
- The engine check uses the workflow's token, so it no longer runs into GitHub's limit (#89)

### Security
- The shared password login (`TUBEHAUS_AUTH=basic` behind Caddy) allows 10 wrong passwords in 10 minutes, then answers 429
- Redirects from YouTube are followed only to Google's own servers

## v1.6.2 — 2026-11-16

### Added
- **Single sign-on with OpenID Connect** (#81): with `TUBEHAUS_AUTH=accounts`, set `TUBEHAUS_OIDC_ISSUER`, `TUBEHAUS_OIDC_CLIENT_ID` and `TUBEHAUS_OIDC_CLIENT_SECRET` and the sign-in page gets a "Continue with …" button for your provider (Authentik, Authelia, Keycloak, Pocket ID, ...). The redirect URI is `<TUBEHAUS_URL>/api/p/auth/oidc/callback`. A first sign-in makes that person's account, tied to the provider's `sub` and never to a password account of the same name. `TUBEHAUS_OIDC_ONLY=1` turns passwords off; `TUBEHAUS_OIDC_NAME` names the button
- **Light and dark theme when following the system** (#78): Settings → Theme → "When it's light" / "When it's dark" pick the light or light glass theme, and the dark or glass theme

### Security
- Watch history files from Takeout are read without a regular expression that took quadratic time on a crafted file
- The TV apps' start page opens only http and https addresses

## v1.6.1 — 2026-11-15

### Fixed
- **Videos made for kids and some labels' music videos** ("This video is not available", #76): the server now asks for these through YouTube's TV client and opens their locked stream links with yt-dlp's EJS solver (bundled in `server/ejs`, run by deno or node). They take a few seconds longer to start, as YouTube holds the links back behind the start ad it placed

### Changed
- **Settings and the "You" page** are grouped lists: each row a rounded piece of its own, a small gap between them instead of a line
- **The player on phones and tablets:** a lighter dim with darker edges, previous and next as plain icons beside a round play button that squeezes under the finger, the time in a small pill, and a seek bar that eases thicker. **Swipe sideways over the video to seek** (the whole width is a minute and a half); where it lands shows in the middle

## v1.6.0 — 2026-11-14

TubeHaus' server now talks to YouTube itself. Invidious, invidious-companion and PostgreSQL are no longer part of it: three fewer containers to run and keep up to date, and an install that is just the TubeHaus server, Caddy and (for live streams) the PO token provider.

It is also quicker. Side by side with Invidious on the same server, through the same WARP address (first visits, medians): opening a video 0.60 s (Invidious 1.29 s), a channel 0.27 s (0.66 s), its videos tab 0.21 s (0.61 s), comments 0.19 s (0.16 s), a search 0.63 s (0.56 s), and video streams about 10% faster.

### Changed
- **A built-in YouTube engine** in the server, in place of Invidious and its companion. It asks YouTube the way the TubeHaus apps do (lists from the web client, streams from the visionOS client, the exact upload time from the web player) and answers in Invidious' API format, so the web app, the apps' server mode and other tools that speak that API keep working. Video streams, captions and pictures come through the server as before
- **Updating:** after `git pull`, `docker compose up -d --remove-orphans` stops the old Invidious, companion and PostgreSQL containers; their volumes and the `COMPANION_KEY`, `INVIDIOUS_HMAC_KEY`, `POSTGRES_PASSWORD`, `TUBEHAUS_DOMAIN`, `TUBEHAUS_HTTPS` and `TUBEHAUS_EXTERNAL_PORT` settings can go (see [Updating](README.md#updating-and-backups)). The store packages (Umbrel, CasaOS, Unraid) are two containers now
- New settings: `HT_REGION` (the default region of searches and trending) and `HT_HL` (YouTube's language for its texts)
- `--doctor` checks a search, a video lookup and a few bytes of its stream instead of Invidious
- Requests to YouTube reuse open connections and come gzip'd (about a tenth of the bytes); the first page of comments is one request instead of two
- `?local=true` on `/api/v1/videos` works as in Invidious (the stream addresses point at this server), for other Invidious clients

### Fixed
- **The player's controls stayed up** for good after clicking one of its buttons (fullscreen, for one); they hide again after a few seconds, and only keyboard or TV remote focus keeps them up

### Removed
- "Import subscriptions from your Invidious account" on the subscriptions page (there is no Invidious account any more; Invidious export files still import)

## v1.5.1 — 2026-11-13

### Added
- **Importing from FreeTube and Google Takeout**: FreeTube's playlists and history files (.db) and Takeout's watch-history.html and playlist CSVs (one per playlist; Liked videos and Watch later go to your likes and Watch later) now import, and you can pick several files at once
- **Samsung (Tizen) and LG (webOS) TV apps** (experimental, [`tv-apps/`](tv-apps/)): they remember your server's address and open it; the TV mode now handles these TVs' Back and play / pause / fast-forward / rewind keys, and Back on the first screen closes the app

### Fixed
- **Shorts on Home showing grey placeholders**: when YouTube has no tall thumbnail for a Short it sends an empty image instead of an error; that now falls back to the normal thumbnail too
- **The "what's new" card on Home** introduced 1.0 in 1.5.0; it now shows 1.5 (new design, watch together, video at a glance), also for people who closed the old one

## v1.5.0 — 2026-11-12

TubeHaus 1.5: a new look, watch together, and the gist of a video before you watch it. Captions keep working when the caption service is rate-limited, and TubeHaus is ready for the self-hosting app stores. The apps go to 1.5.0 too (the same look, a new Music home, nearby devices, kids mode; see their own release).

### Added
- **The TubeHaus 1.5 design** (Settings → Design, the new default; Glass themes keep the classic one): calmer colours, and a Home that greets you and puts **Continue watching** (videos you stopped part-way) at the top. "Classic" brings back the old look
- **Watch together** (the people button on the watch page): start a room and share its link or code. Everyone in the room stays on the same moment (play, pause, seek and the next video follow the room), with a chat and reactions that float over the video. Not on public instances
- **Video at a glance** (Settings → "Video at a glance", on by default): under a video, the words it keeps coming back to, its key moments and a search for anything said in it, made in your browser from the captions. Videos without chapters get chapters on the seek bar
- **Store images:** `ghcr.io/biolend83/tubehaus-web` (the web app with its router) next to `ghcr.io/biolend83/tubehaus`, both for amd64 and arm64, and [`deploy/docker-compose.home.yml`](deploy/docker-compose.home.yml), a stack for a home server with one port and no extra permissions. `HT_WARP=0` runs the server without Cloudflare WARP (`HT_PROXY` for your own proxy). Packages for Umbrel, CasaOS and Unraid are in [`packaging/`](packaging/)

### Fixed
- **Captions when YouTube rate-limits the caption service** ("429"): the server fetches the caption file itself (directly, then through WARP with a fresh address) and keeps it for a week, for the player, the transcript and translated captions

## v1.0.6 — 2026-11-11

Titles in your language, switches to hide the Music tab and the logo, and room for a server's own additions (caption tracks, more live-caption engines). The apps go to 1.0.6 too (crash fixes, an AirPlay button that matches the others, AppImage and Flatpak; see their own release).

### Added
- **Titles in your language** (Settings → Look → Translate titles, off by default): video titles written in another script are shown in the interface language, on cards, the watch page and the mini player; the original stays in the tooltip. The titles go from your server to the translator the captions already use (Google) and the answers are kept on the server, so each title is asked once. Not on public instances. For a language in Latin letters, titles in other scripts (Korean, Japanese, Russian, ...) are translated; a title in another Latin-script language can't be told apart and stays as it is
- **Hide the Music tab** and **Hide the logo** in Settings → Look, for people who want less on the screen
- Live captions from more than one engine: `HT_LIVECC_ALT="name=/path/to/cli"` adds engines that take whisper-cli's arguments and print its lines, and the player lists one live-caption track per engine (`live_caption_engines` in `/api/p/health`, `?engine=` on `cc.json`)
- A server's own web add-on: if `web/y/local.js` exists, the web app loads it (it is in .gitignore, so updates leave it alone). It can add caption tracks to the player (`window.tubehaus.captionSources`), for example captions the server makes itself for videos without any

## v1.0.5 — 2026-11-11

Captions through the server are clean and complete again, and the installed web app gets back and forward buttons. The apps go to 1.0.5 today too (a video queue and new switches; see their own release).

### Fixed
- **Captions through the server** ([#53](https://github.com/biolend83/tubehaus/pull/53), by [Neatly9509](https://github.com/Neatly9509)): in the iPhone/iPad app playing through a server, automatic captions showed YouTube's word timings as text (`Now<00:03:09.217><c> is</c>`). Caption files now go through the server, which takes the timings out and shows each rolling line once; the web player gets the same clean captions
- **Lines after a pause were lost or a second late** in automatic captions (274 of 1091 lines on a one-hour video), and in translated captions too: a line holding only a space no longer ends the cue

### Added
- **Back and forward** at the top of the side menu when TubeHaus is installed as an app (where there is no browser bar); dimmed when there is nowhere to go

### Changed
- **Your own Caddy or nginx:** add the `/companion/api/v1/captions/` block from [`deploy/Caddyfile.example`](deploy/Caddyfile.example) or [`deploy/nginx.conf.example`](deploy/nginx.conf.example) to get the caption fix in the apps. Docker Compose setups get it with the usual `git pull` and `docker compose up -d`
- The daily engine check takes a new Cloudflare WARP address and runs again before it reports "Sign in to confirm you're not a bot", which is about the address, not the engine

## v1.0.4 — 2026-11-10

A library for each person in the household, password change, two glass themes and a prefetch setting, from the forks. The apps stay at 1.0.3 (nothing in them changed).

From Vildor Pierre's fork ([micronlogivdev/tubehaus](https://github.com/micronlogivdev/tubehaus)), written into this code:

### Added
- **A library for each person:** with `TUBEHAUS_AUTH=accounts` (or `HT_ACCOUNTS=1` on a server that isn't public), everyone signs up with a name and password and gets their own subscriptions, history, playlists, resume points and Shorts recommendations, and sees only their own TVs to cast to. The first account keeps the library that was there before. `TUBEHAUS_MAX_ACCOUNTS` closes sign-ups once the household has its accounts. The server itself turns away library calls from anyone not signed in
- **Change password** in Settings (with accounts): every other device is signed out
- **Glass themes:** "Glass" and "Light glass" in Settings → Theme, frosted panels over a soft blurred backdrop. Not on TVs; lighter for people who asked their system for less transparency or motion
- `HT_VID_PREFETCH` (`TUBEHAUS_PREFETCH`): how many of the videos you're likely to click next are looked up ahead (4, as before; 0 sends YouTube only what you ask for)

### Changed
- The theme choice in Settings wraps under its title when it doesn't fit on one line

### Security
- Account folders are normalised and checked to stay inside `STATE/users`, and a new session after a password change is made apart from the passwords (GitHub code scanning alerts on the unreleased per-person libraries; none was reachable)

## v1.0.3 — 2026-11-09

Security fixes for personal servers, a guide to opening TubeHaus only to your household, and a daily check of the apps' YouTube engine. The apps 1.0.3 work with screen readers.

### Security
- Other web sites can no longer read or change a personal server's library: requests for the library, downloads, casting and sign-in that a browser marks as coming from another site are refused, and those parts no longer give other sites CORS permission. Streams, captions and thumbnails stay open to every origin
- `X-Forwarded-For` is only believed from a proxy on this machine or a private network, and read from the end, so a visitor can't get around the rate and sign-in limits by writing another address in it (`HT_PUBLIC_PROXIES` for public-address proxies in front)
- Request bodies over `HT_MAX_BODY_MB` (64 MB) are refused before they're read; a negative `Content-Length` no longer holds a connection open
- A flood of made-up user names or addresses can no longer reset the sign-in and rate counts of everyone else
- Player beacons can't write extra lines into the server log

### Added
- [Opening TubeHaus to your household](README.md#opening-tubehaus-to-your-household): home network only, Tailscale or WireGuard, or the internet with a login
- [Security](README.md#security) now says what the server protects against and what it doesn't
- A daily engine check runs every call of the apps' YouTube engine against live YouTube and opens an issue when one breaks

## v1.0.2 — 2026-11-08

Choose the audio track and captions when you save a video, transcripts in any language and as files, and more search filters. The apps 1.0.2 have the same.

### Added
- Save offline: choose the audio track (original, a dubbed language or audio description) for the video or for the sound alone, and put a caption track into the saved video as a subtitle stream (MP4 or WebM, language tagged). If the captions can't be fetched, the video is saved without them and you're told

From Vildor Pierre's fork ([micronlogivdev/tubehaus](https://github.com/micronlogivdev/tubehaus)), written into this code:

### Added
- Transcript: pick any caption language in the panel, and download the transcript as text, text with timestamps, SRT or WebVTT. Automatic captions no longer repeat each line
- Search filters: "Fewest views" and "Oldest first", and a view count range (minimum, maximum). They sort and filter the results loaded so far, with a button to load more; the filter panel stays open after a pick

### Fixed
- The web player's video is made in the page itself: one made in a template could play sound with a black picture on Apple WebKit
- Shorts cards without a vertical thumbnail are zoomed past the 4:3 thumbnail's black bars

## v1.0.1 — 2026-11-08

Every quality up to 8K in the web player, audio tracks with the original first, a buffer slider, and your instance's own name.

### Added
- `GET /api/p/dash/<id>.mpd`: the server's own DASH list of qualities for the web player, with VP9 (WebM) as well as H.264 and AV1, and 8K (YouTube often has it only in HDR, which is kept where there is no SDR copy)
- Settings → Preferred quality: 8K (4320p)
- Settings → Buffer ahead: a slider from Auto to 5 minutes. The player buffers that far ahead, still within the browser's memory limit at high quality
- `HT_NAME` and `HT_LINKS` (`TUBEHAUS_NAME`, `TUBEHAUS_LINKS` in `.env`): your instance's own name in the page title and menu, and extra side-menu links (a home page, an app to download). Any of the names can be one per language, `{"ko": "홈튜브", "en": "HomeTube"}`, and visitors see theirs (else English)
- `GET /api/p/hls/<id>.m3u8?h=1080`: only the best quality up to that height
- Audio tracks (dubs and audio description) in the web player's menu, named in your language with the original marked; the language you pick is remembered for the next videos that have it. iPhone and iPad's own player lists them too

### Changed
- iPad plays with the device's own player too, like iPhone (Shaka on iPadOS Chrome showed a black picture), and on both the quality stays at the preferred one instead of the player stepping down on its own. The setting is now "Device's own player"
- The 홈튜브 TV app (user agent `HomeTubeTV`) is treated as a TV
- The web player uses that list: videos whose 1440p and 4K exist only as VP9 played at most 1080p, because the companion's list has only the MP4 formats. The companion's list is still used if the server's fails
- TVs play at the best quality by default too, instead of 720p (a cap in Settings or data saver still limits it)

### Fixed
- Videos with dubbed audio could play a dub (often YouTube's automatic English one) instead of the original: the companion doesn't say which language each audio is, so it is now read from the stream itself
- Transcript: `&amp;` and the like showed as written instead of `&`; cue text is now read by the browser's own HTML parser instead of a pattern (also what CodeQL asked for)

## v1.0.0 — 2026-11-07

The biggest update so far: a Music tab, a new look with motion throughout, and a much better phone layout.

### Added
- **Music** (`/feed/music`): a YouTube Music–style home (quick picks, listen again, liked songs, recently opened albums and artists, YouTube's music shelves), search with a top result, songs, albums and artists, album and artist pages, a player bar at the bottom and a full player with the queue, shuffle, repeat, radio ("similar songs" keep playing) and **synced lyrics** from [LRCLIB](https://lrclib.net) (tap a line to jump there). Songs play as audio only, keep playing while you browse, and show on the lock screen (Media Session). Liked songs and history stay in the browser
- `GET /api/p/yt/music/{search,album,artist,mix,lyrics,song,img}` on the server: YouTube Music's own answers through `YT_PROXY`, kept 6 hours; lyrics from LRCLIB (at most 3 lookups a song); `img` passes pictures only from YouTube's own picture hosts. Stateless, so open on public instances too
- **Motion**: pages rise in, cards arrive one after another, pictures fade in once loaded, menus and dialogs grow from where they open, buttons give under the finger, like and subscribe pop, loading placeholders shimmer. TVs get none of it, and neither does a device set to reduce motion
- Home: a "TubeHaus 1.0" card that says what's new, until it's closed
- Lyrics in time from the first second: a music video played in Music plays as the song's own recording (its album track on YouTube Music, the one the lyrics are timed for), as YouTube Music itself does. Live stages, covers, remixes and other versions stay as chosen. `GET /api/p/yt/music/song?v=…&title=…&artist=…&len=…` finds it (one album search, at most three albums opened); the browser remembers the answer
- Lyrics timing: nudge the lyrics half a second earlier or later, or tap the line being sung to line them up; kept per song in the browser. A music video longer than the song says so above the lyrics

### Changed
- New look: the Pretendard font (bundled, no outside requests), new icons, rounder cards and buttons
- Settings: grouped cards with a list of sections (a strip on phones), side-by-side choices for the theme, TV mode and caption size, new switches, and tiles for your data
- Phones: one video per row, like the YouTube app (two narrow columns left three-word titles), and the bottom menu shows again (a later style rule had hidden it)

### Fixed
- Channel pictures that never loaded (some newer picture addresses are refused by Invidious' `/ggpht/` relay): they now come straight from YouTube's picture host through the server, then from the channel, and only then fall back to an icon. The same for community post pictures and channel banners
- Commenters' pictures: newer Invidious sends one `authorThumbnail` address instead of the `authorThumbnails` list, so every comment showed the empty icon
- The watch page showed "- subscribers" and no channel picture for some channels (Invidious loses both for them); they now come from the channel
- "- Topic" (auto-generated artist) channels get their picture from YouTube Music, since Invidious can't open them
- Playlist results in search, playlist cards and the trending tabs no longer push the page sideways on phones; like and dislike counts are no longer cut off
- A failed request no longer leaves an "Uncaught (in promise)" error in the console
- An album or artist that doesn't exist says so instead of showing an empty page
- Synced lyrics: LRCLIB keeps copies of the same lyrics under wrong song lengths; the copies are now grouped and the length most of them agree on wins, so the right timing is picked
- Auto-generated captions showed word timings like `<00:01:01.809>` as text, in the player and in the transcript

## v0.7.19 — 2026-11-05

### Added
- Home: the Live, Music, News, Gaming, Sports, Learning and Fashion & beauty chips show YouTube's own topic pages, shelf by shelf in YouTube's order ("Trending", "This week's best", "Live now", ...), with charts and albums as playlists. A long shelf shows two rows and "N more". Learning and Fashion & beauty are new chips. Where YouTube has nothing for the region (News in some countries) or can't be reached, the chip falls back to the search it used before
- `GET /api/p/yt/topic?key=music|live|news|sports|learning|gaming|fashion&region=KR&hl=ko`: a topic page as titled shelves of Invidious-shaped videos and playlists, read from YouTube's browse API through `YT_PROXY` and kept 30 minutes. Open on public instances too (stateless)
- **DeArrow**: clickbait titles and thumbnails are replaced, as the cards appear, with the ones [DeArrow](https://dearrow.ajay.app)'s users chose (the original title stays as the tooltip). The browser asks with 4 characters of the video ID's hash, like SponsorBlock; the thumbnails come through the server (`GET /api/p/yt/dathumb?v=&t=`) so DeArrow doesn't see the viewer. On by default; Settings has a switch for titles and one for thumbnails
- **"Most replayed"**: the player draws YouTube's heat wave over the progress bar while the pointer is on it, and the tooltip says "Most replayed" at the peak. `GET /api/p/yt/heat?v=` reads it from YouTube's watch page answer through `YT_PROXY`, kept 6 hours. A switch in Settings
- SponsorBlock **highlights**: where people marked a video's highlight, the progress bar shows a pink mark and, in the first 20 seconds, the skip button offers "Jump to the highlight"

### Changed
- Every video card shows its channel's picture. Many YouTube lists come without one, and only subscriptions had it saved, so cards showed an empty circle; the browser now asks the server for that channel's picture (a few channels at a time, `/api/v1/channels/<id>?fields=authorThumbnails`) and keeps it
- Chips are flat with rounded corners, as on YouTube today; playlist cards no longer leave a gap where a channel picture would be
- README: app download links to 0.5.16

## v0.7.18 — 2026-11-02

### Added
- The server stack can also run with [Flisk](https://flisk.sh) (`flisk up`), as an option: the same six containers as `docker-compose.yml`, one `service.json` each under `services/tubehaus/`, reading the same `.env` (#40, #42, thanks @odykyi). docker compose stays the main way; see [Running with Flisk](README.md#running-tubehaus-with-flisk-optional)

### Changed
- README: the Flisk setup in *Quick start*, app download links to 0.5.13, a project page and launch badges

## v0.7.17 — 2026-11-01

### Added
- iPhone: videos play with Safari's own player, through the server's HLS (`/api/p/hls`), so they no longer start on a black picture, and Picture-in-Picture over other apps and AirPlay work (#41, thanks @Neatly9509). A video without HLS falls back to the usual player. Settings has a toggle (iPhone only, on by default). Other devices, iPad included, are unchanged

### Fixed
- iPhone home-screen app: the top bar, the side menu and the full-screen player clear the status bar (#41)

## v0.7.16 — 2026-10-30

### Added
- For the apps (0.5.8), which now play videos through the connected server: `GET /api/p/hls/<id>.m3u8` lists a video's MP4 streams as HLS (byte ranges from the file's index, segments through the companion), because Apple's player on the iPad/iPhone plays only HLS

### Fixed
- Captions in the web player, the apps and translated subtitles (`/api/p/sub`) came back empty: Invidious' own caption requests go to YouTube from the server's address. They now come from the companion, through WARP like the videos

## v0.7.15 — 2026-10-28

### Added
- For the apps' new server sync: a playlist made in an app keeps its ID on the server, and `POST /api/p/yt/pl/move` reorders a playlist

### Changed
- Wording: no more "ad-free" in the interface (the SponsorBlock settings are now called "SponsorBlock and dislikes", the home footer says "No tracking · on your own server") or in the README, and the WARP section describes what it does instead of "doesn't get blocked"
- README: a contact for rights holders in the disclaimer

## v0.7.14 — 2026-10-27

### Fixed
- Subscription feed: old videos showed up on top as "just now, 0 views" (#33, thanks @DarekRobert). One deleted channel answering 404 made the server think YouTube's RSS was down and fetch every channel from Invidious for an hour, and Invidious reports some videos as "0 seconds ago, 0 views". Now RSS counts as down only after 8 failures in a row, and such Invidious entries keep the date and views known before (or get no date, instead of "just now")

## v0.7.13 — 2026-10-27

### Added
- Settings: a Disclaimer section at the bottom, in all 13 languages. TubeHaus is independent and not affiliated with YouTube or Google, hosts no videos and comes with no warranty; downloaded videos are for your own viewing, and sharing or re-uploading them is your own responsibility

### Changed
- README: the disclaimer is at the top. The maintainer's public instance is closed and no longer listed

## v0.7.12 — 2026-10-26

### Fixed
- The player's volume slider was only a few pixels tall to click on. It now takes clicks and drags anywhere on a 32px-tall strip, with a bigger handle that grows under the pointer (#32, thanks @JamesMowery)

### Changed
- README: the server version and the apps compared side by side (what each installs, who talks to YouTube, where your library lives), and the app links point to 0.5.0, which adds Android TV / Google TV

## v0.7.11 — 2026-10-25

### Changed
- Spanish: clearer wording for Calm mode, rate limits, account privacy and user names (#31, thanks @Aaqibhafeezkhan)

### Fixed
- docker compose always published Caddy on ports 80 and 443, so `TUBEHAUS_SITE=:8080` didn't work and running behind your own nginx clashed with it. The host ports now come from `TUBEHAUS_HTTP_BIND` / `TUBEHAUS_HTTPS_BIND` in `.env` (default 80/443), and the README shows the LAN and own-proxy setups

### Added
- A usage page for public instances, `/y/admin.html`: people watching now, accounts, today's totals, visitors and plays per hour for the last 48 hours, sign-ups per day and a daily table. It refreshes every 5 seconds while open. It needs a key, `TUBEHAUS_ADMIN_TOKEN` in `.env`; without one the page is off. After 10 wrong keys in 10 minutes nothing is checked

## v0.7.10 — 2026-10-24

### Added
- Public instances keep anonymous usage counts per hour in `state/stats.json`: visitors, people who opened a video, videos played, people turned away when full, sign-ups and log-ins. Only numbers are stored, no addresses, accounts or videos. People are told apart within an hour by a keyed hash whose key lives only in memory. The last 60 days are kept. Private servers count nothing

## v0.7.9 — 2026-10-24

### Fixed
- A video whose upload time wasn't a plain number (on the page or in its related videos) stopped the watch page with "Invalid time value": the exact-date tooltip from v0.7.6 now skips times it can't read instead of failing

## v0.7.8 — 2026-10-24

### Fixed
- Pressing Enter right after typing a search left the suggestion list open over the results: a suggestion request that was still on its way reopened it. Late answers are now ignored once the search box is left

## v0.7.7 — 2026-10-24

### Changed
- TubeHaus has its own icon: a house with a play button, replacing the YouTube-like red play button, as the favicon, the app icon and the header logo (#30, thanks @Aaqibhafeezkhan)

## v0.7.6 — 2026-10-24

### Added
- Hovering a relative time ("3 days ago") shows the exact date and time (#27, thanks @bh-official)
- Settings → Playback → *Remember playback speed* keeps your speed between visits (#29, thanks @Aaqibhafeezkhan)
- An nginx reverse proxy example, `deploy/nginx.conf.example` (#28, thanks @Aaqibhafeezkhan)
- Tests for the exact upload time from RSS (#26, thanks @bh-official)

### Fixed
- When YouTube's RSS feeds stop answering (they return 404 from some addresses for hours at a time), the subscription feed now gets each channel's latest uploads from Invidious instead of coming up empty, and RSS is skipped for an hour

## v0.7.5 — 2026-10-24

### Fixed
- Under load the WARP relay for the companion (socat) could hit the container's process limit and exit, after which every video failed until a restart. It is now capped, restarted if it exits, and `init: true` reaps finished helper processes; the public compose allows 512 processes
- The watch page showed recent videos as posted at midnight UTC (e.g. "17 hours ago" for a video from 2 hours ago): YouTube only gives Invidious the upload date, so the exact time now comes from the channel's RSS feed (#20)

## v0.7.4 — 2026-10-23

### Changed
- English is the default language until one is chosen (it used to follow the browser); the first-visit picker
  preselects English

## v0.7.3 — 2026-10-23

### Changed
- The sign-up / sign-in page asks for the language first on a first visit (like the app), and has a language selector at the bottom; the choice carries over to the app

## v0.7.2 — 2026-10-23

### Fixed
- `Caddyfile.public`: the sign-up / sign-in page is never cached, so an update shows at once

## v0.7.1 — 2026-10-23

### Fixed
- The sign-up / sign-in page loaded its texts from the wrong path when served at /signup and /login

## v0.7.0 — 2026-10-23

### Added
- **Sign-up wall for public instances** (`HT_ACCOUNTS=1`): user name + password, no e-mail. PBKDF2-SHA256 (600k rounds)
  hashes, HMAC-signed HttpOnly/Secure session cookies, sign-ups limited to 3 per hour per network, log-ins to 10 per
  10 minutes per network and per user, a honeypot field, constant-work login. The reverse proxy asks
  `GET /api/p/auth/check`; sign-up/sign-in page `web/y/auth.html`, sign-out in Settings
- **`deploy/docker-compose.public.yml`**: the hardened public setup - Anubis proof-of-work bot check in front
  (`deploy/anubis-policy.yaml`), the sign-up wall, Invidious accounts/admin off, companion limited to the player's reads,
  load limits, CPU/memory/process caps, no access log
- Strings in 13 languages

## v0.6.1 — 2026-10-23

### Fixed
- docker compose: the TubeHaus container gets `NET_ADMIN` (inside its own network namespace only); without it WARP
  never finishes connecting and every YouTube request fails
- docker compose: invidious-companion gets `NETWORKING_FETCH_RETRY_INITIAL_DEBOUNCE` and
  `NETWORKING_FETCH_RETRY_DEBOUNCE_MULTIPLIER`; without them its PO-token job never succeeds

### Added
- A public instance to try TubeHaus without installing it: https://try.168-107-27-85.sslip.io

## v0.6.0 — 2026-10-23

### Added
- **Public instance mode** (`TUBEHAUS_PUBLIC=1` / `HT_PUBLIC_MODE=1`): each visitor's library lives in their own
  browser, the server stores nothing about visitors and only fetches feeds, parses imports and converts exports;
  send to TV and server downloads are off. A note in Settings reminds visitors to export backups
- **Load limits**: max viewers at once (`HT_MAX_VIEWERS`), max quality (`HT_MAX_HEIGHT`), requests per visitor per
  minute (`HT_RATE_PER_MIN`, 120 on public instances) and concurrent requests (`HT_MAX_CONNECTIONS`, 256)
- Many people opening the same uncached video, or the same channel feeds, at once cause a single YouTube request;
  idle connections are dropped after 30 s; public instances don't pre-load recommended videos
- Bengali interface, the 13th language (thanks @rahul05ranjan, #16)

### Changed
- Hindi: a native speaker's review of strings that read unnaturally (thanks @rahul05ranjan, #17)

## v0.5.0 — 2026-10-23

### Added
- **Calm mode** (Settings → Playback): the home screen shows only new videos from your subscriptions; Shorts,
  trending, the explore menu and recommended videos are hidden everywhere; nothing plays after a video ends (playlists
  still continue); comments stay folded behind a button. Shorts links open as regular videos
- README: a Thanks section for everyone who helped

## v0.4.0 — 2026-10-23

### Added
- **Import from file** (Settings → My data, and the subscriptions page): Google Takeout subscriptions CSV and
  `watch-history.json`, Invidious export, NewPipe, FreeTube, OPML, and TubeHaus backups. Channel names and pictures,
  and the titles of videos that come as bare IDs, are filled in afterwards. Importing the same file twice adds nothing (#15)
- **Export**: a full TubeHaus backup (re-importable), Invidious format, Takeout-style CSV, or OPML (#14)
- `GET /api/p/yt/export?format=tubehaus|invidious|csv|opml`, `POST /api/p/yt/import`

## v0.3.0 — 2026-10-22

### Added
- **Shorts recommendations learned on your own server.** Watch time, loops, likes, dislikes and swipes move a score
  per channel and per topic; the next Shorts come from subscriptions, liked channels, liked topics and popular Shorts,
  with every fourth slot for something new and at most two per channel. Stored in `shorts.json` next to the library;
  reset under History. New endpoints: `GET /api/p/yt/shorts/next`, `POST /api/p/yt/shorts/sig`, `POST /api/p/yt/shorts/reset`

### Fixed
- Trending (gaming) and the popular Shorts lists sent the literal text `${REGION}` instead of your region

## v0.2.1 — 2026-10-22

### Added
- Turkish interface (thanks @SakarPaisen, #8)
- Privacy headers in the Caddy configs (no referrer to other sites, no FLoC/Topics, no framing) and a robots.txt that keeps search engines out
- CI starts the server and checks it answers; the image workflow smoke-tests the published image
- Pull requests are labeled automatically by the files they touch; CodeRabbit review settings

## v0.2.0 — 2026-10-22

### Added
- `--doctor` self-check: `docker compose exec tubehaus python3 /app/server/tubehaus_server.py --doctor` tests WARP,
  YouTube, Invidious, a real video lookup and the optional tools
- `GET /api/p/health` and a Docker healthcheck for the TubeHaus container
- Optional built-in login for the docker compose setup (`TUBEHAUS_AUTH=basic`)
- [Troubleshooting](README.md#troubleshooting) and [Updating and backups](README.md#updating-and-backups) guides
- Server unit tests and a translation completeness check, both run in CI
- **Prebuilt images** for amd64 and arm64 (`ghcr.io/biolend83/tubehaus`): `docker compose pull` instead of compiling whisper.cpp on your server
- CodeQL code scanning

### Changed
- docker compose uses the prebuilt image (`--build` still builds from the checkout)
- Server log lines are tagged `[tag]` instead of `ha[tag]`

### Fixed
- The library file is always read and written as UTF-8, whatever the system locale
- Subtitle cache paths are validated inside the cache function too (CodeQL)
- Caption text is cleaned with DOMParser instead of innerHTML

## v0.1.0 — 2026-10-22

First public release.

- YouTube-identical web app (home, search, channels, playlists, subscriptions, history, library, trending)
- Cloudflare WARP egress with automatic re-connect when YouTube flags the address
- Live streams with live captions (whisper.cpp)
- One library shared by every device, send to TV, TV mode
- Full-quality offline downloads
- 11 languages
- docker compose setup for x86-64 and ARM64
