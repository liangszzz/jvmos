#!/usr/bin/env bash
# Many connections open at the same time, a virtual thread blocked on each (Many.java). N=list of connection counts.
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
fails=0
(cd tests/appcompat && /data/tools/maven/bin/mvn -q -B package -DskipTests > /tmp/mn-mvn.log 2>&1) || { echo "  FAIL build"; exit 1; }
IMG=$KROOT/out/root-ac.ext4 SIZE=1200M JRE=$KROOT/out/jre-sb APP_JARS=$KROOT/tests/appcompat/target/appcompat.jar tools/mkroot.sh >/dev/null 2>&1 || { echo "  FAIL image"; exit 1; }
for n in ${N:-1000 5000 10000}; do
  LOG=/tmp/mn.log; PIDF=/tmp/mn.pid; rm -f $PIDF
  env JAVADEV=1 DISK=$KROOT/out/root-ac.ext4 SMP=4 MEM=2G PIDFILE=$PIDF NETDEV=user,id=n0 NET=user taskset -c 2-5 \
    tools/run.sh --module-path /jvmos/mods --add-modules $JV_MODS $JV_JVMFLAGS --enable-native-access=jvmos.kernel --illegal-native-access=deny \
    -cp /app/appcompat.jar -Djava.nio.channels.spi.SelectorProvider=jvmos.kernel.NioProvider -Djvmos.apps=/none -Djvmos.ip=10.0.2.15 \
    -Djvmos.main=Many -Djvmos.args=$n -Xshare:auto -m jvmos.kernel/jvmos.kernel.Kernel > $LOG 2>&1 < /dev/null &
  Q=$!
  for i in $(seq 200); do grep -aq "^FAILURES\|panic\|fatal signal" $LOG && break; kill -0 $Q 2>/dev/null || break; sleep 1; done
  tr -d '\r' < $LOG | grep -a "^MANY\|^  ok\|^  FAIL\|panic\|fatal\|^server:\|^client:\|OutOfMemory" | head -6 | cut -c1-200
  grep -aq "^FAILURES: 0" $LOG || { echo "  FAIL $n connections"; fails=$((fails+1)); }
  [ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; wait $Q 2>/dev/null
done
echo "FAILURES: $fails"
