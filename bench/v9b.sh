#!/usr/bin/env bash
# V9b: containers at equivalent pressure (limit minus idle floor ~ the VMs' 1900M case)
set -uo pipefail
cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.."; export RES=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd)/bench/results/v9; rm -f $RES/DONE2
B() { EXTRA_JOPTS=-XX:+ExplicitGCInvokesConcurrent BROKER_SIGNAL="--headroom 500" BROKER_ARGS="--hint --max-held 32 --admit-need" "$@"; }
for L in 1500M 1400M; do
  RUNTIME=container MEMHIGH=$L MEMMAX=3000M TAG=c-$L-none bench/e8.sh none 180 > $RES/c-$L-none.summary 2>&1
  RUNTIME=container MEMHIGH=$L MEMMAX=3000M TAG=c-$L-timer bench/e8.sh timer 180 > $RES/c-$L-timer.summary 2>&1
  B env RUNTIME=container MEMHIGH=$L MEMMAX=3000M TAG=c-$L-broker bench/e8.sh broker 180 > $RES/c-$L-broker.summary 2>&1
done
echo DONE > $RES/DONE2
