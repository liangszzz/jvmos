#!/usr/bin/env bash
# Many connections open at the same time, a virtual thread blocked on each (Many.java). N=list of connection counts.
. /data/formbc/formc/modules.sh; FBC=${FBC:-/data/formbc}; cd $FBC; . /data/jvmos/env.sh; export FBC
fails=0
(cd appcompat && /data/tools/maven/bin/mvn -q -B package -DskipTests > /tmp/mn-mvn.log 2>&1) || { echo "  FAIL build"; exit 1; }
IMG=$FBC/out/root-ac.ext4 SIZE=1200M JRE=$FBC/out/jre-sb APP_JARS=$FBC/appcompat/target/appcompat.jar rootfs/mkroot.sh >/dev/null 2>&1 || { echo "  FAIL image"; exit 1; }
for n in ${N:-1000 5000 10000}; do
  LOG=/tmp/mn.log; PIDF=/tmp/mn.pid; rm -f $PIDF
  env JAVADEV=1 DISK=$FBC/out/root-ac.ext4 SMP=4 MEM=2G PIDFILE=$PIDF NETDEV=user,id=n0 NET=user taskset -c 2-5 \
    ./run.sh --module-path /formc/mods --add-modules $JK_MODS $JK_JVMFLAGS --enable-native-access=jkern.kernel --illegal-native-access=deny \
    -cp /app/appcompat.jar -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none -Djkern.ip=10.0.2.15 \
    -Djkern.main=Many -Djkern.args=$n -Xshare:auto -m jkern.kernel/jkern.kernel.Kernel > $LOG 2>&1 < /dev/null &
  Q=$!
  for i in $(seq 200); do grep -aq "^FAILURES\|panic\|fatal signal" $LOG && break; kill -0 $Q 2>/dev/null || break; sleep 1; done
  tr -d '\r' < $LOG | grep -a "^MANY\|^  ok\|^  FAIL\|panic\|fatal\|^server:\|^client:\|OutOfMemory" | head -6 | cut -c1-200
  grep -aq "^FAILURES: 0" $LOG || { echo "  FAIL $n connections"; fails=$((fails+1)); }
  [ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; wait $Q 2>/dev/null
done
echo "FAILURES: $fails"
