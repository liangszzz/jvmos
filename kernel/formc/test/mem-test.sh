#!/usr/bin/env bash
# Physical memory above 4 GiB: boot with 12 GiB, directly (PVH) and through UEFI, fill 8 GiB of Java heap and read it back.
FBC=${FBC:-/data/formbc}; cd $FBC; . /data/jvmos/env.sh; export FBC
fails=0; ok() { echo "  ok   $*"; }; bad() { echo "  FAIL $*"; fails=$((fails+1)); }
clean() { tr -d '\r' | sed 's/\x1b\[[0-9;=?]*[a-zA-Z]//g'; }
IMG=$FBC/out/root-mem.ext4 rootfs/mkroot.sh > /dev/null 2>&1 || { bad "image"; exit 1; }
check() { # check <name> <output>
  local free=$(grep -o "layer, [0-9]* MiB free" <<<"$2" | grep -o "[0-9]*")
  [ "${free:-0}" -gt 11000 ] && ok "$1: $free MiB of 12 GiB usable" || bad "$1: ${free:-no} MiB free"
  grep -q "^PASS" <<<"$2" && ok "$1: $(grep -o "MemFill [0-9]* MiB,.*" <<<"$2")" || bad "$1: $(grep -E 'MemFill|panic|Error|exception' <<<"$2" | head -4)"
}
check direct "$(NOLKL=1 MEM=12G SMP=4 DISK=out/root-mem.ext4 timeout 250 taskset -c 2-5 ./run.sh -Xmx9g -cp /app MemFill 8192 2>&1 | clean)"
check uefi "$(IMG=$FBC/out/root-mem.ext4 ESP=$FBC/out/esp-mem MEM=12G SMP=4 timeout 250 taskset -c 2-5 ./run-uefi.sh -Xmx9g -cp /app MemFill 8192 2>&1 | clean)"
rm -rf out/root-mem.ext4 out/esp-mem out/esp-mem.root.img out/esp-mem.vars
echo "FAILURES: $fails"
