#!/usr/bin/env bash
# V14 on the busy GPU node (WSL2, RTX 4070 Ti): Qwen2.5-7B Q4_K_M, 120 users, think 20-60 s, limit 4835M (V12 gpu7b).
# Here recompute is cheap (~3 ms/MiB of engine time) and an SSD read is ~1 ms/MiB: does the SSD tier still pay?
#   gpu7b-nossd-svc   V12 services first, by return, same engine build (baseline)
#   gpu7b-ssd-svc     + SSD tier (O_DIRECT), services first
#   gpu7b-ssd-ai      + SSD tier, AI first (V12b stall fallback)
set -uo pipefail
cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.."; R=bench/results/v14; mkdir -p $R; rm -f $R/DONE-gpu
export RESDIR=v14 EVICT=return SVC=proc DROPCACHE=1 NGL=99 LIB=/data/src/llama.cpp-b13043/build-cuda/bin AITHREADS=4 \
  USERS=120 THINKMIN=20 THINKMAX=60 MODEL=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd)/prototypes/v7/models/qwen2.5-7b-instruct-q4_k_m.gguf SSDMB=${SSDMB:-8192}
SSDDIR=${SSDDIR:-$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd)/ssd-kv}; L=${LIMIT:-4835M}
run() { local tag=$1; shift; env "$@" TAG=$tag bench/v12/v12.sh kv 360 > $R/$tag.summary 2>&1; }
run gpu7b-nossd-svc MEMHIGH=$L KVPRIO=services
run gpu7b-ssd-svc   MEMHIGH=$L KVPRIO=services SSD=$SSDDIR
run gpu7b-ssd-ai    MEMHIGH=$L KVPRIO=ai       SSD=$SSDDIR
rm -rf $SSDDIR
echo DONE > $R/DONE-gpu
