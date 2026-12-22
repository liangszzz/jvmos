#!/usr/bin/env bash
# Two jkern machines on a private network of their own (a QEMU socket link): IPv4 multicast with the JDK's two APIs, then
# JGroups and Hazelcast finding each other with their default settings.
. /data/formbc/formc/modules.sh; FBC=${FBC:-/data/formbc}; cd $FBC; . /data/jvmos/env.sh; export FBC
fails=0; ok() { echo "  ok   $1"; }; bad() { echo "  FAIL $1"; fails=$((fails+1)); }
(cd cluster && /data/tools/maven/bin/mvn -q -B package > /tmp/mc-mvn.log 2>&1) || { bad build; grep ERROR /tmp/mc-mvn.log | head; exit 1; }
IMG=$FBC/out/root-cl.ext4 SIZE=1200M JRE=$FBC/out/jre-sb APP_JARS=$FBC/cluster/target/cluster.jar rootfs/mkroot.sh >/dev/null 2>&1 || { bad image; exit 1; }
start() { # start <a|b> <ip> <mac> <netdev>
  rm -f /tmp/mc-$1.pid
  env JAVADEV=1 DISK=$FBC/out/root-cl.ext4 SMP=2 MEM=2G PIDFILE=/tmp/mc-$1.pid NET=user NETDEV="$4" MAC=$3 \
    ./run.sh --module-path /formc/mods --add-modules $JK_MODS,jdk.unsupported $JK_JVMFLAGS --enable-native-access=jkern.kernel,ALL-UNNAMED --illegal-native-access=deny \
    -cp /app/cluster.jar -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none -Djkern.ip=$2 \
    -Djkern.main=Cluster -Djkern.args=$1 -Xshare:auto -m jkern.kernel/jkern.kernel.Kernel > /tmp/mc-$1.log 2>&1 < /dev/null &
}
PORT=18199
start a 10.7.0.1 52:54:00:00:07:01 "socket,id=n0,listen=127.0.0.1:$PORT"; A=$!
sleep 1
start b 10.7.0.2 52:54:00:00:07:02 "socket,id=n0,connect=127.0.0.1:$PORT"; B=$!
for i in $(seq 400); do
  [ $(cat /tmp/mc-a.log /tmp/mc-b.log | grep -ac "^FAILURES") -ge 2 ] && break
  grep -aq "panic\|fatal signal" /tmp/mc-a.log /tmp/mc-b.log && break
  sleep 1
done
for n in a b; do
  echo "== machine $n"; tr -d '\r' < /tmp/mc-$n.log | grep -a "^  ok\|^  FAIL\|^  view\|panic\|fatal" | cut -c1-250
  grep -aq "^FAILURES: 0" /tmp/mc-$n.log || { bad "machine $n"; tr -d '\r' < /tmp/mc-$n.log | grep -a "Exception\|WARN\|SEVERE" | head -8 | cut -c1-250; }
done
[ -f /tmp/mc-a.pid ] && kill $(cat /tmp/mc-a.pid) 2>/dev/null; [ -f /tmp/mc-b.pid ] && kill $(cat /tmp/mc-b.pid) 2>/dev/null; wait $A $B 2>/dev/null
echo "FAILURES: $fails"
