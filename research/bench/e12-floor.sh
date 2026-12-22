#!/usr/bin/env bash
# E12: idle footprint of one sbapp VM. Usage: e12-floor.sh NAME [extra JVM opts, comma-separated] ; env THREADS
set -uo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd); cd $JVMOS; . env.sh
G1=-XX:+UseG1GC,-Xms16m,-Xmx700m,-XX:MinHeapFreeRatio=10,-XX:MaxHeapFreeRatio=20,-javaagent:/app/jvmos-agent.jar,-XX:NativeMemoryTracking=summary${2:+,$2}
LOG=/tmp/e12-$1.log
MEM=1G PORT=18099 MPORT=19199 SYSIMG=${SYSIMG:-out/system-sb.erofs} JOPTS=$G1 ./run.sh > $LOG 2>&1 < /dev/null &
P=$!
for _ in $(seq 600); do grep -qa JVMOS_APP_READY $LOG && break; sleep 0.05; done
ag() { exec 3<>/dev/tcp/127.0.0.1/19199; printf "%s\n" "$1" >&3; timeout 10 cat <&3 | head -${2:-1}; exec 3<&-; }
# short warm-up so that request paths are loaded, then idle
for _ in $(seq 200); do curl -s -o /dev/null "http://127.0.0.1:18099/api/items?n=50"; curl -s -o /dev/null "http://127.0.0.1:18099/api/report?kb=2048"; done
curl -s -o /dev/null "http://127.0.0.1:18099/api/batch?mb=200&secs=2"
ag RECLAIM >/dev/null; sleep 8
rss() { echo $(( $(ps -o rss= -p $P) / 1024 ))  $(grep -E "RssAnon|RssFile" /proc/$(pgrep -P $P qemu-system || echo $P)/status | tr -s " " | tr "\n" " "); }
echo "== $1 qemu_rss=$(rss)"
echo "mem: $(ag MEM)"
ag "DCMD vmNativeMemory summary scale=MB" 200 | grep -E "^-|Total|committed=" | grep -E "Total:|^-" | sed "s/(reserved=[0-9]*MB, //;s/)//" | head -25
echo "dropcaches: $(ag DROPCACHES)"; sleep 4; echo "qemu_rss after drop=$(rss)"
curl -s -o /dev/null --max-time 2 http://127.0.0.1:18099/api/exit; sleep 2; kill -9 $P 2>/dev/null; true
