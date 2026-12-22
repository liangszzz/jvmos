#!/usr/bin/env bash
# V9: the E8 scenario (Spring Boot x3, open-loop traffic + batches, one MemoryHigh slice) with the same JVMs as
# host processes in cgroup scopes (RUNTIME=container) vs microvms. Broker = E11 configuration.
set -uo pipefail
cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.."; export RES=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd)/bench/results/v9; mkdir -p $RES
B() { EXTRA_JOPTS=-XX:+ExplicitGCInvokesConcurrent BROKER_SIGNAL="--headroom 500" BROKER_ARGS="--hint --max-held 32 --admit-need" "$@"; }
run() { echo "=== $*"; env "$@" > /dev/null 2>&1; }
# idle floor of one instance (after warm-up + RECLAIM), container: scope memory.current
floor() {
  systemd-run --user --scope --unit=v9floor-$$ -q out/jre-sb/bin/java -XX:+UseG1GC -Xms16m -Xmx700m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=20 \
    -javaagent:out/jvmos-agent.jar=19199 -Xshare:auto -Xlog:disable -Dserver.port=18099 -jar sbapp/target/sbapp.jar > /tmp/v9floor.log 2>&1 &
  P=$!; for _ in $(seq 600); do grep -qa JVMOS_APP_READY /tmp/v9floor.log && break; sleep 0.05; done
  for _ in $(seq 200); do curl -s -o /dev/null "http://127.0.0.1:18099/api/items?n=50"; curl -s -o /dev/null "http://127.0.0.1:18099/api/report?kb=2048"; done
  curl -s -o /dev/null "http://127.0.0.1:18099/api/batch?mb=200&secs=2"
  exec 3<>/dev/tcp/127.0.0.1/19199; printf 'RECLAIM\n' >&3; timeout 10 head -1 <&3; exec 3<&-; sleep 8
  CG=/sys/fs/cgroup$(systemctl --user show -p ControlGroup --value v9floor-$$.scope)
  echo "container_floor rss_mib=$(( $(ps -o rss= -p $P) / 1024 )) cgroup_current_mib=$(( $(cat $CG/memory.current) >> 20 )) $(grep -E '^(anon|file) ' $CG/memory.stat | awk '{printf "%s_mib=%d ", $1, $2/1048576}')"
  curl -s -o /dev/null --max-time 2 http://127.0.0.1:18099/api/exit; sleep 2; kill -9 $P 2>/dev/null
}
floor > $RES/floor.txt 2>&1; cat $RES/floor.txt
for i in 1 2 3; do sleep 1; done
RUNTIME=container TAG=c-cal-none bench/e8.sh none 180 > $RES/c-cal-none.summary 2>&1
for L in 2200M 1900M; do
  RUNTIME=container MEMHIGH=$L TAG=c-$L-none bench/e8.sh none 180 > $RES/c-$L-none.summary 2>&1
  RUNTIME=container MEMHIGH=$L TAG=c-$L-timer bench/e8.sh timer 180 > $RES/c-$L-timer.summary 2>&1
  for k in 1 2; do B env RUNTIME=container MEMHIGH=$L TAG=c-$L-broker-$k bench/e8.sh broker 180 > $RES/c-$L-broker-$k.summary 2>&1; done
  B env RUNTIME=microvm MEMHIGH=$L TAG=vm-$L-broker bench/e8.sh broker 180 > $RES/vm-$L-broker.summary 2>&1
done
echo DONE > $RES/DONE
