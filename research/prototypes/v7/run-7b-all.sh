#!/usr/bin/env bash
# V7b driver (local GPU): our engine, then vLLM (AWQ), then Ollama (same GGUF), one at a time on the GPU.
cd "$(dirname "$0")"
./v7b-gpu.sh ours
docker rm -f v7-vllm >/dev/null 2>&1
MSYS_NO_PATHCONV=1 docker run -d --gpus all --name v7-vllm -p 8000:8000 --ipc=host -v "$(cygpath -m $PWD/deps/models/hf7b-awq):/model:ro" \
  vllm/vllm-openai:v0.34.0-x86_64 --model /model --served-model-name qwen --dtype float16 --kv-cache-memory-bytes 1409286144 \
  --gpu-memory-utilization 0.75 --max-model-len 4096 --enable-prefix-caching >/dev/null
for i in $(seq 1 120); do curl -sf http://127.0.0.1:8000/v1/models >/dev/null && break; sleep 5; done
./v7b-gpu.sh vllm
docker logs v7-vllm > results/gpu-7b/vllm-server.log 2>&1; docker rm -f v7-vllm >/dev/null
OLLAMA_HOST=127.0.0.1:11500 OLLAMA_MODELS="$(cygpath -w $PWD/deps/ollama-models)" OLLAMA_NUM_PARALLEL=16 OLLAMA_FLASH_ATTENTION=1 \
  OLLAMA_KEEP_ALIVE=30m OLLAMA_MAX_LOADED_MODELS=1 ollama serve > results/gpu-7b/ollama-serve.log 2>&1 &
OP=$!; sleep 8
OLLAMA_HOST=127.0.0.1:11500 ollama create v7-qwen7b -f deps/Modelfile7b
./v7b-gpu.sh ollama
# stop only our instance (port 11500); the user's own Ollama (11434) keeps running
for pid in $(netstat -ano | grep "127.0.0.1:11500 .*LISTENING" | awk '{print $NF}' | sort -u); do taskkill //F //PID $pid >/dev/null 2>&1; done
echo ALL-DONE
