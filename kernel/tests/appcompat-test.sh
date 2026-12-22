#!/usr/bin/env bash
# What popular Java libraries need from the platform apart from the network (appcompat/): files, locks, mmap, watching,
# TLS, databases, ORM, search, logging, monitoring. Every check also passes on an ordinary Linux.
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
fails=0; ok() { echo "  ok   $*"; }; bad() { echo "  FAIL $*"; fails=$((fails+1)); }
(cd tests/appcompat && /data/tools/maven/bin/mvn -q -B package -DskipTests > /tmp/ac-mvn.log 2>&1) || { bad "build"; tail -5 /tmp/ac-mvn.log; exit 1; }
IMG=$KROOT/out/root-ac.ext4 SIZE=1200M JRE=$KROOT/out/jre-sb APP_JARS=$KROOT/tests/appcompat/target/appcompat.jar tools/mkroot.sh >/dev/null 2>&1 || { bad image; exit 1; }
LOG=/tmp/ac.log; PIDF=/tmp/ac.pid; rm -f $PIDF
env JAVADEV=1 DISK=$KROOT/out/root-ac.ext4 SMP=${SMP:-4} MEM=2G PIDFILE=$PIDF NETDEV=user,id=n0 NET=user taskset -c 2-5 \
  tools/run.sh --module-path /jvmos/mods --add-modules $JV_MODS $JV_JVMFLAGS --enable-native-access=jvmos.kernel,ALL-UNNAMED --illegal-native-access=deny \
  -cp /app/appcompat.jar ${AC_ARGS:-} -Djava.nio.channels.spi.SelectorProvider=jvmos.kernel.NioProvider -Djvmos.apps=/none -Djvmos.ip=10.0.2.15 \
  -Djvmos.main=AppCompat -Xshare:auto -m jvmos.kernel/jvmos.kernel.Kernel > $LOG 2>&1 < /dev/null &
for i in $(seq 4000); do grep -aq "^FAILURES\|panic" $LOG && break; kill -0 $! 2>/dev/null || break; sleep 0.1; done
tr -d "\r" < $LOG | grep -a "^  ok\|^  FAIL\|^FAILURES\|panic" | cut -c1-600
grep -aq "^FAILURES: 0" $LOG && ok "all checks inside the guest" || bad "checks inside the guest"
[ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; sleep 1
if [ -z "${AC_ARGS:-}" ]; then AC_ARGS=-XX:+UseZGC bash $0 2>&1 | grep -q "^FAILURES: 0" && ok "all checks again with ZGC" || bad "under ZGC"; fi
echo "FAILURES: $fails"
