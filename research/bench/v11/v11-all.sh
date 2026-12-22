#!/usr/bin/env bash
# V11 matrix: calibrate (no limit), then tight limit = mean + 100 MiB; none / fixed / kv / nohost, fixed and kv twice.
set -uo pipefail
cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.."; R=bench/results/v11; mkdir -p $R; rm -f $R/DONE
export USERS=${USERS:-80}
TAG=cal bench/v11/v11.sh none 360 > $R/cal.summary 2>&1
read MEAN PEAK < <(python3 -c "
import csv; c=[int(r['cg_current_mib']) for r in csv.DictReader(open('$R/cal.csv'))][40:]
print(sum(c)//len(c), max(c))")
L=$(( MEAN + 100 ))
echo "users=$USERS mean=$MEAN peak=$PEAK tight=${L}M" > $R/limits.txt
for P in none fixed kv nohost fixed kv; do
  T=$P; [ -f $R/$T.summary ] && T=$P-2
  MEMHIGH=${L}M TAG=$T bench/v11/v11.sh $P 360 > $R/$T.summary 2>&1
done
echo DONE > $R/DONE
