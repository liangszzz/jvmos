#!/usr/bin/env bash
# V12 (and V11 redone) on a GPU node: WSL2 Ubuntu on the workstation, RTX 4070 Ti, llama.cpp b13043 CUDA build.
# Services as plain JVMs in the slice (SVC=proc: no Docker engine inside the distro), AI on the GPU (NGL=99).
# Calibrate with no limit, then limit = mean + 100 MiB (V11's method), 80 users:
#   fixed            V11 baseline: the AI's host tier is not managed
#   kv-svc-lru       V11's "KV first" (--kv-prio services, LRU drops)
#   kv-svc-return    same, drop order by expected return
#   kv-ai-return     take only what the AI reports as cheap (--kv-prio ai)
#   nohost           the AI keeps no host tier
# Env: PFX (result prefix, gpu), MODEL (gguf; default 0.5B), USERS (80), CELLS (cells to run after calibration).
# Busy GPU: PFX=gpu7b USERS=120 THINKMIN=20 THINKMAX=60 MODEL=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd)/prototypes/v7/models/qwen2.5-7b-instruct-q4_k_m.gguf
set -uo pipefail
cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.."; R=bench/results/v12; mkdir -p $R; P=${PFX:-gpu}; rm -f $R/DONE-$P
export SVC=proc DROPCACHE=1 NGL=99 LIB=/data/src/llama.cpp-b13043/build-cuda/bin AITHREADS=4 USERS=${USERS:-80} THINKMIN=${THINKMIN:-30} THINKMAX=${THINKMAX:-90}
run() { local tag=$1 p=$2; shift 2; env "$@" TAG=$tag bench/v12/v12.sh $p 360 > $R/$tag.summary 2>&1; }
[ -n "${MODEL:-}" ] && export MODEL
run $P-cal none
read MEAN PEAK < <(python3 -c "
import csv; c=[int(r['cg_current_mib']) for r in csv.DictReader(open('$R/$P-cal.csv'))][40:]
print(sum(c)//len(c), max(c))")
L=$(( MEAN + 100 ))
cell() { [ -z "${CELLS:-}" ] || [[ " $CELLS " == *" $1 "* ]]; }
[ "${CALONLY:-0}" = 1 ] && { echo "$P users=$USERS think=$THINKMIN-$THINKMAX mean=$MEAN peak=$PEAK tight=${L}M"; exit 0; }
echo "$P users=$USERS think=$THINKMIN-$THINKMAX mean=$MEAN peak=$PEAK tight=${L}M" > $R/$P-limits.txt
cell fixed && run $P-fixed         fixed  MEMHIGH=${L}M
cell kv-svc-lru && run $P-kv-svc-lru    kv     MEMHIGH=${L}M EVICT=lru    KVPRIO=services
cell kv-svc-return && run $P-kv-svc-return kv     MEMHIGH=${L}M EVICT=return KVPRIO=services
cell kv-ai-return && run $P-kv-ai-return  kv     MEMHIGH=${L}M EVICT=return KVPRIO=ai
cell nohost && run $P-nohost        nohost MEMHIGH=${L}M
echo DONE > $R/DONE-$P
