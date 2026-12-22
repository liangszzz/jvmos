#!/usr/bin/env bash
# V9b: containers at 1500M / 1400M with container-safe admission (factor 1.4, serial, stall guard 10 s)
set -uo pipefail
cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.."; export RES=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd)/bench/results/v9; rm -f $RES/DONE4
for L in 1500M:500 1400M:400; do M=${L%:*} H=${L#*:}
  for k in 1 2; do
  EXTRA_JOPTS=-XX:+ExplicitGCInvokesConcurrent BROKER_SIGNAL="--headroom $H" \
    BROKER_ARGS="--hint --max-held 32 --admit-need --admit-factor 1.4 --admit-serial --stall-guard 10 --agent-timeout 1" \
    RUNTIME=container MEMHIGH=$M MEMMAX=3000M TAG=c-$M-safe-$k bench/e8.sh broker 180 > $RES/c-$M-safe-$k.summary 2>&1
  done
done
echo DONE > $RES/DONE4
