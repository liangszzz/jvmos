#!/usr/bin/env bash
# V9b fairness: microvms at 1900M with the same container-safe admission
set -uo pipefail
cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.."; export RES=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd)/bench/results/v9
for k in 1 2; do
  EXTRA_JOPTS=-XX:+ExplicitGCInvokesConcurrent BROKER_SIGNAL="--headroom 500" \
    BROKER_ARGS="--hint --max-held 32 --admit-need --admit-factor 1.4 --admit-serial --stall-guard 10 --agent-timeout 1" \
    RUNTIME=microvm MEMHIGH=1900M TAG=vm-1900M-safe-$k bench/e8.sh broker 180 > $RES/vm-1900M-safe-$k.summary 2>&1
done
echo DONE > $RES/DONE5
