#!/usr/bin/env bash
# V17: V15b / V16 with two broker fixes, each cell repeated (REPS, 3) to size the noise.
#   - an unknown price (cache with too few samples, AI with too few returns seen) sorts last instead of reading as free
#   - a unit's cap grows from what it holds now: a batch that grows its JVM's heap no longer squeezes the cache in that
#     JVM while the node has room
# Usage: bench/v17/v17.sh cpu|gpu
#   cpu  the V15 server mix (0.5B AI on CPU), limit 3040M: kv-svc kv-cheap
#   gpu  the V16 GPU-node mix (7B on the GPU), limit 6161M: kv-svc kv-svc-oneoff kv-cheap
set -uo pipefail
NODE=${1:-cpu}; REPS=${REPS:-3}; J=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd); OUT=$J/bench/results/v17/$NODE
mkdir -p $OUT; rm -f $OUT/DONE
if [ "$NODE" = gpu ]; then
  export LIB=/data/src/llama.cpp-b13043/build-cuda/bin NGL=99 AITHREADS=4 AIUSERS=120 THINKMIN=20 THINKMAX=60 \
    DROPCACHE=1 MODEL=$J/prototypes/v7/models/qwen2.5-7b-instruct-q4_k_m.gguf
  L=${LIMIT:-6161}; C=${CELLS:-"kv-svc kv-svc-oneoff kv-cheap"}
else
  L=${LIMIT:-3040}; C=${CELLS:-"kv-svc kv-cheap"}
fi
for r in $(seq $REPS); do
  RESDIR=v17/$NODE/r$r LIMIT=$L CELLS="$C" bash $J/bench/v15/v15-all.sh
done
python3 $J/bench/v17/v17-table.py $OUT $C > $OUT/table.md
echo DONE > $OUT/DONE
