#!/bin/sh
# One worker's address on a box whose workers run in one program (server/box.py): WARP in proxy mode and nothing else.
# Its proxy listens inside this container only; the kernel hands port 40001 on to it, so no program sits in between.
# The box's program asks for another address through a pipe (HT_EXIT_CTL): "again <word>" reconnects, "new <word>" takes
# a new registration, and the word in <pipe>.done says it is over.
W="warp-cli --accept-tos"
P=${HT_EXIT_CTL:-/ctl/x1}
rm -f "$P" "$P.done"          # the pipe is there once WARP is: the box's program goes by that

MALLOC_ARENA_MAX=2 MALLOC_MMAP_THRESHOLD_=65536 MALLOC_TRIM_THRESHOLD_=131072 warp-svc >/dev/null 2>&1 &
S=$!
for i in $(seq 1 30); do $W status >/dev/null 2>&1 && break; sleep 1; done

setup() {
  $W registration show >/dev/null 2>&1 || $W registration new
  $W mode proxy
  $W proxy port 40000
  $W connect
}
setup >/dev/null

nft -f - <<'N' || exit 1
table ip box {
  chain in { type nat hook prerouting priority -100; tcp dport 40001 dnat to 127.0.0.1:40000; }
  chain back { type nat hook input priority 100; tcp dport 40000 snat to 127.0.0.1; }
}
N

for i in $(seq 1 40); do
  curl -s -m 5 -x http://127.0.0.1:40000 https://www.cloudflare.com/cdn-cgi/trace | grep -q "^warp=on" && echo "WARP is on" && break
  sleep 1
done

# without WARP there is nothing here: the container ends, and docker starts it again
( while kill -0 $S 2>/dev/null; do sleep 30; done; kill $$ ) &

mkfifo -m 600 "$P"
exec 3<>"$P"
while read -r order word <&3; do
  case $order in
    again) $W disconnect; sleep 1; $W connect ;;
    new) $W registration delete; setup ;;
    *) continue ;;
  esac >/dev/null 2>&1
  echo "$word" >"$P.done"
done
