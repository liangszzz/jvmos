#!/usr/bin/env bash
# Embedded server software (serverapps/): Kafka, ZooKeeper, gRPC, Tomcat, RocksDB, HSQLDB, Quartz, JFR.
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
fails=0; ok() { echo "  ok   $*"; }; bad() { echo "  FAIL $*"; fails=$((fails+1)); }
(cd tests/serverapps && /data/tools/maven/bin/mvn -q -B package -DskipTests > /tmp/sa-mvn.log 2>&1) || { bad "build"; tail -5 /tmp/ac-mvn.log; exit 1; }
IMG=$KROOT/out/root-sa.ext4 SIZE=1200M JRE=$KROOT/out/jre-sb APP_JARS=$KROOT/tests/serverapps/target/serverapps.jar tools/mkroot.sh >/dev/null 2>&1 || { bad image; exit 1; }
LOG=/tmp/sa.log; PIDF=/tmp/sa.pid; rm -f $PIDF
env JAVADEV=1 DISK=$KROOT/out/root-sa.ext4 SMP=${SMP:-4} MEM=4G PIDFILE=$PIDF NETDEV=user,id=n0 NET=user taskset -c 2-5 \
  tools/run.sh --module-path /formc/mods --add-modules $JK_MODS $JK_JVMFLAGS --enable-native-access=jkern.kernel,ALL-UNNAMED --illegal-native-access=deny \
  -cp /app/serverapps.jar ${SA_ARGS:-} -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none -Djkern.ip=10.0.2.15 \
  -Djkern.main=ServerApps -Xshare:auto -m jkern.kernel/jkern.kernel.Kernel > $LOG 2>&1 < /dev/null &
for i in $(seq 4000); do grep -aq "^FAILURES\|panic" $LOG && break; kill -0 $! 2>/dev/null || break; sleep 0.1; done
tr -d "\r" < $LOG | grep -a "^  ok\|^  FAIL\|^FAILURES\|panic" | cut -c1-600
grep -aq "^FAILURES: 0" $LOG && ok "all checks inside the guest" || bad "checks inside the guest"
[ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; sleep 1
echo "FAILURES: $fails"
