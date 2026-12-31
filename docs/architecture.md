## How TubeHaus is put together


A map for finding your way around the code. TubeHaus is two small pieces with no build step and no
dependencies of their own: a web app (plain ES modules) and a server (Python standard library only).

```
browser ──► Caddy ─┬─ /y/*, page navigations ──► web/            (the app, static files)
                   └─ everything else ─────────► TubeHaus server (server/tubehaus_server.py)
                                                          │
                                          Cloudflare WARP (proxy mode) ──► YouTube
```

- **The TubeHaus server** talks to YouTube with its own engine (the section "the built-in YouTube engine"
  in `tubehaus_server.py`) and answers YouTube data in Invidious' API shapes: `/api/v1/videos`, `search`,
  `channels`, `playlists`, `comments`, ... It also passes the video streams (`/companion/videoplayback`,
  the path Invidious' companion used, so older apps find it), captions and pictures (`/vi/`, `/ggpht/`,
  `/sb/`), and adds the rest: live streams, captions, the shared library, ...
  - Lists come from YouTube's web client, the video streams from its visionOS client (plain addresses,
    no PO token) with Android VR as a fallback, and the exact upload time and category from the web player.
  - Every request carries a visitor identity (kept a week in `STATE/visitor.json`). When every client is
    walled ("Sign in to confirm you're not a bot") it gets a new identity once, then a new WARP address.
  - The same engine exists in the apps (`common/src/app/tubehaus/engine` on the `android-app` branch);
    when YouTube changes a client, the versions in `ENG_PLAYERS` are the first thing to update.
- **The web app** calls `/api/v1/...` for YouTube data and the TubeHaus API (`/api/p/...`) for everything else.

### The web app: `web/`

`web/index.html` loads `y/main.js`. Every file starts with a comment saying what it is for.

| File | What lives there |
|---|---|
| `y/main.js` | Entry point: header (search, notifications, account menu), side menu, the routes, global shortcuts |
| `y/core.js` | App skeleton: router, shared state, video cards, popup menus, dialogs, the video-info cache and prefetch |
| `y/pages.js` | List pages: home, search, channel, playlist, subscriptions, history, library, trending, **settings** |
| `y/watch.js` | Watch page, Shorts, mini player |
| `y/player.js` | The player on top of Shaka: controls, captions, storyboards, chapters, SponsorBlock, quality and codec choice, keyboard shortcuts |
| `y/util.js` | Shared helpers: DOM, number/time formatting, `api()`, settings, icons |
| `y/i18n.js` | Interface language: `$t()` lookups, language picker, number and date styles |
| `y/lang/<code>.js` | Translations, keyed by the original Korean text |
| `y/locallib.js` | The library kept in the browser (used on public instances, where the server stores nothing) |
| `y/cast.js` | "Send to TV" |
| `y/tv.js` | TV mode: spatial navigation with a remote |
| `y/tvhome.js` | TV mode: the menu at the side with search, notifications, settings and the account in it, and the search filters |
| `y/tvwatch.js` | TV mode: the player's bar for a remote, the details beside the video, and what is on the screen when it ends |
| `y/tvmini.js` | TV mode: the mini player, its keys and the way to it and back |
| `y/bell.js` | Notifications: what counts as new, and the list of them on a TV |
| `y/app.css` | All styles |
| `y/lib/` | Shaka Player, vendored. Don't edit |

Good to know:

- **Text in the code is Korean** (the original language) and wrapped in `$t("...")`. To add a string,
  write it in Korean inside `$t()` and add the same key to every `y/lang/*.js` file
  (`node scripts/i18n-check.mjs` tells you what is missing). If you don't speak Korean, write it in
  English inside `$t()`, add it to `en.js`, and say so in the pull request. The maintainer adds the Korean key
- **Pages are functions that render HTML strings.** Routes are listed in `main.js` as `[regex, handler, options]`;
  the handler gets the `#page` element and the regex match and fills it
- **Settings** are plain properties: `settings.theme`, `settings.theme = "dark"` (`util.js` saves them and fires a
  `settings` event). Defaults are in `DEFAULTS` in `util.js`; the settings page is in `pages.js`

### The server: `server/tubehaus_server.py`

`tubehaus_server.py` is the starting point; the program itself is the package `server/tubehaus/`, one module per
subject. The imports at the top of a module say where each name comes from:

| Package | What is in it |
|---|---|
| `core` | Settings (`base.py`), the log, limits, pictures, WARP, stream workers, `--doctor` |
| `youtube` | The engine: YouTube's own answers read here (`client.py`, `video.py`, `tv_client.py`, search, playlists, comments) |
| `streams` | Videos and live streams on their way to the player (`googlevideo.py`, `hls.py`, `live_pull.py`) |
| `captions` | Subtitles, translated ones, live captions |
| `library` | Subscriptions, history, playlists, the feed, saved videos, import and export |
| `recommend`, `music`, `accounts` | Home and Shorts, the Music tab, accounts and the settings page |
| `web` | `handler.py`: where every request arrives, and the order the addresses are tried in; `request` (reading and answering), `access` (who may), `account_routes`, `library_routes`, `media_routes` (the addresses by subject), `stream_out`, `live_out` (video on its way to the player); casting and watching together |

- `app.py` starts the server and lists the modules in order. A module imports from earlier ones at its top; the few
  names it needs from a later one are imported inside the function that uses them.
- A setting that can change while the server runs is read through its module (`base.ACCOUNTS`, never
  `from ..core.base import ACCOUNTS`, which would keep the old value).
- The tests reach every module through one object (`tests/server_modules.py`).

Each section starts with a `# ---------- ... ----------` comment; search for it to jump there:

| Section | What it does |
|---|---|
| `/api/v1/videos cache` | Answers video info instantly from a cache; refreshes it in the background; warms the next likely videos |
| `machine-translated subtitles` | Subtitles in your language for videos that have none |
| `live pull-ahead` | Live streams as HLS: fetches segments before the player asks, rebuilds a longer playlist |
| `self-healing egress` | Reconnects WARP for a fresh address when YouTube starts refusing |
| `library` | Subscriptions, history, resume points, playlists (JSON files in `HT_STATE`) |
| `import / export` | Getting your data in and out |
| `Shorts recommendations` | Shorts ranked from what you watched, learned on this server only |
| `Home recommendations` | Home ordered by an account's own scores, opt-in, learned on this server only |
| `high-quality offline save` | Downloads 720p+ video and audio separately and merges them with ffmpeg |
| `"send to TV"` | Screens long-poll for commands, a phone posts them |
| `live captions` | whisper.cpp transcription of live streams |
| `self-check` | `--doctor` and `GET /api/p/health` |
| `accounts` | Sign-up and sign-in, for family/household or public instances |
| `invites` | Invite codes for `HT_INVITE_ONLY`: made, listed for the owner, checked, used up and revoked |
| `signing a device in with a code` | A TV or browser shows a code and a QR code; a phone that is signed in allows it at `/activate` |

Requests arrive in `web/handler.py`, in `class H` (`do_GET`, `do_POST`), which asks the groups in
`web/account_routes.py`, `web/library_routes.py` and `web/media_routes.py` one after another: plain `if` checks on the
path, one after another. Settings come from environment variables, read in `core/base.py` (`HT_*`, see `.env.example`).

### Tests and checks

- `tests/test_server.py`: unit tests for the server (`python3 -m unittest discover -s tests`)
- `scripts/i18n-check.mjs`: translations complete and placeholders matching
- CI (`.github/workflows/check.yml`) runs both, plus a syntax check of every JS file

### The container

`Dockerfile` builds one image with the server, the official Cloudflare WARP client, yt-dlp (+ the PO token
plugin) and whisper.cpp. `deploy/entrypoint.sh` starts WARP in proxy mode, then starts the server.
`docker-compose.yml` adds Caddy and the PO token provider for live streams.
