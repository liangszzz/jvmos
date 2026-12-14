#!/usr/bin/env bash
# V7b: the V7 GPU matrix with a 14x larger model, Qwen2.5-7B-Instruct Q4_K_M (KV 56 KiB/token, 4.7x V7's 12 KiB).
# Same workload and same cell budget as V7: 16 x 1536 cells = 24576 cells = 1344 MiB KV in every mode;
# vLLM: Qwen2.5-7B-Instruct-AWQ with --kv-cache-memory-bytes 1409286144 (24576 tokens); Ollama: same GGUF, 16 x 1536.
# usage: ./v7b-gpu.sh ours | vllm | ollama
set -uo pipefail
cd "$(dirname "$0")"; R=results/gpu-7b; mkdir -p $R
M=$(cygpath -w $PWD/deps/models/qwen2.5-7b-instruct-q4_k_m.gguf); LIB=$PWD/deps/bin-cuda
RATES=${RATES:-"1 2 4 8"}; LEAKRATE=${LEAKRATE:-4}
run() { local name=$1; shift; echo "== $name $*"; ./run-local.sh "$@" model="$M" ngl=99 slots=16 out=$R/$name > $R/$name.log 2>&1; grep RESULT $R/$name.log | cut -c1-300; }
http() { local name=$1; shift; echo "== $name $*"
  PATH="$LIB:$PATH" java -Xmx2g --enable-native-access=ALL-UNNAMED -cp classes HttpBench lib="$(cygpath -w $LIB)" \
    model="$M" out=$R/$name "$@" > $R/$name.log 2>&1; grep RESULT $R/$name.log | cut -c1-300; }
case $1 in
ours)
  run swapcheck test=swapcheck rate=5 duration=5 checks=5
  run l2 test=l2 sessions=16 steps=256
  for m in static unified shared jvmos; do run cap-$m test=capacity mode=$m rate=100 duration=30 maxsessions=600 blockms=10000; done
  for rate in $RATES; do for m in static unified shared jvmos; do
    run load-$m-r$rate test=load mode=$m rate=$rate duration=120 abandon=0 timeout=120; done; done
  for m in static shared jvmos; do run leak-$m test=load mode=$m rate=$LEAKRATE duration=240 abandon=0.2 timeout=120 seed=2; done ;;
vllm)
  for rate in $RATES; do http vllm-r$rate engine=vllm url=http://127.0.0.1:8000 name=qwen rate=$rate duration=120 timeout=120; done ;;
ollama)
  for rate in $RATES; do http ollama-r$rate engine=ollama url=http://127.0.0.1:11500 name=v7-qwen7b rate=$rate duration=120 timeout=120 numctx=1536; done ;;
esac
echo DONE
