#!/usr/bin/env bash
# V15: one node, three kinds of elastic memory under one budget. In one MemoryHigh slice:
#   - 3 x V13Svc (E8 service + a 400 MiB Caffeine product cache in front of a database outside the slice; batch jobs)
#   - 1 x V12App (embedded AI runtime, Qwen2.5-0.5B on CPU, simulated users; KV host tier, optional SSD tier)
# All report their elastic memory and its price (cache: elastic_*, AI: kv_* + KVCOST); the V10b broker admits batches
# and, with --kv-budget, splits the slice between them cheapest first.
# Usage: bench/v15/v15.sh POLICY [duration_s=360]
#   POLICY  none     no broker (calibration when MEMHIGH is unset)
#           fixed    broker admission only; caches fixed at CACHEMB, AI host tier unmanaged (today)
#           kv       broker --kv-budget --kv-prio $KVPRIO; caches elastic (the AI always reports)
# Env: MEMHIGH  TAG  KVPRIO (services | cheap)  SSD (dir: the AI's SSD tier)  SSDMB (8192)  AIUSERS (40)
#      CACHEMB (400)  HOSTMB (8192: the AI host tier bound)  XMX (900m)  PRODUCT_RPS (150)  AIGRACE (900)
#      V16 (7B on the GPU node): LIB MODEL NGL (0) AITHREADS (6) THINKMIN (30) THINKMAX (90)
#      PRICEUNIT (rate | oneoff: the V13-V15 sort, control)  HEAPWAIT (0; V19: s a held batch waits before its heap's cache gives beyond the cold tail)
#      DROPCACHE=1 (drop the page cache once the AI is loaded: the mmapped model file is charged to the slice)
#      KVFLOOR (V21: MiB, --kv-ai-floor: the AI cap never goes below this much host tier unless the slice stalls)
#      AIPEAKS (V22: S:E[,S:E...] windows with AIPEAKUSERS (40) more AI users, arriving over AIPEAKRAMP s (30))
# CPUs: AI 0-5 (6 threads), database 6-7, services 8-13, load generator + broker 14-15.
set -uo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd); . $JVMOS/env.sh; POLICY=$1 DUR=${2:-360}; TAG=${TAG:-$POLICY}
RES=$JVMOS/bench/results/${RESDIR:-v15}; mkdir -p $RES
SLICE=jvmosv15.slice; CG=/sys/fs/cgroup/$SLICE; AICG=$CG/v15ai
O13=$JVMOS/out/v13; O12=$JVMOS/out/v12; CAF=$JVMOS/lib/caffeine-3.3.1.jar
DBPORT=19400 AIPORT=19300
LIB=${LIB:-/data/src/llama.cpp-b13043/build-cpu/bin}; MODEL=${MODEL:-$JVMOS/prototypes/v7/models/qwen2.5-0.5b-instruct-q8_0.gguf}
cleanup() {
  for i in 1 2 3; do sudo systemctl stop v15svc$i >/dev/null 2>&1; sudo systemctl reset-failed v15svc$i >/dev/null 2>&1; done
  pkill -f "V13Db port=$DBPORT" 2>/dev/null; pkill -f "V12App lib=" 2>/dev/null; sleep 1
  [ -d $CG ] && sudo systemctl set-property --runtime $SLICE MemoryHigh=infinity >/dev/null 2>&1
}
cleanup
# The model file's page cache is charged to the cgroup that first reads it. If an earlier run's AI read it, it stays
# charged to the slice (~0.66 GiB for 0.5B) and every later run has that much less room (seen in V19b, 2026-12-18).
# Evict it and read it back from here, outside the slice, so every run starts the same way.
python3 -c "import os,sys;fd=os.open(sys.argv[1],os.O_RDONLY);os.posix_fadvise(fd,0,0,os.POSIX_FADV_DONTNEED)" "$MODEL"
cat "$MODEL" > /dev/null
find $RES -maxdepth 1 -name "$TAG.*" ! -name "$TAG.summary" -delete
MODE=fixed; [ "$POLICY" = kv ] && MODE=elastic
CMB=${CACHEMB:-400}
# the database: outside the slice
taskset -c 6-7 $JAVA_HOME/bin/java -Xmx256m -cp $O13/classes V13Db port=$DBPORT threads=${DBTHREADS:-4} ms=${DBMS:-5} \
  log=$RES/$TAG.db.csv > $RES/$TAG.db.log 2>&1 &
DBPID=$!
# GC for the services and the AI (GC=g1 default, as in every run up to V19c; GC=zgc for V20). ZGC gives heap back
# by uncommitting regions idle for ZUncommitDelay (default 300 s, far too slow for a 600 s run). Without
# SoftMaxHeapSize (ZSOFT) ZGC lets each service heap grow toward -Xmx whatever its cache holds (V20 pilot).
case ${GC:-g1} in
  g1)  GCF="-XX:+UseG1GC -Xms16m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=20 -XX:+ExplicitGCInvokesConcurrent";;
  zgc) GCF="-XX:+UseZGC -Xms16m -XX:+ZUncommit -XX:ZUncommitDelay=${ZDELAY:-5}${ZSOFT:+ -XX:SoftMaxHeapSize=$ZSOFT}";;
  *) echo "GC must be g1 or zgc" >&2; exit 2;;
esac
for i in 1 2 3; do
  AP=$((18100+i)) GP=$((19100+i))
  sudo systemd-run --quiet --slice=$SLICE --unit=v15svc$i --uid=$(id -u) --gid=$(id -g) \
    -p StandardOutput=file:$RES/$TAG.svc$i.log -p StandardError=file:$RES/$TAG.svc$i.err \
    taskset -c 8-13 $JAVA_HOME/bin/java $GCF -Xmx${XMX:-900m} -javaagent:$O13/jvmos-agent.jar=$GP \
    -Xlog:disable -Xlog:all=warning:stderr -cp $O13/classes:$CAF V13Svc port=$AP db=$DBPORT cache=$MODE cachemb=$CMB \
    warmmb=$CMB delta=${DELTA:-0.05} keys=${KEYS:-200000} out=$RES/$TAG.svc$i
done
# the AI service: its own child cgroup in the slice (its memory is read apart)
sudo mkdir -p $AICG
SSDARGS=""; [ -n "${SSD:-}" ] && { rm -rf $SSD; mkdir -p $SSD; SSDARGS="ssd=$SSD ssdmb=${SSDMB:-8192} ssddirect=${SSDDIRECT:-1}"; }
MALLOC_MMAP_THRESHOLD_=65536 sh -c "echo \$\$ | sudo tee $AICG/cgroup.procs >/dev/null; exec taskset -c 0-5 $JAVA_HOME/bin/java -Xmx512m $GCF \
  -javaagent:$O12/jvmos-agent.jar=$AIPORT --enable-native-access=ALL-UNNAMED -cp $O12/classes:$O12/jvmos-agent.jar V12App \
  lib=$LIB model=$MODEL ngl=${NGL:-0} evict=return users=${AIUSERS:-40} duration=$DUR \
  ramp=120 thinkmin=${THINKMIN:-30} thinkmax=${THINKMAX:-90} threads=${AITHREADS:-6} slots=8 slotctx=1024 maxtokens=32 ctxwords=220 qmin=15 qspan=15 hostbudget=${HOSTMB:-8192} $SSDARGS${AIPEAKS:+ peaks=$AIPEAKS peakusers=${AIPEAKUSERS:-40} peakramp=${AIPEAKRAMP:-30}} \
  out=$RES/$TAG.ai" > $RES/$TAG.ai.log 2>&1 &
AIPID=$!
VMS=""
for i in 1 2 3; do
  for _ in $(seq 900); do grep -q JVMOS_APP_READY $RES/$TAG.svc$i.log 2>/dev/null && break; sleep 0.2; done
  VMS="$VMS --vm v15s$i:$(systemctl show -p MainPID --value v15svc$i):$((19100+i))"
done
for _ in $(seq 900); do grep -q JVMOS_APP_READY $RES/$TAG.ai.log && break; sleep 0.2; done
[ "${DROPCACHE:-0}" = 1 ] && { sync; echo 1 | sudo tee /proc/sys/vm/drop_caches >/dev/null; }
[ -n "${MEMHIGH:-}" ] && sudo systemctl set-property --runtime $SLICE MemoryHigh=$MEMHIGH MemoryMax=${MEMMAX:-9000M} MemorySwapMax=0
sleep 2
stall() { sed -n 's/^some .*total=//p' $CG/memory.pressure; }
stall0=$(stall)
BARGS="--hint --max-held 32 --admit-need --admit-factor 1.4 --stall-guard 10 --agent-timeout 1 --admit-parallel"
[ "$POLICY" = kv ] && BARGS="$BARGS --kv-budget --kv-free ${KVFREE:-300} --kv-min ${KVMIN:-32} --kv-prio ${KVPRIO:-cheap} --price-unit ${PRICEUNIT:-rate} --heap-wait ${HEAPWAIT:-0}${KVFLOOR:+ --kv-ai-floor $KVFLOOR}"
[ "$POLICY" != none ] && { taskset -c 14-15 python3 $JVMOS/../memory-arbiter/node-agent/arbiter.py $VMS --vm v15ai:$AIPID:$AIPORT --cg $CG \
    --headroom ${HEADROOM:-500} $BARGS --log $RES/$TAG.events.csv > $RES/$TAG.broker.log 2>&1 & BPID=$!; }
PRODUCT_RPS=${PRODUCT_RPS:-150} KEYS=${KEYS:-200000} ZIPF=${ZIPF:-0.9} taskset -c 14-15 \
  java $JVMOS/bench/LoadGen.java $RES/$TAG.a $DUR 18101 18102 18103 > $RES/$TAG.a.latency.txt 2>&1 & LA=$!
echo "t_s,cg_current_mib,cg_stall_ms,ai_cg_mib,ai_file_mib,ai_io_some_ms" > $RES/$TAG.csv
io0=$(sed -n 's/^some .*total=//p' $AICG/io.pressure 2>/dev/null); io0=${io0:-0}; t0=$(date +%s.%N)
while kill -0 $LA 2>/dev/null || kill -0 $AIPID 2>/dev/null; do
  # Watchdog: the AI gets AIGRACE s after the load ends. A plain kill is not enough when the slice sits above
  # MemoryHigh with memory it cannot reclaim (ZGC shmem, no swap; V20b r1 froze for 6000 s, 2026-12-19): every
  # process is throttled too hard to exit. So lift MemoryHigh, TERM the AI, and KILL it 30 s later. The run is then
  # marked in $TAG.watchdog and its numbers stop at the deadline.
  # A load generator stuck the same way gets 300 s more, then goes too.
  el=$(echo "$(date +%s.%N) - $t0" | bc | cut -d. -f1); el=${el:-0}  # bc prints .5, not 0.5
  if { ! kill -0 $LA 2>/dev/null || [ $el -gt $(( DUR + ${AIGRACE:-900} + 300 )) ]; } && [ $el -gt $(( DUR + ${AIGRACE:-900} )) ]; then
    if [ -z "${WD:-}" ]; then WD=$(date +%s)
      echo "ai did not finish: stopped at $el s" >> $RES/$TAG.ai.log; echo "watchdog $el s" > $RES/$TAG.watchdog
      sudo systemctl set-property --runtime $SLICE MemoryHigh=infinity >/dev/null 2>&1; kill $AIPID $LA 2>/dev/null
    elif [ $(( $(date +%s) - WD )) -ge 30 ]; then kill -9 $AIPID $LA 2>/dev/null; fi
  fi
  io=$(sed -n 's/^some .*total=//p' $AICG/io.pressure 2>/dev/null); fl=$(sed -n 's/^file //p' $AICG/memory.stat 2>/dev/null)
  printf '%.1f,%d,%d,%d,%d,%d\n' $(echo "$(date +%s.%N) - $t0" | bc) $(( $(cat $CG/memory.current) >> 20 )) $(( ($(stall) - stall0) / 1000 )) \
    $(( $(cat $AICG/memory.current 2>/dev/null || echo 0) >> 20 )) $(( ${fl:-0} >> 20 )) $(( (${io:-0} - io0) / 1000 )) >> $RES/$TAG.csv
  sleep 0.5
done
[ -n "${BPID:-}" ] && { kill $BPID; wait $BPID 2>/dev/null; }
kill $DBPID 2>/dev/null
cleanup
[ -n "${SSD:-}" ] && rm -rf $SSD
python3 $JVMOS/bench/v15/v15-table.py $RES $TAG
echo "[a]"; cat $RES/$TAG.a.latency.txt
