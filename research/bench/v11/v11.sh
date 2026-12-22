#!/usr/bin/env bash
# V11: the node agent manages an AI service's off-heap KV budget alongside ordinary Java services.
# Usage: bench/v11/v11.sh POLICY [duration_s=360]
#   POLICY  none      no broker; AI host tier unbounded
#           fixed     broker (V10b parallel + heap check) for the services; AI host tier unbounded, not managed
#           kv        same broker + --kv-budget: the AI's budget (heap + host tier) is driven by the node
#           nohost    same broker; AI keeps no host tier (every returning conversation recomputes)
# Env: MEMHIGH (slice memory.high), TAG, USERS (AI users, default 100)
# Node: 3 x E8 Spring Boot service in Docker (profile a of V10) + 1 AI service (V11App, CPU, Qwen2.5-0.5B) as a
# host process in a child cgroup of the same slice. Services on CPUs 8-15, AI on CPUs 0-7.
set -uo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd); . $JVMOS/env.sh; POLICY=$1 DUR=${2:-360}; TAG=${TAG:-$POLICY}
RES=$JVMOS/bench/results/v11; mkdir -p $RES
SLICE=jvmosv11.slice; CG=/sys/fs/cgroup/$SLICE; AICG=$CG/v11ai
V7=$JVMOS/v7; AIPORT=19300
cleanup() {
  docker rm -f $(docker ps -aq --filter label=jvmos.v11) >/dev/null 2>&1
  pkill -f "V11App" 2>/dev/null; sleep 1
  [ -d $CG ] && sudo systemctl set-property --runtime $SLICE MemoryHigh=infinity >/dev/null 2>&1
}
cleanup
G1="-XX:+UseG1GC -Xms16m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=20 -XX:+ExplicitGCInvokesConcurrent"
start() {  # name app_port agent_port xmx
  docker run -d --name $1 --label jvmos.v11=1 --label jvmos.agent=$3 --cgroup-parent=$SLICE --network host --cpuset-cpus 8-15 \
    -e JAVA_OPTS="$G1 -Xmx$4 -javaagent:/app/jvmos-agent.jar=$3 -Dserver.port=$2" jvmos-sbapp:v11 >/dev/null
}
for i in 1 2 3; do start v11a$i $((18090+i)) $((19190+i)) 700m; done
sudo mkdir -p $AICG
case $POLICY in nohost) HB=1 ;; *) HB=8192 ;; esac
# the wrapper moves itself into the AI cgroup, then execs the JVM: every page is charged to the slice
MALLOC_MMAP_THRESHOLD_=65536 sh -c "echo \$\$ | sudo tee $AICG/cgroup.procs >/dev/null; exec taskset -c 0-7 java -Xmx512m $G1 \
  -javaagent:$JVMOS/out/v11/jvmos-agent.jar=$AIPORT --enable-native-access=ALL-UNNAMED -cp $JVMOS/out/v11/classes:$JVMOS/out/v11/jvmos-agent.jar V11App \
  lib=/data/src/llama.cpp-b13043/build-cpu/bin model=$V7/models/qwen2.5-0.5b-instruct-q8_0.gguf users=${USERS:-100} duration=$DUR \
  ramp=120 thinkmin=30 thinkmax=90 threads=8 slots=8 slotctx=1024 maxtokens=32 ctxwords=220 qmin=15 qspan=15 hostbudget=$HB \
  out=$RES/$TAG.ai" > $RES/$TAG.ai.log 2>&1 &
AIPID=$!
for c in $(docker ps --filter label=jvmos.v11 --format '{{.Names}}'); do
  for _ in $(seq 600); do docker logs $c 2>&1 | grep -q JVMOS_APP_READY && break; sleep 0.1; done
done
for _ in $(seq 600); do grep -q JVMOS_APP_READY $RES/$TAG.ai.log && break; sleep 0.2; done
[ -n "${MEMHIGH:-}" ] && sudo systemctl set-property --runtime $SLICE MemoryHigh=$MEMHIGH MemoryMax=${MEMMAX:-8000M} MemorySwapMax=0
sleep 2
pids() { docker inspect -f '{{.State.Pid}}' $(docker ps -q --filter label=jvmos.v11); echo $AIPID; }
cpu() { local s=0; for p in $(pids); do s=$((s + $(awk '{print $14+$15}' /proc/$p/stat))); done; echo $s; }
stall() { sed -n 's/^some .*total=//p' $CG/memory.pressure; }
cpu0=$(cpu); stall0=$(stall)
BARGS="--hint --max-held 32 --admit-need --admit-factor 1.4 --stall-guard 10 --agent-timeout 1 --admit-parallel"
[ "$POLICY" = kv ] && BARGS="$BARGS --kv-budget --kv-free ${KVFREE:-300} --kv-min ${KVMIN:-32}"
[ "$POLICY" != none ] && { python3 $JVMOS/../memory-arbiter/node-agent/arbiter.py --discover-label jvmos.agent --vm v11ai:$AIPID:$AIPORT --cg $CG \
    --headroom ${HEADROOM:-500} $BARGS --log $RES/$TAG.events.csv > $RES/$TAG.broker.log 2>&1 & BPID=$!; }
java $JVMOS/bench/LoadGen.java $RES/$TAG.a $DUR 18091 18092 18093 > $RES/$TAG.a.latency.txt 2>&1 & LA=$!
echo "t_s,cg_current_mib,cg_stall_ms,ai_cg_mib" > $RES/$TAG.csv; t0=$(date +%s.%N)
while kill -0 $LA 2>/dev/null || kill -0 $AIPID 2>/dev/null; do
  printf '%.1f,%d,%d,%d\n' $(echo "$(date +%s.%N) - $t0" | bc) $(( $(cat $CG/memory.current) >> 20 )) $(( ($(stall) - stall0) / 1000 )) \
    $(( $(cat $AICG/memory.current 2>/dev/null || echo 0) >> 20 )) >> $RES/$TAG.csv
  sleep 0.5
done
cpu_ms=$(( ($(cpu 2>/dev/null) - cpu0) * 1000 / $(getconf CLK_TCK) ))
[ -n "${BPID:-}" ] && { kill $BPID; wait $BPID 2>/dev/null; }
cleanup
python3 - $RES/$TAG.csv $TAG <<'PY'
import csv, sys
rows = list(csv.DictReader(open(sys.argv[1]))); cg = [int(r['cg_current_mib']) for r in rows]; ai = [int(r['ai_cg_mib']) for r in rows]
print(f"{sys.argv[2]}: cgroup mean={sum(cg)/len(cg):.0f} peak={max(cg)} MiB  ai mean={sum(ai)/len(ai):.0f} peak={max(ai)} MiB  stall={int(rows[-1]['cg_stall_ms'])/1000:.1f}s")
PY
echo "[a]"; cat $RES/$TAG.a.latency.txt
grep RESULT $RES/$TAG.ai.log | cut -c1-420
