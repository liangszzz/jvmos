#!/usr/bin/env bash
# Boot the jvmos image in KVM.  Host 127.0.0.1:$PORT -> guest 8080.  Quit console: Ctrl-a x
#   MACHINE=microvm (default): PVH-booted vmlinux-tiny, virtio-mmio, erofs system disk, no firmware
#   MACHINE=q35              : step-1 layout, SeaBIOS + bzImage-full + everything in initramfs
# Env: MEM (512M), CPUS (2), PORT (18080), MPORT (19100: jvmos-agent control), KARGS (extra kernel args),
#      PR_ORDER (guest page reporting order, default 3 = 32 KiB; kernel default 9 = 2 MiB, see E3)
#      REPORT (on|off: virtio-balloon free page reporting), JOPTS (JVM options, comma separated)
set -euo pipefail
OUT=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")" && pwd)/out
MACHINE=${MACHINE:-microvm}
common=(-accel kvm -cpu host -smp "${CPUS:-2}" -m "${MEM:-512M}"
        -nodefaults -no-user-config -nographic -no-reboot -serial mon:stdio)
# V6: TAP=ifname puts eth0 on a host TAP device (with vhost-net) instead of user-mode networking; the guest keeps
# its static 10.0.2.15/24, so give the host side of the TAP 10.0.2.2/24.
if [ -n "${TAP:-}" ]; then netdev=(-netdev tap,id=n0,ifname=$TAP,script=no,downscript=no,vhost=on)
else netdev=(-netdev user,id=n0,hostfwd=tcp:127.0.0.1:${PORT:-18080}-:8080,hostfwd=tcp:127.0.0.1:${MPORT:-19100}-:9100); fi
if [ "$MACHINE" = microvm ]; then
  exec qemu-system-x86_64 "${common[@]}" \
    -machine microvm,acpi=off,pit=off,pic=off,rtc=off,isa-serial=on \
    -kernel "$OUT/vmlinux-tiny" -initrd "$OUT/initrd.lz4" \
    -append "console=ttyS0 quiet panic=-1 reboot=t tsc=reliable pci=off page_reporting.page_reporting_order=${PR_ORDER:-3} ${JOPTS:+jvmos.jopts=$JOPTS} ${KARGS:-}" \
    -drive id=sys,file="${SYSIMG:-$OUT/system.erofs}",format=raw,if=none,readonly=on \
    -device virtio-blk-device,drive=sys \
    "${netdev[@]}" \
    -device virtio-net-device,netdev=n0 \
    -device virtio-rng-device \
    -device virtio-balloon-device,free-page-reporting=${REPORT:-on} \
    "$@"
elif [ "$MACHINE" = ubuntu ] || [ "$MACHINE" = ubuntu-tuned ]; then
  # V0 baseline: stock Ubuntu 24.04 cloud image (SeaBIOS + GRUB + distro kernel + systemd), same JRE/app/
  # agent installed as a systemd unit (bench/v0-provision.sh). JVM options and page reporting order
  # arrive on a 4 KiB raw "param disk" (the stock cloud kernel has no qemu_fw_cfg module).
  # -snapshot: every boot starts from the same disk state.
  # ubuntu-tuned: same distro + kernel, ~50 non-essential units masked, direct kernel boot (no SeaBIOS/GRUB).
  boot=() bidx=",bootindex=0"
  if [ "$MACHINE" = ubuntu-tuned ]; then
    V0IMG=${V0IMG:-/data/v0/ubuntu-tuned.qcow2} bidx=""
    boot=(-kernel /data/v0/vmlinuz -initrd /data/v0/initrd.img
          -append "root=LABEL=cloudimg-rootfs ro console=ttyS0 quiet panic=-1 page_reporting.page_reporting_order=${PR_ORDER:-3} ${KARGS:-}")
  fi
  PARAM=$(mktemp /tmp/jvmos-param.XXXXXX)
  printf '%s\n%s\n' "${JOPTS:--XX:+UseSerialGC,-Xmx128m}" "${PR_ORDER:-3}" > "$PARAM"; truncate -s 4096 "$PARAM"
  exec qemu-system-x86_64 "${common[@]}" -machine q35 -snapshot "${boot[@]}" \
    -drive id=root,file="${V0IMG:-/data/v0/ubuntu.qcow2}",format=qcow2,if=none \
    -device virtio-blk-pci,drive=root$bidx \
    -drive id=param,file="$PARAM",format=raw,if=none,readonly=on \
    -device virtio-blk-pci,drive=param,serial=jvmosparam \
    -netdev user,id=n0,hostfwd=tcp:127.0.0.1:${PORT:-18080}-:8080,hostfwd=tcp:127.0.0.1:${MPORT:-19100}-:9100 \
    -device virtio-net-pci,netdev=n0 \
    -device virtio-rng-pci \
    -device virtio-balloon-pci,free-page-reporting=${REPORT:-on} \
    "$@"
else
  exec qemu-system-x86_64 "${common[@]}" -machine q35 \
    -kernel "$OUT/bzImage-full" -initrd "$OUT/jvmos.cpio.gz" \
    -append "console=ttyS0 quiet panic=-1 ${JOPTS:+jvmos.jopts=$JOPTS} ${KARGS:-}" \
    -netdev user,id=n0,hostfwd=tcp:127.0.0.1:${PORT:-18080}-:8080,hostfwd=tcp:127.0.0.1:${MPORT:-19100}-:9100 \
    -device virtio-net-pci,netdev=n0 \
    -device virtio-rng-pci \
    -device virtio-balloon-pci,free-page-reporting=${REPORT:-on} \
    "$@"
fi
