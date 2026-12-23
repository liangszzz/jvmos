#!/usr/bin/env bash
# arbiter end-to-end check on the k3s test node (K2: 0.1; K3: 0.2): the Helm chart deploys the node agent (list + watch), three pods
# of the example service use the Spring Boot starter (no -javaagent). Checks: the agent finds the pods through the
# watch, admits batch work by need, follows a pod that is deleted and recreated, and the node stays under its limit.
# 0.2 (K3) adds: the example's product reads go through a arbiter elastic Caffeine cache (arbiter.cache.enabled), and
# the agent runs with kvBudget=cheap and priceUnit=rate: it shrinks / regrows the caches by price.
# Usage: memory-arbiter/k8s/e2e.sh [memory.high=2000M] [duration_s=120]    Env: VER (0.2.1)  RESNAME (k3b)  KVBUDGET (cheap)
#   PRODUCT_RPS (60, product reads per pod per s)  VALUE_CHARS (512: product value size; K3b 4096, so the caches fill)
#   KEYS (200000)
# K3b: the load goes through one Service per pod (e2e1..3), so the recreated pod gets its traffic back
#   (K2 / K3 kept the old pod IP: every error was on the deleted pod).
set -uo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd); P=$JVMOS/memory-arbiter; . $JVMOS/env.sh; export KUBECONFIG=/etc/rancher/k3s/k3s.yaml
MEMHIGH=${1:-2000M}; DUR=${2:-120}; VER=${VER:-0.2.1}; RES=$JVMOS/research/bench/results/${RESNAME:-k3b}; mkdir -p $RES; rm -f $RES/*
SLICE=kubepods-burstable.slice; CG=/sys/fs/cgroup/kubepods.slice/$SLICE

# ---- jars, then images (local base images; Maven may fetch dependencies the first time) ----
MVN=${MVN:-$(command -v mvn || echo /data/tools/maven/bin/mvn)}; EX=$P/examples/sbapp-starter
{ $MVN -q -B -f $P/pom.xml install -DskipTests && $MVN -q -B -f $EX/pom.xml package dependency:copy-dependencies \
    -DincludeScope=runtime -DoutputDirectory=target/lib; } > $RES/maven.log 2>&1 || { tail -20 $RES/maven.log; exit 1; }
TAG=$VER bash $JVMOS/research/k8s/build.sh > $RES/build.log 2>&1 || { cat $RES/build.log; exit 1; }
docker tag jvmos-nodeagent:$VER arbiter-nodeagent:$VER
IMG=$P/examples/sbapp-starter/target/image; rm -rf $IMG; mkdir -p $IMG/lib
cp $P/examples/sbapp-starter/target/sbapp-starter.jar $IMG/app.jar
cp $EX/target/lib/*.jar $IMG/lib/     # the starter and arbiter-agent are among them
cp $P/examples/sbapp-starter/Dockerfile $IMG/
docker build -q -t arbiter-example-sbapp:$VER $IMG >/dev/null

# ---- the chart through k3s's helm-controller (HelmChart with the chart inlined) ----
kubectl delete helmchart -n kube-system arbiter-nodeagent --ignore-not-found --wait=true >/dev/null 2>&1
kubectl delete ns arbiter-system arbiter-e2e --ignore-not-found --wait=true >/dev/null 2>&1
kubectl delete clusterrole,clusterrolebinding arbiter-nodeagent --ignore-not-found >/dev/null 2>&1   # K1 left these (plain manifests)
CHART=$(mktemp -d)/arbiter-nodeagent-$VER.tgz
tar -C $P/k8s/helm -czf $CHART arbiter-nodeagent || exit 1
kubectl create ns arbiter-system >/dev/null
cat <<EOF | kubectl apply -f - >/dev/null
apiVersion: helm.cattle.io/v1
kind: HelmChart
metadata: {name: arbiter-nodeagent, namespace: kube-system}
spec:
  targetNamespace: arbiter-system
  chartContent: $(base64 -w0 $CHART)
  valuesContent: |-
    image: {tag: "$VER", pullPolicy: Never}
    policy: {kvBudget: ${KVBUDGET:-cheap}, priceUnit: rate}
    logDir: $RES
EOF
for _ in $(seq 120); do kubectl get ds -n arbiter-system arbiter-nodeagent >/dev/null 2>&1 && break; sleep 1; done
kubectl rollout status -n arbiter-system ds/arbiter-nodeagent --timeout=120s

# ---- three example pods ----
kubectl create ns arbiter-e2e >/dev/null
pod() { cat <<EOF
apiVersion: v1
kind: Pod
metadata:
  name: $1
  namespace: arbiter-e2e
  labels:
    app: arbiter-e2e
    jvmos.io/vm: $1
  annotations:
    jvmos.io/agent-port: "9100"
spec:
  terminationGracePeriodSeconds: 1
  containers:
  - name: app
    image: arbiter-example-sbapp:$VER
    imagePullPolicy: Never
    env:
    - name: JAVA_OPTS
      value: "-Darbiter.example.value-chars=${VALUE_CHARS:-512} -XX:+UseG1GC -Xms16m -Xmx600m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=20 -XX:+ExplicitGCInvokesConcurrent"
    readinessProbe:
      httpGet:
        path: /api/items?n=1
        port: 8080
      periodSeconds: 2
    resources:
      requests:
        cpu: 100m
        memory: 256Mi
      limits:
        memory: 1500Mi
---
EOF
}
svc() { cat <<EOF
apiVersion: v1
kind: Service
metadata: {name: $1, namespace: arbiter-e2e}
spec:
  selector: {jvmos.io/vm: $1}
  ports: [{port: 8080, targetPort: 8080}]
---
EOF
}
{ pod e2e1; pod e2e2; pod e2e3; svc e2e1; svc e2e2; svc e2e3; } | kubectl apply -f - >/dev/null
kubectl wait -n arbiter-e2e --for=condition=Ready pod -l app=arbiter-e2e --timeout=180s >/dev/null
sudo systemctl set-property --runtime $SLICE MemoryHigh=$MEMHIGH MemorySwapMax=0
IPS=$(for p in e2e1 e2e2 e2e3; do echo -n "$(kubectl get svc -n arbiter-e2e $p -o jsonpath='{.spec.clusterIP}'):8080 "; done)
echo "services: $IPS"

# ---- load; in the middle, delete one pod and recreate it ----
PRODUCT_RPS=${PRODUCT_RPS:-60} KEYS=${KEYS:-200000} java $JVMOS/research/bench/LoadGen.java $RES/e2e.a $DUR $IPS > $RES/e2e.latency.txt 2>&1 & LA=$!
echo "t_s,cg_current_mib,cg_high_mib" > $RES/e2e.csv; t0=$(date +%s)
( sleep $((DUR / 2)); kubectl delete pod -n arbiter-e2e e2e3 --wait=true >/dev/null; pod e2e3 | kubectl apply -f - >/dev/null; echo "$(( $(date +%s) - t0 )) recreated e2e3" > $RES/e2e.recreate ) &
while kill -0 $LA 2>/dev/null; do
  echo "$(( $(date +%s) - t0 )),$(( $(cat $CG/memory.current) >> 20 )),$(( $(cat $CG/memory.high) >> 20 ))" >> $RES/e2e.csv; sleep 1
done
wait
sudo systemctl set-property --runtime $SLICE MemoryHigh=infinity
kubectl logs -n arbiter-system ds/arbiter-nodeagent > $RES/agent.log 2>&1

echo "== events"; cut -d, -f2 $RES/events.csv | sort | uniq -c
echo "== discovery"; grep -E "discovered|k8s-" $RES/events.csv
echo "== elastic (0.2)"; grep -E ",(kvbudget|heapshrink)," $RES/events.csv | head -5; echo "kvbudget=$(grep -c ,kvbudget, $RES/events.csv) heapshrink=$(grep -c ,heapshrink, $RES/events.csv)"
for p in e2e1 e2e2; do ip=$(kubectl get pod -n arbiter-e2e $p -o jsonpath='{.status.podIP}'); echo "$p: $(python3 -c "import socket,sys; s=socket.create_connection((sys.argv[1],9100),2); s.sendall(b'STAT\n'); print(s.makefile().readline())" $ip 2>/dev/null | grep -oE "(elastic_mib|elastic_cheap_mib|elastic_cost_ms_per_mib|products_mib|mem_budget_mib)=[^ ]*" | tr "\n" " ")"; done
echo "== recreate"; cat $RES/e2e.recreate
echo "== load"; cat $RES/e2e.latency.txt
echo "== errors by pod and 10 s window"; python3 -c "
import csv,collections; c=collections.Counter()
for r in csv.DictReader(open('$RES/e2e.a.req.csv')):
    if r['status']!='200': c[(r['vm'], int(float(r['t_s'])//10*10))]+=1
print(sorted(c.items()) or 'none')"
python3 -c "
import csv; r=list(csv.DictReader(open('$RES/e2e.csv'))); c=[int(x['cg_current_mib']) for x in r]
print(f'cgroup mean={sum(c)//len(c)} peak={max(c)} MiB, memory.high={r[-1][\"cg_high_mib\"]} MiB')"
kubectl delete ns arbiter-e2e --wait=false >/dev/null
kubectl delete helmchart -n kube-system arbiter-nodeagent >/dev/null
