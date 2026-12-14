#!/usr/bin/env bash
# V8 GPU matrix on the local PC (RTX 4070 Ti 12 GB, CUDA). Inference: V7 engine, jvmos mode, 16 x 1536 cells KV.
# Training job: 320 sequences x 256 tokens (lr 5e-5) on attn_q/attn_v of layers 22-23, submitted 10 s into the load.
set -uo pipefail
cd "$(dirname "$0")"; R=results/v8-gpu; mkdir -p $R
LIB=$PWD/deps/bin-cuda; M=$(cygpath -w $PWD/deps/models/qwen-v8-train.gguf); S=$(cygpath -w $PWD/deps/models/v8-published.gguf)
RATES=${RATES:-"4 8 16"}
run() { local name=$1; shift; echo "== $name $*"
  PATH="$LIB:$PATH" java -Xmx2g --enable-native-access=ALL-UNNAMED -cp classes V8Bench lib="$(cygpath -w $LIB)" model="$M" ngl=99 slots=16 \
    duration=120 timeout=120 jobstart=10 jobseqs=320 lr=5e-5 probe=10 savepath="$S" out=$R/$name "$@" > $R/$name.log 2>&1
  grep -E "^RESULT" $R/$name.log | cut -c1-400; }
for rate in $RATES; do for t in none naive broker separate; do run $t-r$rate train=$t rate=$rate; done; done
for duty in 0.1 0.5; do run broker-d$duty-r8 train=broker rate=8 duty=$duty; done
echo DONE
