#!/usr/bin/env bash
# Form C (Java virtio-net driver + Java TCP/IP in ring 0, apps in module layers) under the V6 HTTP benchmark.
# Usage: bench/bench-c.sh RUN [SRV_CPUS]   -> bench/results/jkern-RUN.txt
set -uo pipefail
FBC=/data/jvmos/formbc; J=/data/jvmos; cd $FBC; . $J/env.sh
RUN=${1:-1} SRV_CPUS=${SRV_CPUS:-2,3} LOAD_CPUS=${LOAD_CPUS:-8-15} CONNS=${CONNS:-"1 8 32"} SECS=${SECS:-15}
RES=$FBC/bench/results; mkdir -p $RES; OUT=$RES/formc-$RUN
PF=$FBC/out/jkern.pid; [ -f $PF ] && kill $(cat $PF) 2>/dev/null; rm -f $PF; sleep 0.3
IP=10.98.0.2; t0=$(date +%s%N)
JAVADEV=1 PIDFILE=$PF NET=jktap0 STATS=${STATS:-1} MEM=${MEM:-512M} taskset -c $SRV_CPUS ./run.sh --module-path /formc/mods --enable-native-access=jkern.kernel --illegal-native-access=deny ${JOPTS:-} "-Djkern.grant=app.items=8080;app.evil=8081" -m jkern.kernel/jkern.kernel.Kernel > $OUT.log 2>&1 < /dev/null & P=$!
for _ in $(seq 2000); do curl -sf -o /dev/null --max-time 0.2 "http://$IP:8080/item?id=1" && break; sleep 0.005; done
ready_ms=$(( ($(date +%s%N) - t0) / 1000000 ))
QP=$(cat $PF)
{
  echo "config=formc run=$RUN cpus=$SRV_CPUS launch_to_first_response_ms=$ready_ms"
  echo "idle_rss_mib=$(( $(ps -o rss= -p $QP) / 1024 ))"
  for c in $CONNS; do taskset -c $LOAD_CPUS java -cp $J/v6/v6.jar V6Load $IP 8080 $c $SECS 3; done
  echo "rss_after_load_mib=$(( $(ps -o rss= -p $QP) / 1024 ))"
} | tee $OUT.txt
kill $QP 2>/dev/null; sleep 1; kill -9 $QP 2>/dev/null; wait $P 2>/dev/null; true
