#!/usr/bin/env bash
# Memory-return experiment: does guest memory go back to the host after a load wave?
# Usage: bench/mem-return.sh NAME REPORT(on|off) JOPTS [duration_s]
#   e.g. bench/mem-return.sh zgc on -XX:+UseZGC,-Xms16m,-Xmx700m,-XX:ZUncommitDelay=5
# Timeline: idle 5 s -> /load 400 MiB live set held 3 s -> drop -> observe until duration.
# MACHINE=ubuntu runs the V0 baseline; WARM=S waits S s after the app is ready before t=0.
# RECLAIM_AT=S : at t=S send RECLAIM to the jvmos-agent (host-triggered reclaim, experiment E2).
# Also reports QEMU CPU time (utime+stime) from app ready to the end: the cost of each policy.
# Samples every 0.5 s: QEMU RSS on the host + JVM heap and guest MemFree (from /stat).
set -uo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd)
NAME=$1 REPORT=$2 JOPTS=$3 DUR=${4:-60}
PORT=18081 MPORT=19101 LOADMB=${LOADMB:-400} RECLAIM_AT=${RECLAIM_AT:-}
RES=$JVMOS/bench/results/mem; mkdir -p "$RES"
CSV=$RES/$NAME.csv
echo "t_s,host_rss_mib,heap_used_mib,heap_committed_mib,guest_memfree_mib" > "$CSV"

MEM=1G PORT=$PORT MPORT=$MPORT REPORT=$REPORT JOPTS=$JOPTS "$JVMOS/run.sh" > "$RES/$NAME.console.log" 2>&1 < /dev/null &
QPID=$!
for _ in $(seq 1 3000); do curl -fs -o /dev/null --max-time 0.05 "http://127.0.0.1:$PORT/" && break; sleep 0.01; done
sleep "${WARM:-0}"   # V0: let a distro guest finish starting its services before t=0
QEMU=$(pgrep -P "$QPID" qemu-system || echo "$QPID")   # run.sh execs qemu, so usually the same pid

cpu() { awk '{print $14+$15}' "/proc/$QEMU/stat"; }
HZ=$(getconf CLK_TCK); cpu0=$(cpu)
reclaim() {  # one-line request to the guest agent over the forwarded control port
  exec 3<>"/dev/tcp/127.0.0.1/$MPORT" && printf 'RECLAIM\n' >&3 && timeout 30 head -1 <&3; exec 3<&-
}
t0=$(date +%s.%N); loaded=0; reclaimed=0
while :; do
  t=$(echo "$(date +%s.%N) - $t0" | bc)
  (( $(echo "$t >= $DUR" | bc) )) && break
  if [ $loaded = 0 ] && (( $(echo "$t >= 5" | bc) )); then
    curl -fs -o /dev/null --max-time 60 "http://127.0.0.1:$PORT/load?mb=$LOADMB&hold=3" & loaded=1
  fi
  if [ -n "$RECLAIM_AT" ] && [ $reclaimed = 0 ] && (( $(echo "$t >= $RECLAIM_AT" | bc) )); then
    (r=$(reclaim); echo "t=$RECLAIM_AT $r" > "$RES/$NAME.reclaim.txt") & reclaimed=1
  fi
  rss=$(( $(ps -o rss= -p "$QEMU" 2>/dev/null || echo 0) / 1024 ))
  st=$(curl -fs --max-time 0.3 "http://127.0.0.1:$PORT/stat" || true)
  hu=$(sed -nE 's/.*heap_used_mib=([0-9]+).*/\1/p' <<<"$st")
  hc=$(sed -nE 's/.*heap_committed_mib=([0-9]+).*/\1/p' <<<"$st")
  mf=$(sed -nE 's/.*guest_memfree_mib=([0-9]+).*/\1/p' <<<"$st")
  printf '%.1f,%s,%s,%s,%s\n' "$t" "$rss" "${hu:-}" "${hc:-}" "${mf:-}" >> "$CSV"
  sleep 0.5
done
cpu_ms=$(( ($(cpu) - cpu0) * 1000 / HZ ))
curl -fs -o /dev/null --max-time 2 "http://127.0.0.1:$PORT/exit" || kill "$QPID"
wait "$QPID" 2>/dev/null
peak=$(tail -n +2 "$CSV" | cut -d, -f2 | sort -n | tail -1)
end=$(tail -1 "$CSV" | cut -d, -f2)
echo "$NAME: report=$REPORT peak_rss=${peak}MiB end_rss=${end}MiB returned=$((peak - end))MiB qemu_cpu=${cpu_ms}ms  -> $CSV"
[ -f "$RES/$NAME.reclaim.txt" ] && cat "$RES/$NAME.reclaim.txt"
