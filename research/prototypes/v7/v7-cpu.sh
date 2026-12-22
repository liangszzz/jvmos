#!/usr/bin/env bash
# V7 CPU matrix on 192.168.0.13 (Ryzen 7 2700X, engine pinned to CPUs 0-7, 8 threads, Qwen2.5-0.5B-Instruct Q8_0).
# KV budget: 8 slots x 1536 cells = 12288 cells = 144 MiB in every mode.
set -uo pipefail
V7=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")" && pwd); R=$V7/results/cpu; mkdir -p $R; cd $V7
run() { local name=$1; shift; echo "== $name $*"; ./run-server.sh "$@" out=$R/$name > $R/$name.log 2>&1; grep RESULT $R/$name.log; }
run swapcheck test=swapcheck slots=8 rate=5 duration=5 checks=5
run l2 test=l2 sessions=8 steps=128
for m in static unified shared jvmos; do run cap-$m test=capacity mode=$m slots=8 rate=50 duration=30 maxsessions=400 blockms=20000; done
for rate in 0.15 0.3 0.6; do for m in static unified shared jvmos; do
  run load-$m-r$rate test=load mode=$m slots=8 rate=$rate duration=180 abandon=0 timeout=120; done; done
for m in static shared jvmos; do run leak-$m test=load mode=$m slots=8 rate=0.3 duration=300 abandon=0.2 timeout=120 seed=2; done
echo DONE
