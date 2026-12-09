#!/usr/bin/env bash
# TubeHaus server in an LXC container (Proxmox, Incus/LXD) or any Debian/Ubuntu machine, without Docker.
# Run as root inside a Debian 12/13 or Ubuntu 22.04+ container:
#   curl -fsSL https://raw.githubusercontent.com/biolend83/tubehaus/main/deploy/lxc.sh | bash
# then open http://<the container's address>:8080, or connect the TubeHaus apps to it.
# Run it again to update. On a Proxmox host, deploy/proxmox.sh makes the container and runs this in it.
#
# Settings (environment variables, before "bash"):
#   TUBEHAUS_PORT=8080     the port the web app and the apps use
#   TUBEHAUS_WARP=1        send YouTube's traffic through Cloudflare WARP (proxy mode), as the Docker image does.
#                          Off by default: from a home connection YouTube needs no detour. In an unprivileged
#                          Proxmox container WARP needs /dev/net/tun passed in (deploy/proxmox.sh does it)
# Logs: journalctl -u tubehaus -u caddy. Settings later: /etc/tubehaus.env, then: systemctl restart tubehaus
set -euo pipefail

DIR=/opt/tubehaus
STATE=/var/lib/tubehaus
VENV=/opt/tubehaus-venv
PORT="${TUBEHAUS_PORT:-8080}"
WARP="${TUBEHAUS_WARP:-0}"
export DEBIAN_FRONTEND=noninteractive

[ "$(id -u)" = 0 ] || { echo "Run this as root (inside the container: pct enter <id>)"; exit 1; }
. /etc/os-release
case "${ID:-}" in debian|ubuntu) ;; *) echo "This script is for Debian or Ubuntu (found: ${ID:-unknown})"; exit 1 ;; esac

echo "== packages"
apt-get update -qq
apt-get install -y -qq --no-install-recommends ca-certificates curl gnupg git unzip python3 python3-venv ffmpeg \
  debian-keyring debian-archive-keyring apt-transport-https >/dev/null 2>&1 || \
apt-get install -y -qq --no-install-recommends ca-certificates curl gnupg git unzip python3 python3-venv ffmpeg apt-transport-https >/dev/null

# Caddy from its own repository (Debian's is years behind)
if ! command -v caddy >/dev/null; then
  echo "== Caddy"
  curl -fsSL https://dl.cloudsmith.io/public/caddy/stable/gpg.key | gpg --dearmor --yes -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg
  curl -fsSL https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt > /etc/apt/sources.list.d/caddy-stable.list
  apt-get update -qq && apt-get install -y -qq caddy >/dev/null
fi

# Deno: yt-dlp solves YouTube's JavaScript challenges with it, and the server's SABR helper runs on it
if ! [ -x /usr/local/bin/deno ]; then
  echo "== Deno"
  curl -fsSL https://deno.land/install.sh | DENO_INSTALL=/usr/local sh -s -- -y --no-modify-path >/dev/null
fi

echo "== yt-dlp (live streams)"
[ -x "$VENV/bin/pip" ] || python3 -m venv "$VENV"
"$VENV/bin/pip" install -q --upgrade "yt-dlp[default]"

echo "== TubeHaus"
if [ -d "$DIR/.git" ]; then git -C "$DIR" pull -q --ff-only; else git clone -q --depth 1 https://github.com/biolend83/tubehaus "$DIR"; fi
mkdir -p "$STATE"

PROXY=""
ROTATE=0
if [ "$WARP" = "1" ]; then
  echo "== Cloudflare WARP (proxy mode)"
  if ! command -v warp-cli >/dev/null; then
    curl -fsSL https://pkg.cloudflareclient.com/pubkey.gpg | gpg --dearmor --yes -o /usr/share/keyrings/cloudflare-warp-archive-keyring.gpg
    echo "deb [signed-by=/usr/share/keyrings/cloudflare-warp-archive-keyring.gpg] https://pkg.cloudflareclient.com/ ${VERSION_CODENAME} main" \
      > /etc/apt/sources.list.d/cloudflare-client.list
    apt-get update -qq && apt-get install -y -qq cloudflare-warp >/dev/null
  fi
  systemctl enable --now warp-svc >/dev/null 2>&1 || true
  W="warp-cli --accept-tos"
  for i in $(seq 1 30); do $W status >/dev/null 2>&1 && break; sleep 1; done
  $W registration show >/dev/null 2>&1 || $W registration new >/dev/null
  # proxy mode BEFORE connect, or WARP takes over all of the container's routing
  $W mode proxy >/dev/null
  $W proxy port 40000 >/dev/null
  $W connect >/dev/null
  ok=0
  for i in $(seq 1 40); do
    if curl -s -m 5 -x http://127.0.0.1:40000 https://www.cloudflare.com/cdn-cgi/trace | grep -q "^warp=on"; then ok=1; break; fi
    sleep 1
  done
  if [ "$ok" = 1 ]; then echo "WARP is on"; PROXY=127.0.0.1:40000; ROTATE=1
  else echo "WARP didn't connect (in an unprivileged container it needs /dev/net/tun); going on without it"; fi
fi

# the server's settings: kept when the script runs again, except the ones this script decides
ENVF=/etc/tubehaus.env
touch "$ENVF"
setenv() { grep -q "^$1=" "$ENVF" && sed -i "s#^$1=.*#$1=$2#" "$ENVF" || echo "$1=$2" >> "$ENVF"; }
setenv HT_BIND 127.0.0.1
setenv HT_PORT 3010
setenv HT_STATE "$STATE"
setenv HT_YT_PROXY "$PROXY"
setenv HT_WARP_ROTATE "$ROTATE"
setenv HT_YTDLP "$VENV/bin/yt-dlp"
setenv HT_DENO /usr/local/bin/deno
setenv HT_JS /usr/local/bin/deno
setenv HT_DOWNLOAD_DIR "$STATE/dl"
setenv DENO_DIR "$STATE/deno"

cat > /etc/systemd/system/tubehaus.service <<UNIT
[Unit]
Description=TubeHaus server
After=network-online.target warp-svc.service
Wants=network-online.target

[Service]
EnvironmentFile=$ENVF
WorkingDirectory=$DIR
ExecStart=/usr/bin/python3 $DIR/server/tubehaus_server.py
Restart=always
RestartSec=3
User=tubehaus
Group=tubehaus

[Install]
WantedBy=multi-user.target
UNIT
id tubehaus >/dev/null 2>&1 || useradd --system --home-dir "$STATE" --shell /usr/sbin/nologin tubehaus
chown -R tubehaus:tubehaus "$STATE"

# the Docker image's Caddyfile, pointed at this checkout's web app and the server on this machine
sed -e "s#/srv/web#$DIR/web#g" "$DIR/deploy/Caddyfile.docker" > /etc/caddy/Caddyfile
mkdir -p /etc/systemd/system/caddy.service.d
cat > /etc/systemd/system/caddy.service.d/tubehaus.conf <<DROP
[Service]
Environment=TUBEHAUS_SERVER=127.0.0.1:3010
Environment=TUBEHAUS_SITE=:$PORT
DROP

systemctl daemon-reload
systemctl enable tubehaus caddy >/dev/null 2>&1
systemctl restart tubehaus caddy

for i in $(seq 1 20); do curl -fs -o /dev/null "http://127.0.0.1:$PORT/api/p/health" && break; sleep 1; done
IP=$(hostname -I 2>/dev/null | awk '{print $1}')
echo
echo "TubeHaus is running: http://${IP:-CONTAINER-ADDRESS}:$PORT"
echo "Open it on any device at home, or enter that address in the apps under Settings → TubeHaus server."
echo "Before you open it to the internet, set up sign-in on its Settings page (accounts)."
echo "Update: run the same command again. Logs: journalctl -u tubehaus -f"
