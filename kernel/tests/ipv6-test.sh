#!/usr/bin/env bash
# IPv6: two jvmos machines on a private link (static and link-local addresses), then one machine with QEMU's user network,
# whose router advertisement gives it an address and whose fec0::2 is the host.
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
fails=0; ok() { echo "  ok   $1"; }; bad() { echo "  FAIL $1"; fails=$((fails+1)); }
(cd tests/appcompat && /data/tools/maven/bin/mvn -q -B package -DskipTests > /tmp/v6-mvn.log 2>&1) || { bad build; tail -5 /tmp/v6-mvn.log; exit 1; }
IMG=$KROOT/out/root-ac.ext4 SIZE=1200M JRE=$KROOT/out/jre-sb APP_JARS=$KROOT/tests/appcompat/target/appcompat.jar tools/mkroot.sh >/dev/null 2>&1 || { bad image; exit 1; }
start() { # start <name> <args> <mac> <netdev> <java options...>
  local n=$1 a=$2 m=$3 d=$4; shift 4
  rm -f /tmp/v6-$n.pid
  env JAVADEV=1 DISK=$KROOT/out/root-ac.ext4 SMP=2 MEM=2G PIDFILE=/tmp/v6-$n.pid NET=user NETDEV="$d" MAC=$m \
    tools/run.sh --module-path /jvmos/mods --add-modules $JV_MODS $JV_JVMFLAGS --enable-native-access=jvmos.kernel,ALL-UNNAMED --illegal-native-access=deny \
    -cp /app/appcompat.jar -Djava.nio.channels.spi.SelectorProvider=jvmos.kernel.NioProvider -Djvmos.apps=/none "$@" \
    -Djvmos.main=V6 "-Djvmos.args=$a" -Xshare:auto -m jvmos.kernel/jvmos.kernel.Kernel > /tmp/v6-$n.log 2>&1 < /dev/null &
}
finish() { # finish <name...>: wait for every machine to report, then stop them
  for i in $(seq 600); do
    done=1; for n in "$@"; do grep -aq "^FAILURES\|panic\|fatal signal" /tmp/v6-$n.log || done=0; done
    [ $done = 1 ] && break; sleep 0.5
  done
  for n in "$@"; do
    echo "== machine $n"; tr -d '\r' < /tmp/v6-$n.log | grep -a "^  \|ipv6\|panic\|fatal" | cut -c1-200 | head -30
    grep -aq "^FAILURES: 0" /tmp/v6-$n.log || bad "machine $n"
    [ -f /tmp/v6-$n.pid ] && kill $(cat /tmp/v6-$n.pid) 2>/dev/null
  done
  wait
}
start a a 52:54:00:00:07:01 "socket,id=n0,listen=127.0.0.1:18198" -Djvmos.ip=10.7.0.1 -Djvmos.ip6=fd00::1/64
sleep 1
start b b 52:54:00:00:07:02 "socket,id=n0,connect=127.0.0.1:18198" -Djvmos.ip=10.7.0.2 -Djvmos.ip6=fd00::2/64
finish a b
PORT=18197
python3 -c '
import socket, threading
s = socket.socket(socket.AF_INET6); s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1); s.bind(("::1", '$PORT')); s.listen()
def echo(c):
    while d := c.recv(65536): c.sendall(d)
    c.close()
while True: threading.Thread(target=echo, args=(s.accept()[0],), daemon=True).start()
' & ECHO=$!
start h host 52:54:00:12:34:56 "user,id=n0,ipv6=on" -Djvmos.ip=10.0.2.15 -Dv6.port=$PORT
finish_h() { for i in $(seq 600); do grep -aq "^FAILURES\|panic\|fatal signal" /tmp/v6-h.log && break; sleep 0.5; done; }
finish_h
echo "== machine h"; tr -d '\r' < /tmp/v6-h.log | grep -a "^  \|ipv6\|panic\|fatal" | cut -c1-200 | head -20
grep -aq "^FAILURES: 0" /tmp/v6-h.log || bad "machine h"
[ -f /tmp/v6-h.pid ] && kill $(cat /tmp/v6-h.pid) 2>/dev/null; kill $ECHO; wait 2>/dev/null
echo "FAILURES: $fails"
