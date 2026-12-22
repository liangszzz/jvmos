#!/usr/bin/env bash
# Memory the guest frees leaves the VM's footprint on the host (virtio-balloon free page reporting); without the device it
# stays. Shrink.java takes 1.2 GiB and gives it back three times and checks its data each time.
. /data/formbc/formc/modules.sh; FBC=${FBC:-/data/formbc}; cd $FBC; . /data/jvmos/env.sh; export FBC
fails=0; ok() { echo "  ok   $1"; }; bad() { echo "  FAIL $1"; fails=$((fails+1)); }
(cd appcompat && /data/tools/maven/bin/mvn -q -B package -DskipTests > /tmp/bl-mvn.log 2>&1) || { bad build; exit 1; }
IMG=$FBC/out/root-ac.ext4 SIZE=1200M JRE=$FBC/out/jre-sb APP_JARS=$FBC/appcompat/target/appcompat.jar rootfs/mkroot.sh >/dev/null 2>&1 || { bad image; exit 1; }
LOG=/tmp/bl.log; PIDF=/tmp/bl.pid
rss() { awk '/VmRSS/ {print int($2/1024)}' /proc/$(cat $PIDF)/status 2>/dev/null; }
run() { # run <BALLOON value>; sets R_<phase>
  : > $LOG; rm -f $PIDF; unset ${!R_*}
  env BALLOON=$1 JAVADEV=1 DISK=$FBC/out/root-ac.ext4 SMP=2 MEM=2G PIDFILE=$PIDF NETDEV=user,id=n0 NET=user \
    ./run.sh --module-path /formc/mods --add-modules $JK_MODS $JK_JVMFLAGS -Xmx1400m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=20 \
    --enable-native-access=jkern.kernel --illegal-native-access=deny -cp /app/appcompat.jar -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider \
    -Djkern.apps=/none -Djkern.ip=10.0.2.15 -Djkern.main=Shrink -Xshare:auto -m jkern.kernel/jkern.kernel.Kernel > $LOG 2>&1 < /dev/null &
  local q=$! seen=
  for i in $(seq 1500); do
    p=$(tr -d '\r' < $LOG | grep -a "^PHASE" | tail -1 | awk '{print $2}')
    if [ -n "$p" ] && [ "$p" != "$seen" ]; then
      sleep 1; printf -v R_$p %s "$(rss)"; seen=$p
    fi
    grep -aq "^FAILURES\|panic\|fatal signal" $LOG && break; kill -0 $q 2>/dev/null || break; sleep 0.2
  done
  grep -aq "^FAILURES: 0" $LOG && ok "data intact over three rounds" || { bad "run failed"; tail -8 $LOG | cut -c1-200; }
  [ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; wait $q 2>/dev/null
}
for b in 1 ""; do
  echo "== ${b:+with}${b:-without} the balloon"; run "$b"
  echo "  host RSS of the VM, MiB: base $R_base; held $R_held1 $R_held2 $R_held3; after dropping $R_dropped1 $R_dropped2 $R_dropped3"
  if [ -n "$b" ]; then
    grep -aq "virtio-balloon: free memory is reported" $LOG && ok "device found" || bad "no balloon device"
    [ -n "$R_dropped3" ] && [ $R_dropped3 -lt $((R_held3 - 700)) ] && ok "the memory came back to the host" || bad "footprint did not shrink"
  fi
done
echo "FAILURES: $fails"
