#!/usr/bin/env bash
# Boot jkern (form B) under QEMU/KVM microvm.
#   ./run.sh [java args...]          e.g. ./run.sh -cp /app Hello
# env: QEMU_EXTRA (more QEMU arguments) MEM (1G) NET (tap name, e.g. jktap0) IP (10.98.0.2) VERBOSE STATS TRACE DISK EXTRA (kernel args)
set -euo pipefail
FBC=${FBC:-/data/formbc}
MEM=${MEM:-1G}
DISK=${DISK:-$FBC/out/root.ext4}
KARGS="jk.ncpu=${SMP:-1} jk.verbose=${VERBOSE:-0} jk.stats=${STATS:-0} jk.trace=${TRACE:-0} ${EXTRA:-}"
net=()
if [ -n "${NET:-}" ]; then
  # NETDEV overrides the tap (e.g. NETDEV="user,hostfwd=tcp::18080-:8080" NET=user IP=10.0.2.15 GW=10.0.2.2)
  net=(-netdev "${NETDEV:-tap,id=n0,ifname=$NET,script=no,downscript=no,vhost=${VHOST:-on}}" -device virtio-net-device,netdev=n0${MAC:+,mac=$MAC})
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
# ROOTBUS=nvme / DATABUS=nvme: the root / data disk is an NVMe controller on PCIe instead of virtio-mmio (the machine then needs
# ACPI and PCIe: QEMU microvm has PCIe only with acpi=on); NVME_LBA=4096 gives the controllers 4 KiB logical blocks.
MACHINE=${MACHINE:-microvm,acpi=off,pit=off,pic=off,rtc=off,isa-serial=on,ioapic2=off}
NVMEOPT=${NVME_LBA:+,logical_block_size=$NVME_LBA,physical_block_size=$NVME_LBA}
if [ "${ROOTBUS:-virtio}" = nvme ] || { [ -n "${DATA:-}" ] && [ "${DATABUS:-virtio}" = nvme ]; } || { [ -n "${VOL:-}" ] && [ "${VOLBUS:-virtio}" = nvme ]; } || { [ -n "${APP:-}" ] && [ "${APPBUS:-virtio}" = nvme ]; }; then
  MACHINE=microvm,acpi=on,pcie=on,pit=off,pic=off,rtc=off,isa-serial=on,ioapic2=off
  KARGS="$KARGS jk.virtio_irq_base=16" # with PCIe QEMU wires the virtio-mmio transports to GSI 16+i, not 5+i; no command line entries list them
fi
ROOTDISK=(-drive id=root,file="$DISK",format=raw,if=none,cache=unsafe$RSNAP)
if [ "${ROOTBUS:-virtio}" = nvme ]; then
  KARGS="$KARGS jk.root=nvme"
  ROOTDISK+=(-device nvme,drive=root,serial=jkroot$NVMEOPT) # declared before the data disk: the kernel takes the first controller
else
  ROOTDISK+=(-device virtio-blk-device,drive=root)
fi
DATADISK=()
# BALLOON=1: free memory inside the guest is returned to the host (virtio-balloon free page reporting)
if [ -n "${BALLOON:-}" ]; then DATADISK+=(-device virtio-balloon-device,free-page-reporting=on); fi
if [ -n "${DATA:-}" ]; then
  if [ "${DATABUS:-virtio}" = nvme ]; then
    DATADISK=(-drive id=data,file="$DATA",format=raw,if=none -device nvme,drive=data,serial=jkdata$NVMEOPT)
  else
    DATADISK=(-drive id=data,file="$DATA",format=raw,if=none -device virtio-blk-device,drive=data)
  fi
fi
# VOL=file: the disk /data is kept on: the disk itself, or a partition of its GPT, starts with JKDATA01
# (printf JKDATA01 | dd of=file conv=notrunc [bs=512 seek=<first sector of the partition>]). VOLBUS=nvme: on NVMe.
if [ -n "${VOL:-}" ]; then
  DATADISK+=(-drive id=vol,file="$VOL",format=raw,if=none)
  if [ "${VOLBUS:-virtio}" = nvme ]; then DATADISK+=(-device nvme,drive=vol,serial=jkvol$NVMEOPT); KARGS="$KARGS jk.data=nvme"
  else DATADISK+=(-device virtio-blk-device,drive=vol); fi
fi
# APP=file: the application disk (mkapp.sh), unpacked into /deploy at boot. APPBUS=nvme: on NVMe.
if [ -n "${APP:-}" ]; then
  DATADISK+=(-drive id=app,file="$APP",format=raw,if=none,snapshot=on)
  if [ "${APPBUS:-virtio}" = nvme ]; then DATADISK+=(-device nvme,drive=app,serial=jkapp$NVMEOPT); KARGS="$KARGS jk.app=nvme"
  else DATADISK+=(-device virtio-blk-device,drive=app); fi
fi
# GRACEFUL=1: Ctrl-C goes to the guest (SIGTERM for the application, shutdown hooks run) instead of killing QEMU
SERIAL=(-serial stdio)
if [ -n "${GRACEFUL:-}" ]; then SERIAL=(-chardev stdio,id=s0,signal=off -serial chardev:s0); fi
# Another Java agent runs before main and may open sockets there: the network has to be up first (jkern.kernel.NetAgent).
case " $* " in *" -javaagent:"*" jkern.kernel/"*) set -- -javaagent:/formc/jkern-net.jar "$@" ;; esac
set +e
qemu-system-x86_64 -machine $MACHINE \
  -enable-kvm -cpu host -smp ${SMP:-1} -m "$MEM" -nodefaults -no-user-config -nographic "${SERIAL[@]}" \
  -kernel "$KERNEL" \
  -append "$KARGS -- $PROG $*" \
  "${ROOTDISK[@]}" \
  "${DATADISK[@]}" \
  "${net[@]}" \
  ${QEMU_EXTRA:-} \
  -device isa-debug-exit,iobase=0xf4,iosize=4 ${PIDFILE:+-pidfile $PIDFILE}
rc=$?
# isa-debug-exit: status = (code << 1) | 1
[ $rc -ge 1 ] && [ $((rc & 1)) = 1 ] && rc=$((rc >> 1))
exit $rc
