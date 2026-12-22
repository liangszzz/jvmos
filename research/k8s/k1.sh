#!/usr/bin/env bash
# K1: V10 on Kubernetes (k3s, Docker runtime), the node agent as a DaemonSet.
# Usage: k8s/k1.sh POLICY [duration_s=180]     POLICY none | serial | parallel
# Env: MEMHIGH (memory.high of kubepods-burstable.slice, e.g. 2452M), TAG
# Same services, load and broker policy as bench/v10/v10.sh PROFILE=ab; what changes:
#   - the services are pods (pod network, port 8080, agent 9100 on the pod IP), not docker run --network host;
#   - the node limit is memory.high of kubepods-burstable.slice (the pods' QoS slice), set as a systemd runtime
#     property (the slice is a systemd unit; kubelet's periodic QoS update would otherwise reset a raw write);
#   - the broker runs in a DaemonSet pod and finds the pods through the API server (--discover-k8s).
set -uo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd); . $JVMOS/env.sh; POLICY=$1 DUR=${2:-180}; TAG=${TAG:-$POLICY}
export KUBECONFIG=/etc/rancher/k3s/k3s.yaml
K=$JVMOS/k8s; RES=$JVMOS/bench/results/k1; mkdir -p $RES
SLICE=kubepods-burstable.slice; CG=/sys/fs/cgroup/kubepods.slice/$SLICE
cleanup() {
  kubectl delete ds -n jvmos-system jvmos-nodeagent --ignore-not-found --wait=true >/dev/null 2>&1
  kubectl delete pod -n jvmos-bench -l app=jvmos-bench --ignore-not-found --wait=true --timeout=60s >/dev/null 2>&1
  sudo systemctl set-property --runtime $SLICE MemoryHigh=infinity >/dev/null 2>&1
}
cleanup
kubectl get ns jvmos-bench >/dev/null 2>&1 || kubectl create ns jvmos-bench >/dev/null
pod() { sed "s/__NAME__/$1/; s/__XMX__/$2/; s/__LIMIT__/$3/" $K/workload.yaml; echo ---; }
{ for i in 1 2 3; do pod v10a$i 700m 1500Mi; done; for i in 4 5 6; do pod v10b$i 500m 1200Mi; done; } | kubectl apply -f - >/dev/null
kubectl wait -n jvmos-bench --for=condition=Ready pod -l app=jvmos-bench --timeout=180s >/dev/null
for i in 1 2 3 4 5 6; do
  n=$( [ $i -le 3 ] && echo v10a$i || echo v10b$i )
  for _ in $(seq 600); do kubectl logs -n jvmos-bench $n 2>&1 | grep -q JVMOS_APP_READY && break; sleep 0.2; done
  IP[$i]=$(kubectl get pod -n jvmos-bench $n -o jsonpath='{.status.podIP}')
done
[ -n "${MEMHIGH:-}" ] && sudo systemctl set-property --runtime $SLICE MemoryHigh=$MEMHIGH MemoryMax=${MEMMAX:-6000M} MemorySwapMax=0
sleep 3
pids() { cat $CG/*pod*/docker-*.scope/cgroup.procs 2>/dev/null; }
cpu() { local s=0; for p in $(pids); do s=$((s + $(awk '{print $14+$15}' /proc/$p/stat 2>/dev/null || echo 0))); done; echo $s; }
stall() { sed -n 's/^some .*total=//p' $CG/memory.pressure; }
cpu0=$(cpu); stall0=$(stall)
BARGS="--hint --max-held 32 --admit-need --admit-factor 1.4 --stall-guard 10 --agent-timeout 1"
case $POLICY in
  serial)   BARGS="$BARGS --admit-serial" ;;
  parallel) BARGS="$BARGS --admit-parallel" ;;
esac
if [ "$POLICY" != none ]; then
  ARGS="--discover-k8s jvmos.io/agent-port --cgroot /host/cgroup --cg /host/cgroup/kubepods.slice/$SLICE --headroom ${HEADROOM:-500} $BARGS --log /out/$TAG.events.csv"
  JARGS=$(python3 -c 'import json,sys; print(json.dumps(sys.argv[1:]))' $ARGS)
  sed "s#__ARGS__#$JARGS#; s#__OUT__#$RES#" $K/nodeagent.yaml | kubectl apply -f - >/dev/null
  kubectl rollout status -n jvmos-system ds/jvmos-nodeagent --timeout=60s >/dev/null
  for _ in $(seq 50); do [ "$(cat $RES/$TAG.events.csv 2>/dev/null | grep -c discovered)" -ge 6 ] && break; sleep 0.2; done
fi
java $JVMOS/bench/LoadGen.java $RES/$TAG.a $DUR ${IP[1]}:8080 ${IP[2]}:8080 ${IP[3]}:8080 > $RES/$TAG.a.latency.txt 2>&1 & LA=$!
SEED=2 ITEMS_RPS=20 REPORT_RPS=15 BATCH_GAP=20 PERIOD=40 java $JVMOS/bench/LoadGen.java $RES/$TAG.b $DUR ${IP[4]}:8080 ${IP[5]}:8080 ${IP[6]}:8080 \
  > $RES/$TAG.b.latency.txt 2>&1 & LB=$!
echo "t_s,cg_current_mib,cg_stall_ms,cg_high_mib" > $RES/$TAG.csv; t0=$(date +%s.%N)
while kill -0 $LA 2>/dev/null || kill -0 $LB 2>/dev/null; do
  h=$(cat $CG/memory.high); [ "$h" = max ] && h=0 || h=$((h >> 20))
  printf '%.1f,%d,%d,%d\n' $(echo "$(date +%s.%N) - $t0" | bc) $(( $(cat $CG/memory.current) >> 20 )) $(( ($(stall) - stall0) / 1000 )) $h >> $RES/$TAG.csv
  sleep 0.5
done
cpu_ms=$(( ($(cpu) - cpu0) * 1000 / $(getconf CLK_TCK) ))
[ "$POLICY" != none ] && kubectl logs -n jvmos-system ds/jvmos-nodeagent > $RES/$TAG.broker.log 2>&1
kubectl get pod -n jvmos-bench -o custom-columns=NAME:.metadata.name,RESTARTS:.status.containerStatuses[0].restartCount,REASON:.status.containerStatuses[0].lastState.terminated.reason --no-headers > $RES/$TAG.pods.txt
cleanup
python3 - $RES/$TAG.csv $cpu_ms $TAG <<'PY'
import csv, sys
rows = list(csv.DictReader(open(sys.argv[1]))); cg = [int(r['cg_current_mib']) for r in rows]; hi = {r['cg_high_mib'] for r in rows}
print(f"{sys.argv[3]}: cgroup mean={sum(cg)/len(cg):.0f} peak={max(cg)} MiB  stall={int(rows[-1]['cg_stall_ms'])/1000:.1f}s  cpu={sys.argv[2]}ms  high={'/'.join(sorted(hi))}")
PY
echo "[pods]"; cat $RES/$TAG.pods.txt
for g in a b; do echo "[$g]"; cat $RES/$TAG.$g.latency.txt; done
