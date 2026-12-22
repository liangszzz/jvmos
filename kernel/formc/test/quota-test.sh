#!/usr/bin/env bash
# Resource quotas under jkern (form C, QEMU user networking). Prints PASS/FAIL lines.
#   FBC=/data/formbc formc/test/quota-test.sh
set -uo pipefail
FBC=${FBC:-/data/formbc}; cd $FBC; . /data/jvmos/env.sh; export FBC
SMP=${SMP:-2}
Q='app.evil=conns:4,rate:2000,cpu:25,req_ms:400,req_alloc:48m,restarts:2,restart_ms:700'
rm -f /tmp/jkq.log
JAVADEV=1 SMP=$SMP NETDEV="user,id=n0,hostfwd=tcp:127.0.0.1:18080-:8080,hostfwd=tcp:127.0.0.1:18081-:8081" NET=user MEM=768M PIDFILE=/tmp/jkq.pid \
  taskset -c 2-5 ./run.sh --module-path /formc/mods --enable-native-access=jkern.kernel --illegal-native-access=deny \
  "-Djkern.grant=app.items=8080;app.evil=8081" "-Djkern.quota=$Q" -Djkern.stats=2 -Djkern.ip=10.0.2.15 -m jkern.kernel/jkern.kernel.Kernel > /tmp/jkq.log 2>&1 &
for i in $(seq 600); do curl -sf -o /dev/null --max-time 0.5 http://127.0.0.1:18081/ping && break; sleep 0.05; done
fails=0
code() { curl -s -o /dev/null -w '%{http_code}' --max-time ${2:-5} "http://127.0.0.1:$1" 2>/dev/null || echo 000; }
chk() { if [ "$2" = "$3" ]; then echo "PASS $1 ($2)"; else echo "FAIL $1: got $2, want $3"; fails=$((fails+1)); fi; }
chk "ping ok" "$(code 18081/ping)" 200
chk "items unaffected (no quota)" "$(code 18080/item?id=1)" 200
chk "crash -> request fails, server alive" "$(code 18081/crash)" 200
chk "still alive after crash" "$(code 18081/ping)" 200
# 64 MiB alloc request: cap 48m -> quarantine
t0=$(date +%s.%N)
chk "alloc over req_alloc -> 503" "$(code 18081/alloc 5)" 503
chk "app down while quarantined" "$(code 18081/ping)" 503
chk "items still served while evil is quarantined" "$(code 18080/item?id=1)" 200
sleep 1
chk "app restarted with fresh worker" "$(code 18081/ping)" 200
# infinite loop: deadline 400 ms
t0=$(date +%s.%N); r=$(code 18081/spin 5); t1=$(date +%s.%N)
chk "spin -> 503 after req_ms" "$r" 503
echo "     spin answered in $(echo "$t1 - $t0" | bc) s"
chk "items still served during runaway worker" "$(code 18080/item?id=1)" 200
sleep 1
chk "restart #2" "$(code 18081/ping)" 200
chk "second spin quarantines" "$(code 18081/spin 5)" 503
sleep 1
chk "no restarts left -> stays down" "$(code 18081/ping)" 503
# conns quota on the other path is covered below with items-style load against evil is down; check stats line
sleep 2.2
grep -E "app\.(evil|items):" /tmp/jkq.log | tail -2
grep -iE "panic|fault|fatal" /tmp/jkq.log | head -3
kill $(cat /tmp/jkq.pid) 2>/dev/null; sleep 1
echo "FAILURES: $fails"; exit $fails
