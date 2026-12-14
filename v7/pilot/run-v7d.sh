#!/usr/bin/env bash
# V7d: the pilot's jvmos backend with conversation end wired through ChatMemory (lifecycle=1) and a 2 GiB host-tier budget.
set -uo pipefail
cd "$(dirname "$0")/.."; R=results/pilot; RATES=${RATES:-"1 2 4 8"}
for r in $RATES; do echo "== v7d rate=$r"; ./pilot/run.sh engine=jvmos rate=$r duration=120 timeout=120 lifecycle=1 hostbudget=2048 out=../$R/v7d-r$r > $R/v7d-r$r.log 2>&1; grep RESULT $R/v7d-r$r.log | cut -c1-200; done
echo "== budget only, rate 8"; ./pilot/run.sh engine=jvmos rate=8 duration=120 timeout=120 lifecycle=0 hostbudget=2048 out=../$R/v7d-budgetonly-r8 > $R/v7d-budgetonly-r8.log 2>&1
echo DONE
