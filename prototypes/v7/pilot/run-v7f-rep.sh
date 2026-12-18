#!/usr/bin/env bash
# V7f repeats: agents workload, jvmos and vLLM, rates 2 4 8, runs 2 and 3 (run 1 is in run-v7f.sh), seed changes per run.
set -uo pipefail
cd "$(dirname "$0")/.."; R=results/v7f/rep; mkdir -p $R
for k in 2 3; do for r in 2 4 8; do
  ./pilot/run.sh engine=jvmos workload=agents rate=$r duration=120 timeout=120 seed=$k lifecycle=1 hostbudget=2048 out=../$R/jvmos-agents-r$r-run$k > $R/jvmos-agents-r$r-run$k.log 2>&1
  grep RESULT $R/jvmos-agents-r$r-run$k.log | cut -c1-160; done; done
docker rm -f v7-vllm >/dev/null 2>&1
MSYS_NO_PATHCONV=1 docker run -d --gpus all --name v7-vllm -p 8000:8000 --ipc=host -v "$(cygpath -m $PWD/deps/models/hf7b-awq):/model:ro" \
  vllm/vllm-openai:v0.34.0-x86_64 --model /model --served-model-name qwen --dtype float16 --kv-cache-memory-bytes 1409286144 \
  --gpu-memory-utilization 0.75 --max-model-len 4096 --enable-prefix-caching >/dev/null
until curl -s 127.0.0.1:8000/v1/models >/dev/null; do sleep 2; done
for k in 2 3; do for r in 2 4 8; do
  ./pilot/run.sh engine=vllm workload=agents rate=$r duration=120 timeout=120 seed=$k out=../$R/vllm-agents-r$r-run$k > $R/vllm-agents-r$r-run$k.log 2>&1
  grep RESULT $R/vllm-agents-r$r-run$k.log | cut -c1-160; done; done
docker rm -f v7-vllm >/dev/null
echo DONE > $R/DONE
