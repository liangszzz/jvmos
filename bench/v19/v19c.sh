#!/usr/bin/env bash
# V19c: the static setting V19b left open (bench/results/v19b/README.md, finding 4).
# In V19b the elastic budget beat its own mean split set statically, because the AI's KV demand grows during the run
# (41 / 131 / 228 MiB by phase, peak 293) and a static bound stops it. A static bound is a cap, not a reservation:
# with a cap above that peak the AI can grow as under the elastic budget. What a static setting lacks is a way to take
# KV back when a batch needs room. Does that matter on this load?
#   adm230-h320  kv-cheap's cache size, AI bound above its peak
#   adm200-h320  the cache size that ran the most batches in V19 / V19b, AI bound above the peak
#   kv-cheap     anchor (V19 46.8 / 0.761, V19b 47.4 / 0.761)
# Same load, limit and admission as V19 / V19b. Usage: bench/v19/v19c.sh   Env: REPS (5)  CELLS  LIMIT
set -uo pipefail
J=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd); REPS=${REPS:-5}; OUT=$J/bench/results/v19c/cpu; L=${LIMIT:-3040}; DUR=600
C=${CELLS:-"kv-cheap adm230-h320 adm200-h320"}
export B_START=200 B_END=400 BATCH_GAP=60 BATCH_GAP_B=15 BATCH_MB_MIN_B=350 BATCH_MB_MAX_B=500 PRODUCT_RPS=250 PRODUCT_RPS_B=40
export PHASES=A1:0:200,B:200:400,A2:400:600
mkdir -p $OUT; rm -f $OUT/DONE
cell() {
  case $1 in
    adm*-h*) s=${1#adm}; echo "fixed CACHEMB=${s%-h*} HOSTMB=${s#*-h}";;
    kv-cheap) echo "kv KVPRIO=cheap";;
  esac
}
for r in $(seq $REPS); do
  R=$OUT/r$r; mkdir -p $R
  for t in $C; do
    [ -s $R/$t.summary ] && continue
    set -- $(cell $t); p=$1; shift
    env "$@" MEMHIGH=${L}M RESDIR=v19c/cpu/r$r TAG=$t bash $J/bench/v15/v15.sh $p $DUR > $R/$t.summary 2>&1
  done
done
python3 $J/bench/v17/v17-table.py $OUT $C > $OUT/table.md
python3 $J/bench/v18/v18-phase.py $OUT $C >> $OUT/table.md
echo DONE > $OUT/DONE
