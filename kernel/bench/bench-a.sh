#!/usr/bin/env bash
# Form A reference (jvmos microvm, TAP + vhost-net) with the SAME vCPU count as jkern (1),
# using the V6 harness unchanged; results are moved into bench/results/forma-1vcpu-RUN.*
# Usage: bench/bench-a.sh RUN
set -uo pipefail
RUN=${1:-r1}
VCPUS=${VCPUS:-1} /data/jvmos/v6/bench.sh vm fbc-$RUN
for x in txt log; do mv /data/jvmos/v6/results/vm-fbc-$RUN.$x /data/jvmos/formbc/bench/results/forma-${VCPUS:-1}vcpu-$RUN.$x; done
