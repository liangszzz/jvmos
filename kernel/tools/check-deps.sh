#!/usr/bin/env bash
# What building and testing the kernel needs from the machine. kernel/ci/Dockerfile installs all of it on a clean Ubuntu.
PATH=$PATH:/usr/sbin:/sbin
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../../env.sh"
missing=0
no() { echo "missing: $1"; missing=$((missing + 1)); }
for c in gcc make ld objcopy python3 java javac jar jlink "${MVN:-mvn}" qemu-system-x86_64 mke2fs grub-mkstandalone curl nc bc unzip fsck.vfat sfdisk; do
  command -v "$c" >/dev/null || { [ "$c" = mvn ] && [ -x /data/tools/maven/bin/mvn ]; } || no "$c"
done
for f in /usr/share/OVMF/OVMF_CODE_4M.fd /usr/share/OVMF/OVMF_VARS_4M.fd /usr/share/consolefonts/Lat15-VGA16.psf.gz /usr/lib/grub/x86_64-efi; do
  [ -e "$f" ] || no "$f"
done
v=$(javac -version 2>&1 | grep -oE '[0-9]+' | head -1); [ "${v:-0}" -ge 25 ] || no "JDK 25 or later (found ${v:-none})"
[ -r /dev/kvm ] && [ -w /dev/kvm ] || no "/dev/kvm, readable and writable (the tests boot under KVM)"
[ $missing = 0 ] && echo "all there" || exit 1
