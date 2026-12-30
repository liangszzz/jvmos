#!/usr/bin/env bash
# One disk that a UEFI arm64 machine starts from, for example an imported image of a cloud machine: the kernel as an EFI
# program with its command line, the root file system, optionally the application and a partition that keeps /data.
#   APP=app.img DATA=1G tools/mkdisk-arm64.sh [java arguments]     (app.img: tools/mkapp.sh)
# env: OUT (out/arm64/jvmos-arm64.qcow2; *.img: raw) DISK (root.ext4) IP (dhcp) CPUS (0: all) EXTRA (kernel arguments)
#      JAVA_OPTS ADD_MODULES (jdk.httpserver) KERNEL (platform/jvmos-arm64.img)
# Needs python3 and qemu-img. Without arguments: the network stack, then the application of APP or else HttpHello on port 8080.
set -euo pipefail
HERE=$(cd "$(dirname "$(readlink -f "$0")")" && pwd)
KROOT=${KROOT:-$(cd "$HERE/.." && pwd)}
OUT=${OUT:-$KROOT/out/arm64/jvmos-arm64.qcow2}
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
K="jv.ncpu=${CPUS:-0} jv.verbose=0 ${EXTRA:-}"
parts=("+jvroot=${DISK:-$KROOT/out/arm64/root.ext4}")
if [ $# = 0 ]; then
  set -- --module-path /jvmos/mods --add-modules "${ADD_MODULES:-jdk.httpserver}" --enable-native-access=jvmos.kernel --illegal-native-access=deny \
    -Djava.nio.channels.spi.SelectorProvider=jvmos.kernel.NioProvider -Djvmos.apps=/none "-Djvmos.ip=${IP:-dhcp}" ${JAVA_OPTS:-}
  [ -n "${APP:-}" ] || set -- "$@" -cp /app -Djvmos.main=HttpHello # the application disk says itself how to start it
  set -- "$@" -m jvmos.kernel/jvmos.kernel.Kernel
fi
if [ -n "${APP:-}" ]; then parts+=("+app=$APP"); fi
if [ -n "${DATA:-}" ]; then printf JVDATA01 > "$W/data"; truncate -s "$DATA" "$W/data"; parts+=("+data=$W/data"); fi
printf '%s-- /lib/ld-linux-aarch64.so.1 /jre/bin/java %s\n' "$K " "$*" > "$W/cmdline.txt"
[ "$(stat -c %s "$W/cmdline.txt")" -lt 4000 ] || { echo "mkdisk: the command line is too long" >&2; exit 1; }
rm -f "$OUT"
raw=$W/disk.img; case $OUT in *.img) raw=$OUT ;; esac
python3 -I "$HERE/mkgptfat.py" "$raw" "/EFI/BOOT/BOOTAA64.EFI=${KERNEL:-$KROOT/platform/jvmos-arm64.img}" "/jvmos/cmdline.txt=$W/cmdline.txt" "${parts[@]}"
case $OUT in *.img) ;; *.vmdk) qemu-img convert -O vmdk -o subformat=streamOptimized "$raw" "$OUT" ;; *) qemu-img convert -c -O qcow2 "$raw" "$OUT" ;; esac
cat "$W/cmdline.txt"; ls -lh "$OUT"
