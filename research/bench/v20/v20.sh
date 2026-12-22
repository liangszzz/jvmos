#!/usr/bin/env bash
# V20: the V19 load on ZGC. Every run up to V19c used G1 (bench/v15/v15.sh). Two questions:
#   1. Does what V18-V19c found on G1 hold on ZGC: admission keeps the node safe, kv-cheap vs tuned static settings?
#   2. G1 vs ZGC for the same cell: batches, hit ratio, AI tail, slice memory.
# ZGC gives heap back by uncommitting regions idle for ZUncommitDelay (here 5 s, ZDELAY), not by shrinking at a
# collection as G1 does with Min/MaxHeapFreeRatio, so the reclaim path and heap-based admission may behave differently.
# Cells (same names and meaning as V19b / V19c; G1 results for each are in bench/results/v19b and v19c):
#   kv-cheap       jvmos 0.2 elastic budget
#   adm200-h128    V19's admission + 200 MiB cell
#   adm230-h144    kv-cheap's mean split, static (V19b)
#   adm230-h320    the best static cell on G1 (V19c)
#   adm200-h320    the most batches with a generous AI bound on G1 (V19c)
# The first pilot ran with no SoftMaxHeapSize: every service heap grew to ~750 MiB whatever its cache, the slice
# stayed above the limit and stalled (results in bench/results/v20/zgc-nosoft). ZSOFT (default 500m, about what a
# service heap commits on G1 here) is ZGC's soft target; it may still grow past it, up to -Xmx, for a batch.
# Usage: bench/v20/v20.sh   Env: REPS (5; 1 for the pilot)  CELLS  LIMIT  GC (zgc)  ZSOFT (500m)  OUT
set -uo pipefail
J=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd); REPS=${REPS:-5}; L=${LIMIT:-3040}; DUR=600
GCN=${GC:-zgc}; export ZSOFT=${ZSOFT-500m}; OUT=${OUT:-$J/bench/results/v20/$GCN-soft${ZSOFT%m}}
C=${CELLS:-"kv-cheap adm200-h128 adm230-h144 adm230-h320 adm200-h320"}
export B_START=200 B_END=400 BATCH_GAP=60 BATCH_GAP_B=15 BATCH_MB_MIN_B=350 BATCH_MB_MAX_B=500 PRODUCT_RPS=250 PRODUCT_RPS_B=40
export PHASES=A1:0:200,B:200:400,A2:400:600
export GC=$GCN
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
    env "$@" MEMHIGH=${L}M RESDIR=${R#$J/bench/results/} TAG=$t bash $J/bench/v15/v15.sh $p $DUR > $R/$t.summary 2>&1
  done
done
python3 $J/bench/v17/v17-table.py $OUT $C > $OUT/table.md
python3 $J/bench/v18/v18-phase.py $OUT $C >> $OUT/table.md
echo DONE > $OUT/DONE
