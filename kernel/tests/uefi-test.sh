#!/usr/bin/env bash
# The UEFI path: OVMF -> GRUB -> jvmos with the root image in memory, on q35. CPUs and PCI configuration space come from
# ACPI. Stress on 1/4/8 CPUs, then the Spring Boot sample over virtio-net on PCI with no disk attached at all.
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
sb_image || exit 1
fails=0; ok() { echo "  ok   $*"; }; bad() { echo "  FAIL $*"; fails=$((fails+1)); }
clean() { tr -d '\r' | sed 's/\x1b\[[0-9;=?]*[a-zA-Z]//g'; }
for n in 1 4 8 16; do
  out=$(SMP=$n timeout 200 taskset -c 0-15 tools/run-uefi.sh -cp /app Stress 2>&1 | clean)
  grep -q "^PASS" <<<"$out" && grep -q "acpi: $n cpu" <<<"$out" && grep -q "$n cpu(s) online" <<<"$out" \
    && ok "Stress on $n cpu(s), count from ACPI" || bad "$n cpus: $(tail -3 <<<"$out")"
done
PIDF=/tmp/uefi.pid; LOG=/tmp/uefi.log; rm -f $PIDF
env SMP=2 MEM=2G IMG=$KROOT/out/root-sb.ext4 ESP=$KROOT/out/esp-sb PIDFILE=$PIDF \
  QEMUX="-netdev user,id=n0,hostfwd=tcp:127.0.0.1:18090-:8080 -device pcie-root-port,id=rp1,chassis=1
         -device virtio-net-pci,netdev=n0,disable-legacy=on,romfile=,bus=rp1" \
  taskset -c 2-5 tools/run-uefi.sh --module-path /jvmos/mods --add-modules $JV_MODS $JV_JVMFLAGS --enable-native-access=jvmos.kernel \
  --illegal-native-access=deny -cp /app/sbmin.jar -Djava.nio.channels.spi.SelectorProvider=jvmos.kernel.NioProvider -Djvmos.apps=/none \
  -Djvmos.ip=10.0.2.15 -Djvmos.main=org.springframework.boot.loader.launch.JarLauncher -Xshare:auto \
  -m jvmos.kernel/jvmos.kernel.Kernel > $LOG 2>&1 < /dev/null &
for i in $(seq 900); do curl -sf --max-time 1 http://127.0.0.1:18090/hello >/dev/null && break; sleep 0.1; done
grep -a -o "virtio-net pci [^,]*" $LOG | head -1
python3 $KROOT/tests/spring-test.py && ok "Spring Boot suite under UEFI" || { bad "Spring suite"; clean < $LOG | tail -15; }
[ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; sleep 1
# behind bridges, as on a PC: the NVMe disk the root file system is on (no boot module), and a second one for the store
cp --sparse=always $KROOT/out/root-fs.ext4 $KROOT/out/uefi-root.img
rm -f $KROOT/out/uefi-data.img; truncate -s 128M $KROOT/out/uefi-data.img
NV="-device pcie-root-port,id=rp2,chassis=2 -device pcie-root-port,id=rp3,chassis=3
  -drive if=none,id=r,format=raw,file=$KROOT/out/uefi-root.img -device nvme,drive=r,serial=root,bus=rp2"
out=$(MODULE= SMP=4 QEMUX="$NV" timeout 200 taskset -c 2-5 tools/run-uefi.sh -cp /app Stress 2>&1 | clean)
grep -q "jvmos: nvme 0[1-9]:00.0" <<<"$out" && grep -q "^PASS" <<<"$out" && ok "root file system on NVMe behind a bridge: $(grep -o 'jvmos: nvme .*' <<<"$out" | cut -c1-60)" \
  || bad "nvme root: $(grep -E 'nvme|panic|PASS' <<<"$out" | head -3)"
rm -f $PIDF
cp --sparse=always $KROOT/out/root-sb.ext4 $KROOT/out/uefi-sb.img
MODULE= SMP=2 MEM=2G PIDFILE=$PIDF QEMUX="-device pcie-root-port,id=rp1,chassis=1 -netdev user,id=n0,hostfwd=tcp:127.0.0.1:18090-:8080
  -device virtio-net-pci,netdev=n0,disable-legacy=on,romfile=,bus=rp1 -device pcie-root-port,id=rp2,chassis=2 -device pcie-root-port,id=rp3,chassis=3
  -drive if=none,id=r,format=raw,file=$KROOT/out/uefi-sb.img -device nvme,drive=r,serial=root,bus=rp2
  -drive if=none,id=d,format=raw,file=$KROOT/out/uefi-data.img -device nvme,drive=d,serial=data,bus=rp3" \
  taskset -c 2-5 tools/run-uefi.sh --module-path /jvmos/mods --add-modules $JV_MODS $JV_JVMFLAGS --enable-native-access=jvmos.kernel \
  --illegal-native-access=deny -cp /app/sbmin.jar -Djava.nio.channels.spi.SelectorProvider=jvmos.kernel.NioProvider -Djvmos.apps=/none \
  -Djvmos.ip=10.0.2.15 -Djvmos.store.dev=nvme -Djvmos.main=org.springframework.boot.loader.launch.JarLauncher -Xshare:auto \
  -m jvmos.kernel/jvmos.kernel.Kernel > $LOG 2>&1 < /dev/null &
for i in $(seq 900); do curl -sf --max-time 1 http://127.0.0.1:18090/hello >/dev/null && break; sleep 0.1; done
curl -s --max-time 5 -X PUT -H "Content-Type: application/octet-stream" --data-binary behind-bridges http://127.0.0.1:18090/kv/a >/dev/null
[ "$(curl -s --max-time 5 http://127.0.0.1:18090/kv/a)" = behind-bridges ] && ok "network, root and data NVMe each behind a bridge: the store works" \
  || { bad "store behind bridges"; clean < $LOG | grep -aE "store|nvme|virtio|panic|Exception" | head -8; }
[ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; sleep 1
rm -f $KROOT/out/uefi-root.img $KROOT/out/uefi-sb.img $KROOT/out/uefi-data.img
echo "FAILURES: $fails"
