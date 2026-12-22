#!/usr/bin/env bash
# /data is as large as its disk, not as memory: 1.2 GiB on a machine with 1 GiB, read back before and after a restart.
. /data/formbc/formc/modules.sh; FBC=${FBC:-/data/formbc}; cd $FBC; . /data/jvmos/env.sh; export FBC
fails=0; ok() { echo "  ok   $*"; }; bad() { echo "  FAIL $*"; fails=$((fails+1)); }
(cd appcompat && /data/tools/maven/bin/mvn -q -B package -DskipTests > /tmp/bd-mvn.log 2>&1) || { bad "build"; tail -5 /tmp/bd-mvn.log; exit 1; }
IMG=$FBC/out/root-ac.ext4 SIZE=1200M JRE=$FBC/out/jre-sb APP_JARS=$FBC/appcompat/target/appcompat.jar rootfs/mkroot.sh >/dev/null 2>&1 || { bad image; exit 1; }
DATA=$FBC/out/jk-big.img; LOG=/tmp/bd.log; PIDF=/tmp/bd.pid
rm -f $DATA; truncate -s 4G $DATA; printf JKDATA01 | dd of=$DATA conv=notrunc status=none
for mode in write verify; do
  echo "== $mode"
  rm -f $PIDF
  env JAVADEV=1 DISK=$FBC/out/root-ac.ext4 VOL=$DATA SMP=2 MEM=1G PIDFILE=$PIDF NETDEV=user,id=n0 NET=user \
    ./run.sh --module-path /formc/mods --add-modules $JK_MODS $JK_JVMFLAGS -Xmx256m --enable-native-access=jkern.kernel,ALL-UNNAMED --illegal-native-access=deny \
    -cp /app/appcompat.jar -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none -Djkern.ip=10.0.2.15 \
    -Djkern.main=Big -Djkern.args=$mode -Xshare:auto -m jkern.kernel/jkern.kernel.Kernel > $LOG 2>&1 < /dev/null &
  Q=$!
  for i in $(seq 3000); do grep -aq "panic\|fatal signal" $LOG && break; kill -0 $Q 2>/dev/null || break; sleep 0.2; done
  [ -f $PIDF ] && kill -0 $(cat $PIDF) 2>/dev/null && kill $(cat $PIDF); wait $Q 2>/dev/null
  tr -d '\r' < $LOG | grep -a "^  \|/data\|panic\|fatal\|Exception" | cut -c1-200
  grep -aq "^FAILURES: 0" $LOG || { bad "$mode"; tail -5 $LOG | cut -c1-200; }
done
rm -f $DATA
echo "FAILURES: $fails"
