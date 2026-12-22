#!/usr/bin/env bash
# Spring AI pilot runner: ./pilot/run.sh engine=jvmos|ollama|vllm rate=.. duration=.. out=.. [more key=value]
set -uo pipefail
cd "$(dirname "$0")"
M=$(cygpath -w $PWD/../deps/models/qwen2.5-7b-instruct-q4_k_m.gguf); LIB=$PWD/../deps/bin-cuda
CP="target/classes;$(cat cp.txt)"
PATH="$LIB:$PATH" exec java -Xmx2g --enable-native-access=ALL-UNNAMED -cp "$CP" PilotBench lib="$(cygpath -w $LIB)" model="$M" ngl=99 "$@"
