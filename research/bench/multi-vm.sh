#!/usr/bin/env bash
# E5: three VMs, staggered load waves, one host memory budget.
# Usage: bench/multi-vm.sh POLICY [budget_mib=900] [duration_s=90]
#   BROKER_ARGS=--hint : broker uses the guest in-flight hint (E6)
#   POLICY none   : no GC timer, no requests (memory stays where the last wave left it)
#          timer  : every JVM runs a periodic GC (G1PeriodicGCInterval=2000)
#          broker : ../memory-arbiter/node-agent/arbiter.py asks one JVM at a time, only while total RSS > budget
# E7 (real pressure): MEMHIGH=1200M puts the three QEMUs in one user slice with MemoryHigh=MEMHIGH,
#   MemorySwapMax=0, MemoryMax=MEMMAX (2600M): above "high" the kernel reclaims and throttles them, which shows
#   up as PSI. BROKER_SIGNAL replaces "--budget N" (e.g. "--psi 5" or "--headroom 150"); --cg is added.
#   Also recorded: per-wave /load latency (the cost of being throttled) and cgroup memory stall seconds.
# VM i (1..3) gets a 400 MiB wave at t = 5, 25, 45 s.  Samples every 0.5 s.
set -uo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd)
POLICY=$1 BUDGET=${2:-900} DUR=${3:-90}
RES=$JVMOS/bench/results/multi; mkdir -p "$RES"
TAG=${TAG:-$POLICY}
G1=-XX:+UseG1GC,-Xms16m,-Xmx700m,-XX:MinHeapFreeRatio=10,-XX:MaxHeapFreeRatio=20,-javaagent:/app/jvmos-agent.jar
[ "$POLICY" = timer ] && G1=$G1,-XX:G1PeriodicGCInterval=2000

declare -a PIDS
WRAP=() CG=""
if [ -n "${MEMHIGH:-}" ]; then
  SLICE=e7-$$.slice
  systemd-run --user --scope --slice=$SLICE -q true          # materialise the slice
  systemctl --user set-property --runtime $SLICE MemoryHigh=$MEMHIGH MemoryMax=${MEMMAX:-2600M} MemorySwapMax=0
  CG=/sys/fs/cgroup$(systemctl --user show -p ControlGroup --value $SLICE)
  WRAP=(systemd-run --user --scope --slice=$SLICE -q)        # execs the command: $! stays the QEMU pid
fi
for i in 1 2 3; do
  MEM=1G PORT=$((18090+i)) MPORT=$((19190+i)) JOPTS=$G1 "${WRAP[@]}" "$JVMOS/run.sh" > "$RES/$TAG.vm$i.log" 2>&1 < /dev/null &
  PIDS[$i]=$!
done
for i in 1 2 3; do
  for _ in $(seq 1 500); do curl -fs -o /dev/null --max-time 0.05 "http://127.0.0.1:$((18090+i))/" && break; sleep 0.01; done
done
cpu() { local s=0; for i in 1 2 3; do s=$((s + $(awk '{print $14+$15}' /proc/${PIDS[$i]}/stat))); done; echo $s; }
cpu0=$(cpu)
stall() { [ -n "$CG" ] && sed -n 's/^some .*total=//p' "$CG/memory.pressure" || echo 0; }
stall0=$(stall); : > "$RES/$TAG.lat"

if [ "$POLICY" = broker ]; then
  SIG=${BROKER_SIGNAL:---budget $BUDGET}; [ -n "$CG" ] && SIG="$SIG --cg $CG"
  python3 "$JVMOS/../memory-arbiter/node-agent/arbiter.py" ${BROKER_ARGS:-} $SIG --log "$RES/$TAG.events.csv" \
    --vm vm1:${PIDS[1]}:19191 --vm vm2:${PIDS[2]}:19192 --vm vm3:${PIDS[3]}:19193 &
  BPID=$!
fi

CSV=$RES/$TAG.csv
echo "t_s,vm1_mib,vm2_mib,vm3_mib,total_mib,cg_current_mib,cg_stall_ms" > "$CSV"
t0=$(date +%s.%N); fired=""
while :; do
  t=$(echo "$(date +%s.%N) - $t0" | bc)
  (( $(echo "$t >= $DUR" | bc) )) && break
  for i in 1 2 3; do
    at=$(( 5 + (i-1)*20 ))
    if [[ $fired != *"$i"* ]] && (( $(echo "$t >= $at" | bc) )); then
      (curl -fs -o /dev/null --max-time 120 -w "vm$i %{time_total}\n" "http://127.0.0.1:$((18090+i))/load?mb=400&hold=3" \
         || echo "vm$i FAIL") >> "$RES/$TAG.lat" & fired="$fired$i"
    fi
  done
  r=(); for i in 1 2 3; do r[$i]=$(( $(ps -o rss= -p ${PIDS[$i]} || echo 0) / 1024 )); done
  cgc=0; [ -n "$CG" ] && cgc=$(( $(cat "$CG/memory.current") >> 20 ))
  printf '%.1f,%d,%d,%d,%d,%d,%d\n' "$t" ${r[1]} ${r[2]} ${r[3]} $(( r[1]+r[2]+r[3] )) $cgc $(( ($(stall) - stall0) / 1000 )) >> "$CSV"
  sleep 0.5
done
cpu_ms=$(( ($(cpu) - cpu0) * 1000 / $(getconf CLK_TCK) ))
for _ in $(seq 1 1300); do [ "$(grep -c . "$RES/$TAG.lat")" -ge 3 ] && break; sleep 0.1; done   # /load replies (<=120 s)
# a cgroup still above MemoryHigh throttles the guests so hard they cannot shut down: lift the limit first
[ -n "$CG" ] && systemctl --user set-property --runtime $SLICE MemoryHigh=infinity
for i in 1 2 3; do curl -fs -o /dev/null --max-time 2 "http://127.0.0.1:$((18090+i))/exit" || kill ${PIDS[$i]}; done
for _ in $(seq 1 100); do ps -p ${PIDS[1]},${PIDS[2]},${PIDS[3]} >/dev/null || break; sleep 0.1; done
kill -9 ${PIDS[1]} ${PIDS[2]} ${PIDS[3]} 2>/dev/null
wait ${PIDS[1]} ${PIDS[2]} ${PIDS[3]} 2>/dev/null
[ -n "${BPID:-}" ] && wait "$BPID" 2>/dev/null

python3 - "$CSV" "$BUDGET" "$POLICY" "$cpu_ms" "$RES/$TAG.events.csv" "$RES/$TAG.lat" <<'PY'
import csv, sys, os
f, budget, pol, cpu, ev, lat = sys.argv[1], int(sys.argv[2]), sys.argv[3], sys.argv[4], sys.argv[5], sys.argv[6]
rows = list(csv.DictReader(open(f))); tot = [int(r['total_mib']) for r in rows]
over = sum(0.5 for x in tot if x > budget); excess = sum(max(0, x - budget) * 0.5 for x in tot)
n = w = 0
if os.path.exists(ev):
    for r in csv.DictReader(open(ev)):
        n += r['event'] == 'reclaim'; w += r['event'] == 'reclaim-wasted'
print(f"{pol}: peak={max(tot)} mean={sum(tot)/len(tot):.0f} end={tot[-1]} MiB  over_budget={over:.0f}s "
      f"excess={excess/1000:.1f}k MiB*s  qemu_cpu={cpu}ms  requests={n} wasted={w}")
if int(rows[-1]['cg_current_mib']):
    cg = [int(r['cg_current_mib']) for r in rows]
    l = sorted(open(lat).read().split("\n")) if os.path.exists(lat) else []
    print(f"  cgroup: peak={max(cg)} mean={sum(cg)/len(cg):.0f} MiB  stall={int(rows[-1]['cg_stall_ms'])/1000:.1f}s  "
          f"load latency: {', '.join(x for x in l if x)}")
PY
