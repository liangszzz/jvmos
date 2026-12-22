#!/usr/bin/env bash
# Boot jvmos the way a PC would: UEFI firmware (OVMF) on a q35 machine -> GRUB (EFI, on an EFI system partition that QEMU
# makes from a directory) -> multiboot2 jvmos, with the root file system as a boot module held in memory. No disk is used.
#   ./run-uefi.sh [java args...]      env: MEM (2G) SMP (4) IMG (root image) EXTRA (kernel args) PIDFILE
set -euo pipefail
KROOT=${KROOT:-$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd)}
IMG=${IMG:-$KROOT/out/root-fs.ext4}
KERNEL=$KROOT/platform/jvmos.elf
SMP=${SMP:-4}
ESP=${ESP:-$KROOT/out/esp}
# Another Java agent runs before main and may open sockets there: the network has to be up first (jvmos.kernel.NetAgent).
case " $* " in *" -javaagent:"*" jvmos.kernel/"*) set -- -javaagent:/jvmos/jvmos-net.jar "$@" ;; esac
KARGS="jv.ncpu=${NCPU:-0} jv.verbose=${VERBOSE:-0} jv.stats=${STATS:-0} ${EXTRA:-} -- ${PROG:-/lib64/ld-linux-x86-64.so.2 /jre/bin/java} $*"
mkdir -p $ESP/EFI/BOOT
# the image is loaded into memory: shrink a copy to what it holds (the FAT partition QEMU makes holds at most 500 MiB)
SMALL=$ESP.root.img
cp --sparse=always "$IMG" $SMALL
e2fsck -fy $SMALL > /dev/null 2>&1 || [ $? -lt 4 ]
resize2fs -M $SMALL > /dev/null 2>&1
CFG=$(mktemp); trap 'rm -f $CFG' EXIT
cat > $CFG <<CFG
serial --unit=0 --speed=115200
terminal_output serial
echo "grub: loading jvmos"
multiboot2 (memdisk)/boot/jvmos.elf $KARGS
${MODULE-module2 (memdisk)/boot/root.img}
boot
CFG
grub-mkstandalone -O x86_64-efi -o $ESP/EFI/BOOT/BOOTX64.EFI "boot/grub/grub.cfg=$CFG" "boot/jvmos.elf=$KERNEL" "boot/root.img=$SMALL"
cp /usr/share/OVMF/OVMF_VARS_4M.fd $ESP.vars
set +e
qemu-system-x86_64 -machine q35 -enable-kvm -cpu host -smp $SMP -m ${MEM:-2G} -nodefaults -no-user-config -display none -serial stdio \
  -drive if=pflash,format=raw,readonly=on,file=/usr/share/OVMF/OVMF_CODE_4M.fd -drive if=pflash,format=raw,file=$ESP.vars \
  -drive format=raw,file=fat:rw:$ESP ${QEMUX:-} \
  -device isa-debug-exit,iobase=0xf4,iosize=4 ${PIDFILE:+-pidfile $PIDFILE}
rc=$?
[ $rc -ge 1 ] && [ $((rc & 1)) = 1 ] && rc=$((rc >> 1))
exit $rc
