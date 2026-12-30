## Running a public instance

<details>
<summary><b>Let people try it without installing: <code>TUBEHAUS_PUBLIC=1</code></b></summary>

Set `TUBEHAUS_PUBLIC=1` in `.env` (or `HT_PUBLIC_MODE=1` for a manual install). Then:

- **Every visitor's library lives in their own browser.** The server stores nothing about its visitors, and visitors never see each other's data. A note in Settings tells them to export a backup now and then
- **The server only does stateless work:** fetching feeds for the channels a browser sends, parsing imports and converting exports, and playing video
- **Switched off:** send to TV and server-side downloads (they would be shared between strangers), and recommendations don't learn (Shorts or Home)

**Handling a crowd.** TubeHaus protects itself, and your YouTube access, when many people show up at once:

| Setting (`.env`) | Default | What it does |
|---|---|---|
| `TUBEHAUS_MAX_VIEWERS` | `0` (off) | people watching at once; newcomers beyond it get "busy, try again in a few minutes", people already watching are never cut off |
| `TUBEHAUS_MAX_HEIGHT` | `0` (off) | highest quality offered, e.g. `1080`, to keep bandwidth in check |
| `TUBEHAUS_RATE_PER_MIN` | `120` on public instances | API requests per visitor per minute; more get "slow down" (429) |
| `HT_MAX_CONNECTIONS` | `256` | requests handled at the same time; beyond it the server answers "busy" at once instead of falling over |

Always on: when many people open the same video (or the same channel feeds) at once, YouTube is asked once and the answer is shared; live streams are fetched once per stream however many people watch; idle connections are dropped after 30 seconds; and public instances don't pre-load recommended videos.

**The ready-made public setup.** `deploy/docker-compose.public.yml` puts all of this together:

- **Anubis** in front: every visitor's browser solves a short proof-of-work check before anything else loads, which keeps scrapers and bulk bots out
- **Sign-up required** (`HT_ACCOUNTS=1`): a user name and a password, no e-mail or other personal details. Passwords are stored as PBKDF2 hashes (600,000 rounds); sessions are signed HttpOnly cookies; sign-ups and log-ins are rate-limited per network. The first account runs the server: signing it up takes the code in the server's log (`docker compose logs tubehaus`), typed as the invite
- Load limits, memory/CPU caps, no access log

```sh
docker compose --env-file .env -f deploy/docker-compose.public.yml up -d
```

Also firewall the box so the containers can reach the internet only: no private networks, no cloud metadata service, none of your other servers. Before you open one:

- **Bandwidth:** video is streamed through your server. Watch your provider's traffic limits
- **YouTube blocks:** many viewers on one address get it flagged sooner; WARP rotation helps but has limits
- **Locked libraries** (`HT_ENCRYPT=1`, off by default): the subscriptions, history, playlists and recommendations of the instance's accounts are on the disk only encrypted (XChaCha20-Poly1305), each account's with a random key of its own. That key is kept locked with the account's password, and a signed-in device carries it in its session, so neither the disk nor a backup of it opens a library. The server opens one only while it answers a request of its owner; whoever runs the server could still change the program to look, so it isn't end-to-end encryption. Accounts from before are locked at their next sign-in with the password, and their other devices then sign in once more. **A forgotten password can't be got around:** you can set a new one, but that account then starts with an empty library. Without single sign-on only. Once libraries are locked, don't go back to a version before this one: it wouldn't find them.
- **Trust:** visitors' requests pass through your server. Be clear about what you log (TubeHaus logs no viewing history), and don't put the built-in password on it
- Leave `TUBEHAUS_AUTH=none`, and consider rate limiting in Caddy

**Stream workers (more than one server).** The main server keeps the pages, search and accounts; workers near your viewers play their videos, so the video traffic never passes through the main server. A worker box runs four workers, each with its own WARP registration, so YouTube sees several addresses instead of one; a viewer stays on one of them. Each viewer goes by country (the free [DB-IP](https://db-ip.com) country list, downloaded monthly): the Americas, Europe/Middle East/Africa, and the rest. Each worker asks YouTube for the video itself, because YouTube's stream addresses only work from the address that asked.

On each worker box, with `deploy/docker-compose.worker.yml`, in its `.env`:

```sh
TUBEHAUS_WORKER_SITE=ca.example.org        # this box's own address (a sslip.io name works)
TUBEHAUS_WORKER_ID=ca                      # its workers are ca1 ... ca4
TUBEHAUS_WORKER_KEY=...                    # openssl rand -hex 32, the same on every server
TUBEHAUS_URL=https://tube.example.org      # the main server
```

On the main server, in its `.env`:

```sh
TUBEHAUS_WORKERS=ca1=https://ca.example.org/w1,ca2=https://ca.example.org/w2,ca3=https://ca.example.org/w3,ca4=https://ca.example.org/w4,de1=https://de.example.org/w1,de2=https://de.example.org/w2
TUBEHAUS_WORKER_KEY=...
TUBEHAUS_WORKER_ROUTES=na=ca*,de*;eu=de*,ca*;as=self   # the default: na/eu/as, in order of preference; ca* = all of ca1, ca2...; self = this server
TUBEHAUS_SELF_MAX_HEIGHT=720               # the highest quality this server streams itself
TUBEHAUS_EGRESS_TX=/sys/class/net/eth0/statistics/tx_bytes   # its traffic counter
TUBEHAUS_EGRESS_SOFT_GB=7500               # past this in a month, its own viewers go to the workers
TUBEHAUS_EGRESS_HARD_GB=8000               # past this, it streams nothing itself
```

Workers can also run on the main server's own box, for more WARP addresses there: name them in `TUBEHAUS_LOCAL_WORKERS` (e.g. `kr` for kr1 ... kr4) so they count as the main server for its monthly traffic, set `TUBEHAUS_WORKER_MAX_HEIGHT` on them for its quality limit, and route its region to them (`as=kr*,self`).

**Accounts and guests on a server that isn't a public instance** need none of this: turn on accounts and *Let people look around without an account* in Settings > Server settings (or `HT_ACCOUNTS=1` and `HT_GUESTS=1`). Guests' subscriptions and history stay in their browser, and the account menu has Sign in and Create account buttons. When a guest signs up or in, what that browser kept (subscriptions, groups, history with where each video was left, playlists, likes, Watch later, the music lists) moves into the account.

On a public instance, to keep the sign-up page but let people in without an account too, change the sign-up wall in your Caddyfile so a browser with the `th_guest` cookie passes, and answer `/y/guest-mode`: the sign-up page then shows a "Continue without an account" button that sets the cookie (their library stays in their browser). They can sign in later from the account menu; that button needs server and web app 3.1 or newer.

```
	@member {
		not path /signup /login /y/* /api/p/auth/* /api/p/health /api/p/admin/stats /robots.txt
		not header Cookie *th_guest=1*
	}
	handle /y/guest-mode {
		respond 204
	}
```

A worker box with a monthly allowance of its own sets `TUBEHAUS_EGRESS_TX` and `TUBEHAUS_EGRESS_HARD_GB` in its .env: past that, its workers say so and the main server sends nobody there until the next month.

To add or take away workers without restarting the main server, keep the list in a file instead: mount a folder into the `tubehaus` service, set `TUBEHAUS_WORKERS_FILE` to the file's path inside it (the same list, commas or one per line, `#` for notes), and edit the file; it is read again within 30 seconds. On a worker box, `/w5`, `/w6` ... reach the containers `w5`, `w6` ... with no change to its Caddyfile.

**Many workers on one box.** `python3 deploy/box.py 30 > deploy/box.yml` writes a compose file in which thirty workers are one program: a worker nobody watches on takes about 10 MB, where a whole server for each took 500. Each has a WARP tunnel of its own in the machine's kernel (WireGuard, Linux 5.6 or newer), so no WARP program runs beside it. Start it with `docker compose --env-file .env -f deploy/docker-compose.worker.yml -f deploy/box.yml up -d caddy box`. The workers' names and addresses stay the same, and what a viewer took up is given back two minutes after they left. Needs Docker Compose 2.24 or newer.

**As containers of their own.** Most of a worker's memory goes into making YouTube's tokens. Those can be shared: `python3 deploy/more-workers.py 30 > deploy/workers.yml` writes a compose file for 30 workers in which `w1` and `w2` make the tokens (about 600 MB each) and the other 28 borrow them (about 100 to 150 MB each). Start them a few at a time, with `-f deploy/workers.yml --profile more` added to the command, then add them to the main server's list. Past some 25, raise Linux's limit first, or WARP restarts itself over and over at full CPU: `sudo sysctl fs.inotify.max_user_instances=2048` (and in `/etc/sysctl.d/`). On a setup of your own: `HT_SABR_SHARE=3034` on the server that makes them, `HT_SABR_MINTER=http://<that server>:3034` on the others (several, by commas). Keep that port inside your own network; it has no password.

The same file can hold the routes, in a line of its own: `routes na=ca*,de*;eu=de*,ca*;as=kr*,de*,self`.

When a box's processor is 70% busy, new viewers go to the next group on their route until it has room again (`HT_WORKER_BUSY`, `0` turns it off). So put a big, distant box after a small, near one.

With servers in more than one place, viewers can also pick one themselves: Settings > Playback > Video server (automatic, Asia, Europe, Americas; only the regions whose route starts at a different server are offered).

A worker that stops answering is skipped until it does again. A worker answers only stream requests and the main server's (by its key); everything else gets 404. Live streams stay on the main server.

**Public instances**

| Address | Region | Limits | Run by |
|---|---|---|---|
| *none listed yet* | | | |

Running one? [Add it here](https://github.com/biolend83/tubehaus/issues/new?template=public_instance.yml) (or in the [discussion](https://github.com/biolend83/tubehaus/discussions/18)) so others can find it.

</details>
