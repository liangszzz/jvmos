#!/usr/bin/env bash
# V0: boot + idle footprint, jvmos (microvm) vs stock Ubuntu 24.04 (MACHINE=ubuntu), same JRE/app/agent.
# Usage: MACHINE=microvm|ubuntu bench/v0-boot.sh [runs=5]
# Per run: launch -> first HTTP 200 (ready_ms); then idle 60 s and sample QEMU RSS every 5 s
# (Ubuntu keeps starting services after the app is up); guest MemTotal-MemAvailable; QEMU CPU
# time during the idle minute (background noise of the guest OS); /exit -> QEMU gone (stop_ms).
set -uo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd)
RUNS=${1:-5} MACHINE=${MACHINE:-microvm} IDLE=${IDLE:-60}
PORT=18084 MPORT=19104
JOPTS=${JOPTS:--XX:+UseG1GC,-Xms16m,-Xmx700m,-XX:MinHeapFreeRatio=10,-XX:MaxHeapFreeRatio=20,-javaagent:/app/jvmos-agent.jar}
RES=$JVMOS/bench/results/v0; mkdir -p "$RES"
CSV=$RES/boot-$MACHINE.csv
echo "run,ready_ms,rss_ready_mib,rss_idle_end_mib,guest_used_mib,idle_cpu_ms,procs,stop_ms" > "$CSV"
HZ=$(getconf CLK_TCK)
get() { curl -fs --max-time 2 "http://127.0.0.1:$PORT/$1"; }
for i in $(seq 1 "$RUNS"); do
  t0=$(date +%s%N)
  MEM=1G MACHINE=$MACHINE PORT=$PORT MPORT=$MPORT JOPTS=$JOPTS "$JVMOS/run.sh" > "$RES/boot-$MACHINE.console.log" 2>&1 < /dev/null &
  Q=$!
  ready=""
  for _ in $(seq 1 6000); do
    curl -fs -o /dev/null --max-time 0.05 "http://127.0.0.1:$PORT/" && { ready=$(( ($(date +%s%N) - t0) / 1000000 )); break; }
    kill -0 $Q 2>/dev/null || break; sleep 0.01
  done
  [ -z "$ready" ] && { echo "$i,FAIL"; tail -20 "$RES/boot-$MACHINE.console.log"; kill $Q 2>/dev/null; wait $Q; continue; }
  rss0=$(( $(ps -o rss= -p $Q) / 1024 ))
  c0=$(awk '{print $14+$15}' /proc/$Q/stat)
  sleep "$IDLE"
  c1=$(awk '{print $14+$15}' /proc/$Q/stat)
  rss1=$(( $(ps -o rss= -p $Q) / 1024 ))
  mi=$(get "cat?p=/proc/meminfo")
  used=$(( ($(awk '/^MemTotal:/{print $2}' <<<"$mi") - $(awk '/^MemAvailable:/{print $2}' <<<"$mi")) / 1024 ))
  procs=$(get "cat?p=/proc/loadavg" | awk '{split($4,a,"/"); print a[2]}')
  t1=$(date +%s%N); get exit > /dev/null
  for _ in $(seq 1 3000); do kill -0 $Q 2>/dev/null || break; sleep 0.01; done
  stop=$(( ($(date +%s%N) - t1) / 1000000 )); kill $Q 2>/dev/null; wait $Q 2>/dev/null
  echo "$i,$ready,$rss0,$rss1,$used,$(( (c1 - c0) * 1000 / HZ )),$procs,$stop" | tee -a "$CSV"
done
