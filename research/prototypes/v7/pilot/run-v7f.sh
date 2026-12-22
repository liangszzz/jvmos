#!/usr/bin/env bash
# V7f: "real app" workloads (agents: 4 system prompts; rag: retrieved context per question), three backends, same app.
set -uo pipefail
cd "$(dirname "$0")/.."; R=results/v7f; mkdir -p $R
RATES=${RATES:-"2 4 8"}; WLS=${WLS:-"agents rag"}
stop_ollama() { for pid in $(netstat -ano | grep "127.0.0.1:11500 .*LISTENING" | awk '{print $NF}' | sort -u); do taskkill //F //PID $pid >/dev/null 2>&1; done; sleep 3; }
bench() { local e=$1 wl=$2 r=$3; shift 3; echo "== $e $wl rate=$r"
  ./pilot/run.sh engine=$e workload=$wl rate=$r duration=120 timeout=120 out=../$R/$e-$wl-r$r "$@" > $R/$e-$wl-r$r.log 2>&1
  grep RESULT $R/$e-$wl-r$r.log | cut -c1-240; }
for wl in $WLS; do for r in $RATES; do bench jvmos $wl $r lifecycle=1 hostbudget=2048; done; done

OLLAMA_HOST=127.0.0.1:11500 OLLAMA_MODELS="$(cygpath -w $PWD/deps/ollama-models)" OLLAMA_NUM_PARALLEL=16 OLLAMA_FLASH_ATTENTION=1 \
  OLLAMA_KEEP_ALIVE=30m OLLAMA_MAX_LOADED_MODELS=1 ollama serve > $R/ollama-serve.log 2>&1 &
until curl -s 127.0.0.1:11500/api/version >/dev/null; do sleep 1; done
for wl in $WLS; do for r in $RATES; do bench ollama $wl $r; done; done
stop_ollama

docker rm -f v7-vllm >/dev/null 2>&1
MSYS_NO_PATHCONV=1 docker run -d --gpus all --name v7-vllm -p 8000:8000 --ipc=host -v "$(cygpath -m $PWD/deps/models/hf7b-awq):/model:ro" \
  vllm/vllm-openai:v0.34.0-x86_64 --model /model --served-model-name qwen --dtype float16 --kv-cache-memory-bytes 1409286144 \
  --gpu-memory-utilization 0.75 --max-model-len 4096 --enable-prefix-caching >/dev/null
until curl -s 127.0.0.1:8000/v1/models >/dev/null; do sleep 2; done
for wl in $WLS; do for r in $RATES; do bench vllm $wl $r; done; done
docker logs v7-vllm 2>&1 | tail -300 > $R/vllm-server.log; docker rm -f v7-vllm >/dev/null
echo DONE > $R/DONE
