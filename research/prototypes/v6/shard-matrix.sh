#!/usr/bin/env bash
# V6b: LKL sharded per core. 2 server CPUs: K=1,2,4. 4 server CPUs: lkl K=4, vm 4 vCPU, host.
cd $(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd)
for r in 1 2; do
  for k in 1 2 4; do K=$k prototypes/v6/bench.sh lkl c2-k$k-r$r; done
  SRV_CPUS=2-5 K=4 prototypes/v6/bench.sh lkl c4-k4-r$r
  SRV_CPUS=2-5 K=8 prototypes/v6/bench.sh lkl c4-k8-r$r
  SRV_CPUS=2-5 VCPUS=4 prototypes/v6/bench.sh vm c4-r$r
  SRV_CPUS=2-5 prototypes/v6/bench.sh host c4-r$r
done
