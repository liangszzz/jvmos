#!/usr/bin/env bash
# What garbage collections do to the network: the same echo server, JVM options and virtual NIC on jkern (the stack is Java
# and stops with the collector) and on a small Linux guest (the kernel keeps answering), measured at the NIC.
#   formc/test/gc-test.sh [seconds]      needs out/linux-guest (see README) for the comparison
. /data/formbc/formc/modules.sh; FBC=${FBC:-/data/formbc}; cd $FBC; . /data/jvmos/env.sh; export FBC
SEC=${1:-40}; PORT=18091; PIDF=/tmp/gc.pid; LOG=/tmp/gc.log; CAP=/tmp/gc.pcap; L=$FBC/out/linux-guest; W=$(mktemp -d)
trap '[ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; rm -rf $W; [ -n "${KEEP:-}" ] || rm -f $CAP' EXIT
javac --release 25 -d $W appcompat/gc/GcProbe.java && jar --create --file $FBC/out/gcprobe.jar -C $W . || exit 1
IMG=$FBC/out/root-gc.ext4 SIZE=600M JRE=$FBC/out/jre-sb APP_JARS=$FBC/out/gcprobe.jar rootfs/mkroot.sh >/dev/null 2>&1 || exit 1
NETDEV=user,id=n0,hostfwd=tcp:127.0.0.1:$PORT-:8080
dump="-object filter-dump,id=f0,netdev=n0,file=$CAP,maxlen=96"
run() { # run <jkern|linux> <label> <java options...>
  local os=$1 label=$2; shift 2
  rm -f $PIDF $CAP $LOG
  if [ $os = jkern ]; then
    env QEMU_EXTRA="$dump" JAVADEV=1 DISK=$FBC/out/root-gc.ext4 SMP=2 MEM=$MEM PIDFILE=$PIDF NET=user NETDEV=$NETDEV taskset -c 2-5 \
      ./run.sh --module-path /formc/mods --add-modules $JK_MODS $JK_JVMFLAGS "$@" --enable-native-access=jkern.kernel --illegal-native-access=deny \
      -cp /app/gcprobe.jar -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none -Djkern.ip=10.0.2.15 \
      -Djkern.main=GcProbe -Xshare:auto -m jkern.kernel/jkern.kernel.Kernel > $LOG 2>&1 < /dev/null &
  else
    local a="$JK_LOOPFLAGS $* -cp /app/gcprobe.jar GcProbe"
    taskset -c 2-5 qemu-system-x86_64 -machine microvm,acpi=off,pit=off,pic=off,rtc=off,isa-serial=on -enable-kvm -cpu host -smp 2 -m $MEM \
      -nodefaults -no-user-config -nographic -no-reboot -serial stdio -kernel $L/vmlinux -initrd $L/initrd.gz \
      -append "console=ttyS0 quiet panic=-1 reboot=t tsc=reliable pci=off jargs=$(echo $a | tr ' ' ',')" \
      -drive id=root,file=$FBC/out/root-gc.ext4,format=raw,if=none,readonly=on -device virtio-blk-device,drive=root \
      -netdev $NETDEV -device virtio-net-device,netdev=n0 $dump -pidfile $PIDF > $LOG 2>&1 < /dev/null &
  fi
  local q=$!
  for i in $(seq 600); do grep -aq "PROBE ready\|panic\|fatal signal" $LOG && break; kill -0 $q 2>/dev/null || break; sleep 0.2; done
  grep -aq "PROBE ready" $LOG || { echo "$os $label: did not start"; [ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; kill $q 2>/dev/null; wait $q 2>/dev/null; tail -5 $LOG; return; }
  sleep 3
  local t0=$(date +%s.%N)
  local load=$(taskset -c 6,7 python3 formc/test/gcload.py $PORT $SEC)
  [ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; wait $q 2>/dev/null
  local gc=$(tr -d '\r' < $LOG | grep -a "\] GC(.*Pause.*ms$" | awk '{v=$NF; sub("ms","",v); v+=0; n++; s+=v; if (v>m) m=v} END {printf "GC pauses=%d max=%.0f total=%.0f", n, m, s}')
  printf '%-6s %-12s | %s | %s | %s\n' $os $label "$gc" "$(python3 formc/test/gcpcap.py $CAP $t0 | sed 's/^WIRE //')" "${load#LOAD }"
}
for c in "g1-small -XX:+UseG1GC -Xmx1g -Dgc.live=100 -Dgc.rate=200" \
         "g1-large -XX:+UseG1GC -Xmx1g -Dgc.live=500 -Dgc.rate=200" \
         "parallel -XX:+UseParallelGC -Xmx1g -Dgc.live=500 -Dgc.rate=200" \
         "serial -XX:+UseSerialGC -Xmx1400m -Dgc.live=900 -Dgc.rate=100" \
         "zgc -XX:+UseZGC -Xlog:gc+phases=debug -Xmx1400m -Dgc.live=300 -Dgc.rate=200" \
         "serial-2g -XX:+UseSerialGC -Xmx2600m -Dgc.live=1700 -Dgc.rate=100"; do
  set -- $c; label=$1; shift
  case " ${ONLY:-$label} " in *" $label "*) ;; *) continue ;; esac
  MEM=2G; [ $label = serial-2g ] && MEM=4G
  for os in ${OSES:-jkern linux}; do
    [ $os = linux ] && [ ! -f $L/vmlinux ] && continue
    run $os $label "$@" -Xlog:gc
  done
done
