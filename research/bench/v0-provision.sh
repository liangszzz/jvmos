#!/usr/bin/env bash
# V0 baseline image: stock Ubuntu 24.04 cloud image + the same JRE/app/agent as jvmos, as a systemd unit.
# Needs sudo (qemu-nbd). Output: $V0/ubuntu.qcow2, booted by `MACHINE=ubuntu run.sh`.
set -euo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd) V0=${V0:-/data/v0} R=/mnt/v0
mkdir -p "$V0"; cd "$V0"
IMG=noble-server-cloudimg-amd64.img
[ -f $IMG ] || curl -fsSLO https://cloud-images.ubuntu.com/noble/current/$IMG
curl -fsSL https://cloud-images.ubuntu.com/noble/current/SHA256SUMS | grep " \*\?$IMG\$" | sha256sum -c
qemu-img convert -O qcow2 $IMG ubuntu.qcow2 && qemu-img resize ubuntu.qcow2 4G
sudo modprobe nbd max_part=8; sudo qemu-nbd -c /dev/nbd0 ubuntu.qcow2; sleep 1
trap 'sudo umount $R 2>/dev/null; sudo qemu-nbd -d /dev/nbd0' EXIT
sudo growpart /dev/nbd0 1 || true; sudo e2fsck -fy /dev/nbd0p1 >/dev/null || true; sudo resize2fs /dev/nbd0p1
sudo mkdir -p $R; sudo mount /dev/nbd0p1 $R
sudo cp -a "$JVMOS/out/rootfs/app" $R/app
sudo cp -a "$JVMOS/out/rootfs/opt/jre" $R/opt/jre
sudo tee $R/usr/local/bin/jvmos-app >/dev/null <<"EOF"
#!/bin/sh
# Same JVM command line as jvmos init. Parameters arrive on a tiny raw disk (serial "jvmosparam"):
# line 1 = JVM options (comma separated), line 2 = page_reporting_order
D=/dev/disk/by-id/virtio-jvmosparam
J="-XX:+UseSerialGC,-Xmx128m"
if [ -b $D ]; then
  J=$(head -c 4096 $D | tr -d "\0" | sed -n 1p)
  O=$(head -c 4096 $D | tr -d "\0" | sed -n 2p)
  [ -n "$O" ] && echo "$O" > /sys/module/page_reporting/parameters/page_reporting_order
fi
exec /opt/jre/bin/java $(echo "$J" | tr , " ") @/app/jvm.args
EOF
sudo chmod +x $R/usr/local/bin/jvmos-app
sudo tee $R/etc/systemd/system/jvmos-app.service >/dev/null <<"EOF"
[Unit]
Description=jvmos benchmark app
Wants=network-online.target
After=network-online.target
[Service]
ExecStart=/usr/local/bin/jvmos-app
StandardOutput=journal+console
ExecStopPost=/bin/systemctl --no-block poweroff
[Install]
WantedBy=multi-user.target
EOF
sudo ln -sf /etc/systemd/system/jvmos-app.service $R/etc/systemd/system/multi-user.target.wants/
sudo touch $R/etc/cloud/cloud-init.disabled          # no datasource: would otherwise wait for one
printf 'network:\n  version: 2\n  ethernets:\n    all:\n      match: {name: "en*"}\n      dhcp4: true\n' \
  | sudo tee $R/etc/netplan/50-v0.yaml >/dev/null; sudo chmod 600 $R/etc/netplan/50-v0.yaml
echo "ok: $V0/ubuntu.qcow2"
