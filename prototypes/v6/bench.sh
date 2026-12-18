#!/usr/bin/env bash
# V6: form B (JVM + in-process LKL on a TAP) vs form A (jvmos microvm, TAP + vhost-net) vs host (no isolation).
# Same server (V6Server), server pinned to SRV_CPUS (2 CPUs = the VM's 2 vCPUs), load generator on LOAD_CPUS.
# Usage: prototypes/v6/bench.sh CONFIG RUN     CONFIG = host | vm | lkl
set -uo pipefail
J=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd); cd $J; . ./env.sh
CFG=$1 RUN=$2 SRV_CPUS=${SRV_CPUS:-2,3} LOAD_CPUS=${LOAD_CPUS:-8-15}
RES=$J/prototypes/v6/results; mkdir -p $RES; OUT=$RES/$CFG-$RUN
case $CFG in
  host) IP=127.0.0.1; t0=$(date +%s%N)
        taskset -c $SRV_CPUS java -cp prototypes/v6/v6.jar V6Server jdk 8080 > $OUT.log 2>&1 & P=$! ;;
  vm)   IP=10.0.2.15; t0=$(date +%s%N)
        MEM=512M CPUS=${VCPUS:-2} TAP=vmtap0 SYSIMG=out/system-v6.erofs taskset -c $SRV_CPUS ./run.sh > $OUT.log 2>&1 < /dev/null & P=$! ;;
  lkl|lkl-ev)  K=${K:-1}; TAPS=$(seq -s, -f lkltap%g 0 $((K-1))); CIDRS=$(seq -s, -f 10.99.%g.2/24 0 $((K-1)))
        IPS=$(seq -s, -f 10.99.%g.2 0 $((K-1))); IP=10.99.0.2; t0=$(date +%s%N)
        taskset -c $SRV_CPUS java --enable-native-access=ALL-UNNAMED -cp prototypes/v6/v6.jar V6Server $CFG 8080 \
          /data/src/lkl/tools/lkl/lib/liblkl.so $TAPS $CIDRS > $OUT.log 2>&1 & P=$! ;;
esac
for _ in $(seq 2000); do curl -sf -o /dev/null --max-time 0.2 "http://$IP:8080/item?id=1" && break; sleep 0.005; done
ready_ms=$(( ($(date +%s%N) - t0) / 1000000 ))
{
  echo "config=$CFG run=$RUN k=${K:-1} cpus=$SRV_CPUS launch_to_first_response_ms=$ready_ms"
  idle_rss=$(( $(ps -o rss= -p $P) / 1024 )); echo "idle_rss_mib=$idle_rss"
  for c in 1 8 32; do taskset -c $LOAD_CPUS java -cp prototypes/v6/v6.jar V6Load ${IPS:-$IP} 8080 $c 15 3; done
  echo "rss_after_load_mib=$(( $(ps -o rss= -p $P) / 1024 ))"
} | tee $OUT.txt
kill $P 2>/dev/null; sleep 1; kill -9 $P 2>/dev/null; wait $P 2>/dev/null; true
