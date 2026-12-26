## Configuration

<details>
<summary><b>All settings</b> (environment variables, see <a href="../.env.example"><code>.env.example</code></a>)</summary>

| Variable | Default | |
|---|---|---|
| `HT_BIND`, `HT_PORT` | `127.0.0.1`, `3010` | where the API listens |
| `HT_STATE` | `./state` | library and subtitle cache |
| `HT_PUBLIC_URL` | `http://localhost:8080` | the address browsers use. Several with commas between them (`https://tube.example.com,https://tube.home.example`): single sign-on then goes back to the one you opened; the first is the main one |
| `HT_LINK_PREVIEWS` (`TUBEHAUS_LINK_PREVIEWS`) | `1` | a link shared in Discord, Telegram, … shows the video's title and picture, also when the server needs a sign-in; `0`: only the name TubeHaus |
| `HT_YT_PROXY` | `127.0.0.1:40000` | WARP proxy (empty = direct) |
| `HT_WARP_ROTATE` | `1` | new WARP address when YouTube blocks (a reconnect, or a new registration when that keeps the address) |
| `HT_READAHEAD` | `0` | seconds of each stream the server reads ahead of the player, so a slow connection to the stream doesn't drop Apple's player to 144p; `180` was tested, ~100 MB per 1080p60 viewer, about 768 MB at most. `0` off (#505) |
| `HT_SABR` | `1` | SABR (what YouTube's own web player gets) when no other way plays a video; `first` to use it before them, `only` for every video but live and age-restricted ones, `0` off. Needs deno. See [How it keeps playing](how-it-works.md) |
| `HT_SABR_LIVE` | – | `first`: live streams over SABR before the usual HLS playlist (otherwise SABR only when that playlist can't be had) |
| `HT_REGION` | `US` | default region of searches and trending |
| `HT_HL` | (the viewer's language) | YouTube's language for its texts |
| `HT_YTDLP` | `yt-dlp` | for live streams |
| `HT_WHISPER_BIN`, `HT_WHISPER_MODEL`, `HT_WHISPER_LANG` | empty, empty, `auto` | live captions |
| `HT_SUB_LANG`, `HT_LIBRETRANSLATE` | `en`, empty | default subtitle translation target (the app asks for its own language), optional fallback |
| `HT_DOWNLOAD_DIR` | `/var/tmp/tubehaus-dl` | offline save workspace |
| `HT_PUBLIC_MODE` | `0` | public instance: libraries stay in visitors' browsers (see above) |
| `HT_ENCRYPT` | `0` | on a public instance with accounts: each member's library is kept locked with a key that only their password opens (see [Running a public instance](public-instance.md)) |
| `HT_ACCOUNTS`, `HT_MAX_ACCOUNTS` | `0`, `1000` | require sign-up (user name + password) before anything else |
| `HT_INVITE_ONLY` (`TUBEHAUS_INVITE_ONLY`) | `0` | with accounts: a new account needs an invite (a link, code or QR code made in Settings → Server settings), with a password or through single sign-on; the first account never does |
| `HT_MAX_VIEWERS`, `HT_MAX_HEIGHT`, `HT_RATE_PER_MIN`, `HT_MAX_CONNECTIONS` | `0`, `0`, `120` public / `0`, `256` | load limits (see *Handling a crowd*) |
| `HT_VID_PREFETCH` (`TUBEHAUS_PREFETCH`) | `4` | videos you're likely to click next, looked up ahead so they start at once (0 = only what you ask for) |
| `TUBEHAUS_AUTH=accounts` | | Docker: a sign-in page and a library for each person (`HT_ACCOUNTS=1` in a manual setup); `TUBEHAUS_MAX_ACCOUNTS` closes sign-ups |
| `HT_OIDC_ISSUER`, `HT_OIDC_CLIENT_ID`, `HT_OIDC_CLIENT_SECRET` (`TUBEHAUS_OIDC_*`) | empty | with accounts: sign in through your OpenID Connect provider; redirect URI `<HT_PUBLIC_URL>/api/p/auth/oidc/callback` (with several addresses, allow each one's at the provider). A first sign-in makes the account, named after the `preferred_username` claim (`HT_OIDC_USER_CLAIM`). To use it with an account you already have: sign in with its password, then Settings → Connect |
| `HT_OIDC_NAME`, `HT_OIDC_ONLY`, `HT_OIDC_SCOPES` | `SSO`, `0`, `openid profile email` | the button's name ("Continue with …"), `1` = no passwords at all, the scopes asked for |
| `HT_PUBLIC_PROXIES` (`TUBEHAUS_PUBLIC_PROXIES`) | `0` | public proxy addresses in the forwarded chain after the visitor's (they can't be told from visitors), your own only when it reaches Caddy from a public address; only when a firewall forces every request through them; see [Security](security.md) |
| `TUBEHAUS_TRUSTED_PROXIES` | empty | Docker: the addresses of your own reverse proxy in front of TubeHaus's Caddy (ranges or addresses separated by spaces, or `private_ranges`), whose `X-Forwarded-For` Caddy passes on; see [Running TubeHaus behind your own reverse proxy](reverse-proxy.md) |
| `HT_MAX_BODY_MB` | `64` | largest request body (YouTube history imports) |
| `HT_MUSIC_LIKES_MAX` | `5000` | most liked songs kept for each person (the newest first) |
| `HT_AUTO_SAVE` | `0` | `1`: new videos of the subscribed channels (last 48 hours, no Shorts) are kept on the server by themselves, one every few minutes, and play from it on every device |
| `HT_AUTO_SAVE_HEIGHT` | `720` | the highest picture auto-saved (H.264 MP4, plays everywhere) |
| `HT_AUTO_SAVE_DAYS` | `7` | auto-saved videos are removed after this many days (`0` keeps them); ones kept by hand stay |
| `HT_AUTO_SAVE_MAX_MIN` | `90` | longer videos aren't auto-saved (`0`: no limit) |
| `HT_LOGO` (`TUBEHAUS_LOGO`) | empty | a picture's address (`https://…` or `/path`) shown in the header in place of the house; also on the server's settings page |
| `HT_NAME`, `HT_LINKS` (`TUBEHAUS_NAME`, `TUBEHAUS_LINKS`) | empty | your instance's own name, and extra side-menu links as JSON `[{"name": "…", "url": "https://…"}]` (or `/path`; a `.apk` link downloads). Any name can be one per language, `{"ko": "홈튜브", "en": "HomeTube"}`: visitors see theirs, else English |

</details>
