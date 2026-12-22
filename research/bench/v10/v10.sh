#!/usr/bin/env bash
# V10: the memory protocol with real Docker containers and a node agent (broker --discover-label).
# Usage: bench/v10/v10.sh POLICY [duration_s=180]     POLICY none | serial | parallel
# Env: MEMHIGH (slice memory.high, e.g. 2600M), PROFILE (a: 3 x E8 service | ab: 3 x E8 + 3 x report-heavy), TAG
# Containers run under jvmosv10.slice (docker --cgroup-parent, systemd driver); the slice gets MemoryHigh as a
# runtime-only property (gone at reboot). No swap for the slice (MemorySwapMax=0).
set -uo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd); . $JVMOS/env.sh; POLICY=$1 DUR=${2:-180}; PROFILE=${PROFILE:-ab}; TAG=${TAG:-$POLICY}
RES=$JVMOS/bench/results/v10; mkdir -p $RES
SLICE=jvmosv10.slice; CG=/sys/fs/cgroup/$SLICE
cleanup() { docker rm -f $(docker ps -aq --filter label=jvmos.v10) >/dev/null 2>&1; [ -d $CG ] && sudo systemctl set-property --runtime $SLICE MemoryHigh=infinity >/dev/null 2>&1; }
cleanup
G1="-XX:+UseG1GC -Xms16m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=20 -XX:+ExplicitGCInvokesConcurrent"
start() {  # name app_port agent_port xmx
  docker run -d --name $1 --label jvmos.v10=1 --label jvmos.agent=$3 --cgroup-parent=$SLICE --network host \
    -e JAVA_OPTS="$G1 -Xmx$4 -javaagent:/app/jvmos-agent.jar=$3 -Dserver.port=$2" jvmos-sbapp:v10 >/dev/null
}
N=3; for i in 1 2 3; do start v10a$i $((18090+i)) $((19190+i)) 700m; done
if [ "$PROFILE" = ab ]; then N=6; for i in 4 5 6; do start v10b$i $((18090+i)) $((19190+i)) 500m; done; fi
for c in $(docker ps --filter label=jvmos.v10 --format '{{.Names}}'); do
  for _ in $(seq 600); do docker logs $c 2>&1 | grep -q JVMOS_APP_READY && break; sleep 0.1; done
done
[ -n "${MEMHIGH:-}" ] && sudo systemctl set-property --runtime $SLICE MemoryHigh=$MEMHIGH MemoryMax=${MEMMAX:-6000M} MemorySwapMax=0
sleep 3
pids() { docker inspect -f '{{.State.Pid}}' $(docker ps -q --filter label=jvmos.v10); }
cpu() { local s=0; for p in $(pids); do s=$((s + $(awk '{print $14+$15}' /proc/$p/stat))); done; echo $s; }
stall() { sed -n 's/^some .*total=//p' $CG/memory.pressure; }
cpu0=$(cpu); stall0=$(stall)
BARGS="--hint --max-held 32 --admit-need --admit-factor 1.4 --stall-guard 10 --agent-timeout 1"
case $POLICY in
  serial)   BARGS="$BARGS --admit-serial" ;;
  parallel) BARGS="$BARGS --admit-parallel" ;;
esac
[ "$POLICY" != none ] && { python3 $JVMOS/../memory-arbiter/node-agent/arbiter.py --discover-label jvmos.agent --cg $CG --headroom ${HEADROOM:-500} $BARGS \
    --log $RES/$TAG.events.csv > $RES/$TAG.broker.log 2>&1 & BPID=$!; }
java $JVMOS/bench/LoadGen.java $RES/$TAG.a $DUR 18091 18092 18093 > $RES/$TAG.a.latency.txt 2>&1 & LA=$!
LB=""
if [ "$PROFILE" = ab ]; then
  SEED=2 ITEMS_RPS=20 REPORT_RPS=15 BATCH_GAP=20 PERIOD=40 java $JVMOS/bench/LoadGen.java $RES/$TAG.b $DUR 18094 18095 18096 > $RES/$TAG.b.latency.txt 2>&1 & LB=$!
fi
echo "t_s,cg_current_mib,cg_stall_ms" > $RES/$TAG.csv; t0=$(date +%s.%N)
while kill -0 $LA 2>/dev/null || { [ -n "$LB" ] && kill -0 $LB 2>/dev/null; }; do
  printf '%.1f,%d,%d\n' $(echo "$(date +%s.%N) - $t0" | bc) $(( $(cat $CG/memory.current) >> 20 )) $(( ($(stall) - stall0) / 1000 )) >> $RES/$TAG.csv
  sleep 0.5
done
cpu_ms=$(( ($(cpu) - cpu0) * 1000 / $(getconf CLK_TCK) ))
[ -n "${BPID:-}" ] && { kill $BPID; wait $BPID 2>/dev/null; }
cleanup
python3 - $RES/$TAG.csv $cpu_ms $TAG <<'PY'
import csv, sys
rows = list(csv.DictReader(open(sys.argv[1]))); cg = [int(r['cg_current_mib']) for r in rows]
print(f"{sys.argv[3]}: cgroup mean={sum(cg)/len(cg):.0f} peak={max(cg)} MiB  stall={int(rows[-1]['cg_stall_ms'])/1000:.1f}s  cpu={sys.argv[2]}ms")
PY
for g in a b; do [ -f $RES/$TAG.$g.latency.txt ] && { echo "[$g]"; cat $RES/$TAG.$g.latency.txt; }; done
