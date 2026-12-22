#!/usr/bin/env bash
# V19b: the static baseline V19 lacked. In V19 the elastic cells gave the AI the memory the caches left
# (139-141 MiB host KV, AI p95 6.8-10.3 s) while every static cell capped the AI host tier at 128 MiB (p95 39-44 s).
# Here the static cells also size the AI host tier, at and above the elastic cells' mean split:
#   adm230-h144  kv-cheap's mean split (cache 230 MiB, AI ~140 MiB)
#   adm200-h144  kv-cheap-wait's mean split (cache 201 MiB, AI ~141 MiB)
#   adm200-h192, adm250-h192  more AI memory than the elastic cells used
#   kv-cheap, adm200-h128  V19 cells rerun in the same session, as anchors against drift since V19
# Same load, limit and admission as V19 (bench/v19/v19.sh). Usage: bench/v19/v19b.sh   Env: REPS (5)  CELLS  LIMIT
set -uo pipefail
J=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd); REPS=${REPS:-5}; OUT=$J/bench/results/v19b/cpu; L=${LIMIT:-3040}; DUR=600
C=${CELLS:-"kv-cheap adm200-h128 adm230-h144 adm200-h144 adm200-h192 adm250-h192"}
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
    env "$@" MEMHIGH=${L}M RESDIR=v19b/cpu/r$r TAG=$t bash $J/bench/v15/v15.sh $p $DUR > $R/$t.summary 2>&1
  done
done
python3 $J/bench/v17/v17-table.py $OUT $C > $OUT/table.md
python3 $J/bench/v18/v18-phase.py $OUT $C >> $OUT/table.md
echo DONE > $OUT/DONE
