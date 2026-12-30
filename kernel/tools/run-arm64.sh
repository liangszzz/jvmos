#!/usr/bin/env bash
# Boot the arm64 version under QEMU ("virt" machine). On an ARM Linux host with KVM: ACCEL=kvm; elsewhere it is emulated.
#   tools/run-arm64.sh -cp /app Hello
# env: MEM (1G) SMP (1) DISK EXTRA (kernel arguments) STATS VERBOSE TRACE QEMU_EXTRA CPU (neoverse-n1: what Oracle's A1 machines have)
#      NET=user FWD="18080:8080" (host:guest ports; user-mode network, guest 10.0.2.15) or NET=<tap name>
#      APP=file: application disk (tools/mkapp.sh)   VOL=file: disk that keeps /data (its first bytes are JVDATA01)
set -euo pipefail
KROOT=${KROOT:-$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd)}
ACCEL=${ACCEL:-tcg,thread=${TCG_THREAD:-multi}}
KARGS="jv.ncpu=${SMP:-1} jv.verbose=${VERBOSE:-0} jv.stats=${STATS:-0} jv.trace=${TRACE:-0} ${EXTRA:-}"
SEMI=()
case $ACCEL in kvm*) CPU=${CPU:-host} ;; *) CPU=${CPU:-neoverse-n1}; SEMI=(-semihosting-config enable=on,target=native); KARGS="jv.semihosting=1 $KARGS" ;; esac
net=()
if [ -n "${NET:-}" ]; then
  if [ "$NET" = user ]; then
    nd=user,id=n0; for f in ${FWD:-}; do nd=$nd,hostfwd=tcp:127.0.0.1:${f%%:*}-:${f##*:}; done
  else nd=tap,id=n0,ifname=$NET,script=no,downscript=no; fi
  net=(-netdev "$nd" -device virtio-net-device,netdev=n0)
  KARGS="$KARGS jv.javadev=net"
fi
disks=()
[ -z "${APP:-}" ] || disks+=(-drive "id=app,file=$APP,format=raw,if=none,snapshot=on" -device virtio-blk-device,drive=app)
[ -z "${VOL:-}" ] || disks+=(-drive "id=vol,file=$VOL,format=raw,if=none" -device virtio-blk-device,drive=vol)
exec qemu-system-aarch64 -machine virt,gic-version=3 -accel "$ACCEL" -cpu "$CPU" -smp "${SMP:-1}" -m "${MEM:-1G}" \
  -nodefaults -no-user-config -nographic -serial stdio ${SEMI[@]+"${SEMI[@]}"} \
  -kernel "${KERNEL:-$KROOT/platform/jvmos-arm64.img}" \
  -append "$KARGS -- ${PROG:-/lib/ld-linux-aarch64.so.1 /jre/bin/java} $*" \
  -drive id=root,file="${DISK:-$KROOT/out/arm64/root.ext4}",format=raw,if=none,snapshot=on -device virtio-blk-device,drive=root \
  ${disks[@]+"${disks[@]}"} ${net[@]+"${net[@]}"} ${QEMU_EXTRA:-}
