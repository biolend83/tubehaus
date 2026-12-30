#!/usr/bin/env python3
"""Many stream workers on one box as ONE program (server/box.py): prints the compose file to use next to
docker-compose.worker.yml, whose own w1 ... w4 then stay off.

    python3 deploy/box.py 30 > deploy/box.yml
    docker compose --env-file .env -f deploy/docker-compose.worker.yml -f deploy/box.yml up -d caddy box

The workers keep their names and addresses (ca1 ... ca30 at /w1 ... /w30), so the main server needs no change. Each has a
WARP tunnel of its own in the machine's kernel (server/ways.py; Linux 5.6 or newer, which every current distribution has).
The registrations are kept in the volume "box" and stay when the container is made anew.
--from 21: w21, w22, ... instead, to put them beside workers that already run and let those finish.
--checkout: the code from this checkout instead of the image's.
"""
import sys


def compose(n, checkout=False, disk_mb=6000, first=1):
    out = ["services:",
           "  caddy:",
           "    environment:",
           "      TUBEHAUS_WORKER_HOST: \"box:310\"",
           "      TUBEHAUS_WORKER_PORT: \"\"",
           "  box:",
           "    extends: {file: docker-compose.worker.yml, service: w1}",
           "    entrypoint: [python3, /app/server/box.py]",
           # for the tunnels and for Cloudflare's client while it registers; the workers themselves run without any
           "    cap_drop: [ALL]",
           "    cap_add: !override [NET_ADMIN, NET_RAW, DAC_OVERRIDE, KILL]",
           "    sysctls: {net.ipv6.conf.all.disable_ipv6: \"0\", net.ipv6.conf.default.disable_ipv6: \"0\"}",
           "    stop_grace_period: 10s",
           "    mem_limit: ${TUBEHAUS_BOX_MEM:-%dm}" % (1500 + 90 * n),
           "    pids_limit: %d" % (1000 + 300 * n),
           "    volumes:",
           "      - box:/data"]
    if checkout:
        out.append("      - ../server:/app/server:ro")
    out += ["    environment:",
            "      HT_BOX_WORKERS: \"%d\"" % n,
            "      HT_BOX_FROM: \"%d\"" % first,
            "      HT_BOX_ID: ${TUBEHAUS_WORKER_ID}",
            "      HT_BOX_URL: https://${TUBEHAUS_WORKER_SITE}",
            "      HT_BOX_EGRESS: /egress",
            "      HT_STATE: /data",
            "      HT_BOX_DISK_MB: \"%d\"" % disk_mb,
            "      MALLOC_ARENA_MAX: \"2\"",
            "      MALLOC_TRIM_THRESHOLD_: \"131072\"",
            "volumes:",
            "  box:"]
    return "\n".join(out) + "\n"


if __name__ == "__main__":
    args = [a for a in sys.argv[1:] if a != "--checkout"]
    first = "1"
    if "--from" in args[:-1]:
        i = args.index("--from")
        first = args[i + 1]
        del args[i:i + 2]
    if len(args) != 1 or not (args[0] + first).isdigit() or int(first) < 1 or not 1 <= int(args[0]) <= 100 - int(first):
        sys.exit(__doc__)
    sys.stdout.write(compose(int(args[0]), "--checkout" in sys.argv, first=int(first)))
