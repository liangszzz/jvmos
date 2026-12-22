#!/usr/bin/env bash
# What an application can do to the kernel through shared resources: heap exhaustion and CPU hogging.
# heap-probe.sh: heap full + a burst of connections (default guard, heap:80 shedding, heap:100 = shedding off, kernel hits OOM itself)
# safepoint-test.sh: a tight loop in one application thread must not hold up safepoints (and with them the kernel)
# stall-test.sh: a wedged VM is aborted by the safepoint watchdog, restarted by supervise.sh, and the stored data survives
# cpu-test.sh:   jvmos.main.quota=cpu:N shares N% of one CPU between all threads of the application
fails=0
for args in "" "-Djvmos.main.quota=heap:80" "-Djvmos.main.quota=heap:100"; do
  r=$($KROOT/tests/heap-probe.sh $args 2>&1 | grep FAILURES | tail -1); echo "heap-probe [$args]: $r"
  [ "$r" = "FAILURES: 0" ] || fails=$((fails+1))
done
r=$($KROOT/tests/cpu-test.sh 2>&1 | grep -E "ok  |FAIL|FAILURES"); echo "$r"
echo "$r" | grep -q "FAILURES: 0" || fails=$((fails+1))
r=$($KROOT/tests/safepoint-test.sh 2>&1 | grep -E "ok  |FAIL|FAILURES|System.gc"); echo "$r"
echo "$r" | grep -q "FAILURES: 0" || fails=$((fails+1))
r=$($KROOT/tests/stall-test.sh 2>&1 | grep -E "ok  |FAIL|FAILURES"); echo "$r"
echo "$r" | grep -q "FAILURES: 0" || fails=$((fails+1))
echo "FAILURES: $fails"
