#!/usr/bin/env bash
# V13 cells on the CPU server: calibrate with no limit, limit = mean + 100 MiB (V11's method), then
#   fixed            today: caches bounded at 400 MiB, unknown to the agent
#   small            caches sized down to 100 MiB by hand
#   soft             400 MiB with soft values
#   elastic-take     elastic, --kv-prio services: the node takes cache memory as needed
#   elastic-cheap    elastic, --kv-prio cheap: the node takes only the cold tail (miss ratio +5 points at most)
set -uo pipefail
cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.."; R=bench/results/v13; mkdir -p $R; rm -f $R/DONE
run() { local tag=$1 p=$2; shift 2; env "$@" TAG=$tag bench/v13/v13.sh $p 360 > $R/$tag.summary 2>&1; }
run cal none
read MEAN PEAK < <(python3 -c "
import csv; c=[int(r['cg_current_mib']) for r in csv.DictReader(open('$R/cal.csv'))][40:]
print(sum(c)//len(c), max(c))")
L=$(( MEAN + 100 ))
echo "mean=$MEAN peak=$PEAK tight=${L}M" > $R/limits.txt
run fixed         fixed   MEMHIGH=${L}M
run small         small   MEMHIGH=${L}M
run soft          soft    MEMHIGH=${L}M
run elastic-take  elastic MEMHIGH=${L}M KVPRIO=services
run elastic-cheap elastic MEMHIGH=${L}M KVPRIO=cheap
echo DONE > $R/DONE
