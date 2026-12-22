#!/usr/bin/env bash
# Stress for MIN minutes (default 8): connections, files with fsync on a /data disk, mmap, watchers, pipes, threads (Soak.java).
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
MIN=${MIN:-8}
(cd tests/appcompat && /data/tools/maven/bin/mvn -q -B package -DskipTests > /tmp/sk-mvn.log 2>&1) || { echo "  FAIL build"; exit 1; }
IMG=$KROOT/out/root-ac.ext4 SIZE=1200M JRE=$KROOT/out/jre-sb APP_JARS=$KROOT/tests/appcompat/target/appcompat.jar tools/mkroot.sh >/dev/null 2>&1 || { echo "  FAIL image"; exit 1; }
VOLF=$KROOT/out/jv-soak.img; LOG=/tmp/sk.log; PIDF=/tmp/sk.pid; rm -f $VOLF $PIDF; truncate -s 256M $VOLF; printf JVDATA01 | dd of=$VOLF conv=notrunc status=none
env JAVADEV=1 DISK=$KROOT/out/root-ac.ext4 VOL=$VOLF SMP=4 MEM=2G PIDFILE=$PIDF NETDEV=user,id=n0 NET=user taskset -c 2-5 \
  tools/run.sh --module-path /jvmos/mods --add-modules $JV_MODS $JV_JVMFLAGS --enable-native-access=jvmos.kernel --illegal-native-access=deny \
  -cp /app/appcompat.jar -Djava.nio.channels.spi.SelectorProvider=jvmos.kernel.NioProvider -Djvmos.apps=/none -Djvmos.ip=10.0.2.15 \
  -Djvmos.main=Soak -Djvmos.args=$MIN -Xshare:auto -m jvmos.kernel/jvmos.kernel.Kernel > $LOG 2>&1 < /dev/null &
Q=$!
for i in $(seq $((MIN * 60 + 120))); do grep -aq "^FAILURES\|panic\|fatal signal" $LOG && break; kill -0 $Q 2>/dev/null || break; sleep 1; done
tr -d '\r' < $LOG | grep -a "^SOAK\|^  ok\|^  FAIL\|^FAILURES\|panic\|fatal\|jvmos: /data\|OutOfMemory\|hs_err" | cut -c1-300
grep -aq "^FAILURES: 0" $LOG || echo "  FAIL soak"
[ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; sleep 1; rm -f $VOLF
