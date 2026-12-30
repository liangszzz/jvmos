#!/usr/bin/env bash
# Everything a jvmos machine in a container needs, in one directory (default out/container; JVMOS_HOME=/opt/jvmos in the
# images): the kernel, a root image with the JRE, QEMU with its libraries. Without the launcher, which is built with Go:
#   (cd launcher && CGO_ENABLED=0 go build -o ../../out/container/launcher .)
# The programs in it run in any image: QEMU brings its own C library. container/Dockerfile calls this.
#   container/bundle.sh [DIR]
set -euo pipefail
KROOT=$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd); export KROOT; cd "$KROOT"
. ../env.sh; . java/modules.sh
OUT=${1:-$KROOT/out/container}; rm -rf "$OUT"; mkdir -p "$OUT/qemu/lib" "$OUT/qemu/share"
make -C platform -j"$(nproc)" >/dev/null
java/build.sh >/dev/null
MODULES=$JV_JRE_MODULES JRE=$KROOT/out/jre-sb APPS= IMG=$OUT/root.ext4 SIZE=min tools/mkroot.sh >/dev/null
cp platform/jvmos.elf "$OUT/"
echo "$JV_MODS" > "$OUT/java-modules"
echo "$JV_JVMFLAGS" | sed 's/ *-XX:ErrorFile=[^ ]*//' > "$OUT/java-flags"
"$KROOT/out/jre-sb/bin/java" -version 2> "$OUT/java-version"
Q=$(command -v qemu-system-x86_64)
cp -L "$Q" "$OUT/qemu/"
cp -L /lib64/ld-linux-x86-64.so.2 "$OUT/qemu/ld.so"
ldd "$Q" | grep -oE '/[^ ]+\.so[^ ]*' | grep -v ld-linux | while read -r l; do cp -L "$l" "$OUT/qemu/lib/"; done
gcc -O2 -shared -fPIC -o "$OUT/qemu/lib/backlog.so" container/backlog.c
for f in qboot.rom bios-microvm.bin pvh.bin linuxboot_dma.bin; do # what QEMU loads for a microvm with -kernel
  for d in /usr/share/qemu /usr/share/seabios /usr/share/qemu/optionrom; do [ ! -f $d/$f ] || cp -L $d/$f "$OUT/qemu/share/"; done
  [ -f "$OUT/qemu/share/$f" ] || { echo "no $f" >&2; exit 1; }
done
# software emulation (JVMOS_ACCEL=tcg) is a module of its own
for d in /usr/lib/x86_64-linux-gnu/qemu; do [ ! -f $d/accel-tcg-x86_64.so ] || { mkdir -p "$OUT/qemu/modules"; cp -L $d/accel-tcg-*.so "$OUT/qemu/modules/"; }; done
qemu-system-x86_64 --version | head -1 > "$OUT/qemu/version"
du -sh "$OUT"
