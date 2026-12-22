#!/usr/bin/env bash
# LangChain4j pilot, three backends behind the same AI-service app, same load (rates 1 2 4 8 sessions/s, 120 s each).
# GPU budget as V7b: our engine 16 x 1536 KV cells; Ollama num_ctx 1536 x 16 parallel; vLLM AWQ with 24576-token KV.
set -uo pipefail
cd "$(dirname "$0")/.."; R=results/pilot-lc4j; mkdir -p $R
RATES=${RATES:-"1 2 4 8"}
stop_ollama() { for pid in $(netstat -ano | grep "127.0.0.1:11500 .*LISTENING" | awk '{print $NF}' | sort -u); do taskkill //F //PID $pid >/dev/null 2>&1; done; sleep 3; }
procs() { tasklist //FO CSV //NH | grep -ciE "$1"; }
bench() { local e=$1 r=$2; echo "== $e rate=$r"; ./pilot-lc4j/run.sh engine=$e rate=$r lifecycle=1 hostbudget=2048 duration=120 timeout=120 out=../$R/$e-r$r > $R/$e-r$r.log 2>&1 &
  local pid=$!; sleep 30; echo "processes($e r$r): java=$(procs 'java.exe') ollama=$(procs 'ollama') docker/wsl=$(procs 'docker|vmmem|wsl')" >> $R/processes.txt
  wait $pid; grep RESULT $R/$e-r$r.log | cut -c1-260; }
echo "idle gpu used MiB: $(nvidia-smi --query-gpu=memory.used --format=csv,noheader,nounits)" > $R/processes.txt
for r in $RATES; do bench jvmos $r; done

OLLAMA_HOST=127.0.0.1:11500 OLLAMA_MODELS="$(cygpath -w $PWD/deps/ollama-models)" OLLAMA_NUM_PARALLEL=16 OLLAMA_FLASH_ATTENTION=1 \
  OLLAMA_KEEP_ALIVE=30m OLLAMA_MAX_LOADED_MODELS=1 ollama serve > $R/ollama-serve.log 2>&1 &
until curl -s 127.0.0.1:11500/api/version >/dev/null; do sleep 1; done
for r in $RATES; do bench ollama $r; done
stop_ollama

docker rm -f v7-vllm >/dev/null 2>&1
MSYS_NO_PATHCONV=1 docker run -d --gpus all --name v7-vllm -p 8000:8000 --ipc=host -v "$(cygpath -m $PWD/deps/models/hf7b-awq):/model:ro" \
  vllm/vllm-openai:v0.34.0-x86_64 --model /model --served-model-name qwen --dtype float16 --kv-cache-memory-bytes 1409286144 \
  --gpu-memory-utilization 0.75 --max-model-len 4096 --enable-prefix-caching >/dev/null
until curl -s 127.0.0.1:8000/v1/models >/dev/null; do sleep 2; done
for r in $RATES; do bench vllm $r; done
docker logs v7-vllm > $R/vllm-server.log 2>&1; docker rm -f v7-vllm >/dev/null
echo DONE
