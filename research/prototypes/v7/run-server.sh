#!/usr/bin/env bash
# Server (192.168.0.13): run V7Bench on the CPU build. Extra args are key=value. CPUS: taskset list for the engine.
set -uo pipefail
V7=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")" && pwd); . $(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd)/env.sh
LIB=/data/src/llama.cpp-b13043/build-cpu/bin
exec taskset -c ${CPUS:-0-7} java -Xmx2g --enable-native-access=ALL-UNNAMED -cp $V7/classes V7Bench lib=$LIB \
  model=${MODEL:-$V7/models/qwen2.5-0.5b-instruct-q8_0.gguf} ngl=0 threads=${THREADS:-8} "$@"
