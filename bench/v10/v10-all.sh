#!/usr/bin/env bash
set -uo pipefail
cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.."; R=bench/results/v10; rm -f $R/DONE $R/smoke*
PROFILE=ab TAG=cal bench/v10/v10.sh none 180 > $R/cal.summary 2>&1
read MEAN PEAK < <(python3 -c "
import csv; c=[int(r['cg_current_mib']) for r in csv.DictReader(open('$R/cal.csv'))][20:]
print(sum(c)//len(c), max(c))")
L1=$(( (MEAN + PEAK) / 2 )); L2=$(( MEAN + 100 ))
echo "mean=$MEAN peak=$PEAK moderate=${L1}M tight=${L2}M" > $R/limits.txt
for P in none serial parallel; do PROFILE=ab MEMHIGH=${L1}M TAG=mod-$P bench/v10/v10.sh $P 180 > $R/mod-$P.summary 2>&1; done
for P in none serial parallel; do PROFILE=ab MEMHIGH=${L2}M TAG=tight-$P bench/v10/v10.sh $P 180 > $R/tight-$P.summary 2>&1; done
for P in serial parallel; do PROFILE=ab MEMHIGH=${L2}M TAG=tight-$P-2 bench/v10/v10.sh $P 180 > $R/tight-$P-2.summary 2>&1; done
echo DONE > $R/DONE
