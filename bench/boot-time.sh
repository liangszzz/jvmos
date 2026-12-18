#!/usr/bin/env bash
# Measure: QEMU launch -> first successful HTTP response, plus guest-side timestamps and host RSS.
# Usage: bench/boot-time.sh [runs]   (default 5)
set -uo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd)
RUNS=${1:-5}
PORT=18080
RES=$JVMOS/bench/results
mkdir -p "$RES"
CSV=$RES/boot-${MACHINE:-microvm}-$(date +%Y%m%d-%H%M%S).csv
echo "run,http_ready_ms,kernel_uptime_s,jvm_uptime_ms,host_rss_mib,image_mib,kernel_mib" > "$CSV"
MACHINE=${MACHINE:-microvm}
if [ "$MACHINE" = microvm ]; then IMGF="$JVMOS/out/initrd.lz4 $JVMOS/out/system.erofs"; KF=$JVMOS/out/vmlinux-tiny; else IMGF=$JVMOS/out/jvmos.cpio.gz; KF=$JVMOS/out/bzImage-full; fi
IMG=$(du -cm $IMGF | tail -1 | cut -f1)
KER=$(du -m "$KF" | cut -f1)

for i in $(seq 1 "$RUNS"); do
  LOGF=$(mktemp)
  t0=$(date +%s%N)
  MACHINE=$MACHINE PORT=$PORT "$JVMOS/run.sh" > "$LOGF" 2>&1 < /dev/null &
  QPID=$!
  ready=""
  for _ in $(seq 1 3000); do
    if curl -fs -o /dev/null --max-time 0.05 "http://127.0.0.1:$PORT/"; then ready=$(( ($(date +%s%N) - t0) / 1000000 )); break; fi
    sleep 0.005
  done
  sleep 0.5
  rss=$(( $(ps -o rss= -p "$QPID" 2>/dev/null || echo 0) / 1024 ))
  curl -fs -o /dev/null --max-time 2 "http://127.0.0.1:$PORT/exit" || true
  wait "$QPID" 2>/dev/null
  line=$(grep -a JVMOS_APP_READY "$LOGF" | tr -d '\r')
  ku=$(sed -nE 's/.*kernel_uptime=([0-9.]+)s.*/\1/p' <<<"$line")
  ju=$(sed -nE 's/.*jvm_uptime=([0-9]+)ms.*/\1/p' <<<"$line")
  echo "$i,${ready:-FAIL},${ku:-?},${ju:-?},$rss,$IMG,$KER" | tee -a "$CSV"
  [ -z "$ready" ] && { echo "--- console log ---"; tail -40 "$LOGF"; }
  rm -f "$LOGF"
done
echo "saved: $CSV"
