#!/usr/bin/env bash
# V19: looking for a load where elastic memory beats a tuned static cache (V18: it did not).
# A nightly batch window: during the day (A) a large cache pays off; in the window (B) the batches are much larger,
# so a static cache must stay small for them to fit the heap, while an elastic one can give room for the window only.
#   A1 0-200 s, A2 400-600 s: product 250/s per svc, a batch (150-350 MiB) every 60 s per svc
#   B  200-400 s:             product 40/s, a batch of 350-500 MiB every 15 s per svc (900 MiB heaps)
# Cells: adm100/200/300/400 (jvmos 0.1: admission + a static cache of S MiB; V18 showed admission is needed),
#        kv-cheap (jvmos 0.2, bound 400 MiB). Limit 3040M, as V15b-V18.
#        kv-cheap-wait: + --heap-wait 10 (added after the pilot, r1: cheap never gave more than its cold tail, so the
#        window's batches waited behind full heaps: 161 holds, 0 shrinks). Pilot r1 is kept apart (results/v19/pilot).
# Usage: bench/v19/v19.sh   Env: REPS (5)  CELLS  LIMIT
set -uo pipefail
J=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd); REPS=${REPS:-5}; OUT=$J/bench/results/v19/cpu; L=${LIMIT:-3040}; DUR=600
C=${CELLS:-"adm100 adm200 adm300 adm400 kv-cheap kv-cheap-wait"}
export B_START=200 B_END=400 BATCH_GAP=60 BATCH_GAP_B=15 BATCH_MB_MIN_B=350 BATCH_MB_MAX_B=500 PRODUCT_RPS=250 PRODUCT_RPS_B=40
export PHASES=A1:0:200,B:200:400,A2:400:600
mkdir -p $OUT; rm -f $OUT/DONE
cell() {
  case $1 in
    static*) echo "none CACHEMB=${1#static} HOSTMB=128";;
    adm*)    echo "fixed CACHEMB=${1#adm} HOSTMB=128";;
    kv-cheap) echo "kv KVPRIO=cheap";;
    kv-cheap-wait) echo "kv KVPRIO=cheap HEAPWAIT=10";;
    kv-svc)   echo "kv KVPRIO=services";;
  esac
}
for r in $(seq $REPS); do
  R=$OUT/r$r; mkdir -p $R
  for t in $C; do
    [ -s $R/$t.summary ] && continue
    set -- $(cell $t); p=$1; shift
    env "$@" MEMHIGH=${L}M RESDIR=v19/cpu/r$r TAG=$t bash $J/bench/v15/v15.sh $p $DUR > $R/$t.summary 2>&1
  done
done
python3 $J/bench/v17/v17-table.py $OUT $C > $OUT/table.md
python3 $J/bench/v18/v18-phase.py $OUT $C >> $OUT/table.md
echo DONE > $OUT/DONE
