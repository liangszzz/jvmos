#!/usr/bin/env bash
# What running it as a server needs: an address by DHCP (on a network that is not QEMU's default) and its renewal, the clock
# from an NTP server, the admin port (there is no shell), and a restart after a failure.
. /data/formbc/formc/modules.sh; FBC=${FBC:-/data/formbc}; cd $FBC; . /data/jvmos/env.sh; export FBC
fails=0; ok() { echo "  ok   $1"; }; bad() { echo "  FAIL $1"; fails=$((fails+1)); }
(cd appcompat && /data/tools/maven/bin/mvn -q -B package -DskipTests > /tmp/sv-mvn.log 2>&1) || { bad build; exit 1; }
IMG=$FBC/out/root-ac.ext4 SIZE=1200M JRE=$FBC/out/jre-sb APP_JARS=$FBC/appcompat/target/appcompat.jar rootfs/mkroot.sh >/dev/null 2>&1 || { bad image; exit 1; }
LOG=/tmp/sv.log; PIDF=/tmp/sv.pid; QPID=; NTPPID=
TOKEN=$(head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \n'); HASH=$(printf %s "$TOKEN" | sha256sum | cut -c1-64)
PORT=18097; URL=http://127.0.0.1:$PORT
python3 - <<'PY' &
import socket, struct, time
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.bind(("127.0.0.1", 18123))
def ts(t): return struct.pack(">II", int(t) + 2208988800, int((t % 1) * 2**32))
while True:
    d, a = s.recvfrom(100)
    now = time.time() + 7200   # two hours ahead: it shows whether the guest took it
    s.sendto(bytes([0x24, 2, 0, 0]) + bytes(20) + d[40:48] + ts(now) + ts(now), a)
PY
NTPPID=$!
trap 'kill $NTPPID 2>/dev/null' EXIT
boot() { # boot <args of Serve> [-D flags...]
  local arg=$1; shift
  : > $LOG; rm -f $PIDF
  env JAVADEV=1 DISK=$FBC/out/root-ac.ext4 SMP=2 MEM=2G PIDFILE=$PIDF NET=user \
    NETDEV="user,id=n0,net=192.168.77.0/24,host=192.168.77.2,dns=192.168.77.3,dhcpstart=192.168.77.50,hostfwd=tcp:127.0.0.1:$PORT-192.168.77.50:9900" \
    ./run.sh --module-path /formc/mods --add-modules $JK_MODS $JK_JVMFLAGS --enable-native-access=jkern.kernel --illegal-native-access=deny \
    -cp /app/appcompat.jar -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none -Djkern.ip=dhcp \
    -Djkern.main=Serve -Djkern.args=$arg "$@" -Xshare:auto -m jkern.kernel/jkern.kernel.Kernel >> $LOG 2>&1 < /dev/null &
  QPID=$!
}
wait_for() { for i in $(seq 300); do grep -aq "$1" $LOG && return 0; kill -0 $QPID 2>/dev/null || return 1; sleep 0.1; done; return 1; }
stop() { [ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; wait $QPID 2>/dev/null; }
show() { tr -d '\r' < $LOG | grep -a "dhcp\|ntp\|admin\|SERVE\|panic\|fatal\|Exception\|denied" | head -15 | cut -c1-200; }
get() { curl -s --max-time 20 -H "Authorization: Bearer $TOKEN" "$@"; }
code() { curl -s -o /dev/null -w '%{http_code}' --max-time 10 "$@"; }

echo "== DHCP, NTP, the admin port (the application is granted no port)"
boot run -Djkern.ntp=192.168.77.2:18123 -Djkern.admin.port=9900 -Djkern.admin.token.sha256=$HASH -Djkern.main.grant= -Djkern.dhcp.renewSec=3
wait_for "SERVE ungranted\|SERVE bound" || { bad "did not start"; show; tail -5 $LOG; }
grep -aq "dhcp: 192.168.77.50 mask 255.255.255.0 gateway 192.168.77.2 dns 192.168.77.3" $LOG && ok "address, mask, gateway and DNS from DHCP" || { bad "dhcp"; show; }
wait_for "dhcp: lease renewed" && ok "the lease is renewed" || { bad "no renewal"; show; }
grep -aq "ntp: clock stepped" $LOG && ok "clock set by NTP" || { bad "ntp"; show; }
t=$(tr -d '\r' < $LOG | grep -a "SERVE started at" | awk '{print $NF}'); d=$(( t - $(date +%s) ))
[ $d -gt 7100 ] && [ $d -lt 7300 ] && ok "the application sees the server's time (+${d} s)" || bad "application time is off by $d s, wanted 7200"
[ "$(curl -s --max-time 10 $URL/health)" = ok ] && ok "/health without a token" || bad "/health"
[ "$(code $URL/info)" = 401 ] && ok "no token: 401" || bad "info without token: $(code $URL/info)"
[ "$(code -H 'Authorization: Bearer wrong' $URL/info)" = 401 ] && ok "wrong token: 401" || bad "wrong token accepted"
[ "$(code -H "Authorization: Bearer $HASH" $URL/info)" = 401 ] && ok "the hash is not the token" || bad "hash accepted as token"
get $URL/info | grep -q "heap_used_mib" && ok "/info: $(get $URL/info | grep -E 'memory_free|tcp_conn' | tr '\n' ' ')" || bad "/info"
get $URL/threads | grep -q "a-worker-of-the-application" && ok "/threads lists the application's virtual thread" || { bad "/threads"; get $URL/threads | head -5; }
get $URL/histogram | grep -q "\[B" && ok "/histogram" || bad "/histogram"
get $URL/log | grep -q "SERVE started" && ok "/log has the application's output" || bad "/log"
[ "$(code -H "Authorization: Bearer $TOKEN" $URL/heapdump)" = 403 ] && ok "heap dumps are off unless asked for" || bad "heapdump allowed"
[ "$(code -X POST -H "Authorization: Bearer $TOKEN" $URL/gc)" = 200 ] && ok "POST /gc" || bad "gc"
grep -aq "SERVE transferTo true" $LOG && ok "file to file transferTo (sendfile)" || bad "transferTo"
grep -aq "SERVE ungranted port refused" $LOG && ok "the application still cannot bind what it was not granted" || bad "grant bypassed"
get -X POST $URL/shutdown | grep -q stopping && ok "shutdown accepted" || bad "shutdown"
for i in $(seq 100); do kill -0 $QPID 2>/dev/null || break; sleep 0.1; done
kill -0 $QPID 2>/dev/null && { bad "still running"; stop; } || ok "the machine stopped"
grep -aq "^HOOK RAN" $LOG && ok "shutdown hook ran" || bad "no shutdown hook"

echo "== heap dump, when allowed"
boot run -Djkern.admin.port=9900 -Djkern.admin.token.sha256=$HASH -Djkern.admin.heapdump=true
wait_for "SERVE ungranted\|SERVE bound"
get -o /tmp/sv.hprof $URL/heapdump; head -c 12 /tmp/sv.hprof | grep -q "JAVA PROFILE" && ok "/heapdump: $(($(stat -c %s /tmp/sv.hprof) >> 20)) MiB, ends with the end record: $(tail -c 9 /tmp/sv.hprof | od -An -tx1 | tr -d " \n")" || bad "heapdump"
rm -f /tmp/sv.hprof; stop

echo "== restart after a failure (jk.reboot=1)"
EXTRA=jk.reboot=1 boot fail
for i in $(seq 300); do [ $(grep -ac "SERVE started" $LOG) -ge 2 ] && break; sleep 0.1; done
[ $(grep -ac "SERVE started" $LOG) -ge 2 ] && ok "the machine started again" || { bad "no restart"; tail -8 $LOG | cut -c1-200; }
grep -aq "restarting the machine" $LOG && ok "said why" || bad "no message"
stop
echo "FAILURES: $fails"
