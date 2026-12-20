#!/usr/bin/env bash
# V22 (direction 2): a load whose total demand exceeds the slice at times. Up to V21 memory was never short: the AI's
# host tier grew to ~310 MiB by 600 s and the slice peaked ~300 MiB under its limit, so a static 320 MiB AI bound
# cost nothing. V22 adds periodic AI peaks (AIPEAKS: AIPEAKUSERS more chat users per window, who end their
# conversations and leave at the window's end), one of them inside the batch window B. A static setting must now
# either keep the AI bound low (recomputes in the peaks) or set it high (less room for batches when a peak and B
# overlap); the elastic budget can move memory between them. Does it beat both?
# Same G1 setup, services, batches, phases (A1 0-200 s / B 200-400 s / A2 400-600 s) and limit (3040M) as V19-V21.
# Cells:
#   kv-cheap       jvmos 0.2 elastic budget (control)
#   kv-floor320    kv-cheap + --kv-ai-floor 320 (V21)
#   adm230-h320    static: 230 MiB cache per service, 320 MiB AI host tier (best static cell in V19c / V21)
#   adm230-h640    static: the same caches, an AI bound large enough for the peaks
#   cal            no broker, no limit (calibration: the slice's demand with the peaks)
# Cell suffixes: -wN = --heap-wait N (V19).
# Usage: bench/v22/v22.sh   Env: REPS (5)  CELLS  LIMIT  OUT  AIPEAKS (60:180,240:380,440:560; none = no peaks)
#        AIPEAKUSERS (40)  AIPEAKRAMP (30). On the CPU node the AI's peaks saturate its compute long before memory
#        runs short (pilots in v22/pilot-*); the AI-peak sweep runs on the GPU node (v22-gpu.sh), and the CPU node
#        runs a service-side overload instead (v22b.sh).
set -uo pipefail
J=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd); REPS=${REPS:-5}; L=${LIMIT:-3040}; DUR=600
OUT=${OUT:-$J/bench/results/v22/cpu}
C=${CELLS:-"kv-cheap kv-floor320 adm230-h320 adm230-h640"}
export B_START=200 B_END=400 BATCH_GAP=60 BATCH_GAP_B=15 BATCH_MB_MIN_B=350 BATCH_MB_MAX_B=500 PRODUCT_RPS=250 PRODUCT_RPS_B=40
export PHASES=A1:0:200,B:200:400,A2:400:600
export AIPEAKS=${AIPEAKS:-60:180,240:380,440:560} AIPEAKUSERS=${AIPEAKUSERS:-40}
[ "$AIPEAKS" = none ] && unset AIPEAKS
mkdir -p $OUT; rm -f $OUT/DONE
cell() {
  local c=${1%-w*} w=""; [ "$c" != "$1" ] && w="HEAPWAIT=${1##*-w}"
  case $c in
    cal) echo "none";;
    adm*-h*) s=${c#adm}; echo "fixed CACHEMB=${s%-h*} HOSTMB=${s#*-h}";;
    kv-cheap) echo "kv KVPRIO=cheap $w";;
    kv-floor*) echo "kv KVPRIO=cheap KVFLOOR=${c#kv-floor} $w";;
  esac
}
for r in $(seq $REPS); do
  R=$OUT/r$r; mkdir -p $R
  for t in $C; do
    [ -s $R/$t.summary ] && continue
    set -- $(cell $t); p=$1; shift
    M="MEMHIGH=${L}M"; [ $p = none ] && M="MEMHIGH=infinity"  # cal: no limit (MemoryMax from MEMMAX)
    env "$@" $M RESDIR=${R#$J/bench/results/} TAG=$t bash $J/bench/v15/v15.sh $p $DUR > $R/$t.summary 2>&1
  done
done
python3 $J/bench/v17/v17-table.py $OUT $C > $OUT/table.md
python3 $J/bench/v18/v18-phase.py $OUT $C >> $OUT/table.md
echo DONE > $OUT/DONE
