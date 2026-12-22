#!/usr/bin/env bash
# The jvmos node agent's guest side, unmodified (/data/jvmos, built from a copy), against a jvmos VM: STAT, MEM, RECLAIM from
# the host, and the reclaimed memory leaving the VM's footprint through the balloon.
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
fails=0; ok() { echo "  ok   $1"; }; bad() { echo "  FAIL $1"; fails=$((fails+1)); }
[ -d /data/jvmos/product ] || { echo "  skip: no /data/jvmos"; echo "FAILURES: 0"; exit 0; }
(cd tests/appcompat && /data/tools/maven/bin/mvn -q -B package -DskipTests > /tmp/jv-mvn.log 2>&1) || { bad build; exit 1; }
W=$(mktemp -d); cp -r /data/jvmos/product $W/
(cd $JVMOS/memory-arbiter && /data/tools/maven/bin/mvn -q -B package -DskipTests -pl jvmos-agent > /tmp/jv-agent.log 2>&1)
JAR=$(ls $JVMOS/memory-arbiter/jvmos-agent/target/jvmos-agent-*[0-9].jar 2>/dev/null | head -1)
[ -n "$JAR" ] || { bad "agent build"; tail -5 /tmp/jv-agent.log; exit 1; }
mkdir -p out; cp $JAR out/jvmos-agent.jar; rm -rf $W
IMG=$KROOT/out/root-ac.ext4 SIZE=1200M JRE=$KROOT/out/jre-sb APP_JARS="$KROOT/tests/appcompat/target/appcompat.jar $KROOT/out/jvmos-agent.jar" tools/mkroot.sh >/dev/null 2>&1 || { bad image; exit 1; }
LOG=/tmp/jv.log; PIDF=/tmp/jv.pid; rm -f $PIDF
env BALLOON=1 JAVADEV=1 DISK=$KROOT/out/root-ac.ext4 SMP=2 MEM=2G PIDFILE=$PIDF NET=user NETDEV=user,id=n0,hostfwd=tcp:127.0.0.1:18098-:9100 \
  tools/run.sh --module-path /jvmos/mods --add-modules $JV_MODS $JV_JVMFLAGS -Xmx1400m --enable-native-access=jvmos.kernel --illegal-native-access=deny \
  -javaagent:/app/jvmos-agent.jar -cp /app/appcompat.jar -Djava.nio.channels.spi.SelectorProvider=jvmos.kernel.NioProvider -Djvmos.apps=/none \
  -Djvmos.ip=10.0.2.15 -Djvmos.main=Serve -Djvmos.args=fat -Xshare:auto -m jvmos.kernel/jvmos.kernel.Kernel > $LOG 2>&1 < /dev/null &
q=$!
for i in $(seq 600); do grep -aq "SERVE garbage made\|panic\|fatal signal" $LOG && break; kill -0 $q 2>/dev/null || break; sleep 0.2; done
ask() { python3 - "$1" <<'PY'
import socket, sys
s = socket.create_connection(("127.0.0.1", 18098), timeout=30); s.sendall((sys.argv[1] + "\n").encode())
r = b""
while c := s.recv(65536): r += c
print(r.decode(errors="replace").strip())
PY
}
rss() { awk '/VmRSS/ {print int($2/1024)}' /proc/$(cat $PIDF)/status; }
sleep 2
st=$(ask STAT); echo "  STAT: $st"
grep -q "heap_used_mib=" <<<"$st" && ok "STAT" || { bad "STAT"; tail -5 $LOG; }
m=$(ask MEM); echo "  MEM: $m"
grep -q "MemTotal_mib=" <<<"$m" && ok "MEM" || bad "MEM"
before=$(rss); r=$(ask RECLAIM); echo "  RECLAIM: $r"
grep -q "^ok" <<<"$r" && ok "RECLAIM" || bad "RECLAIM"
sleep 8; after=$(rss)
echo "  host RSS of the VM: $before MiB before RECLAIM, $after MiB after"
[ $after -lt $((before - 400)) ] && ok "reclaimed memory reached the host" || bad "footprint did not shrink"
ask "DCMD vmNativeMemory summary" | head -1 | grep -q . && ok "DCMD" || bad "DCMD"
[ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; wait $q 2>/dev/null
echo "FAILURES: $fails"
