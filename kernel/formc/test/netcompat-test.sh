#!/usr/bin/env bash
# Networking libraries and frameworks on form C (netcompat/): each starts a server and talks to it over loopback inside
# the guest, then the servers stay up and are called from the host.
. /data/formbc/formc/modules.sh; FBC=${FBC:-/data/formbc}; cd $FBC; . /data/jvmos/env.sh; export FBC
fails=0; ok() { echo "  ok   $*"; }; bad() { echo "  FAIL $*"; fails=$((fails+1)); }
(cd netcompat && /data/tools/maven/bin/mvn -q -B package -DskipTests > /tmp/nc-mvn.log 2>&1) || { bad "build"; tail -5 /tmp/nc-mvn.log; exit 1; }
IMG=$FBC/out/root-nc.ext4 SIZE=1200M JRE=$FBC/out/jre-sb APP_JARS=$FBC/netcompat/target/netcompat.jar rootfs/mkroot.sh >/dev/null 2>&1 || { bad image; exit 1; }
LOG=/tmp/nc.log; PIDF=/tmp/nc.pid; rm -f $PIDF
FWD=""; for p in 1 2 3 4 5 6; do FWD="$FWD,hostfwd=tcp:127.0.0.1:1810$p-:808$p"; done
env JAVADEV=1 DISK=$FBC/out/root-nc.ext4 SMP=${SMP:-4} MEM=2G PIDFILE=$PIDF NETDEV=user,id=n0$FWD NET=user taskset -c 2-5 \
  ./run.sh --module-path /formc/mods --add-modules $JK_MODS $JK_JVMFLAGS --enable-native-access=jkern.kernel --illegal-native-access=deny \
  -cp /app/netcompat.jar ${NC_ARGS:-} -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none -Djkern.ip=10.0.2.15 \
  -Djkern.main=NetCompat -Djkern.args=serve -Xshare:auto -m jkern.kernel/jkern.kernel.Kernel > $LOG 2>&1 < /dev/null &
for i in $(seq 1800); do grep -aq "^serving\|panic" $LOG && break; kill -0 $! 2>/dev/null || break; sleep 0.1; done
tr -d '\r' < $LOG | grep -a "^  ok\|^  FAIL\|^FAILURES" | cut -c1-600
grep -aq "^FAILURES: 0" $LOG && ok "all checks inside the guest" || bad "checks inside the guest"
for p in 1 2 3 4 5 6; do
  [ "$(curl -s --max-time 5 http://127.0.0.1:1810$p/)" = ok ] && ok "port 808$p reachable from outside" || bad "port 808$p from outside"
done
[ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; sleep 1
echo "FAILURES: $fails"
