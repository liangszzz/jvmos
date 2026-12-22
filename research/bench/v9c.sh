#!/usr/bin/env bash
set -uo pipefail
cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.."; export RES=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd)/bench/results/v9; rm -f $RES/DONE3
for L in 1500M:500 1400M:400; do M=${L%:*} H=${L#*:}
  mv $RES/c-$M-broker.summary $RES/c-$M-broker.crashed.summary 2>/dev/null
  EXTRA_JOPTS=-XX:+ExplicitGCInvokesConcurrent BROKER_SIGNAL="--headroom $H" BROKER_ARGS="--hint --max-held 32 --admit-need" \
    RUNTIME=container MEMHIGH=$M MEMMAX=3000M TAG=c-$M-broker bench/e8.sh broker 180 > $RES/c-$M-broker.summary 2>&1
done
echo DONE > $RES/DONE3
