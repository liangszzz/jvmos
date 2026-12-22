#!/usr/bin/env bash
# V12: V11 with the price of KV (KVCOST) and eviction by expected return. Same node as V11: 3 x E8 Spring Boot
# service + 1 AI service (V12App) in one MemoryHigh slice, the V10b broker for the services.
# Usage: bench/v12/v12.sh POLICY [duration_s=360]
#   POLICY  none | fixed | kv | nohost      as in V11 (kv = broker --kv-budget)
# Env:
#   MEMHIGH  slice memory.high (unset: calibration)      TAG   result name
#   USERS    AI users (80)                               EVICT lru | return (AI host-tier drop order)
#   KVPRIO   services | ai (broker --kv-prio)            KVMIN broker --kv-min (32)
#   THINKMIN THINKMAX  user think time s (30 90)
#   NGL      GPU layers for the AI (0 = CPU)             AITHREADS (8)  AICPUS (0-7)  SVCCPUS (8-15)
#   SSD      V14: directory of the AI's SSD tier (unset: none)   SSDMB  its budget (8192)   SSDDIRECT  1 = O_DIRECT (1)
#   AIGRACE  s after the load before an unfinished AI is stopped (900)
#   SVC      docker (server, as V11) | proc (services as plain JVMs in the slice: WSL, no Docker engine there)
#   LIB      llama.cpp lib dir      MODEL  gguf      DROPCACHE=1  drop the page cache once the AI is loaded (GPU)
set -uo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd); . $JVMOS/env.sh; POLICY=$1 DUR=${2:-360}; TAG=${TAG:-$POLICY}
RES=$JVMOS/bench/results/${RESDIR:-v12}; mkdir -p $RES
SLICE=jvmosv12.slice; CG=/sys/fs/cgroup/$SLICE; AICG=$CG/v12ai
AIPORT=19300; SVC=${SVC:-docker}; O=$JVMOS/out/v12
LIB=${LIB:-/data/src/llama.cpp-b13043/build-cpu/bin}; MODEL=${MODEL:-$JVMOS/prototypes/v7/models/qwen2.5-0.5b-instruct-q8_0.gguf}
cleanup() {
  docker rm -f $(docker ps -aq --filter label=jvmos.v12) >/dev/null 2>&1
  for i in 1 2 3; do sudo systemctl stop v12svc$i >/dev/null 2>&1; sudo systemctl reset-failed v12svc$i >/dev/null 2>&1; done
  pkill -f "V12App" 2>/dev/null; sleep 1
  [ -d $CG ] && sudo systemctl set-property --runtime $SLICE MemoryHigh=infinity >/dev/null 2>&1
}
cleanup
G1="-XX:+UseG1GC -Xms16m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=20 -XX:+ExplicitGCInvokesConcurrent"
VMS=""
for i in 1 2 3; do
  AP=$((18090+i)) GP=$((19190+i))
  if [ $SVC = docker ]; then
    docker run -d --name v12a$i --label jvmos.v12=1 --label jvmos.agent=$GP --cgroup-parent=$SLICE --network host --cpuset-cpus ${SVCCPUS:-8-15} \
      -e JAVA_OPTS="$G1 -Xmx700m -javaagent:/app/jvmos-agent.jar=$GP -Dserver.port=$AP" jvmos-sbapp:v11 >/dev/null
  else
    sudo systemd-run --quiet --slice=$SLICE --unit=v12svc$i --uid=$(id -u) --gid=$(id -g) \
      -p StandardOutput=file:$RES/$TAG.svc$i.log -p StandardError=file:$RES/$TAG.svc$i.err \
      taskset -c ${SVCCPUS:-8-15} $JAVA_HOME/bin/java $G1 -Xmx700m -javaagent:$O/jvmos-agent.jar=$GP -Dserver.port=$AP \
      -Xshare:auto -Xlog:disable -Xlog:all=warning:stderr -jar $JVMOS/sbapp/target/sbapp.jar
  fi
done
sudo mkdir -p $AICG
case $POLICY in nohost) HB=1 ;; *) HB=8192 ;; esac
SSDARGS=""; [ -n "${SSD:-}" ] && { rm -rf $SSD; mkdir -p $SSD; SSDARGS="ssd=$SSD ssdmb=${SSDMB:-8192} ssddirect=${SSDDIRECT:-1}"; }
MALLOC_MMAP_THRESHOLD_=65536 sh -c "echo \$\$ | sudo tee $AICG/cgroup.procs >/dev/null; exec taskset -c ${AICPUS:-0-7} $JAVA_HOME/bin/java -Xmx512m $G1 \
  -javaagent:$O/jvmos-agent.jar=$AIPORT --enable-native-access=ALL-UNNAMED -cp $O/classes:$O/jvmos-agent.jar V12App \
  lib=$LIB model=$MODEL ngl=${NGL:-0} evict=${EVICT:-lru} users=${USERS:-80} duration=$DUR \
  ramp=120 thinkmin=${THINKMIN:-30} thinkmax=${THINKMAX:-90} threads=${AITHREADS:-8} slots=8 slotctx=1024 maxtokens=32 ctxwords=220 qmin=15 qspan=15 hostbudget=$HB $SSDARGS \
  out=$RES/$TAG.ai" > $RES/$TAG.ai.log 2>&1 &
AIPID=$!
for i in 1 2 3; do
  for _ in $(seq 600); do
    if [ $SVC = docker ]; then docker logs v12a$i 2>&1 | grep -q JVMOS_APP_READY && break
    else grep -q JVMOS_APP_READY $RES/$TAG.svc$i.log 2>/dev/null && break; fi
    sleep 0.1
  done
  [ $SVC = proc ] && VMS="$VMS --vm v12a$i:$(systemctl show -p MainPID --value v12svc$i):$((19190+i))"
done
for _ in $(seq 900); do grep -q JVMOS_APP_READY $RES/$TAG.ai.log && break; sleep 0.2; done
# a GPU model file is read once into VRAM; drop its page cache so the limit is set on what the processes hold
[ "${DROPCACHE:-0}" = 1 ] && { sync; echo 1 | sudo tee /proc/sys/vm/drop_caches >/dev/null; }
[ -n "${MEMHIGH:-}" ] && sudo systemctl set-property --runtime $SLICE MemoryHigh=$MEMHIGH MemoryMax=${MEMMAX:-8000M} MemorySwapMax=0
sleep 2
pids() { if [ $SVC = docker ]; then docker inspect -f '{{.State.Pid}}' $(docker ps -q --filter label=jvmos.v12); else for i in 1 2 3; do systemctl show -p MainPID --value v12svc$i; done; fi; echo $AIPID; }
stall() { sed -n 's/^some .*total=//p' $CG/memory.pressure; }
stall0=$(stall)
BARGS="--hint --max-held 32 --admit-need --admit-factor 1.4 --stall-guard 10 --agent-timeout 1 --admit-parallel"
[ "$POLICY" = kv ] && BARGS="$BARGS --kv-budget --kv-free ${KVFREE:-300} --kv-min ${KVMIN:-32} --kv-prio ${KVPRIO:-services}"
DISC="--discover-label jvmos.agent"; [ $SVC = proc ] && DISC="$VMS"
[ "$POLICY" != none ] && { python3 $JVMOS/../memory-arbiter/node-agent/arbiter.py $DISC --vm v12ai:$AIPID:$AIPORT --cg $CG \
    --headroom ${HEADROOM:-500} $BARGS --log $RES/$TAG.events.csv > $RES/$TAG.broker.log 2>&1 & BPID=$!; }
java $JVMOS/bench/LoadGen.java $RES/$TAG.a $DUR 18091 18092 18093 > $RES/$TAG.a.latency.txt 2>&1 & LA=$!
echo "t_s,cg_current_mib,cg_stall_ms,ai_cg_mib,ai_file_mib,ai_io_some_ms" > $RES/$TAG.csv
io0=$(sed -n 's/^some .*total=//p' $AICG/io.pressure 2>/dev/null); io0=${io0:-0}; t0=$(date +%s.%N)
while kill -0 $LA 2>/dev/null || kill -0 $AIPID 2>/dev/null; do
  # an AI service throttled at memory.high may never finish its users: stop it AIGRACE s after the load (7B fixed
  # cell). A CPU AI drains queued turns for minutes after the load: the grace must cover that (V14 cpu80: >120 s).
  if ! kill -0 $LA 2>/dev/null && [ $(echo "$(date +%s.%N) - $t0 > $DUR + ${AIGRACE:-900}" | bc) = 1 ]; then
    echo "ai did not finish: stopped at $(echo "$(date +%s.%N) - $t0" | bc | cut -d. -f1) s" >> $RES/$TAG.ai.log; kill $AIPID; fi
  io=$(sed -n 's/^some .*total=//p' $AICG/io.pressure 2>/dev/null); fl=$(sed -n 's/^file //p' $AICG/memory.stat 2>/dev/null)
  printf '%.1f,%d,%d,%d,%d,%d\n' $(echo "$(date +%s.%N) - $t0" | bc) $(( $(cat $CG/memory.current) >> 20 )) $(( ($(stall) - stall0) / 1000 )) \
    $(( $(cat $AICG/memory.current 2>/dev/null || echo 0) >> 20 )) $(( ${fl:-0} >> 20 )) $(( (${io:-0} - io0) / 1000 )) >> $RES/$TAG.csv
  sleep 0.5
done
[ -n "${BPID:-}" ] && { kill $BPID; wait $BPID 2>/dev/null; }
cleanup
python3 - $RES/$TAG.csv $TAG <<'PY'
import csv, sys
rows = list(csv.DictReader(open(sys.argv[1]))); cg = [int(r['cg_current_mib']) for r in rows]; ai = [int(r['ai_cg_mib']) for r in rows]
print(f"{sys.argv[2]}: cgroup mean={sum(cg)/len(cg):.0f} peak={max(cg)} MiB  ai mean={sum(ai)/len(ai):.0f} peak={max(ai)} MiB  stall={int(rows[-1]['cg_stall_ms'])/1000:.1f}s")
PY
echo "[a]"; cat $RES/$TAG.a.latency.txt
grep RESULT $RES/$TAG.ai.log | cut -c1-420
