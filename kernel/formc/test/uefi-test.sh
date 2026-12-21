#!/usr/bin/env bash
# The UEFI path: OVMF -> GRUB -> jkern with the root image in memory, on q35. CPUs and PCI configuration space come from
# ACPI. Stress on 1/4/8 CPUs, then the Spring Boot sample over virtio-net on PCI with no disk attached at all.
. /data/formbc/formc/modules.sh; FBC=${FBC:-/data/formbc}; cd $FBC; . /data/jvmos/env.sh; export FBC
fails=0; ok() { echo "  ok   $*"; }; bad() { echo "  FAIL $*"; fails=$((fails+1)); }
clean() { tr -d '\r' | sed 's/\x1b\[[0-9;=?]*[a-zA-Z]//g'; }
for n in 1 4 8; do
  out=$(SMP=$n timeout 200 taskset -c 2-9 ./run-uefi.sh -cp /app Stress 2>&1 | clean)
  grep -q "^PASS" <<<"$out" && grep -q "acpi: $n cpu" <<<"$out" && grep -q "$n cpu(s) online" <<<"$out" \
    && ok "Stress on $n cpu(s), count from ACPI" || bad "$n cpus: $(tail -3 <<<"$out")"
done
PIDF=/tmp/uefi.pid; LOG=/tmp/uefi.log; rm -f $PIDF
env SMP=2 MEM=2G IMG=$FBC/out/root-sb.ext4 ESP=$FBC/out/esp-sb PIDFILE=$PIDF \
  QEMUX="-netdev user,id=n0,hostfwd=tcp:127.0.0.1:18090-:8080 -device virtio-net-pci,netdev=n0,disable-legacy=on,romfile=" \
  taskset -c 2-5 ./run-uefi.sh --module-path /formc/mods --add-modules $JK_MODS $JK_JVMFLAGS --enable-native-access=jkern.kernel \
  --illegal-native-access=deny -cp /app/sbmin.jar -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none \
  -Djkern.ip=10.0.2.15 -Djkern.main=org.springframework.boot.loader.launch.JarLauncher -Xshare:auto \
  -m jkern.kernel/jkern.kernel.Kernel > $LOG 2>&1 < /dev/null &
for i in $(seq 900); do curl -sf --max-time 1 http://127.0.0.1:18090/hello >/dev/null && break; sleep 0.1; done
grep -a -o "virtio-net pci [^,]*" $LOG | head -1
python3 $FBC/formc/test/spring-test.py && ok "Spring Boot suite under UEFI" || { bad "Spring suite"; clean < $LOG | tail -15; }
[ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; sleep 1
echo "FAILURES: $fails"
