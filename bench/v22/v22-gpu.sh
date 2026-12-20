#!/usr/bin/env bash
# V22 on the GPU node (WSL2, RTX 4070 Ti): the AI-peak sweep (v22.sh) with the V16 AI: Qwen2.5-7B Q4_K_M on the GPU,
# 120 users, think 20-60 s. Here a returning user's KV is GiB-scale and prefill is fast, so AI peaks (AIPEAKUSERS
# more users per window) raise memory, not compute. Run `CELLS=cal REPS=1` first (no limit) and set LIMIT from it.
set -uo pipefail
J=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd)
export LIB=/data/src/llama.cpp-b13043/build-cuda/bin NGL=99 AITHREADS=4 AIUSERS=120 THINKMIN=20 THINKMAX=60 DROPCACHE=1 \
  MODEL=$J/prototypes/v7/models/qwen2.5-7b-instruct-q4_k_m.gguf AIPEAKUSERS=${AIPEAKUSERS:-60} MEMMAX=${MEMMAX:-20000M} OUT=${OUT:-$J/bench/results/v22/gpu}
exec bash $J/bench/v22/v22.sh
