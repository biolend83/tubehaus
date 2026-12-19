## How it works

This is the long version: what YouTube does to players that aren't its own, and what TubeHaus does about it, from the first request to the last byte on screen. It's written for the curious. You don't need any of it to use TubeHaus, but if you've ever wondered why third-party YouTube apps break every few months, and why this one keeps going, this is the answer.

**The short version:** TubeHaus asks YouTube the way YouTube's own apps do. When one way is refused it moves down a chain of others, and at the end of the chain it speaks **SABR**, the protocol youtube.com itself streams with, using a BotGuard token it makes itself, without an account. On the server, an address YouTube has flagged is swapped for a new one automatically, and every day an automatic check runs the whole engine against live YouTube.

<details open>
<summary><b>Contents</b></summary>

1. [YouTube is an app API, not a website](#1-youtube-is-an-app-api-not-a-website)
2. [InnerTube, and why the client matters](#2-innertube-and-why-the-client-matters)
3. [Visitor identities and walls](#3-visitor-identities-and-walls)
4. [The fallback chain](#4-the-fallback-chain)
5. [Videos made for kids](#5-videos-made-for-kids)
6. [Locked links: signatures and the n parameter](#6-locked-links-signatures-and-the-n-parameter)
7. [The ad that holds the links back](#7-the-ad-that-holds-the-links-back)
8. [SABR: youtube.com's own streaming protocol](#8-sabr-youtubecoms-own-streaming-protocol)
9. [UMP: reading the answer](#9-ump-reading-the-answer)
10. [PO tokens and BotGuard, without an account](#10-po-tokens-and-botguard-without-an-account)
11. [Turning SABR back into a file](#11-turning-sabr-back-into-a-file)
12. [SABR in the apps: a hidden browser page](#12-sabr-in-the-apps-a-hidden-browser-page)
13. [WARP: an address YouTube will talk to](#13-warp-an-address-youtube-will-talk-to)
14. [Making it fast](#14-making-it-fast)
15. [Captions: translated in seconds, written live](#15-captions-translated-in-seconds-written-live)
16. [Live streams](#16-live-streams)
17. [The players, and why nothing is transcoded](#17-the-players-and-why-nothing-is-transcoded)
18. [One file from two streams, without ffmpeg](#18-one-file-from-two-streams-without-ffmpeg)
19. [Casting without Google's SDK](#19-casting-without-googles-sdk)
20. [Recommendations without a cloud](#20-recommendations-without-a-cloud)
21. [Knowing when it breaks](#21-knowing-when-it-breaks)
22. [What doesn't work, honestly](#22-what-doesnt-work-honestly)

</details>

### 1. YouTube is an app API, not a website

Open a video on youtube.com and look at what arrives. The page itself has no video in it. It has a large JavaScript player (`base.js`, a few megabytes, renamed with every release), and that player asks a private API for a **player response**: one JSON document that describes the video.

A player response has a handful of parts that matter:

| Part | What's in it |
|---|---|
| `playabilityStatus` | `OK`, or why not: `UNPLAYABLE`, `LOGIN_REQUIRED` ("sign in to confirm you're not a bot", or an age check), `ERROR` ("this video is not available") |
| `streamingData.adaptiveFormats` | every format of the video: picture in each resolution and codec (H.264, VP9, AV1) and sound in each bitrate and language (AAC, Opus), each with its size, bitrate, and either a `url` or a locked `signatureCipher` |
| `streamingData.hlsManifestUrl` | for live streams (and for Apple clients), an HLS playlist instead |
| `streamingData.serverAbrStreamingUrl` | the SABR address (section 8) |
| `captions` | the caption tracks and the languages YouTube can machine-translate into |
| `videoDetails`, `microformat` | title, channel, length, keywords, upload date |
| `storyboards` | the sprite sheets for seek previews |
| `adPlacements` | where ads go, which matters more than you'd think (section 7) |

Every official YouTube app (the Android app, the iOS app, the smart-TV app, YouTube Kids, the VR apps) asks the **same** API for the same document, and each says who it is. YouTube answers each one differently: different formats, different restrictions, different protections. That's the whole game. A third-party player is only as good as the answers it can get, and YouTube changes which clients get which answers, without notice, every few weeks.

TubeHaus never scrapes video addresses out of HTML, never uses a Google account and never runs YouTube's player. It asks the API the way the official apps do, and it has several ways to ask.

### 2. InnerTube, and why the client matters

The private API is called **InnerTube**. A request is a plain HTTPS POST to `https://www.youtube.com/youtubei/v1/<endpoint>` (`player`, `next`, `browse`, `search`, …) with a JSON body. The part that matters is `context.client`:

```json
{
  "context": {
    "client": {
      "clientName": "VISIONOS",
      "clientVersion": "0.1",
      "deviceMake": "Apple",
      "deviceModel": "RealityDevice14,1",
      "osName": "visionOS",
      "osVersion": "26.0",
      "hl": "en",
      "gl": "US",
      "visitorData": "Cgt..."
    }
  },
  "videoId": "dQw4w9WgXcQ",
  "contentCheckOk": true,
  "racyCheckOk": true
}
```

Headers back it up: `X-YouTube-Client-Name` (a number per client), `X-YouTube-Client-Version`, a matching `User-Agent`, `Origin: https://www.youtube.com`. YouTube checks that they agree with each other, so a client that claims to be a TV with a phone's user agent gets a worse answer.

Here's what each client gets as of November 2026. I tried every client name and version I could find (from the official apps, yt-dlp and YouTube.js) against live YouTube, from a cloud address and from a home address. Most were dead or half-working:

| Client | Lists (search, channels, comments) | Streams | Catch |
|---|---|---|---|
| `WEB` | ✅ the best | only through SABR | needs a PO token (section 10) |
| `VISIONOS` (Apple Vision Pro) | – | ✅ **plain addresses** | refuses videos made for kids and some label videos |
| `ANDROID_VR` (Meta Quest) | – | ✅ plain addresses | same refusals as visionOS |
| `ANDROID_KIDS` | – | ✅ videos *made for kids* | only those |
| `TVHTML5` (a Samsung smart TV) | – | ✅ almost everything | locked addresses (section 6) and an ad wait (section 7) |
| `ANDROID`, `IOS`, `MWEB`, … | – | ❌ or ⚠️ | want a PO token, or stop after a minute |

So TubeHaus uses `WEB` for everything that isn't a stream (search, channels, playlists, comments, the home feed's shelves, trending), and **VISIONOS** as its first choice for streams. VISIONOS is the fastest way from a video ID to a playable address: one request, about 0.2 s, no tokens, no puzzles.

The exact versions, device names and user agents live in one table (`clients.json` in the apps, `ENG_*` constants in the server), because when YouTube moves, it's usually a version number that has to move with it.

### 3. Visitor identities and walls

Every request carries a **visitor ID** (`visitorData`), the API's version of an anonymous browser cookie. YouTube hands one out on the first request and expects to see it again. It's how YouTube tells a returning viewer from a bot hammering it with fresh requests.

When YouTube doesn't like what it sees, the answer is `LOGIN_REQUIRED` with *"Sign in to confirm you're not a bot"*. That's a **wall**, and it can be on one of two things:

- **the visitor ID.** It got too many requests, or it was born in a suspicious place. A fresh one usually gets through. TubeHaus takes a new visitor ID (`eng_reroll` on the server, `InnerTube.reroll()` in the apps) and asks again.
- **the address.** Every visitor ID from that IP gets the wall. Only a new address helps. On the server that's WARP's job (section 13). On a phone it's usually not a problem, because home and mobile addresses are rarely walled.

TubeHaus tells the two apart by trying the cheap fix first: if a new visitor ID still gets the wall, the address is walled.

### 4. The fallback chain

No single client plays everything, so a video goes down a chain until one way works:

```
 VISIONOS ──► ANDROID_VR ──► (all walled? new visitor ID, again) ──► ANDROID_KIDS ──► SABR ──► TVHTML5
  ~0.2 s        ~0.2 s                                                 ~1 s          2-3 s     3-8 s
```

Each step reads the refusal before moving on:

| Refusal | What it means | What happens |
|---|---|---|
| `ERROR`, "This video is not available" | this client isn't allowed this video (kids, some labels) | next client, at once |
| `LOGIN_REQUIRED`, "not a bot" | a wall | new visitor ID; on the server, a new address if that fails |
| `LOGIN_REQUIRED`, age check | needs a signed-in adult | stop: no client here can pass it |
| `UNPLAYABLE`, private / removed / members only | the video itself | stop and show YouTube's reason |
| network error | the device is offline | stop, nothing to retry |

Live streams take a separate path: they normally come as an HLS playlist, and when that's refused the server plays them over SABR too (section 16).

The order is a trade-off between speed and reach. VISIONOS is instant but refuses more. SABR plays almost anything but costs a page load and a token, about 2-3 s. The TV client plays nearly everything but waits behind an ad. So the cheap ways go first.

**You can change the order.** On the server, `HT_SABR`:

| `HT_SABR` | What plays a video | Opens in |
|---|---|---|
| `1` (default) | visionOS client; Kids, then SABR, then the TV client when it's refused | ~0.7 s, SABR ~3 s |
| `first` | SABR, then the others | ~3 s |
| `only` | SABR for everything except live streams and age-restricted videos | ~3 s |
| `0` | never SABR | – |

**In the apps**, the player's settings have **Playback method**. Leave it on *Auto* for the chain above, or pin one way (visionOS, Android VR, YouTube Kids, SABR, TV). A pinned way is asked directly with nothing else tried, so a video it can't play says so instead of quietly falling back. The pick sticks for the next videos, which helps on a network where one way is always blocked.

### 5. Videos made for kids

Since 2020, videos marked *made for kids* (nursery rhymes, BabyBus, CoComelon, a lot of toy channels) are treated differently. Comments are off, personalised ads are off, and for many clients the video is simply *"not available"*. YouTube wants them watched in YouTube Kids.

So TubeHaus asks as YouTube Kids: `ANDROID_KIDS`, with the Kids app's version and user agent. For most kids' videos that's all it takes, about a second after the first refusal.

Some still come back refused, often music-label kids' content. For those the chain goes on to SABR and then the TV client, which plays nearly everything. The desktop app even starts its SABR browser (section 12) *while* YouTube Kids is being asked, so it's warm if Kids says no. That cut a kids' video from 12.8 s to 5.8 s on the first try and 1.6 s on the next.

### 6. Locked links: signatures and the n parameter

The TV client's formats don't come with a `url`. They come with a `signatureCipher`:

```
s=AOq0QJ8wRgIhAP...&sp=sig&url=https://rr3---sn-....googlevideo.com/videoplayback?...
```

The `s` value is a **scrambled signature**. YouTube's player unscrambles it with a function hidden in `base.js` (a few reverses, swaps and slices, different in every player version) and appends the result as `sig=`. Separately, every googlevideo address carries an `n` parameter, which must be put through *another* hidden function, a much bigger one. If you skip `n`, YouTube doesn't refuse you outright. It throttles the download to a crawl, so a 1080p video can't keep up with playback.

For years, third-party players found these functions with regular expressions over `base.js`. That no longer works: current players build the functions in ways no regex can follow. TubeHaus uses the **EJS solver from yt-dlp** (Unlicense) instead. It parses the player script into a syntax tree, finds both functions by structure rather than by name, and runs them in a JavaScript engine:

| Where | How the solver runs |
|---|---|
| Server | `server/ejs/solve.js` under deno (or node). The preprocessed player is cached on disk by version, so a new `base.js` is parsed once, not per video |
| Android | the same solver in a hidden WebView (`WebSolver.kt`), fed the player script once per version |
| iPad / iPhone | embedded in the engine script and run in JavaScriptCore |
| Desktop | through the SABR browser page when needed |

One more detail: the TV request must say which player version it'll unscramble with. That's the player's **signature timestamp** (`sts`, a number inside `base.js`), sent as `playbackContext.contentPlaybackContext.signatureTimestamp`. YouTube then scrambles the links for that version. Get it wrong and every signature comes out as garbage.

### 7. The ad that holds the links back

Unscrambled TV links still don't play at first. The TV client's player response includes `adPlacements`, usually a start ad with a `skipOffsetMilliseconds`. Until roughly **80% of that offset** has passed since the answer, googlevideo returns **403 Forbidden** for the video's links. A real TV would be showing the ad meanwhile. YouTube simply doesn't serve the video until the ad would have been watched.

TubeHaus doesn't play the ad, and the first version simply waited out the offset, up to 8 s, before handing the links to the player. Then I noticed the links often open well before that. So now:

```
answer arrives (t = 0)
every 0.5 s: GET <video link>&range=0-0   and   GET <audio link>&range=0-0
  both 200/206? → hand the links to the player now
  deadline (0.8 × skip offset, max 8 s) reached? → hand them over anyway
```

That's about **3.9 s on average** instead of up to 8. Picture and sound are both probed, because one opening doesn't always mean the other has.

And if the player still gets a 403 later, say a phone that moved from Wi-Fi to mobile data and whose links were tied to the old address, the Android app asks for fresh links **once per video every few minutes**, then shows the error. In 1.7.0 it asked every time, which looked like a video stuck flicking between play and stop ([#101](https://github.com/biolend83/tubehaus/issues/101)).

### 8. SABR: youtube.com's own streaming protocol

Everything above is a **side door**: an app YouTube allows for some purpose (VR headsets, kids, TVs), which a third-party player borrows. YouTube closes side doors one at a time, and every closure breaks some apps for a few weeks. But there's a front door it can't close without breaking its own website: **SABR**, *Server-side Adaptive Bit Rate*, the protocol youtube.com now uses to stream almost every video.

Classic streaming (DASH, HLS, and YouTube's own older way) gives the player one address per format, and the player fetches byte ranges or segments and decides the quality itself. SABR turns that around. The player gets **one** address, `serverAbrStreamingUrl`, and holds a conversation with it. Each request is a POST with a protobuf body, `VideoPlaybackAbrRequest`. Simplified, it says:

```
client_abr_state {
  player_time_ms: 83400                  # "I'm at 1:23.4"
  bandwidth_estimate: 25000000           # "my link does about 25 Mbit/s"
  enabled_track_types: VIDEO_AND_AUDIO
  sticky_resolution: 1080
}
selected_format_ids: [ itag 299 (1080p60 H.264), itag 251 (Opus) ]
buffered_ranges: [ itag 299: 0-42 s, itag 251: 0-45 s ]
playback_cookie: <what the server sent last time>
streamer_context {
  client { WEB, 2.2026xxxx }
  po_token: <proof of origin>            # section 10
}
```

The server answers with whatever it decides the player needs next: media pieces in the chosen formats, possibly a different server to continue on, possibly an instruction to wait. In other words, **the quality decision moves to YouTube's side**, and YouTube sees exactly where the player is, which is what makes SABR hard to fake: a "player" that downloads a whole video in three seconds without ever advancing its clock looks nothing like a person watching.

TubeHaus implements the player half of that conversation. It keeps the state a real player would (player time advancing as it plays, buffered ranges per format, the selected formats, the `playbackCookie` YouTube sends back each time), follows redirects, honours back-off requests, and asks for more only when the buffer runs low. The protobuf messages and the UMP reader come from [googlevideo](https://github.com/LuanRT/googlevideo) (MIT), which reverse-engineered them; the parts that turn the conversation into a seekable file (section 11) are TubeHaus' own.

The player response for SABR comes from the **watch page** (`ytInitialPlayerResponse` in `https://www.youtube.com/watch?v=…`), not from an InnerTube `player` call, because the WEB client's answer only works when it matches the current web player version exactly. A stale version gives "the page needs to be reloaded" a minute in. The `serverAbrStreamingUrl` also has an `n` parameter, unscrambled with the same EJS solver as the TV links.

### 9. UMP: reading the answer

The answer to each SABR request isn't JSON or protobuf. It's **UMP**, *Universal Media Protocol*, a framing format: a stream of parts, each a **type** number, a varint **size**, and that many bytes of payload, back to back:

```
[MEDIA_HEADER][size][protobuf: header_id=3, itag=299, start_ms=42000, duration_ms=5000,
                              start_range=8_400_000, content_length=1_250_000, ...]
[MEDIA][size][header_id=3][1 250 000 bytes of H.264]
[MEDIA_END][size][header_id=3]
[NEXT_REQUEST_POLICY][size][protobuf: backoff_time_ms=2000, playback_cookie=...]
[SABR_REDIRECT][size][protobuf: url=https://rr5---...]
[STREAM_PROTECTION_STATUS][size][protobuf: status=1]
```

The varints are UMP's own (the first byte's high bits say how many bytes follow), not protobuf's. The parts that matter:

| Part | What TubeHaus does with it |
|---|---|
| `FORMAT_INITIALIZATION_METADATA` | the format's total length and duration, and where its index is: sizes the file (section 11) |
| `MEDIA_HEADER` | where this piece goes in the file (byte range) and in time (ms) |
| `MEDIA`, `MEDIA_END` | the bytes; pieces can be split across many MEDIA parts |
| `NEXT_REQUEST_POLICY` | wait this long before asking again; the new playback cookie |
| `SABR_REDIRECT` | continue on another server |
| `STREAM_PROTECTION_STATUS` | YouTube's verdict on the PO token (section 10) |
| `SABR_ERROR`, `RELOAD_PLAYER_RESPONSE` | start over with a fresh player response |

### 10. PO tokens and BotGuard, without an account

SABR only keeps streaming to a player that proves it's a real browser on youtube.com. The proof is a **PO token** (*proof of origin*). A player without one gets about a minute, roughly 1.7 MB for native clients, and then nothing.

PO tokens come from **BotGuard**, Google's anti-bot system: an obfuscated virtual machine shipped as JavaScript, which inspects the environment it runs in (the DOM, the canvas, timing, dozens of browser APIs) and produces an opaque blob that Google's servers can check. Making a token goes like this:

1. **Get the challenge.** The youtube.com home page bootstraps BotGuard itself: inside it is a call to `ytAtN({...})` carrying a `bgChallenge` with the interpreter script's URL and the program to run. TubeHaus reads it from there, from the same page a browser would.
2. **Run it.** Load the interpreter, run the program, and take a **snapshot**. BotGuard looks around and returns its blob (`webPoSignalOutput` goes with it, a set of functions for later).
3. **Get an integrity token.** Send the blob to Google's **GenerateIT** endpoint, the same way youtube.com does, through `www.youtube.com/api/jnn/v1/GenerateIT`. Back comes an *integrity token*, valid for a few hours.
4. **Mint.** With the integrity token and the functions from step 2, mint a PO token **bound to an identifier**. Minting is local and takes milliseconds.

Step 4's identifier is where a week went. Tokens bound to the visitor ID, or the session's data-sync ID, are accepted at first and then turned down after about a minute: YouTube streams happily, then reports status 3 (*attestation failed*) and stops. Tokens bound to the **video ID**, the way YouTube's own player does it for this kind of session, stream to the end. So TubeHaus mints a fresh token per video.

YouTube reports its verdict in the stream itself, as `STREAM_PROTECTION_STATUS`, and TubeHaus listens:

| Where | Environment | How a bad token is spotted |
|---|---|---|
| Server | BotGuard in **deno + jsdom** (a DOM in JavaScript, with a stub canvas), no browser | about half the minters jsdom makes turn out bad: a first status of **1** keeps the minter, **2** replaces it at once |
| Apps | BotGuard in a real browser engine (section 12) | the first status is 2 even for good tokens, so only **three 3s in a row** count as bad |

Three dead ends worth writing down, so nobody repeats them: the *WAA Create* challenge with `jnn-pa.googleapis.com` gives tokens that die after a minute even in a real headless Edge; native clients (Android, iOS, VR) over SABR without a token stop at about 1.7 MB; and an old web client version gives "the page needs to be reloaded".

No cookies, no Google account, and on the server no browser at all: the libraries are bundled into one file (`server/sabr/vendor.mjs`), so deno downloads nothing at run time.

### 11. Turning SABR back into a file

Players (ExoPlayer, mpv, AVPlayer, the browser's Media Source Extensions) want something they can read by **byte range**: "give me bytes 8,400,000 to 9,650,000 of the 1080p file". SABR hands out **pieces in time order, when it decides**. Bridging the two is the heart of TubeHaus' SABR support:

```
 SABR pieces ──► written at their byte offset ──► sparse file per format ──► 127.0.0.1 server ──► player
                 (MEDIA_HEADER.start_range)       + list of ranges held       answers Range: requests
                                                  + (byte, ms) points seen    from the file
```

- Each `MEDIA_HEADER` says exactly where its bytes sit in YouTube's original file. They're written **at that offset** into a **sparse file**: the operating system only allocates the parts actually written, so a 2-hour 4K format "exists" at full size from the start but costs nothing until it's watched.
- Per format, TubeHaus keeps a sorted, merged list of the byte ranges on disk, and every `(byte offset, time in ms)` pair the headers have revealed.
- A small HTTP server on `127.0.0.1` answers the player's `Range:` requests. If the range is on disk, it's served at once. If not, the server **waits** for it, holding the player's connection open, and makes sure SABR is fetching it.
- **Seeking.** When the player asks for a byte that isn't there and SABR isn't about to reach it, TubeHaus estimates *the time* of that byte from the nearest known points, and starts a **new SABR conversation at that time**. A jump to 70% fetches from 70% instead of downloading everything before it: 0.77 s in tests. If the first piece lands later than the byte wanted, it restarts a little earlier.
- **Not too far ahead.** It reads at most 24 MB past what the player has asked for, then pauses the conversation. Bandwidth isn't wasted on a video you close after a minute.
- **Cleaning up.** A format untouched for 20 minutes is closed and its file deleted. All formats together are capped at 2 GB.

To the player it's an ordinary file on a fast server. Seeking, quality changes, audio-track changes and captions (also served from `127.0.0.1`, with their own token) all work without the player knowing anything about SABR.

On the server, the same files are served to the web app as `/companion/sabr?v=&itag=`, behind the same DASH manifest every other video uses. The web player doesn't know either.

### 12. SABR in the apps: a hidden browser page

The apps can't run deno and jsdom. But every platform has a real browser engine, which BotGuard trusts more anyway. So each app runs SABR in a **hidden browser page whose origin is `https://www.youtube.com`**. To BotGuard and to YouTube's servers it looks like what it is: a browser on youtube.com.

| | The hidden page | The file server (section 11) |
|---|---|---|
| **Android** | a WebView, `loadDataWithBaseURL("https://www.youtube.com/tubehaus-sabr", page)`, with a desktop Chrome user agent | Kotlin, `common/jvm/Sabr.kt` |
| **Windows, macOS, Linux** | Edge or Chrome, headless with its own profile, driven over the **DevTools protocol**; the page is answered at a youtube.com address with `Fetch.fulfillRequest` | the same Kotlin |
| **iPad, iPhone** | a 1×1-point WKWebView in the window, `loadHTMLString(page, baseURL: youtube.com)` | Kotlin/Native over POSIX sockets, serving **HLS** (AVPlayer only plays HLS), built from each format's `sidx` index |

The page is `sabr-page.js`, about 180 KB, bundled with esbuild from googlevideo, BgUtils and TubeHaus' own glue. It does the BotGuard and SABR work and posts each piece (format, offset, bytes) to the native side through a message bridge, and the native side keeps the sparse file and serves the player.

Things that each cost a day to find:

- The EJS solver must run in a **Web Worker**. Inside the page, YouTube's player script, once loaded, tries to navigate the page to a watch URL.
- BotGuard's interpreter has to load through a `<script src>` tag. `fetch` is refused by CORS.
- `window.yt.config_` must hold the **home page's `ytcfg`** (client version, API key, visitor data). With anything less, every token is turned down.
- SABR request bodies go as `text/plain`, so the browser sends no preflight and no forbidden headers are needed.
- `--remote-debugging-port=0` (a random DevTools port) makes **YouTube turn every token down**. The app picks a free port itself.
- On Android, `InetAddress.getLoopbackAddress()` is `::1`, and ExoPlayer asks `127.0.0.1`. The server binds `127.0.0.1` explicitly.
- Newer Edge versions hand off to another process at start, which looked like a crash. The app now waits for the DevTools port to answer instead of watching the process, and clears a browser left over from a crash that was holding the profile.
- The desktop keeps the hidden browser alive between videos (1.6 s for a second video) and closes it with the app.

### 13. WARP: an address YouTube will talk to

A server in a data centre has an address YouTube knows is a data centre. Those are the first to get "sign in to confirm you're not a bot", and some are walled permanently. A home connection rarely is, but a server at home exposes your home address to YouTube for everything the household watches.

The server sends YouTube traffic through **Cloudflare WARP in proxy mode**. The official `warp-cli` runs a local proxy on `127.0.0.1:40000`; the server's YouTube requests (InnerTube, watch pages, googlevideo streams, captions, pictures) go through it, and nothing else does. The rest of the server's routing is untouched, which matters: WARP in its default mode would move the whole machine's traffic, SSH included.

WARP addresses are shared with millions of Cloudflare users, so YouTube can't wall them wholesale, but it does flag individual ones. The server watches for two signs:

- an InnerTube answer with the **"not a bot" wall**, even after a new visitor ID;
- Google's **"sorry" page** (`google.com/sorry/...`, the unusual-traffic check) instead of a watch page, which is what SABR gets when an address reads too many watch pages.

Either one triggers a **rotation**:

```
1. warp-cli disconnect, warp-cli connect          → wait until traffic flows (up to 40 s, usually 1-2)
2. same exit address as before? (often, yes)
     warp-cli registration delete
     warp-cli registration new                    → a new device, a new address
     warp-cli mode proxy, warp-cli proxy port 40000
     warp-cli connect                             → wait again
3. replay the request that hit the wall
```

The reconnect alone usually keeps the same address, so the **re-registration** is what actually gets a new one. A rotation takes about 2 s.

Requests that arrive during a rotation **wait** on the rotation's lock and then go through on the new address, rather than failing or each starting a rotation of their own. In a test, four requests sent mid-rotation all succeeded. Rotations are also rate-limited, with a minimum gap and a cap per 30 minutes, so a YouTube-wide outage doesn't turn into the server registering hundreds of WARP devices.

### 14. Making it fast

When TubeHaus ran on Invidious, a video page took 1.3 s. Now the video starts in **0.16 s**. No single trick did it; it's a stack of small ones:

- **The streams first.** A player response has the streams; the title, description, chapters and related videos come from a separate `next` call. TubeHaus answers the player with streams alone, and the rest fills in a moment later. The video is already playing.
- **One request to YouTube, however many ask.** If ten people (or one person's prefetch and their click) ask for the same thing at once, one call goes to YouTube and the rest wait on it (`Cache.get_or_fetch`). The same goes for translated captions.
- **Stale while refreshing.** Answers are kept for a time that suits each kind: search 15 min, channels 10 min, playlists 15 min, trending 30 min, search suggestions 1 h. After that they're still served instantly, for up to 6 hours, while a background refresh fetches the new version. A page you've seen opens in 2 ms.
- **Prefetch.** Hovering a video for a moment, or search results appearing, fetches the player answers for the first few. Most clicks land on something already fetched. With `HT_SABR=only` it prefetches just the next video, since each SABR prefetch costs a watch page.
- **Kept-open connections.** A new TLS connection to googlevideo costs 0.17 s. Stream pieces go over a pool of open connections, about 0.07 s each. InnerTube calls ask for compressed answers.
- **Comments early.** A video's comments are fetched as it opens, so they're ready when you scroll down: 2 ms instead of 160.

Measured on one server through the same WARP address, medians of 10-12 first visits:

| | TubeHaus | Invidious |
|---|---|---|
| A video starts playing | **0.16 s** | 1.29 s |
| The whole video page | **0.59 s** | 1.29 s |
| A channel | **0.38 s** | 0.66 s |
| A search | 0.56 s | 0.56 s |
| Anything opened again | **0.002 s** | – |

A search is mostly YouTube's own time, so it can't get much faster. What TubeHaus adds is that the video plays before the page is complete, the next click is fetched while you look, and nothing is fetched twice.

### 15. Captions: translated in seconds, written live

**Translated captions.** YouTube can machine-translate captions (`&tlang=ko` on a caption URL), but for long videos the answer is often empty, or a 429 (*too many requests*). The server does it differently:

1. Fetch the original track once.
2. Split it into chunks of lines and translate **six chunks at a time**.
3. Hand the player whatever is done, as it's done. The player asks with `?part=1` and gets a complete WebVTT file: translated lines where they're ready, original lines where they're not, and an `X-Sub-Done: 0` header. It asks again every 1.5 s until `X-Sub-Done: 1`.
4. Several viewers asking for the same translation share one job.

A 1-hour video went from **93 s to about 10 s**, and the first lines show up in **0.3 s**, in the original language first, then swapped for the translation.

**Live captions.** Most live streams have no captions at all. The server writes them itself: it pulls the stream's audio a few seconds ahead of what the viewer sees, runs **whisper.cpp** (`ggml-base-q5_1`, quantised, one CPU core) on it, and serves the text as a WebVTT track with timestamps that line up with the picture. It only runs while someone is watching that stream with captions on.

### 16. Live streams

Live streams come as an HLS playlist that changes every few seconds, with segment addresses that expire. Two things make them hard:

- **Addresses that die.** Live segment URLs stop working after a while, and need a PO token to last. The server keeps a fresh playlist per stream (refreshed in the background while anyone is watching), and the PO-token provider container keeps live URLs alive.
- **Stalls.** Players fetch a segment when they need it, and a slow fetch is a stall. The server pulls segments **ahead** of the viewers, keeps about a minute per quality (~40 MB at 1080p), and serves them from memory with exact timing, so every viewer of a stream shares one download.
- **When the HLS playlist is refused**, the server plays the stream over **live SABR**. There's no file to fill this time: one SABR conversation per quality carries picture and sound together near the live edge (a picture-only live conversation makes YouTube resend the same sound segment forever), and the server keeps the newest minute of segments in memory and writes its own **live HLS playlist** from them. The init part goes once as `EXT-X-MAP` and then the numbered media parts, with durations taken from each next segment's start time (live headers don't carry one). Every HLS player plays it unchanged. At the live edge the library would ask again immediately, so requests are spaced to one a second, and a quality nobody has asked for in a minute is stopped. `HT_SABR_LIVE=first` tries it before the usual HLS.

### 17. The players, and why nothing is transcoded

| Where | Player | How it plays |
|---|---|---|
| Web app | [Shaka Player](https://github.com/shaka-project/shaka-player) | a DASH manifest the server writes from the player response: every format, with its index ranges, so Shaka can switch quality mid-video |
| Android, Android TV | ExoPlayer (Media3) | the same DASH description; picks the codec the device decodes **in hardware** (AV1 → VP9 → H.264, by what the device's decoders say), 60 fps first, a buffer sized for 8K |
| Windows, macOS, Linux | **mpv** (libmpv), GPU decoding | the same DASH manifest, so quality switches are seamless; mpv ships inside the app |
| iPad, iPhone, Apple TV | AVPlayer | HLS: master and media playlists built from each format's `sidx` index, up to 4K |

**Nothing is ever transcoded**, not on the server and not on the device. YouTube already offers every video in several codecs: H.264 for everything, VP9 for most, AV1 for many. The player looks at what the device can decode in hardware and asks for that. An older phone without AV1 gets VP9 or H.264, and a NAS without AV1 support isn't involved at all, since the server only passes bytes through. That's why a Raspberry Pi can serve a household.

### 18. One file from two streams, without ffmpeg

Above 720p, YouTube sends picture and sound as separate files. A download is two files, which most video apps won't play together. The usual fix is ffmpeg, a large native dependency. The desktop app's **Save as one file** does it in Kotlin instead (`Mux.kt`):

- **MP4 (H.264/AAC, AV1):** read both files' boxes (`ftyp`, `moov`, the fragment boxes `moof` + `mdat`), write one `moov` that describes both tracks, and copy the fragments of each, renumbered, into one fragmented MP4.
- **WebM (VP9/Opus):** read both files' EBML elements, write one `Segment` with both `Tracks`, and interleave the `Cluster`s by time.

The samples themselves are copied byte for byte. Nothing is decoded or re-encoded, so a 1-hour 1080p video joins in a few seconds, at full quality.

### 19. Casting without Google's SDK

Casting usually means Google's Cast SDK (Android-only, closed-source, tied to Play Services) and Apple's AirPlay frameworks (Apple-only). TubeHaus speaks the protocols itself, from shared Kotlin code, so it works the same from a Windows PC, a Linux laptop or a de-Googled phone:

- **Google Cast:** find devices with **mDNS** (`_googlecast._tcp`), open a TLS connection to port 8009, and speak **Cast v2**: length-prefixed protobuf `CastMessage` frames on named channels (connection, heartbeat, receiver, media). Launch the Default Media Receiver, load the stream, and follow its status for the progress bar.
- **AirPlay:** find Apple TVs over mDNS (`_airplay._tcp`) and drive playback over AirPlay's HTTP API.

The casting code became its own library, [Castwire](https://github.com/biolend83/castwire), tested on real Google TVs.

### 20. Recommendations without a cloud

The apps learn their Home feed **on the device**. The server learns Shorts and, when an account switches on *Personal recommendations*, Home in the web app. There's no model in the cloud. To find candidates the server asks YouTube, without an account: it searches for a few of your top topics and fetches the related list of what you watched last and the feeds of channels you like. The profile itself never leaves your server, and nothing goes to anyone else:

- Each video you watch adds to a score for its **channel** and for each meaningful **word** of its title and keywords (split per language, so Korean, Japanese and English titles all work).
- The weight depends on what you did: how much of it you watched, whether you looped it, liked or disliked it, hid it (apps), or swiped away in two seconds. In the apps time of day counts too, so what you watch in the evening shapes the evening's feed.
- The feed mixes YouTube's related videos and your subscriptions' new uploads, ranked by those scores. Every fourth Short is deliberately something new, so the feed doesn't close in on itself.
- The scores are a small file on the device, or on your server: `STATE/users/<name>/shorts.json` per account, or one `STATE/shorts.json` for the household on a server without accounts. *Learn from what I watch* turns learning off and keeps your history; *Reset recommendations* clears the scores on all of the account's devices. Regular videos are learned only from a signal the web app sends once per viewing, never from saved positions.

### 21. Knowing when it breaks

YouTube changes things without notice, and a broken engine is usually noticed by users first. TubeHaus tries to notice first:

- **Every day**, a [GitHub Actions check](../.github/workflows/engine-check.yml) runs each engine call (search, channel, playlist, comments, a normal video, a kids' video, captions, a few bytes of a real stream) against live YouTube through a fresh WARP address. If YouTube walls the runner, it retries on a new address before calling it a failure.
- When something breaks, it opens an issue, and runs a **repair tool** that probes the known clients and versions (gathered from the apps, yt-dlp and YouTube.js), finds a combination that works, and proposes an updated `clients.json` on a branch.
- On your own server, `docker compose exec tubehaus python3 /app/server/tubehaus_server.py --doctor` runs the same checks, one line each: WARP, YouTube, a search, a real video and a few bytes of its stream, and the optional tools.

### 22. What doesn't work, honestly

- **Age-restricted videos** need a signed-in adult account, and TubeHaus never uses one. They don't play.
- **Members-only and paid videos**, for the same reason.
- **SABR costs a watch page per new video.** That's fine for a household, but an instance serving many strangers will meet Google's "sorry" page more often (WARP rotation handles it, within its limits).
- **The Apple TV app has no SABR**: tvOS has no web engine to run BotGuard in. It plays what the other clients give, or goes through your server.
- **YouTube will change again.** Everything above is how it works in November 2026. The daily check is there because something in this list will be out of date by next year.

TubeHaus stands on others' work: [yt-dlp](https://github.com/yt-dlp/yt-dlp) (the EJS solver, and years of public knowledge about YouTube), [googlevideo](https://github.com/LuanRT/googlevideo), [BgUtils](https://github.com/LuanRT/BgUtils) and [YouTube.js](https://github.com/LuanRT/YouTube.js) (SABR, UMP and BotGuard), [Invidious](https://invidious.io) and invidious-companion (TubeHaus' foundation up to 1.5), [whisper.cpp](https://github.com/ggml-org/whisper.cpp), Shaka Player, ExoPlayer and mpv. Thank you.
