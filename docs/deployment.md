## How it fits together

```
browser ──► Caddy ─┬─ /y/*, page navigations ──► web/ (the app)
                   └─ everything else ─────────► TubeHaus server
                                                   │  library, live streams, captions, downloads,
                                                   │  and its own YouTube engine (/api/v1/*,
                                                   │  video streams, captions, pictures)
                                                   ▼
                                       Cloudflare WARP (proxy mode)
                                                   │
                                                YouTube
```

The engine asks YouTube the way YouTube's own apps do: lists (search, channels, playlists, comments) from the web client, the video streams from the visionOS client (plain addresses, no PO token) or over SABR when that one is refused, and the exact upload time and category from the web player, over kept-open, compressed connections. It answers in Invidious' API shapes (`/api/v1/videos`, `/api/v1/search`, ...; `?local=true` included), so tools that speak that API can use it too. Streams, captions and pictures come through the server, so the viewer's browser only ever talks to it. More in [How TubeHaus is put together](architecture.md#how-tubehaus-is-put-together).

### On a spare Android phone

An old phone on its charger can be the household's server: no root, no Docker, just [Termux](https://f-droid.org/packages/com.termux/) (from F-Droid). In Termux:

```sh
curl -fsSL https://raw.githubusercontent.com/biolend83/tubehaus/main/deploy/termux.sh | bash
```

It installs Python, Caddy and Node.js, starts TubeHaus on port 8080 and prints the address to open from the other devices (or to enter in the apps' Settings → TubeHaus server). Run the same line again to update. With [Termux:Boot](https://f-droid.org/packages/com.termux.boot/) it starts again after the phone restarts. There is no WARP client on a phone, so YouTube sees the phone's own connection; let Termux run without battery limits in Android's settings.

### In a Proxmox LXC container (no Docker)

On a Proxmox VE host, this makes an unprivileged Debian 12 container (2 cores, 1 GB RAM, 8 GB disk) and installs TubeHaus in it. Run it in the host's shell:

```sh
bash -c "$(curl -fsSL https://raw.githubusercontent.com/biolend83/tubehaus/main/deploy/proxmox.sh)"
```

In a container you already have (Proxmox, Incus/LXD), or on any Debian 12/13 or Ubuntu 22.04+ machine, run this as root instead:

```sh
curl -fsSL https://raw.githubusercontent.com/biolend83/tubehaus/main/deploy/lxc.sh | bash
```

It installs Python, Caddy, Deno and yt-dlp, runs TubeHaus as a systemd service on port 8080, and prints the address. Run the same line again to update. Settings live in `/etc/tubehaus.env`, logs in `journalctl -u tubehaus`.

YouTube sees your own connection by default. Put `TUBEHAUS_WARP=1` before `bash` to send it through Cloudflare WARP, as the Docker image does. `proxmox.sh` then passes `/dev/net/tun` into the container for it. `proxmox.sh` also takes `CTID`, `STORAGE`, `DISK`, `CORES`, `RAM`, `BRIDGE` and `CT_HOSTNAME`.

## Manual setup

<details>
<summary><b>Without Docker: Python, Caddy or nginx, and the WARP client</b></summary>

You need a Linux server with Python 3.10+ and [Caddy](https://caddyserver.com) (or nginx).

**1. Cloudflare WARP in proxy mode.** Install the official client ([pkg.cloudflareclient.com](https://pkg.cloudflareclient.com)), then **set proxy mode before connecting**, or the whole server's routing moves into WARP:

```sh
warp-cli --accept-tos registration new
warp-cli --accept-tos mode proxy        # listens on 127.0.0.1:40000
warp-cli --accept-tos connect
curl -x http://127.0.0.1:40000 https://www.cloudflare.com/cdn-cgi/trace   # warp=on
```

(Unofficial WARP clients such as `wgcf` get rate-limited by Cloudflare; use the official one.)

**2. The TubeHaus server.**

```sh
git clone https://github.com/biolend83/tubehaus /opt/tubehaus
cd /opt/tubehaus && cp .env.example .env    # edit it
sudo cp deploy/tubehaus.service /etc/systemd/system/ && sudo systemctl enable --now tubehaus
```

Optional extras:
- **Live streams:** [yt-dlp](https://github.com/yt-dlp/yt-dlp) with the [bgutil-ytdlp-pot-provider](https://github.com/Brainicism/bgutil-ytdlp-pot-provider) plugin (PO tokens keep live URLs alive)
- **Live captions:** build whisper.cpp and download `ggml-base-q5_1.bin`; set `HT_WHISPER_BIN` / `HT_WHISPER_MODEL`
- **Offline save:** `ffmpeg`

**3. Caddy or nginx.** Copy `web/` to `/srv/tubehaus/web` and adapt [`deploy/Caddyfile.example`](../deploy/Caddyfile.example). For nginx, start from [`deploy/nginx.conf.example`](../deploy/nginx.conf.example) and replace the hostname, certificate paths and upstream addresses; it keeps video streams, long polls and downloads unbuffered with extended timeouts.

Without `HT_ACCOUNTS=1`, anyone who can open it shares the same library: put your own login in front (Caddy `basic_auth`, or `forward_auth` to Authelia / Authentik / a passkey gate) before exposing it. Set `window.TUBEHAUS_LOGIN_URL` in `index.html` if expired sessions should be sent to your login page.

</details>
