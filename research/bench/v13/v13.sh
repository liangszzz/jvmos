#!/usr/bin/env bash
# V13: application caches as elastic memory. 3 x cache service (V13Svc: E8 + a Caffeine product cache in front of a
# database) in one MemoryHigh slice, the database (V13Db) outside it, the V10b broker (parallel admission + heap check).
# Usage: bench/v13/v13.sh POLICY [duration_s=360]
#   POLICY  none    no broker (calibration when MEMHIGH is unset)
#           fixed   cache bounded at CACHEMB, unknown to the agent (today)
#           small   cache bounded at SMALLMB (the operator sized it down to make room)
#           soft    cache bounded at CACHEMB with soft values (the GC decides)
#           elastic cache registered as elastic memory; broker --kv-budget (MEMBUDGET + heap shrink)
# Env:
#   MEMHIGH  slice memory.high (unset: no limit)   TAG  result name      KVPRIO services | cheap (elastic only)
#   CACHEMB (400)  SMALLMB (100)  XMX (900m)  DELTA (0.05: miss-ratio increase counted as cheap)
#   PRODUCT_RPS (150 per service)  KEYS (200000)  ZIPF (0.9)  DBTHREADS (4)  DBMS (5)
set -uo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd); . $JVMOS/env.sh; POLICY=$1 DUR=${2:-360}; TAG=${TAG:-$POLICY}
RES=$JVMOS/bench/results/${RESDIR:-v13}; mkdir -p $RES
SLICE=jvmosv13.slice; CG=/sys/fs/cgroup/$SLICE; O=$JVMOS/out/v13; CAF=$JVMOS/lib/caffeine-3.3.1.jar
DBPORT=19400
cleanup() {
  for i in 1 2 3; do sudo systemctl stop v13svc$i >/dev/null 2>&1; sudo systemctl reset-failed v13svc$i >/dev/null 2>&1; done
  pkill -f "V13Db" 2>/dev/null; sleep 1
  [ -d $CG ] && sudo systemctl set-property --runtime $SLICE MemoryHigh=infinity >/dev/null 2>&1
}
cleanup
find $RES -maxdepth 1 -name "$TAG.*" ! -name "$TAG.summary" -delete
case $POLICY in
  small)   MODE=fixed;   CMB=${SMALLMB:-100} ;;
  soft)    MODE=soft;    CMB=${CACHEMB:-400} ;;
  elastic) MODE=elastic; CMB=${CACHEMB:-400} ;;
  *)       MODE=fixed;   CMB=${CACHEMB:-400} ;;
esac
# the database: outside the slice, its own CPUs
taskset -c 0-3 $JAVA_HOME/bin/java -Xmx256m -cp $O/classes V13Db port=$DBPORT threads=${DBTHREADS:-4} ms=${DBMS:-5} \
  log=$RES/$TAG.db.csv > $RES/$TAG.db.log 2>&1 &
DBPID=$!
G1="-XX:+UseG1GC -Xms16m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=20 -XX:+ExplicitGCInvokesConcurrent"
VMS=""
for i in 1 2 3; do
  AP=$((18100+i)) GP=$((19100+i))
  sudo systemd-run --quiet --slice=$SLICE --unit=v13svc$i --uid=$(id -u) --gid=$(id -g) \
    -p StandardOutput=file:$RES/$TAG.svc$i.log -p StandardError=file:$RES/$TAG.svc$i.err \
    taskset -c ${SVCCPUS:-8-15} $JAVA_HOME/bin/java $G1 -Xmx${XMX:-900m} -javaagent:$O/jvmos-agent.jar=$GP \
    -Xlog:disable -Xlog:all=warning:stderr -cp $O/classes:$CAF V13Svc port=$AP db=$DBPORT cache=$MODE cachemb=$CMB \
    warmmb=$CMB delta=${DELTA:-0.05} keys=${KEYS:-200000} out=$RES/$TAG.svc$i
done
for i in 1 2 3; do
  for _ in $(seq 900); do grep -q JVMOS_APP_READY $RES/$TAG.svc$i.log 2>/dev/null && break; sleep 0.2; done
  VMS="$VMS --vm v13a$i:$(systemctl show -p MainPID --value v13svc$i):$((19100+i))"
done
[ -n "${MEMHIGH:-}" ] && sudo systemctl set-property --runtime $SLICE MemoryHigh=$MEMHIGH MemoryMax=${MEMMAX:-8000M} MemorySwapMax=0
sleep 2
stall() { sed -n 's/^some .*total=//p' $CG/memory.pressure; }
stall0=$(stall)
BARGS="--hint --max-held 32 --admit-need --admit-factor 1.4 --stall-guard 10 --agent-timeout 1 --admit-parallel"
[ "$POLICY" = elastic ] && BARGS="$BARGS --kv-budget --kv-free ${KVFREE:-300} --kv-min ${KVMIN:-32} --kv-prio ${KVPRIO:-services}"
[ "$POLICY" != none ] && { taskset -c 4-7 python3 $JVMOS/../memory-arbiter/node-agent/arbiter.py $VMS --cg $CG --headroom ${HEADROOM:-500} $BARGS \
    --log $RES/$TAG.events.csv > $RES/$TAG.broker.log 2>&1 & BPID=$!; }
PRODUCT_RPS=${PRODUCT_RPS:-150} KEYS=${KEYS:-200000} ZIPF=${ZIPF:-0.9} taskset -c 4-7 \
  java $JVMOS/bench/LoadGen.java $RES/$TAG.a $DUR 18101 18102 18103 > $RES/$TAG.a.latency.txt 2>&1 & LA=$!
echo "t_s,cg_current_mib,cg_stall_ms" > $RES/$TAG.csv; t0=$(date +%s.%N)
while kill -0 $LA 2>/dev/null; do
  printf '%.1f,%d,%d\n' $(echo "$(date +%s.%N) - $t0" | bc) $(( $(cat $CG/memory.current) >> 20 )) $(( ($(stall) - stall0) / 1000 )) >> $RES/$TAG.csv
  sleep 0.5
done
[ -n "${BPID:-}" ] && { kill $BPID; wait $BPID 2>/dev/null; }
kill $DBPID 2>/dev/null
cleanup
python3 - $RES $TAG <<'PY'
import csv, sys, statistics as S
res, tag = sys.argv[1], sys.argv[2]
rows = list(csv.DictReader(open(f"{res}/{tag}.csv"))); cg = [int(r['cg_current_mib']) for r in rows]
db = [int(r['requests_per_s']) for r in csv.DictReader(open(f"{res}/{tag}.db.csv"))][30:]
hr, cm = [], []
for i in (1, 2, 3):
    c = list(csv.DictReader(open(f"{res}/{tag}.svc{i}.cache.csv")))[15:]
    hr += [float(r['hit_ratio']) for r in c]; cm += [int(r['cache_mib']) for r in c]
print(f"{tag}: cgroup mean={sum(cg)/len(cg):.0f} peak={max(cg)} MiB  stall={int(rows[-1]['cg_stall_ms'])/1000:.1f}s  "
      f"db mean={S.mean(db):.0f}/s p95={sorted(db)[int(len(db)*.95)]}/s  hit={S.mean(hr):.3f}  cache mean={S.mean(cm)/1:.0f} MiB/svc")
PY
echo "[a]"; cat $RES/$TAG.a.latency.txt
