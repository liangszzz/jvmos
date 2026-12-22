#!/usr/bin/env bash
# V18: jvmos against external baselines, under a load that shifts phase (A cache-heavy, B batch-heavy, A again).
# A static setting can be tuned for one phase only; elastic memory should win if it is worth having.
#   static100/200/300  no jvmos at all: no broker; product cache a plain size-bounded Caffeine of S MiB (pre-warmed),
#                      AI host tier bounded at HOSTMB; a static partition (= fixed requests/limits per component)
#   adm200/250/300     jvmos 0.1: broker admission (heap check, need) only; cache S MiB, AI host 128 MiB
#   kv-cheap, kv-svc   jvmos 0.2: elastic caches (bound 400 MiB) and AI KV under one budget
# Load (LoadGen): 360 s; A 0-120 s and 240-360 s: product 150/s per svc, a batch every 60 s per svc;
#   B 120-240 s: product 40/s, a batch every 10 s. Limit 3040M (V15 calibration, as V15b/V17).
# Usage: bench/v18/v18.sh   Env: REPS (5)  CELLS  LIMIT (3040)
set -uo pipefail
J=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd); REPS=${REPS:-5}; OUT=$J/bench/results/v18/cpu; L=${LIMIT:-3040}
C=${CELLS:-"static100 static200 static300 adm200 adm250 adm300 kv-cheap kv-svc"}
export B_START=120 B_END=240 BATCH_GAP=60 BATCH_GAP_B=10 PRODUCT_RPS=150 PRODUCT_RPS_B=40
mkdir -p $OUT; rm -f $OUT/DONE
cell() {   # tag -> v15.sh POLICY and env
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
    [ -s $R/$t.summary ] && continue          # resumable
    set -- $(cell $t); p=$1; shift
    env "$@" MEMHIGH=${L}M RESDIR=v18/cpu/r$r TAG=$t bash $J/bench/v15/v15.sh $p 360 > $R/$t.summary 2>&1
  done
done
python3 $J/bench/v17/v17-table.py $OUT $C > $OUT/table.md
python3 $J/bench/v18/v18-phase.py $OUT $C >> $OUT/table.md
echo DONE > $OUT/DONE
