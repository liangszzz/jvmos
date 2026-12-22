#!/usr/bin/env bash
# A tight loop in one application thread must not keep the whole VM (kernel packet loop included) waiting at a safepoint.
# With the form C JVM flags (java/modules.sh: UseCountedLoopSafepoints) a System.gc() while 4 threads spin returns at once;
# without them it waits until the loops end (the test checks that it does, so that it notices if the flags stop mattering).
. "$(dirname "$(readlink -f "$0")")/abuse-lib.sh"
export SMP=4
one() { # one <label> <jvm flags> <quota arg>: seconds a System.gc() takes while four threads spin
  JK_JVMFLAGS="$2" boot $3 || { bad "no boot"; echo 99; return; }
  curl -s --max-time 60 "http://127.0.0.1:18093/spin?iters=20000000" >/dev/null || bad "warm-up request got no answer"
  for i in 1 2 3 4; do (curl -s --max-time 120 "http://127.0.0.1:18093/spin?iters=1500000000" >/dev/null &); sleep 0.1; done
  sleep 0.3
  s=$(date +%s.%N); curl -s -o /dev/null --max-time 90 http://127.0.0.1:18093/leak/clear; e=$(date +%s.%N)
  stop
  echo "$e $s" | awk '{printf "%.2f", $1-$2}'
}
# note: abuse-lib's boot uses $JK_JVMFLAGS from the environment, so it is set per call above
a=$(one flags "-XX:+UseCountedLoopSafepoints -XX:LoopStripMiningIter=100" "")
b=$(one flags "-XX:+UseCountedLoopSafepoints -XX:LoopStripMiningIter=100" "-Djkern.main.quota=cpu:25")
c=$(one noflags "-Dx=1" "")
echo "  System.gc() while 4 threads spin: ${a}s with the flags, ${b}s with the flags and cpu:25, ${c}s without the flags"
awk "BEGIN{exit !($a < 1.0)}" && ok "no quota, with the flags: the safepoint is reached at once" || bad "slow safepoint with the flags"
awk "BEGIN{exit !($b < 1.5)}" && ok "cpu:25, with the flags: the safepoint is reached within a throttling period or two" || bad "slow safepoint under cpu:25"
awk "BEGIN{exit !($c > 1.5)}" && ok "without the flags the hazard is real (it waits for the loops)" || bad "the hazard did not show without the flags: this test no longer proves anything"
echo "FAILURES: $fails"
