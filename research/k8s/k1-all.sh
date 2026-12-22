#!/usr/bin/env bash
# K1: calibration, then V10's policies at a moderate and a tight node limit, on k8s with the DaemonSet node agent.
set -uo pipefail
cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.."; R=bench/results/k1; rm -f $R/DONE $R/smoke*
TAG=cal k8s/k1.sh none 180 > $R/cal.summary 2>&1
read MEAN PEAK < <(python3 -c "
import csv; c=[int(r['cg_current_mib']) for r in csv.DictReader(open('$R/cal.csv'))][20:]
print(sum(c)//len(c), max(c))")
L1=$(( (MEAN + PEAK) / 2 )); L2=$(( MEAN + 100 ))
echo "mean=$MEAN peak=$PEAK moderate=${L1}M tight=${L2}M" > $R/limits.txt
for P in none serial parallel; do MEMHIGH=${L1}M TAG=mod-$P k8s/k1.sh $P 180 > $R/mod-$P.summary 2>&1; done
for P in none serial parallel; do MEMHIGH=${L2}M TAG=tight-$P k8s/k1.sh $P 180 > $R/tight-$P.summary 2>&1; done
for P in serial parallel; do MEMHIGH=${L1}M TAG=mod-$P-2 k8s/k1.sh $P 180 > $R/mod-$P-2.summary 2>&1; done
echo DONE > $R/DONE
