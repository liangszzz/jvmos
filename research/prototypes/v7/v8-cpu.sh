#!/usr/bin/env bash
# V8 CPU matrix. Inference: V7 engine, jvmos mode, 8 x 1536 cells KV, 8 threads; training also 8 threads.
#   server (192.168.0.13, Ryzen 7 2700X): everything pinned to CPUs 0-7 (the trainer process inherits the pinning,
#           so "separate" competes for the same cores, as a second deployment on the same machine would)
#   local  (Windows, CUDA hidden): ./v8-cpu.sh local
# The CPU job is smaller (JOBSEQS sequences x 256 tokens): it measures interference and memory; whether the
# fact is learned is shown by the GPU runs (same training, 320 sequences).
set -uo pipefail
cd "$(dirname "$0")"
WHERE=${1:-server}; RATE=${RATE:-0.3}; DUR=${DUR:-480}; JOBSEQS=${JOBSEQS:-32}
if [ "$WHERE" = server ]; then
  . $(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd)/env.sh; R=results/v8-cpu; LIB=/data/src/llama.cpp-b13043/build-cpu/bin; M=$PWD/models/qwen-v8-train.gguf; S=$PWD/models/v8-published.gguf
  J() { taskset -c ${CPUS:-0-7} java "$@"; }
else
  R=results/v8-cpu-local; LIB=$(cygpath -w $PWD/deps/bin-cuda); M=$(cygpath -w $PWD/deps/models/qwen-v8-train.gguf); S=$(cygpath -w $PWD/deps/models/v8-published.gguf)
  export CUDA_VISIBLE_DEVICES=-1 PATH="$PWD/deps/bin-cuda:$PATH"
  J() { java "$@"; }
fi
mkdir -p $R
run() { local name=$1; shift; echo "== $name $*"
  J -Xmx2g --enable-native-access=ALL-UNNAMED -cp classes V8Bench lib="$LIB" model="$M" ngl=0 threads=8 slots=8 \
    duration=$DUR timeout=300 jobstart=30 jobseqs=$JOBSEQS lr=5e-5 probe=600 savepath="$S" out=$R/$name "$@" > $R/$name.log 2>&1
  grep -E "^RESULT" $R/$name.log | cut -c1-400; }
for t in none naive broker separate; do run $t-r$RATE train=$t rate=$RATE; done
echo DONE
