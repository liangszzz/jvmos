#!/usr/bin/env bash
# V7f part 2: RAG with the "free KV of history-rewriting conversations" fix; tools through LangChain4j; unified
# memory budget; C1 (LangChain4j -> vLLM client path at 8 sessions/s, with vLLM's own server-side metrics).
set -uo pipefail
cd "$(dirname "$0")/.."; R=results/v7f; mkdir -p $R
P=./pilot/run.sh; L=./pilot-lc4j/run.sh
for r in 2 4 8; do echo "== jvmos rag fix r$r"; $P engine=jvmos workload=rag rate=$r duration=120 timeout=120 lifecycle=1 hostbudget=2048 out=../$R/jvmosfix-rag-r$r > $R/jvmosfix-rag-r$r.log 2>&1; grep RESULT $R/jvmosfix-rag-r$r.log | cut -c1-200; done
echo "== tools"; MAIN=Lc4jToolsDemo $L engine=jvmos conversations=24 lifecycle=1 > $R/tools-jvmos.log 2>&1; grep -A6 RESULT $R/tools-jvmos.log | cut -c1-400
echo "== unified budget"
$P engine=jvmos workload=chat rate=8 duration=120 timeout=120 lifecycle=1 hostbudget=2048 membudget=100000 ballast=1200 out=../$R/mem-fixed > $R/mem-fixed.log 2>&1; grep RESULT $R/mem-fixed.log | cut -c1-200
$P engine=jvmos workload=chat rate=8 duration=120 timeout=120 lifecycle=1 hostbudget=2048 membudget=2560 ballast=1200 out=../$R/mem-unified > $R/mem-unified.log 2>&1; grep RESULT $R/mem-unified.log | cut -c1-200
echo "== C1 vLLM client path"
docker rm -f v7-vllm >/dev/null 2>&1
MSYS_NO_PATHCONV=1 docker run -d --gpus all --name v7-vllm -p 8000:8000 --ipc=host -v "$(cygpath -m $PWD/deps/models/hf7b-awq):/model:ro" \
  vllm/vllm-openai:v0.34.0-x86_64 --model /model --served-model-name qwen --dtype float16 --kv-cache-memory-bytes 1409286144 \
  --gpu-memory-utilization 0.75 --max-model-len 4096 --enable-prefix-caching >/dev/null
until curl -s 127.0.0.1:8000/v1/models >/dev/null; do sleep 2; done
met() { curl -s 127.0.0.1:8000/metrics | grep -E '^vllm:(time_to_first_token_seconds|e2e_request_latency_seconds|request_queue_time_seconds)_(sum|count)' > $R/c1-$1-$2.prom; }
c1() { local name=$1; shift; met $name before; "$@" engine=vllm rate=8 duration=120 timeout=120 out=../$R/c1-$name > $R/c1-$name.log 2>&1; met $name after; grep RESULT $R/c1-$name.log | cut -c1-200; }
c1 spring $P workload=chat
c1 lc4j-default $L http=default
c1 lc4j-vt $L http=vt
c1 lc4j-bp $L http=bp
c1 lc4j-default2 $L http=default
docker rm -f v7-vllm >/dev/null
echo DONE > $R/DONE2
