#!/usr/bin/env bash
# V22b (direction 2 on the CPU node): a service-side overload. The V19-V21 load (no AI peaks: on this node they
# saturate the AI's compute before memory runs short) under a lower limit, so the batch window B is short of memory
# and A1 / A2 are not. A static cache size picks one point for the whole run: big (hit ratio) or small (batches).
# The elastic budget can give cache to batches in B (--heap-wait, V19) and grow back in A2. Does it get past the
# static frontier when the shortage comes and goes?
# Cells: adm230-h320 adm200-h320 adm170-h320 (static frontier), kv-floor320 (V21), kv-floor320-w10 (+ --heap-wait 10)
# Usage: bench/v22/v22b.sh   Env: REPS (5)  CELLS  LIMIT (2850)  OUT
set -uo pipefail
J=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd)
export AIPEAKS=none LIMIT=${LIMIT:-2850} OUT=${OUT:-$J/bench/results/v22b/cpu} \
  CELLS=${CELLS:-"kv-floor320 kv-floor320-w10 adm230-h320 adm200-h320 adm170-h320"}
exec bash $J/bench/v22/v22.sh
