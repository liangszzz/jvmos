#!/usr/bin/env bash
# V7b CPU (192.168.0.13, Ryzen 7 2700X, CPUs 0-7, 8 threads): Qwen2.5-7B-Instruct Q4_K_M, KV 8 x 1536 cells = 672 MiB.
# The 7B model is ~10x slower than V7's 0.5B on this CPU (841-token prefix: 32 s; TPOT ~330 ms), so: capacity up to
# 200 sessions, load at 0.03 / 0.06 sessions/s for 600 s, no L2 / leak runs (V7: no difference on CPU / no pressure).
set -uo pipefail
V7=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")" && pwd); R=$V7/results/cpu-7b; mkdir -p $R; cd $V7
export MODEL=$V7/models/qwen2.5-7b-instruct-q4_k_m.gguf
run() { local name=$1; shift; echo "== $name $*"; ./run-server.sh "$@" out=$R/$name > $R/$name.log 2>&1; grep RESULT $R/$name.log | cut -c1-300; }
run swapcheck test=swapcheck slots=8 rate=5 duration=5 checks=3
for m in static unified shared jvmos; do run cap-$m test=capacity mode=$m slots=8 rate=50 duration=30 maxsessions=200 blockms=120000; done
for rate in 0.03 0.06; do for m in static shared jvmos; do
  run load-$m-r$rate test=load mode=$m slots=8 rate=$rate duration=600 abandon=0 timeout=300; done; done
echo DONE
