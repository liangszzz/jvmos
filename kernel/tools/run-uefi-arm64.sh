#!/usr/bin/env bash
# Start a disk made by tools/mkdisk-arm64.sh the way a cloud machine does: UEFI firmware, ACPI only, the disk on virtio-scsi and
# the network card on PCI, message signalled interrupts (GICv3 ITS). Changes to the disk are kept only with KEEP=1.
#   NET=user FWD=18080:8080 tools/run-uefi-arm64.sh out/arm64/jvmos-arm64.qcow2
# env: ACCEL (tcg; kvm on an arm64 host) SMP (1) MEM (6G) NET FWD as run-arm64.sh   FW (firmware, package qemu-efi-aarch64)
#      RNG=0: without a random number device   ITS=off: without message signalled interrupts   QEMU_EXTRA
set -euo pipefail
FW=${FW:-/usr/share/AAVMF/AAVMF_CODE.no-secboot.fd}
ACCEL=${ACCEL:-tcg,thread=multi}
case $ACCEL in kvm*) CPU=${CPU:-host} ;; *) CPU=${CPU:-neoverse-n1} ;; esac
nd=user,id=n0
if [ "${NET:-user}" = user ]; then for f in ${FWD:-}; do nd=$nd,hostfwd=tcp:127.0.0.1:${f%%:*}-:${f##*:}; done
else nd=tap,id=n0,ifname=$NET,script=no,downscript=no; fi
rng=(); [ "${RNG:-1}" = 0 ] || rng=(-device virtio-rng-pci)
fmt=raw; case $1 in *.qcow2) fmt=qcow2 ;; *.vmdk) fmt=vmdk ;; esac
snap=on; [ "${KEEP:-0}" = 0 ] || snap=off
exec qemu-system-aarch64 -machine "virt,gic-version=3,its=${ITS:-on}" -accel "$ACCEL" -cpu "$CPU" -smp "${SMP:-1}" -m "${MEM:-6G}" \
  -nodefaults -no-user-config -nographic -serial stdio -no-reboot -bios "$FW" \
  -device virtio-scsi-pci,id=scsi0,disable-legacy=on -drive "id=d0,if=none,file=$1,format=$fmt,snapshot=$snap" -device scsi-hd,drive=d0,bus=scsi0.0,bootindex=0 \
  -netdev "$nd" -device virtio-net-pci,netdev=n0,disable-legacy=on,romfile= ${rng[@]+"${rng[@]}"} ${QEMU_EXTRA:-}
