#!/usr/bin/env bash
# V13 second run of the elastic cells after two fixes (cold tail relative to the configured maximum; the broker counts
# memory ordered released but still in RSS). First-run elastic results are kept in first/.
set -uo pipefail
cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.."; R=bench/results/v13; mkdir -p $R/first; rm -f $R/DONE2
for t in elastic-take elastic-cheap; do mv $R/$t.* $R/first/ 2>/dev/null; done
bash bench/v13/build.sh > /dev/null
L=$(sed -n 's/.*tight=\([0-9]*\)M.*/\1/p' $R/limits.txt)
run() { local tag=$1 p=$2; shift 2; env "$@" TAG=$tag bench/v13/v13.sh $p 360 > $R/$tag.summary 2>&1; }
run elastic-take  elastic MEMHIGH=${L}M KVPRIO=services
run elastic-cheap elastic MEMHIGH=${L}M KVPRIO=cheap
echo DONE > $R/DONE2
