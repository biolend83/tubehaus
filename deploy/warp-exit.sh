#!/bin/sh
# One worker's address on a box whose workers run in one program (server/box.py): WARP in proxy mode and nothing else.
# Its proxy listens inside this container only; the kernel hands port 40001 on to it, so no program sits in between.
# The box's program asks for another address through a pipe (HT_EXIT_CTL): "again <word>" reconnects, "new <word>" takes
# a new registration, and the word in <pipe>.done says it is over. The pipe is there only while WARP works: the box goes by
# that, and sends nobody to a worker without it.
W="timeout 20 warp-cli --accept-tos"
P=${HT_EXIT_CTL:-/ctl/x1}
rm -f "$P" "$P.done"

MALLOC_ARENA_MAX=2 MALLOC_MMAP_THRESHOLD_=65536 MALLOC_TRIM_THRESHOLD_=131072 warp-svc >/dev/null 2>&1 &
S=$!
for i in $(seq 1 30); do $W status >/dev/null 2>&1 && break; sleep 1; done

on() { curl -s -m 5 -x http://127.0.0.1:40000 https://www.cloudflare.com/cdn-cgi/trace | grep -q "^warp=on"; }
setup() {
  $W registration show >/dev/null 2>&1 || $W registration new
  $W mode proxy
  $W proxy port 40000
  $W connect
}
setup >/dev/null 2>&1

nft delete table ip box 2>/dev/null       # (the container's network stays when only its program begins again)
nft -f - <<'N' || exit 1
table ip box {
  chain in { type nat hook prerouting priority -100; tcp dport 40001 dnat to 127.0.0.1:40000; }
  chain back { type nat hook input priority 100; tcp dport 40000 snat to 127.0.0.1; }
}
N

ok=
for i in $(seq 1 40); do on && ok=1 && break; sleep 1; done
[ -n "$ok" ] || { echo "WARP doesn't come up"; exit 1; }      # docker begins it again, later each time
echo "WARP is on"
mkfifo -m 600 "$P" || exit 1

# looked at every minute: WARP that has ended ends the container (docker begins it again); one that has carried nothing for
# three minutes reconnects, and after six the container begins again
(
  bad=0
  while sleep 60; do
    kill -0 $S 2>/dev/null || break
    if on || on; then bad=0; continue; fi
    bad=$((bad + 1))
    [ $bad = 3 ] && { echo "nothing goes through: reconnecting"; echo "again watch" >"$P"; }
    [ $bad -ge 6 ] && { echo "nothing goes through: beginning again"; break; }
  done
  rm -f "$P"
  kill $$
) &

exec 3<>"$P"
while read -r order word <&3; do
  case $order in
    again) $W disconnect; sleep 1; $W connect ;;
    new) $W registration delete; setup ;;
    *) continue ;;
  esac >/dev/null 2>&1
  echo "$word" >"$P.done"
done
