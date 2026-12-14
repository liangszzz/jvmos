#!/usr/bin/env bash
# Local (Windows, Git Bash): run V7Bench with the b13043 CUDA DLLs + v7shim. Extra args are key=value.
cd "$(dirname "$0")"
LIB=$PWD/deps/bin-cuda
PATH="$LIB:$PATH" exec java -Xmx2g --enable-native-access=ALL-UNNAMED -cp classes V7Bench lib="$(cygpath -w "$LIB")" "$@"
