#!/usr/bin/env bash
# V7 GPU matrix on the local PC (RTX 4070 Ti 12 GB, CUDA, Qwen2.5-0.5B-Instruct F16, all layers on GPU).
# KV budget: 16 slots x 1536 cells = 24576 cells = 288 MiB in every mode (and for vLLM: --kv-cache-memory-bytes).
# usage: ./v7-gpu.sh ours | vllm | ollama
set -uo pipefail
cd "$(dirname "$0")"; R=results/gpu; mkdir -p $R
M=$(cygpath -w $PWD/deps/models/qwen2.5-0.5b-instruct-fp16.gguf); LIB=$PWD/deps/bin-cuda
RATES=${RATES:-"2 4 8 16"}
run() { local name=$1; shift; echo "== $name $*"; ./run-local.sh "$@" model="$M" ngl=99 slots=16 out=$R/$name > $R/$name.log 2>&1; grep RESULT $R/$name.log; }
http() { local name=$1; shift; echo "== $name $*"
  PATH="$LIB:$PATH" java -Xmx2g --enable-native-access=ALL-UNNAMED -cp classes HttpBench lib="$(cygpath -w $LIB)" \
    model="$(cygpath -w $PWD/deps/models/qwen2.5-0.5b-instruct-q8_0.gguf)" out=$R/$name "$@" > $R/$name.log 2>&1; grep RESULT $R/$name.log; }
case $1 in
ours)
  run swapcheck test=swapcheck rate=5 duration=5 checks=5
  run l2 test=l2 sessions=16 steps=256
  for m in static unified shared jvmos; do run cap-$m test=capacity mode=$m rate=100 duration=30 maxsessions=600 blockms=5000; done
  for rate in $RATES; do for m in static unified shared jvmos; do
    run load-$m-r$rate test=load mode=$m rate=$rate duration=120 abandon=0 timeout=120; done; done
  for m in static shared jvmos; do run leak-$m test=load mode=$m rate=4 duration=240 abandon=0.2 timeout=120 seed=2; done ;;
vllm)
  for rate in $RATES; do http vllm-r$rate engine=vllm url=http://127.0.0.1:8000 name=qwen rate=$rate duration=120 timeout=120; done ;;
ollama)
  for rate in $RATES; do http ollama-r$rate engine=ollama url=http://127.0.0.1:11500 name=v7-qwen05 rate=$rate duration=120 timeout=120 numctx=1536; done ;;
esac
echo DONE
