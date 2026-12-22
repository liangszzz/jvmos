#!/usr/bin/env bash
# V14: an SSD tier for the AI's KV, on the V11/V12 CPU node (80 users, limit 1587M as V11; 40 users 1460M).
# The host copies the budget no longer holds go to NVMe (O_DIRECT) instead of being dropped; a returning
# conversation reads its KV back instead of recomputing it.
#   *-nossd-svc      V12 services first, eviction by return, no SSD tier (baseline, same engine build)
#   *-ssd-svc        + SSD tier, services first
#   *-ssd-ai         + SSD tier, AI first: the broker takes only what the AI reports as cheap (now incl. SSD read-back)
#   cpu80-ssd-svc-buffered   SSD tier through the page cache (no O_DIRECT): does the memory really leave the cgroup?
set -uo pipefail
cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.."; R=bench/results/v14; mkdir -p $R; rm -f $R/DONE
export RESDIR=v14 EVICT=return SSDMB=${SSDMB:-8192}
SSDDIR=${SSDDIR:-$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd)/ssd-kv}
run() { local tag=$1; shift; env "$@" TAG=$tag bench/v12/v12.sh kv 360 > $R/$tag.summary 2>&1; }
for u in 80 40; do
  L=$([ $u = 80 ] && echo 1587M || echo 1460M)
  run cpu$u-nossd-svc USERS=$u MEMHIGH=$L KVPRIO=services
  run cpu$u-ssd-svc   USERS=$u MEMHIGH=$L KVPRIO=services SSD=$SSDDIR
  run cpu$u-ssd-ai    USERS=$u MEMHIGH=$L KVPRIO=ai       SSD=$SSDDIR
done
run cpu80-ssd-svc-buffered USERS=80 MEMHIGH=1587M KVPRIO=services SSD=$SSDDIR SSDDIRECT=0
rm -rf $SSDDIR
echo DONE > $R/DONE
