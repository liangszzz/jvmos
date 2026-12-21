#!/usr/bin/env bash
# The UEFI path: OVMF -> GRUB -> jkern with the root image in memory, on q35. CPUs and PCI configuration space come from
# ACPI. Stress on 1/4/8 CPUs, then the Spring Boot sample over virtio-net on PCI with no disk attached at all.
. /data/formbc/formc/modules.sh; FBC=${FBC:-/data/formbc}; cd $FBC; . /data/jvmos/env.sh; export FBC
fails=0; ok() { echo "  ok   $*"; }; bad() { echo "  FAIL $*"; fails=$((fails+1)); }
clean() { tr -d '\r' | sed 's/\x1b\[[0-9;=?]*[a-zA-Z]//g'; }
for n in 1 4 8 16; do
  out=$(SMP=$n timeout 200 taskset -c 0-15 ./run-uefi.sh -cp /app Stress 2>&1 | clean)
  grep -q "^PASS" <<<"$out" && grep -q "acpi: $n cpu" <<<"$out" && grep -q "$n cpu(s) online" <<<"$out" \
    && ok "Stress on $n cpu(s), count from ACPI" || bad "$n cpus: $(tail -3 <<<"$out")"
done
PIDF=/tmp/uefi.pid; LOG=/tmp/uefi.log; rm -f $PIDF
env SMP=2 MEM=2G IMG=$FBC/out/root-sb.ext4 ESP=$FBC/out/esp-sb PIDFILE=$PIDF \
  QEMUX="-netdev user,id=n0,hostfwd=tcp:127.0.0.1:18090-:8080 -device pcie-root-port,id=rp1,chassis=1
         -device virtio-net-pci,netdev=n0,disable-legacy=on,romfile=,bus=rp1" \
  taskset -c 2-5 ./run-uefi.sh --module-path /formc/mods --add-modules $JK_MODS $JK_JVMFLAGS --enable-native-access=jkern.kernel \
  --illegal-native-access=deny -cp /app/sbmin.jar -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none \
  -Djkern.ip=10.0.2.15 -Djkern.main=org.springframework.boot.loader.launch.JarLauncher -Xshare:auto \
  -m jkern.kernel/jkern.kernel.Kernel > $LOG 2>&1 < /dev/null &
for i in $(seq 900); do curl -sf --max-time 1 http://127.0.0.1:18090/hello >/dev/null && break; sleep 0.1; done
grep -a -o "virtio-net pci [^,]*" $LOG | head -1
python3 $FBC/formc/test/spring-test.py && ok "Spring Boot suite under UEFI" || { bad "Spring suite"; clean < $LOG | tail -15; }
[ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; sleep 1
# behind bridges, as on a PC: the NVMe disk the root file system is on (no boot module), and a second one for the store
cp --sparse=always $FBC/out/root-fs.ext4 $FBC/out/uefi-root.img
rm -f $FBC/out/uefi-data.img; truncate -s 128M $FBC/out/uefi-data.img
NV="-device pcie-root-port,id=rp2,chassis=2 -device pcie-root-port,id=rp3,chassis=3
  -drive if=none,id=r,format=raw,file=$FBC/out/uefi-root.img -device nvme,drive=r,serial=root,bus=rp2"
out=$(MODULE= SMP=4 QEMUX="$NV" timeout 200 taskset -c 2-5 ./run-uefi.sh -cp /app Stress 2>&1 | clean)
grep -q "jkern: nvme 0[1-9]:00.0" <<<"$out" && grep -q "^PASS" <<<"$out" && ok "root file system on NVMe behind a bridge: $(grep -o 'jkern: nvme .*' <<<"$out" | cut -c1-60)" \
  || bad "nvme root: $(grep -E 'nvme|panic|PASS' <<<"$out" | head -3)"
rm -f $PIDF
cp --sparse=always $FBC/out/root-sb.ext4 $FBC/out/uefi-sb.img
MODULE= SMP=2 MEM=2G PIDFILE=$PIDF QEMUX="-device pcie-root-port,id=rp1,chassis=1 -netdev user,id=n0,hostfwd=tcp:127.0.0.1:18090-:8080
  -device virtio-net-pci,netdev=n0,disable-legacy=on,romfile=,bus=rp1 -device pcie-root-port,id=rp2,chassis=2 -device pcie-root-port,id=rp3,chassis=3
  -drive if=none,id=r,format=raw,file=$FBC/out/uefi-sb.img -device nvme,drive=r,serial=root,bus=rp2
  -drive if=none,id=d,format=raw,file=$FBC/out/uefi-data.img -device nvme,drive=d,serial=data,bus=rp3" \
  taskset -c 2-5 ./run-uefi.sh --module-path /formc/mods --add-modules $JK_MODS $JK_JVMFLAGS --enable-native-access=jkern.kernel \
  --illegal-native-access=deny -cp /app/sbmin.jar -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none \
  -Djkern.ip=10.0.2.15 -Djkern.store.dev=nvme -Djkern.main=org.springframework.boot.loader.launch.JarLauncher -Xshare:auto \
  -m jkern.kernel/jkern.kernel.Kernel > $LOG 2>&1 < /dev/null &
for i in $(seq 900); do curl -sf --max-time 1 http://127.0.0.1:18090/hello >/dev/null && break; sleep 0.1; done
curl -s --max-time 5 -X PUT -H "Content-Type: application/octet-stream" --data-binary behind-bridges http://127.0.0.1:18090/kv/a >/dev/null
[ "$(curl -s --max-time 5 http://127.0.0.1:18090/kv/a)" = behind-bridges ] && ok "network, root and data NVMe each behind a bridge: the store works" \
  || { bad "store behind bridges"; clean < $LOG | grep -aE "store|nvme|virtio|panic|Exception" | head -8; }
[ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; sleep 1
rm -f $FBC/out/uefi-root.img $FBC/out/uefi-sb.img $FBC/out/uefi-data.img
echo "FAILURES: $fails"
