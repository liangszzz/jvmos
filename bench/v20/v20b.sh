#!/usr/bin/env bash
# V20b: V20 with the agent's ZGC reclaim path (agent/JvmosAgent.java, RECLAIM on ZGC).
# In V20 a RECLAIM on ZGC handed back nothing: System.gc() frees the heap but ZGC keeps it committed, so the slice
# stayed ~300 MiB fuller than on G1 and admission held batches back (17-37 of 57 vs 45-51 on G1). The agent now also
# lowers SoftMaxHeapSize to the live set + 25 % and waits up to 1.5 s for the uncommit, then raises the soft max
# again as the live set grows. ZUncommitDelay is 1 s here (5 s in V20) so the uncommit can land within that wait:
# V20b changes the agent and the delay together.
# Same cells, load and limit as V20. Usage: bench/v20/v20b.sh   Env: REPS (5)  CELLS  LIMIT  ZSOFT (500m)
set -uo pipefail
J=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd)
export ZDELAY=${ZDELAY:-1}
OUT=${OUT:-$J/bench/results/v20b/zgc-soft$(z=${ZSOFT:-500m}; echo ${z%m})} exec bash $J/bench/v20/v20.sh
