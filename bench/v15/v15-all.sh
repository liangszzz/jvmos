#!/usr/bin/env bash
# V15: calibrate (no limit), limit = mean + 100 MiB, then:
#   fixed         broker admission only (caches fixed 400 MiB, AI host tier unmanaged): today
#   kv-svc        services first: the broker takes what the batches need, cheapest unit first
#   kv-cheap      each unit gives only what it reports as cheap (cache cold tail; AI KV within spare compute)
#   kv-cheap-ssd  + the AI's SSD tier (its KV becomes cheap to give back: read back, not recompute)
#   kv-svc-ssd    services first + SSD tier
# V15b: RESDIR=v15b LIMIT=3040 CELLS="kv-svc kv-cheap kv-cheap-ssd kv-svc-ssd" re-runs some cells at a given limit
set -uo pipefail
export RESDIR=${RESDIR:-v15}
cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.."; R=bench/results/$RESDIR; mkdir -p $R; rm -f $R/DONE
CELLS=${CELLS:-"fixed kv-svc kv-cheap kv-cheap-ssd kv-svc-ssd"}
want() { case " $CELLS " in *" $1 "*) return 0;; esac; return 1; }
run() { local tag=$1 p=$2; shift 2; want $tag || [ $tag = cal ] || return 0; env "$@" TAG=$tag bench/v15/v15.sh $p 360 > $R/$tag.summary 2>&1; }
if [ -n "${LIMIT:-}" ]; then L=$LIMIT; echo "limit=${L}M (given)" > $R/limits.txt
else
run cal none
read MEAN PEAK < <(python3 -c "
import csv; c=[int(r['cg_current_mib']) for r in csv.DictReader(open('$R/cal.csv'))][40:]
print(sum(c)//len(c), max(c))")
L=$(( MEAN + 100 ))
echo "mean=$MEAN peak=$PEAK limit=${L}M" > $R/limits.txt
fi
SSDDIR=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd)/ssd-kv
run fixed        fixed MEMHIGH=${L}M
run kv-svc       kv    MEMHIGH=${L}M KVPRIO=services
run kv-cheap     kv    MEMHIGH=${L}M KVPRIO=cheap
run kv-cheap-ssd kv    MEMHIGH=${L}M KVPRIO=cheap    SSD=$SSDDIR
run kv-svc-ssd   kv    MEMHIGH=${L}M KVPRIO=services SSD=$SSDDIR
run kv-svc-oneoff   kv MEMHIGH=${L}M KVPRIO=services PRICEUNIT=oneoff   # V16 control: the V15 price sort
run kv-cheap-oneoff kv MEMHIGH=${L}M KVPRIO=cheap    PRICEUNIT=oneoff
python3 bench/v15/v15-table.py $R cal $CELLS > $R/table.md
echo DONE > $R/DONE
