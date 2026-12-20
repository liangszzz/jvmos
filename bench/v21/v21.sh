#!/usr/bin/env bash
# V21: the elastic budget without needless KV cuts (broker --kv-ai-floor). In V19c kv-cheap cut or froze the AI's
# cap whenever a batch was queued, though the slice had 400-900 MiB free: ~35 recomputes a run, AI p95 9.3 s, against
# 1.4 s for a static 320 MiB AI bound at the same batches and hit ratio. With the floor the AI keeps what it holds,
# and grows, until free memory falls under --kv-free; admission still decides when a batch runs.
# Same G1 setup, load (V19: A1 / batch window B / A2, 600 s), limit (3040M) and admission as V19b / V19c.
# Cells:
#   kv-cheap       jvmos 0.2 elastic budget (control, run again on the same day)
#   kv-floor       kv-cheap + --kv-ai-floor
#   adm230-h320    the best static cell (V19c)
#   adm200-h320    the most batches with a generous AI bound (V19c)
# Usage: bench/v21/v21.sh   Env: REPS (5)  CELLS  LIMIT  OUT
set -uo pipefail
J=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd); REPS=${REPS:-5}; L=${LIMIT:-3040}; DUR=600
OUT=${OUT:-$J/bench/results/v21/cpu}
C=${CELLS:-"kv-cheap kv-floor adm230-h320 adm200-h320"}
export B_START=200 B_END=400 BATCH_GAP=60 BATCH_GAP_B=15 BATCH_MB_MIN_B=350 BATCH_MB_MAX_B=500 PRODUCT_RPS=250 PRODUCT_RPS_B=40
export PHASES=A1:0:200,B:200:400,A2:400:600
mkdir -p $OUT; rm -f $OUT/DONE
cell() {
  case $1 in
    adm*-h*) s=${1#adm}; echo "fixed CACHEMB=${s%-h*} HOSTMB=${s#*-h}";;
    kv-cheap) echo "kv KVPRIO=cheap";;
    kv-floor) echo "kv KVPRIO=cheap KVFLOOR=1";;
  esac
}
for r in $(seq $REPS); do
  R=$OUT/r$r; mkdir -p $R
  for t in $C; do
    [ -s $R/$t.summary ] && continue
    set -- $(cell $t); p=$1; shift
    env "$@" MEMHIGH=${L}M RESDIR=${R#$J/bench/results/} TAG=$t bash $J/bench/v15/v15.sh $p $DUR > $R/$t.summary 2>&1
  done
done
python3 $J/bench/v17/v17-table.py $OUT $C > $OUT/table.md
python3 $J/bench/v18/v18-phase.py $OUT $C >> $OUT/table.md
echo DONE > $OUT/DONE
