#!/usr/bin/env bash
# Server: llama.cpp b13043 CPU build (shared) + v7shim. Output: $LL/build-cpu/bin/{libllama.so,libggml*.so,libv7shim.so}
set -euo pipefail
LL=${LL:-/data/src/llama.cpp-b13043}; export PATH=/data/tools/cmake-3.31.6-linux-x86_64/bin:$PATH
[ -f $LL/build-cpu/bin/libllama.so ] || { cmake -S $LL -B $LL/build-cpu -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=ON \
  -DGGML_NATIVE=ON -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_SERVER=OFF -DLLAMA_BUILD_TOOLS=OFF \
  -DLLAMA_CURL=OFF && cmake --build $LL/build-cpu -j 16 --target llama ggml ggml-base ggml-cpu; }
gcc -O2 -shared -fPIC -I$LL/include -I$LL/ggml/include "$(dirname "$0")/v7shim.c" -o $LL/build-cpu/bin/libv7shim.so \
  -L$LL/build-cpu/bin -lllama -lggml -lggml-base -Wl,-rpath,'$ORIGIN'
echo SHIM-OK
