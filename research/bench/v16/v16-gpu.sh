#!/usr/bin/env bash
# V16: V15 on the busy GPU node (WSL2, RTX 4070 Ti). The AI is Qwen2.5-7B Q4_K_M on the GPU (120 users, think 20-60 s,
# as V12/V14 gpu7b), next to the same 3 x V13Svc with 400 MiB Caffeine caches, in one MemoryHigh slice. Here the AI's
# KV host tier (GiB) is most of the elastic memory, and its recompute is cheap (GPU prefill, ~3 ms/MiB): the price
# order between caches and KV is no longer obvious from the magnitudes, which is what the rate unit (V15b) is for.
# Cells: cal (no limit) -> limit = mean + 100 MiB -> fixed, kv-svc, kv-cheap, kv-cheap-ssd, kv-svc-ssd (see v15-all.sh).
set -uo pipefail
export RESDIR=${RESDIR:-v16} LIB=/data/src/llama.cpp-b13043/build-cuda/bin NGL=99 AITHREADS=4 AIUSERS=120 \
  THINKMIN=20 THINKMAX=60 DROPCACHE=1 MODEL=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd)/prototypes/v7/models/qwen2.5-7b-instruct-q4_k_m.gguf
exec bash $(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd)/bench/v15/v15-all.sh
