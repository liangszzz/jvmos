#!/usr/bin/env bash
# E9 step 1: one sbapp VM, a 300 MiB batch, then RECLAIM; full GC vs concurrent cycle (ExplicitGCInvokesConcurrent).
# Usage: bench/e9-single.sh NAME [extra JVM opt]
set -uo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd); . $JVMOS/env.sh
G1=-XX:+UseG1GC,-Xms16m,-Xmx700m,-XX:MinHeapFreeRatio=10,-XX:MaxHeapFreeRatio=20,-javaagent:/app/jvmos-agent.jar${2:+,$2}
LOG=/tmp/e9-$1.log
MEM=1G PORT=18099 MPORT=19199 SYSIMG=$JVMOS/out/system-sb.erofs JOPTS=$G1 $JVMOS/run.sh > $LOG 2>&1 < /dev/null &
P=$!
for _ in $(seq 600); do grep -qa JVMOS_APP_READY $LOG && break; sleep 0.05; done
ag() { exec 3<>/dev/tcp/127.0.0.1/19199; printf "%s\n" "$1" >&3; timeout 30 head -1 <&3; exec 3<&-; }
rss() { echo $(( $(ps -o rss= -p $P) / 1024 )); }
sleep 2; echo "idle: rss=$(rss) $(ag STAT)"
curl -s -o /dev/null "http://127.0.0.1:18099/api/batch?mb=300&secs=4" & B=$!
# background light traffic like E8 so young GCs keep happening
( for _ in $(seq 400); do curl -s -o /dev/null "http://127.0.0.1:18099/api/report?kb=2048"; sleep 0.02; done ) &
L=$!
sleep 2; echo "during batch: rss=$(rss) $(ag STAT)"; wait $B
for i in 1 2 3 4 5 6; do sleep 0.5; echo "after batch +${i}x0.5s: rss=$(rss) $(ag STAT)"; done
echo "after batch: rss=$(rss) $(ag STAT)"
echo "RECLAIM: $(ag RECLAIM)"
for s in 0 1 3; do sleep $s; echo "+${s}s rss=$(rss) $(ag STAT)"; done
kill $L; curl -s -o /dev/null --max-time 2 http://127.0.0.1:18099/api/exit; sleep 2; kill -9 $P 2>/dev/null
grep -a "Pause\|Concurrent" $LOG | tail -5
