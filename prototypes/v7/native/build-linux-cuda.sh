#!/usr/bin/env bash
# WSL2 GPU node: llama.cpp b13043 CUDA build (shared) + v7shim. CUDA 12.4 from Ubuntu's nvidia-cuda-toolkit, host
# compiler g++-13 (nvcc 12.4 does not accept gcc 15), RTX 40xx = sm_89. libcuda comes from the Windows driver
# (/usr/lib/wsl/lib). Output: $LL/build-cuda/bin/{libllama.so,libggml*.so,libv7shim.so}
set -euo pipefail
SRC=${SRC:-/mnt/d/workspace/ryo-work/jvmos-v7/deps/llama.cpp}; LL=${LL:-/data/src/llama.cpp-b13043}
[ -d $LL ] || { mkdir -p $LL; tar -C $SRC --exclude='./build*' --exclude=./.git -cf - . | tar -C $LL -xf -; }
[ -f $LL/build-cuda/bin/libllama.so ] || { cmake -S $LL -B $LL/build-cuda -G Ninja -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=ON \
  -DGGML_CUDA=ON -DCMAKE_CUDA_ARCHITECTURES=89 -DCMAKE_CUDA_HOST_COMPILER=g++-13 -DGGML_NATIVE=ON \
  -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_SERVER=OFF -DLLAMA_BUILD_TOOLS=OFF -DLLAMA_CURL=OFF \
  && cmake --build $LL/build-cuda -j 16 --target llama ggml ggml-base ggml-cpu ggml-cuda; }
gcc -O2 -shared -fPIC -I$LL/include -I$LL/ggml/include "$(dirname "$0")/v7shim.c" -o $LL/build-cuda/bin/libv7shim.so \
  -L$LL/build-cuda/bin -lllama -lggml -lggml-base -Wl,-rpath,'$ORIGIN'
echo SHIM-OK
