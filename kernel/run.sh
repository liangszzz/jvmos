#!/usr/bin/env bash
# Boot jkern (form B) under QEMU/KVM microvm.
#   ./run.sh [java args...]          e.g. ./run.sh -cp /app Hello
# env: MEM (1G) NET (tap name, e.g. jktap0) IP (10.98.0.2) VERBOSE STATS TRACE DISK EXTRA (kernel args)
set -euo pipefail
FBC=${FBC:-/data/formbc}
MEM=${MEM:-1G}
DISK=${DISK:-$FBC/out/root.ext4}
KARGS="jk.ncpu=${SMP:-1} jk.verbose=${VERBOSE:-0} jk.stats=${STATS:-0} jk.trace=${TRACE:-0} ${EXTRA:-}"
net=()
if [ -n "${NET:-}" ]; then
  # NETDEV overrides the tap (e.g. NETDEV="user,hostfwd=tcp::18080-:8080" NET=user IP=10.0.2.15 GW=10.0.2.2)
  net=(-netdev "${NETDEV:-tap,id=n0,ifname=$NET,script=no,downscript=no,vhost=${VHOST:-on}}" -device virtio-net-device,netdev=n0)
  KARGS="$KARGS jk.ip=${IP:-10.98.0.2}"
fi
[ -n "${JAVADEV:-}" ] && KARGS="${KARGS/jk.ip=*/} jk.javadev=net"
# form C runs without LKL (native ext4 + tmpfs); NOLKL=0 boots LKL as well
KERNEL=$FBC/kernel/jkern.elf
if [ -n "${JAVADEV:-}" ] && [ "${NOLKL:-1}" = 1 ]; then KARGS="$KARGS jk.nolkl=1"; [ -f $FBC/kernel/jkern-c.elf ] && KERNEL=$FBC/kernel/jkern-c.elf; fi
PROG=${PROG:-/lib64/ld-linux-x86-64.so.2 /jre/bin/java}
RSNAP=,snapshot=on
[ "${PERSIST:-0}" = 1 ] && RSNAP=
# DATA=file: a second virtio-blk disk, persistent (never snapshotted); form C hands it to Java
DATADISK=()
[ -n "${DATA:-}" ] && DATADISK=(-drive id=data,file="$DATA",format=raw,if=none -device virtio-blk-device,drive=data)
set +e
qemu-system-x86_64 -machine microvm,acpi=off,pit=off,pic=off,rtc=off,isa-serial=on,ioapic2=off \
  -enable-kvm -cpu host -smp ${SMP:-1} -m "$MEM" -nodefaults -no-user-config -nographic -serial stdio \
  -kernel "$KERNEL" \
  -append "$KARGS -- $PROG $*" \
  -drive id=root,file="$DISK",format=raw,if=none,cache=unsafe$RSNAP -device virtio-blk-device,drive=root \
  "${DATADISK[@]}" \
  "${net[@]}" \
  -device isa-debug-exit,iobase=0xf4,iosize=4 ${PIDFILE:+-pidfile $PIDFILE}
rc=$?
# isa-debug-exit: status = (code << 1) | 1
[ $rc -ge 1 ] && [ $((rc & 1)) = 1 ] && rc=$((rc >> 1))
exit $rc
