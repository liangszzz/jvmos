#!/usr/bin/env bash
# Stress for MIN minutes (default 8): connections, files with fsync on a /data disk, mmap, watchers, pipes, threads (Soak.java).
. /data/formbc/formc/modules.sh; FBC=${FBC:-/data/formbc}; cd $FBC; . /data/jvmos/env.sh; export FBC
MIN=${MIN:-8}
(cd appcompat && /data/tools/maven/bin/mvn -q -B package -DskipTests > /tmp/sk-mvn.log 2>&1) || { echo "  FAIL build"; exit 1; }
IMG=$FBC/out/root-ac.ext4 SIZE=1200M JRE=$FBC/out/jre-sb APP_JARS=$FBC/appcompat/target/appcompat.jar rootfs/mkroot.sh >/dev/null 2>&1 || { echo "  FAIL image"; exit 1; }
VOLF=$FBC/out/jk-soak.img; LOG=/tmp/sk.log; PIDF=/tmp/sk.pid; rm -f $VOLF $PIDF; truncate -s 256M $VOLF; printf JKDATA01 | dd of=$VOLF conv=notrunc status=none
env JAVADEV=1 DISK=$FBC/out/root-ac.ext4 VOL=$VOLF SMP=4 MEM=2G PIDFILE=$PIDF NETDEV=user,id=n0 NET=user taskset -c 2-5 \
  ./run.sh --module-path /formc/mods --add-modules $JK_MODS $JK_JVMFLAGS --enable-native-access=jkern.kernel --illegal-native-access=deny \
  -cp /app/appcompat.jar -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none -Djkern.ip=10.0.2.15 \
  -Djkern.main=Soak -Djkern.args=$MIN -Xshare:auto -m jkern.kernel/jkern.kernel.Kernel > $LOG 2>&1 < /dev/null &
Q=$!
for i in $(seq $((MIN * 60 + 120))); do grep -aq "^FAILURES\|panic\|fatal signal" $LOG && break; kill -0 $Q 2>/dev/null || break; sleep 1; done
tr -d '\r' < $LOG | grep -a "^SOAK\|^  ok\|^  FAIL\|^FAILURES\|panic\|fatal\|jkern: /data\|OutOfMemory\|hs_err" | cut -c1-300
grep -aq "^FAILURES: 0" $LOG || echo "  FAIL soak"
[ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; sleep 1; rm -f $VOLF
