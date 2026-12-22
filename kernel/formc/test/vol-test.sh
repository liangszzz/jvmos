#!/usr/bin/env bash
# /data on the disks it can be kept on: a whole NVMe disk (512 and 4096 byte blocks) or one partition of a GPT, on NVMe or
# virtio. In the partitioned cases every byte outside the marked partition must come out unchanged.
. /data/formbc/formc/modules.sh; FBC=${FBC:-/data/formbc}; cd $FBC; . /data/jvmos/env.sh; export FBC
fails=0; ok() { echo "  ok   $1"; }; bad() { echo "  FAIL $1"; fails=$((fails+1)); }
(cd appcompat && /data/tools/maven/bin/mvn -q -B package -DskipTests > /tmp/vt-mvn.log 2>&1) || { bad build; exit 1; }
IMG=$FBC/out/root-ac.ext4 SIZE=1200M JRE=$FBC/out/jre-sb APP_JARS=$FBC/appcompat/target/appcompat.jar rootfs/mkroot.sh >/dev/null 2>&1 || { bad image; exit 1; }
VOLF=$FBC/out/jk-vol.img; STORE=$FBC/out/jk-vol-store.img; LOG=/tmp/vt.log; PIDF=/tmp/vt.pid; QPID=
boot() { # boot <mode>
  : > $LOG; rm -f $PIDF
  env JAVADEV=1 DISK=$FBC/out/root-ac.ext4 VOL=$VOLF SMP=2 MEM=2G PIDFILE=$PIDF NETDEV=user,id=n0 NET=user \
    ./run.sh --module-path /formc/mods --add-modules $JK_MODS $JK_JVMFLAGS --enable-native-access=jkern.kernel,ALL-UNNAMED --illegal-native-access=deny \
    -cp /app/appcompat.jar -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none -Djkern.ip=10.0.2.15 \
    -Djkern.main=Persist -Djkern.args=$1 -Xshare:auto -m jkern.kernel/jkern.kernel.Kernel > $LOG 2>&1 < /dev/null &
  QPID=$!
}
wait_for() { for i in $(seq 200); do grep -aq "$1\|panic\|fatal signal" $LOG && return; kill -0 $QPID 2>/dev/null || return; sleep 1; done; }
stop() { [ -f $PIDF ] && kill ${1:-} $(cat $PIDF) 2>/dev/null; wait $QPID 2>/dev/null; }
show() { tr -d '\r' < $LOG | grep -a "/data\|nvme\|^FAILURES\|^  FAIL\|panic\|fatal" | head -8 | cut -c1-200; }
passed() { wait_for "^FAILURES"; grep -aq "^FAILURES: 0" $LOG; }

mkgpt() { # a 192 MiB disk: partition 1 (not ours, random content), partition 2 (/data), partition 3 (not ours)
  rm -f $VOLF; truncate -s 192M $VOLF
  if [ "${1:-512}" = 4096 ]; then # sfdisk on a file knows only 512-byte sectors: write the GPT for 4 KiB blocks here
    python3 - $VOLF <<'PY'
import sys, struct, zlib
f = open(sys.argv[1], "r+b"); n = 192 * 256
ent = bytearray(128 * 128)
for i, (a, z) in enumerate(((256, 8447), (8448, 40959), (40960, n - 40))):
    ent[i * 128:i * 128 + 48] = bytes([i + 1]) * 16 + bytes([i + 9]) * 16 + struct.pack("<QQ", a, z)
h = bytearray(struct.pack("<8sIIIIQQQQ16sQIII", b"EFI PART", 0x10000, 92, 0, 0, 1, n - 1, 6, n - 6, b"g" * 16, 2, 128, 128, zlib.crc32(ent)))
h[16:20] = struct.pack("<I", zlib.crc32(h))
f.seek(4096); f.write(h); f.seek(8192); f.write(ent)
PY
    P1=2048; P2=67584; P3=327680
  else
    printf 'label: gpt\nstart=2048, size=65536\nstart=67584, size=260096\nstart=327680, size=32768\n' | /usr/sbin/sfdisk -q $VOLF || bad "sfdisk"
    P1=2048; P2=67584; P3=327680
  fi
  dd if=/dev/urandom of=$VOLF bs=512 seek=$P1 count=20000 conv=notrunc status=none
  dd if=/dev/urandom of=$VOLF bs=512 seek=$P3 count=20000 conv=notrunc status=none
}
outside() { python3 - $VOLF $1 $2 <<'PY'
import sys, hashlib
f = open(sys.argv[1], "rb"); a, z = int(sys.argv[2]) * 512, int(sys.argv[3]) * 512
h = hashlib.sha256(); h.update(f.read(a)); f.seek(z)
while c := f.read(1 << 20): h.update(c)
print(h.hexdigest())
PY
}
cycle() { # write, kill -9, verify, third boot
  boot write; wait_for "^acked 300"
  grep -aq "^acked 300" $LOG && ok "written and fsynced" || { bad "write phase"; show; }
  stop -9
  boot verify; passed && ok "intact after kill -9" || { bad "verify after kill -9"; show; }; stop
  boot verify2; passed && ok "intact after another restart" || { bad "third boot"; show; }; stop
}

for lbs in 512 4096; do
  echo "== a whole NVMe disk, $lbs-byte blocks"
  rm -f $VOLF; truncate -s 192M $VOLF; printf JKDATA01 | dd of=$VOLF conv=notrunc status=none
  export VOLBUS=nvme; [ $lbs = 4096 ] && export NVME_LBA=4096
  cycle
  grep -aq "a whole NVMe disk" $LOG && ok "claimed as a whole disk" || bad "not claimed"
  unset NVME_LBA
done
for case in "nvme 512" "nvme 4096" "virtio 512"; do
  set -- $case; echo "== a GPT partition on $1, $2-byte blocks"
  export VOLBUS=$1; [ $2 = 4096 ] && export NVME_LBA=4096
  mkgpt $2; printf JKDATA01 | dd of=$VOLF bs=512 seek=67584 conv=notrunc status=none
  before=$(outside 67584 327680)
  cycle
  grep -aq "partition 2 of" $LOG && ok "partition 2 claimed" || { bad "partition not claimed"; show; }
  [ "$before" = "$(outside 67584 327680)" ] && ok "nothing outside the partition changed" || bad "data outside the partition changed"
  unset NVME_LBA
done

echo "== as on a PC: UEFI, root in memory, /data on a partition of an NVMe disk behind a PCIe bridge"
mkgpt 512; printf JKDATA01 | dd of=$VOLF bs=512 seek=67584 conv=notrunc status=none; before=$(outside 67584 327680)
uboot() { # uboot <mode>
  : > $LOG; rm -f $PIDF
  env SMP=2 MEM=3G IMG=$FBC/out/root-ac.ext4 ESP=$FBC/out/esp-vol EXTRA=jk.data=nvme PIDFILE=$PIDF \
    QEMUX="-netdev user,id=n0 -device virtio-net-pci,netdev=n0,disable-legacy=on,romfile= -device pcie-root-port,id=rp1,chassis=1 -drive if=none,id=v,format=raw,file=$VOLF -device nvme,drive=v,serial=jkvol,bus=rp1" \
    ./run-uefi.sh --module-path /formc/mods --add-modules $JK_MODS $JK_JVMFLAGS --enable-native-access=jkern.kernel,ALL-UNNAMED --illegal-native-access=deny \
    -cp /app/appcompat.jar -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none -Djkern.ip=10.0.2.15 \
    -Djkern.main=Persist -Djkern.args=$1 -Xshare:auto -m jkern.kernel/jkern.kernel.Kernel > $LOG 2>&1 < /dev/null &
  QPID=$!
}
uboot write; wait_for "^acked 300"
grep -aq "^acked 300" $LOG && ok "written and fsynced" || { bad "write under UEFI"; show; tail -5 $LOG | cut -c1-200; }
stop -9
uboot verify; passed && ok "intact after power cut" || { bad "verify under UEFI"; show; }; stop
grep -aq "partition 2 of an NVMe disk" $LOG && ok "partition claimed behind a bridge" || { bad "not claimed"; show; }
[ "$before" = "$(outside 67584 327680)" ] && ok "nothing outside the partition changed" || bad "data outside the partition changed"
rm -rf $FBC/out/esp-vol $FBC/out/esp-vol.*

echo "== a partitioned NVMe disk without the mark, next to the Java store on another NVMe disk"
export VOLBUS=nvme; mkgpt 512; before=$(sha256sum < $VOLF)
rm -f $STORE; truncate -s 64M $STORE
DATA=$STORE DATABUS=nvme boot churned; wait_for "^FAILURES\|^  ok\|^  FAIL"; sleep 3
grep -aq "no NVMe disk or partition is marked" $LOG && ok "/data stays in memory" || { bad "claimed an unmarked disk?"; show; }
grep -aq "store:.*NVMe\|store: nvme\|jkern: store" $LOG && ok "Java still gets its store disk" || { bad "no store"; grep -a "store\|nvme" $LOG | head -5; }
stop
[ "$before" = "$(sha256sum < $VOLF)" ] && ok "unmarked disk unchanged" || bad "unmarked disk was written"
rm -f $VOLF $STORE
echo "FAILURES: $fails"
