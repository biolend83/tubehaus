#!/usr/bin/env bash
# A TubeHaus LXC container on a Proxmox VE host: makes an unprivileged Debian 12 container and installs
# TubeHaus in it with deploy/lxc.sh. Run as root in the Proxmox host's shell:
#   bash -c "$(curl -fsSL https://raw.githubusercontent.com/biolend83/tubehaus/main/deploy/proxmox.sh)"
#
# Settings (environment variables, before "bash"); the defaults suit most single-node setups:
#   CTID=<next free id>   STORAGE=local-lvm   DISK=8 (GB)   CORES=2   RAM=1024 (MB)   BRIDGE=vmbr0
#   TEMPLATE_STORAGE=local   CT_HOSTNAME=tubehaus   TUBEHAUS_PORT=8080
#   TUBEHAUS_WARP=1   YouTube through Cloudflare WARP; passes /dev/net/tun into the container for it
# Update later from inside the container: pct exec <id> -- bash -c "curl -fsSL .../deploy/lxc.sh | bash"
set -euo pipefail

command -v pct >/dev/null || { echo "Run this on a Proxmox VE host (pct not found)"; exit 1; }
[ "$(id -u)" = 0 ] || { echo "Run this as root"; exit 1; }

CTID="${CTID:-$(pvesh get /cluster/nextid)}"
STORAGE="${STORAGE:-local-lvm}"
TEMPLATE_STORAGE="${TEMPLATE_STORAGE:-local}"
DISK="${DISK:-8}"
CORES="${CORES:-2}"
RAM="${RAM:-1024}"
BRIDGE="${BRIDGE:-vmbr0}"
NAME="${CT_HOSTNAME:-tubehaus}"
PORT="${TUBEHAUS_PORT:-8080}"
WARP="${TUBEHAUS_WARP:-0}"
SCRIPT=https://raw.githubusercontent.com/biolend83/tubehaus/main/deploy/lxc.sh

echo "== Debian 12 template"
pveam update >/dev/null
TPL=$(pveam available --section system | awk '{print $2}' | grep '^debian-12-standard' | sort -V | tail -1)
[ -n "$TPL" ] || { echo "No Debian 12 template found (pveam available)"; exit 1; }
pveam list "$TEMPLATE_STORAGE" | grep -q "$TPL" || pveam download "$TEMPLATE_STORAGE" "$TPL" >/dev/null

echo "== container $CTID ($NAME)"
pct create "$CTID" "$TEMPLATE_STORAGE:vztmpl/$TPL" \
  --hostname "$NAME" --cores "$CORES" --memory "$RAM" --swap 512 \
  --rootfs "$STORAGE:$DISK" --net0 "name=eth0,bridge=$BRIDGE,ip=dhcp" \
  --unprivileged 1 --features nesting=1 --onboot 1 --ostype debian >/dev/null

if [ "$WARP" = "1" ]; then
  # WARP's client wants the TUN device even in proxy mode
  cat >> "/etc/pve/lxc/$CTID.conf" <<CONF
lxc.cgroup2.devices.allow: c 10:200 rwm
lxc.mount.entry: /dev/net/tun dev/net/tun none bind,create=file
CONF
fi

pct start "$CTID"
echo "== waiting for the network"
for i in $(seq 1 60); do pct exec "$CTID" -- sh -c "getent hosts github.com >/dev/null" 2>/dev/null && break; sleep 1; done

pct exec "$CTID" -- bash -c "apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq curl ca-certificates >/dev/null"
pct exec "$CTID" -- env TUBEHAUS_PORT="$PORT" TUBEHAUS_WARP="$WARP" bash -c "curl -fsSL $SCRIPT | bash"

echo
echo "Container $CTID is ready. Console: pct enter $CTID"
