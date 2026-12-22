#!/usr/bin/env bash
# E8: E5–E7 policies on a real service (Spring Boot, sbapp/) under continuous, overlapping traffic.
# Usage: bench/e8.sh POLICY [duration_s=180]
#   POLICY none | timer | broker      (broker: BROKER_SIGNAL, e.g. "--headroom 500", BROKER_ARGS, e.g. "--hint")
#   MEMHIGH=…  : run the three VMs in a user slice with MemoryHigh (MemorySwapMax=0, MemoryMax=MEMMAX)
#   TAG        : result name (default POLICY); SEED / ITEMS_RPS / REPORT_RPS / BATCH_GAP / PERIOD go to LoadGen
# Records: per-request latency (LoadGen, open loop, same schedule for every policy), total QEMU RSS,
# cgroup memory.current and stall time, QEMU CPU, broker events.
set -uo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd)
POLICY=$1 DUR=${2:-180}
RES=${RES:-$JVMOS/bench/results/e8}; mkdir -p "$RES"
TAG=${TAG:-$POLICY}
. "$JVMOS/env.sh"
G1=-XX:+UseG1GC,-Xms16m,-Xmx700m,-XX:MinHeapFreeRatio=10,-XX:MaxHeapFreeRatio=20,-javaagent:/app/jvmos-agent.jar
[ -n "${EXTRA_JOPTS:-}" ] && G1=$G1,$EXTRA_JOPTS   # E9: e.g. -XX:+ExplicitGCInvokesConcurrent
[ "$POLICY" = timer ] && G1=$G1,-XX:G1PeriodicGCInterval=${TIMER_MS:-2000}

declare -a PIDS
WRAP=() CG="" SLICE=""
if [ -n "${MEMHIGH:-}" ] || [ -n "${CPUSET:-}" ]; then
  SLICE=e8-$$.slice
  systemd-run --user --scope --slice=$SLICE -q true
  [ -n "${MEMHIGH:-}" ] && systemctl --user set-property --runtime $SLICE MemoryHigh=$MEMHIGH MemoryMax=${MEMMAX:-3500M} MemorySwapMax=0
  # V4: confine all VMs' vCPUs to CPUSET host CPUs (e.g. 0-1): overcommit = 3 x CPUS / |CPUSET|
  [ -n "${CPUSET:-}" ] && systemctl --user set-property --runtime $SLICE AllowedCPUs=$CPUSET
  CG=/sys/fs/cgroup$(systemctl --user show -p ControlGroup --value $SLICE)
  WRAP=(systemd-run --user --scope --slice=$SLICE -q)
fi
# V9: RUNTIME=container runs the same JRE, app, agent and JVM options as host processes, each in its own cgroup
# scope under the slice (the memory mechanism a container runtime uses; no guest kernel, no free page reporting)
RUNTIME=${RUNTIME:-microvm}
for i in 1 2 3; do
  if [ "$RUNTIME" = container ]; then
    JO=$(echo "$G1" | tr , ' ' | sed "s#-javaagent:/app/jvmos-agent.jar#-javaagent:$JVMOS/out/jvmos-agent.jar=$((19190+i))#")
    "${WRAP[@]}" "$JVMOS/out/jre-sb/bin/java" $JO -Xshare:auto -Xlog:disable -Xlog:all=warning:stderr \
      -Dserver.port=$((18090+i)) -jar "$JVMOS/sbapp/target/sbapp.jar" > "$RES/$TAG.vm$i.log" 2>&1 < /dev/null &
  else
    MEM=1G PORT=$((18090+i)) MPORT=$((19190+i)) SYSIMG=$JVMOS/out/system-sb.erofs JOPTS=$G1 \
      "${WRAP[@]}" "$JVMOS/run.sh" > "$RES/$TAG.vm$i.log" 2>&1 < /dev/null &
  fi
  PIDS[$i]=$!
done
# V4: AllowedCPUs needs the cpuset controller in the user manager (not delegated here): pin with affinity instead
if [ -n "${CPUSET:-}" ]; then for i in 1 2 3; do taskset -a -p -c "$CPUSET" ${PIDS[$i]} >/dev/null; done; fi
for i in 1 2 3; do   # ready = catalogue built (JVMOS_APP_READY on the console)
  for _ in $(seq 1 600); do grep -qa JVMOS_APP_READY "$RES/$TAG.vm$i.log" && break; sleep 0.05; done
done
# V4: GC pauses + time-to-safepoint to the console (jvm.args has -Xlog:disable, so enable at runtime via the agent)
if [ -n "${GCLOG:-}" ]; then
  for i in 1 2 3; do
    exec 3<>/dev/tcp/127.0.0.1/$((19190+i)); printf 'DCMD vmLog output=stdout what=gc=info,safepoint=info decorators=uptime\n' >&3
    timeout 5 head -1 <&3 >/dev/null; exec 3<&-
  done
fi
sleep 3
cpu() { local s=0; for i in 1 2 3; do s=$((s + $(awk '{print $14+$15}' /proc/${PIDS[$i]}/stat))); done; echo $s; }
stall() { [ -n "$CG" ] && sed -n 's/^some .*total=//p' "$CG/memory.pressure" || echo 0; }
cpu0=$(cpu); stall0=$(stall)
# V4: host run-queue wait of all QEMU threads (vCPUs waiting for a host CPU), from schedstat (ns)
rqwait() { local s=0; for i in 1 2 3; do for f in /proc/${PIDS[$i]}/task/*/schedstat; do s=$((s + $(cut -d" " -f2 "$f" 2>/dev/null || echo 0))); done; done; echo $s; }
rq0=$(rqwait)

if [ "$POLICY" = broker ]; then
  SIG=${BROKER_SIGNAL:---budget 1500}; [ -n "$CG" ] && SIG="$SIG --cg $CG"
  python3 "$JVMOS/../memory-arbiter/node-agent/arbiter.py" ${BROKER_ARGS:-} $SIG --log "$RES/$TAG.events.csv" \
    --vm vm1:${PIDS[1]}:19191 --vm vm2:${PIDS[2]}:19192 --vm vm3:${PIDS[3]}:19193 &
  BPID=$!
fi

java "$JVMOS/bench/LoadGen.java" "$RES/$TAG" "$DUR" 18091 18092 18093 > "$RES/$TAG.latency.txt" 2>&1 &
LG=$!

CSV=$RES/$TAG.csv
echo "t_s,vm1_mib,vm2_mib,vm3_mib,total_mib,cg_current_mib,cg_stall_ms" > "$CSV"
t0=$(date +%s.%N)
while kill -0 $LG 2>/dev/null; do
  t=$(echo "$(date +%s.%N) - $t0" | bc)
  r=(); for i in 1 2 3; do r[$i]=$(( $(ps -o rss= -p ${PIDS[$i]} || echo 0) / 1024 )); done
  cgc=0; [ -n "$CG" ] && cgc=$(( $(cat "$CG/memory.current") >> 20 ))
  printf '%.1f,%d,%d,%d,%d,%d,%d\n' "$t" ${r[1]} ${r[2]} ${r[3]} $(( r[1]+r[2]+r[3] )) $cgc $(( ($(stall) - stall0) / 1000 )) >> "$CSV"
  sleep 0.5
done
cpu_ms=$(( ($(cpu) - cpu0) * 1000 / $(getconf CLK_TCK) ))
echo "rqwait_ms=$(( ($(rqwait) - rq0) / 1000000 ))" > "$RES/$TAG.rqwait"

# a slice above MemoryHigh can throttle its guests too hard to shut down (E7): lift the limit first
[ -n "$SLICE" ] && systemctl --user set-property --runtime $SLICE MemoryHigh=infinity
for i in 1 2 3; do curl -fs -o /dev/null --max-time 2 "http://127.0.0.1:$((18090+i))/api/exit" || kill ${PIDS[$i]}; done
for _ in $(seq 1 100); do ps -p ${PIDS[1]},${PIDS[2]},${PIDS[3]} >/dev/null || break; sleep 0.1; done
kill -9 ${PIDS[1]} ${PIDS[2]} ${PIDS[3]} 2>/dev/null
wait ${PIDS[1]} ${PIDS[2]} ${PIDS[3]} 2>/dev/null
[ -n "${BPID:-}" ] && { kill $BPID 2>/dev/null; wait $BPID 2>/dev/null; }

python3 - "$CSV" "$cpu_ms" "$RES/$TAG.events.csv" "$TAG" <<'PY'
import csv, sys, os
f, cpu, ev, tag = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]
rows = list(csv.DictReader(open(f)))
tot = [int(r['total_mib']) for r in rows]; cg = [int(r['cg_current_mib']) for r in rows]
n = w = 0
if os.path.exists(ev):
    for r in csv.DictReader(open(ev)):
        n += r['event'] == 'reclaim'; w += r['event'] == 'reclaim-wasted'
print(f"{tag}: rss mean={sum(tot)/len(tot):.0f} peak={max(tot)} MiB  cgroup mean={sum(cg)/len(cg):.0f} peak={max(cg)}  "
      f"stall={int(rows[-1]['cg_stall_ms'])/1000:.1f}s  qemu_cpu={cpu}ms  requests={n} wasted={w}")
PY
cat "$RES/$TAG.latency.txt"
