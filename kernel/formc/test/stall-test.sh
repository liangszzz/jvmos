#!/usr/bin/env bash
# A wedged VM is restarted, and what the application stored survives.
# The application gets a thread that never reaches a safepoint (the loop-safepoint JVM flag is switched off to simulate
# code the JIT cannot poll in); HotSpot's safepoint timeout (a native thread, so it runs even when every Java thread,
# the kernel packet loop included, is stopped) names the threads and aborts the VM; supervise.sh starts a new one.
export JK_STALL_MS=2000   # the safepoint watchdog (before modules.sh is read)
. /data/formbc/formc/test/abuse-lib.sh
export SMP=4
DATA=/data/formbc/out/jk-stall.img; rm -f $DATA; truncate -s 64M $DATA
export DATA
echo "== healthy VM with a data disk, supervised, safepoint watchdog 2 s; the loop-safepoint flag is off, to simulate code the JIT cannot poll in"
export SUPERVISE="/data/formbc/formc/test/supervise.sh -n 3 -d 1 --"
JK_JVMFLAGS="$JK_WATCHDOG" boot || bad "no boot"
curl -s -X PUT -H "Content-Type: application/octet-stream" --data-binary "survives the restart" http://127.0.0.1:18093/kv/precious >/dev/null
[ "$(body /kv/precious)" = "survives the restart" ] && ok "value stored" || bad "could not store"
old=$(cat $PID)
echo "== wedge the VM: four threads that cannot reach a safepoint, then something needs one (System.gc)"
t0=$(date +%s.%N)
for i in 1 2 3 4; do (curl -s --max-time 60 "http://127.0.0.1:18093/wedge" >/dev/null &); sleep 0.1; done
sleep 0.3
# the loops are interpreted (with polls) at first; once C2 has compiled them there is no poll and the next safepoint wedges
for i in $(seq 100); do
  curl -s -o /dev/null --max-time 4 http://127.0.0.1:18093/leak/clear
  pid=$(cat $PID 2>/dev/null); [ -n "$pid" ] && [ "$pid" != "$old" ] && break
  sleep 0.3
done
t1=$(date +%s.%N)
[ "$pid" != "$old" ] && ok "the VM was aborted and the supervisor started a new one ($(echo "$t1 $t0" | awk '{printf "%.1f", $1-$2}') s after the wedge began)" || bad "the VM was not restarted"
grep -q "Threads which did not reach the safepoint" $LOG && ok "the watchdog named the threads: $(grep -o '"http-nio[^"]*"' $LOG | sort -u | tr "\n" " ")" || echo "  (first VM log is replaced by the restart; offender names not checked)"
for i in $(seq 300); do curl -sf --max-time 1 http://127.0.0.1:18093/hello >/dev/null && break; sleep 0.1; done
t2=$(date +%s.%N)
[ "$(body /hello)" = "hello jkern" ] && ok "the application serves again ($(echo "$t2 $t0" | awk '{printf "%.1f", $1-$2}') s after the wedge began)" || bad "no service after restart"
[ "$(body /kv/precious)" = "survives the restart" ] && ok "the value stored before the wedge is still there" || bad "stored value lost"
stop
rm -f $DATA
echo "FAILURES: $fails"
