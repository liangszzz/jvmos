#!/usr/bin/env bash
# V0 point C: generic tuning of the provisioned Ubuntu image (after bench/v0-provision.sh).
# Masks non-essential units, starts the app after network.target, and extracts the distro kernel +
# initramfs for direct kernel boot (MACHINE=ubuntu-tuned run.sh). Needs sudo (qemu-nbd).
set -euo pipefail
V0=${V0:-/data/v0} R=/mnt/v0
cd "$V0"; cp --reflink=auto ubuntu.qcow2 ubuntu-tuned.qcow2
sudo qemu-nbd -c /dev/nbd0 ubuntu-tuned.qcow2; sleep 1
trap 'sudo umount $R/boot $R 2>/dev/null; sudo qemu-nbd -d /dev/nbd0' EXIT
sudo mount /dev/nbd0p1 $R; sudo mount /dev/nbd0p16 $R/boot
K=$(ls $R/boot/vmlinuz-* | sort -V | tail -1); V=${K#*/vmlinuz-}
sudo install -o "$USER" -m 644 "$K" vmlinuz; sudo install -o "$USER" -m 644 "$R/boot/initrd.img-$V" initrd.img
U="snapd.service snapd.socket snapd.seeded.service snapd.apparmor.service apport.service cron.service
 unattended-upgrades.service multipathd.service multipathd.socket ModemManager.service udisks2.service
 rsyslog.service systemd-networkd-wait-online.service apt-daily.timer apt-daily-upgrade.timer motd-news.timer
 fwupd-refresh.timer man-db.timer e2scrub_all.timer fstrim.timer logrotate.timer dpkg-db-backup.timer
 update-notifier-download.timer update-notifier-motd.timer ssh.service ssh.socket getty@tty1.service
 serial-getty@ttyS0.service lxd-agent.service open-iscsi.service iscsid.socket iscsid.service
 plymouth-start.service plymouth-quit.service plymouth-quit-wait.service systemd-timesyncd.service
 pollinate.service ua-timer.timer ubuntu-advantage.service secureboot-db.service grub-initrd-fallback.service
 grub-common.service keyboard-setup.service setvtrgb.service console-setup.service polkit.service
 systemd-resolved.service apparmor.service sysstat.service esm-cache.service lvm2-monitor.service
 blk-availability.service dmesg.service finalrd.service systemd-pstore.service"
sudo systemctl --root=$R mask $U
sudo sed -i 's/network-online.target/network.target/' $R/etc/systemd/system/jvmos-app.service
echo "ok: $V0/ubuntu-tuned.qcow2 + vmlinuz/initrd.img ($V)"
