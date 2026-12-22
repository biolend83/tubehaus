#!/usr/bin/env python3
"""Many stream workers on one box: prints a compose file to use next to docker-compose.worker.yml.

    python3 deploy/more-workers.py 30 > deploy/workers.yml
    docker compose --env-file .env -f deploy/docker-compose.worker.yml -f deploy/workers.yml --profile more up -d

w1 and w2 make the tokens (about 600 MB each); every other worker borrows theirs and takes about 150 MB. Each has its
own WARP registration. --checkout: the server code from this checkout instead of the image's.
"""
import sys

MAKERS = 2            # two, so one can restart while the other answers
PORT = 3034


def compose(n, checkout=False, disk_mb=800):
    out = ["services:"]
    for i in range(1, n + 1):
        out.append("  w%d:" % i)
        if i > 8:     # w1 ... w8 are in docker-compose.worker.yml
            out += ["    extends: {file: docker-compose.worker.yml, service: w8}", "    profiles: [more]"]
        if checkout:
            out.append('    volumes: ["../server:/app/server:ro"]')
        if i > MAKERS:
            out.append("    mem_limit: ${TUBEHAUS_LIGHT_MEM:-500m}")
        out.append("    environment:")
        if i > 8:
            out += ["      HT_WORKER_ID: ${TUBEHAUS_WORKER_ID}%d" % i,
                    "      HT_WORKER_URL: https://${TUBEHAUS_WORKER_SITE}/w%d" % i,
                    "      HT_EGRESS_FILE: /egress/w%d.json" % i]
        out.append('      HT_SABR_DISK_MB: "%d"' % disk_mb)
        if i <= MAKERS:
            out.append('      HT_SABR_SHARE: "%d"' % PORT)
        else:         # half ask w1 first, half w2
            order = [(i + k) % MAKERS + 1 for k in range(MAKERS)]
            out.append("      HT_SABR_MINTER: " + ",".join("http://w%d:%d" % (m, PORT) for m in order))
    return "\n".join(out) + "\n"


if __name__ == "__main__":
    args = [a for a in sys.argv[1:] if a != "--checkout"]
    if len(args) != 1 or not args[0].isdigit() or not 3 <= int(args[0]) <= 99:
        sys.exit(__doc__)
    sys.stdout.write(compose(int(args[0]), "--checkout" in sys.argv))
