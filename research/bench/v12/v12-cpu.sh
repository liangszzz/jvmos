#!/usr/bin/env bash
# V12 on the CPU node (server), at V11's limits: 80 users 1587M, 40 users 1460M.
#   fixed            V11 baseline, re-run with the V12 engine
#   kv-svc-return    V11's "KV first" (--kv-prio services), drop order by expected return instead of LRU
#   kv-ai-return     take only what the AI reports as cheap (--kv-prio ai)
set -uo pipefail
cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.."; R=bench/results/v12; mkdir -p $R; rm -f $R/DONE-cpu
run() { local tag=$1; shift; env "$@" TAG=$tag bench/v12/v12.sh ${P} 360 > $R/$tag.summary 2>&1; }
P=fixed run cpu80-fixed          USERS=80 MEMHIGH=1587M
P=kv    run cpu80-kv-svc-return  USERS=80 MEMHIGH=1587M EVICT=return KVPRIO=services
P=kv    run cpu80-kv-ai-return   USERS=80 MEMHIGH=1587M EVICT=return KVPRIO=ai
P=kv    run cpu40-kv-svc-return  USERS=40 MEMHIGH=1460M EVICT=return KVPRIO=services
P=kv    run cpu40-kv-ai-return   USERS=40 MEMHIGH=1460M EVICT=return KVPRIO=ai
echo DONE > $R/DONE-cpu
