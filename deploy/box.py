#!/usr/bin/env python3
"""Many stream workers on one box as ONE program (server/box.py): prints the compose file to use next to
docker-compose.worker.yml, whose own w1 ... w4 then stay off.

    python3 deploy/box.py 30 > deploy/box.yml
    docker compose --env-file .env -f deploy/docker-compose.worker.yml -f deploy/box.yml up -d caddy box

The workers keep their names and addresses (ca1 ... ca30 at /w1 ... /w30), so the main server needs no change. Every
worker's WARP registration is a small container of its own, x1 ... x30, and stays when the box program starts again.
--from 21: w21, w22, ... instead, to put them beside workers that already run and let those finish.
--checkout: the code from this checkout instead of the image's.
"""
import sys


def compose(n, checkout=False, disk_mb=6000, first=1):
    each = range(first, first + n)
    out = ["services:",
           "  caddy:",
           "    environment:",
           "      TUBEHAUS_WORKER_HOST: \"box:310\"",
           "      TUBEHAUS_WORKER_PORT: \"\"",
           "  box:",
           "    extends: {file: docker-compose.worker.yml, service: w1}",
           "    entrypoint: [python3, /app/server/box.py]",
           "    cap_add: !reset []",
           "    cap_drop: [ALL]",
           "    stop_grace_period: 10s",
           "    mem_limit: ${TUBEHAUS_BOX_MEM:-%dm}" % (1500 + 90 * n),
           "    pids_limit: %d" % (1000 + 300 * n),
           "    depends_on: [%s]" % ", ".join("x%d" % i for i in each),
           "    volumes:",
           "      - box:/data",
           "      - ctl:/ctl"]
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
            "      MALLOC_TRIM_THRESHOLD_: \"131072\""]
    for i in each:
        out += ["  x%d:" % i,
                "    image: ghcr.io/biolend83/tubehaus:latest",
                "    entrypoint: [/bin/sh, /warp-exit.sh]",
                "    restart: unless-stopped",
                "    init: true",
                "    cap_drop: [ALL]",
                "    cap_add: [NET_ADMIN, NET_RAW, DAC_OVERRIDE, KILL]",
                "    security_opt: [\"no-new-privileges:true\"]",
                "    sysctls: {net.ipv4.conf.all.route_localnet: \"1\"}",
                "    environment: {HT_EXIT_CTL: /ctl/x%d}" % i,
                "    networks: [pub]",
                "    mem_limit: 300m",
                "    pids_limit: 128",
                "    logging: {driver: json-file, options: {max-size: 1m, max-file: \"2\"}}",
                "    volumes:",
                "      - ctl:/ctl"]
        if checkout:
            out.append("      - ./warp-exit.sh:/warp-exit.sh:ro")
    out += ["volumes:", "  box:", "  ctl:"]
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
