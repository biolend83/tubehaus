## Security

### Reporting a problem

Please report security problems privately through
[GitHub's private vulnerability reporting](https://github.com/biolend83/tubehaus/security/advisories/new)
instead of a public issue.

### Who can see what

A **personal server** (the default) has one shared library: subscriptions, history, playlists and
saved positions. TubeHaus doesn't ask who you are, so **whoever can open the address sees and
changes that library**. That's fine on your home network or behind a VPN, but before it can be
reached from the internet, put a login in front of it:

- the built-in password (`TUBEHAUS_AUTH=basic` in `.env`, see [household access](household-access.md#3-on-the-internet-with-a-login)),
- a sign-in for each person (`TUBEHAUS_AUTH=accounts`): everyone gets a library of their own, and
  the server itself refuses library calls from anyone not signed in,
- Authelia, Authentik or a passkey gate through `forward_auth`,
- or don't expose it at all and reach it over WireGuard or Tailscale: [Opening TubeHaus to your household](household-access.md).

A **public instance** (`HT_PUBLIC_MODE=1`) keeps every visitor's library in their own browser, and
the server refuses the library, download and casting calls entirely. With `HT_ACCOUNTS=1`, people
sign up with a user name and password before they can use it at all.

**Recommendation scores** live per account in `STATE/users/<name>/shorts.json`, or in one shared
`shorts.json` on a server without accounts. Whoever runs the server can read them, like the library.
Public instances and guests store none. Deleting an account leaves its folder in place until it is
removed by hand.

### What the server does to protect you

- **Other web sites can't use it.** A page on another site open in the same browser can't read your
  library or change it (add a playlist, start a download, send a video to your TV). The server
  refuses any request for the personal parts that the browser marks as coming from another site
  (`Sec-Fetch-Site`, `Origin`), and it doesn't give other sites CORS permission for them. Only the
  playback parts (streams, captions, thumbnails, health) are open to every origin, like Invidious' API.
- **Passwords** (with `HT_ACCOUNTS=1`) are stored as PBKDF2-SHA256 hashes with 600,000 rounds and a
  random salt. Sessions are HMAC-signed cookies (`HttpOnly`, `Secure`, `SameSite=Lax`) with a key
  that never leaves the server; removing an account ends its sessions.
- **Guessing is slowed down:** 10 sign-in attempts per address and per user name every 10 minutes,
  3 new accounts per address an hour, 10 wrong admin keys per address every 10 minutes.
- **The first account** runs the server. With accounts turned on in the environment it takes a code that only the
  server's log has (80 random bits, typed or linked as an invite), so nobody who finds a new server first can keep it.
- **Invites** (`HT_INVITE_ONLY=1`) are 16 random characters (80 bits), kept in `STATE/invites.json`
  (written whole, readable by the server alone): looked up by their SHA-256, with the code itself, so the
  owner can show its link, code and QR code again in Server settings. Only the owner's settings page
  ever gets a code back. Used-up and expired invites stay on that list, marked so, for 30 days
  (at most 500 invites are kept). The sign-up page asks whether an invite still works as soon as it has
  one (only "works", "used up", "expired" or "unknown", never the note; 30 questions per address every
  10 minutes). Sending the form with a wrong code counts as one of the 3 sign-ups per address an hour,
  and unknown, expired and used-up codes all get the same answer there. The invite is checked before the
  user name, so nobody without one can find out which names exist, and a use of it is reserved before
  the account is written (it counts from then on), so a single-use code makes one account even when a
  write fails half way. In the link the code is after `#`, which
  browsers don't send, so it stays out of proxy logs; only the start of a single sign-on (`/api/p/auth/oidc?…&invite=…`) carries it, and TubeHaus logs no addresses.
- **Sign-in codes** (*Sign in with a code*) are 8 characters (40 bits) and last 10 minutes. The code is only an
  address: the session goes only to the browser that asked for it, which holds a 256-bit secret in an `HttpOnly`,
  `SameSite=Strict` cookie (the server keeps its SHA-256), so a code seen on a screen, in a photo of the QR code or
  in a browser's history signs nobody in. The session itself is set as a cookie and never reaches the page's
  scripts. Allowing always takes a tap on the confirm page, and Allow only works once that page has been in front
  for a second and, with a mouse, the pointer has moved on it, so a click meant for another page can't land on it.
  The page says what the device claims to be (from fixed lists), how long ago it started and whether it is on the
  same network (never its address, and no hint when everyone arrives through one proxy address); the first Allow or
  Deny stands, and a password change before the device collects the session cancels it. Limits: 20 new codes per
  address every 10 minutes, at most 2000 waiting at once (then new ones are refused, the waiting ones stay), and
  20 wrong codes per account every 10 minutes on the confirm page; after 40 from one address, accounts there that
  typed a wrong one too are stopped as well (right ones never count, so nobody else is held back). Codes, accounts
  and addresses aren't logged. Signing an app in through the browser follows the same rules: the first Allow
  stands, and a full list of waiting codes refuses new ones instead of clearing them. One limit stays: the apps ask
  for their session with the code alone, so after Allow whoever asks first with an app's code gets it. Allow an
  app's code only when nobody else can have seen it.
- **The visitor's address can't be made up.** `X-Forwarded-For` is only believed from a reverse
  proxy on the same machine or a private network, and it's read from the end, so a visitor can't
  get around the limits by writing a different address in it. When proxies with public addresses are in
  front, set `HT_PUBLIC_PROXIES` to how many (`TUBEHAUS_PUBLIC_PROXIES` with Docker), your own proxy
  included only when it reaches TubeHaus from a public address, and only when a firewall lets nobody past them: anyone who can
  skip a counted proxy can choose their own address. The Docker stack's Caddy passes the header on only
  from the proxies in `TUBEHAUS_TRUSTED_PROXIES` (nobody, unless you set it).
- **Requests have limits:** request bodies over `HT_MAX_BODY_MB` (64 MB) are refused before they're
  read, connections that send nothing for 30 seconds are closed, and `HT_RATE_PER_MIN` /
  `HT_MAX_VIEWERS` / `HT_MAX_CONNECTIONS` cap what one visitor or a crowd can take.
- **Input is checked before it's used:** video, channel and playlist IDs, languages and itags must
  match their exact format; picture and stream addresses are only fetched from YouTube's and
  Google's own hosts, so the server can't be used to reach other machines on your network.
- **Nothing about visitors is kept** on a public instance: only hourly counts, told apart by a hash
  whose key exists only in memory.

### What it doesn't protect against

- Anyone who can already open your personal server: they share the library. Use a login or a VPN.
- Someone on your own home network writing a made-up `X-Forwarded-For`: addresses from private
  networks are trusted as proxies.
- YouTube itself: videos are fetched from YouTube through Cloudflare WARP, so YouTube sees a WARP
  address, not yours, but it does see which videos are fetched.

### The apps

On their own, the Android, Windows, macOS, Linux and iPad apps don't use a server at all. Everything they
keep (subscriptions, history, downloads) stays on the device, and they talk to YouTube directly. If you connect
them to your own TubeHaus server, they sync the library with it and, by default, play videos through it
(Settings → *TubeHaus server* → *Play videos through the server*); then the security notes above apply to that
traffic too.
