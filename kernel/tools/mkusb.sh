#!/usr/bin/env bash
# Make a bootable USB stick image: UEFI -> GRUB -> jvmos with the root file system in memory. It uses no disk of the
# machine it runs on and no network; output goes to the screen (and COM1). Write it to a stick with any "raw image" tool.
#   ./mkusb.sh [java args...]     default: the Stress self test      env: IMG (root image) OUT EXTRA (kernel args)
set -euo pipefail
KROOT=${KROOT:-$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd)}
IMG=${IMG:-$KROOT/out/root-fs.ext4}
OUT=${OUT:-$KROOT/out/jvmos-usb.img}
[ $# -gt 0 ] || set -- -cp /app Stress
W=$(mktemp -d); trap 'rm -rf $W' EXIT
cp --sparse=always "$IMG" $W/root.img
e2fsck -fy $W/root.img > /dev/null 2>&1 || [ $? -lt 4 ]
resize2fs -M $W/root.img > /dev/null 2>&1
cat > $W/grub.cfg <<CFG
serial --unit=0 --speed=115200
terminal_output console
insmod all_video
insmod part_gpt
insmod fat
search --no-floppy --file --set=root /jvmos/root.img
echo "grub: loading jvmos (this takes a while from a slow stick)"
multiboot2 /jvmos/jvmos.elf jv.ncpu=0 jv.verbose=0 ${EXTRA:-} -- /lib64/ld-linux-x86-64.so.2 /jre/bin/java $*
module2 /jvmos/root.img
boot
CFG
grub-mkstandalone -O x86_64-efi -o $W/bootx64.efi "boot/grub/grub.cfg=$W/grub.cfg"
python3 $KROOT/tools/mkgptfat.py "$OUT" /EFI/BOOT/BOOTX64.EFI=$W/bootx64.efi /jvmos/jvmos.elf=$KROOT/platform/jvmos.elf /jvmos/root.img=$W/root.img
echo "$OUT: $(($(stat -c %s "$OUT") >> 20)) MiB"
