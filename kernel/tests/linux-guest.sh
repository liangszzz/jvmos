# the Linux guest for the comparison: jvmos's tiny config plus ext4 and an initramfs, built outside both source trees
set -e
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
K=${LINUX_SRC:-/data/src/linux-6.18.66}; O=$KROOT/out/linux-guest; mkdir -p $O; cd $O
make -C $K O=$O -s tinyconfig
printf '%s\n' CONFIG_EXT4_FS=y CONFIG_BLK_DEV_INITRD=y CONFIG_RD_GZIP=y CONFIG_DEVTMPFS=y CONFIG_TMPFS=y CONFIG_PROC_FS=y CONFIG_SYSFS=y \
  CONFIG_BINFMT_SCRIPT=y CONFIG_BINFMT_ELF=y CONFIG_INET=y CONFIG_UNIX=y CONFIG_PACKET=y CONFIG_SMP=y CONFIG_FUTEX=y CONFIG_EPOLL=y > extra.config
$K/scripts/kconfig/merge_config.sh -m -O $O $O/.config $JVMOS/research/kernel/jvmos-tiny.config $O/extra.config >/dev/null
make -C $K O=$O -s olddefconfig
nice -n 19 make -C $K O=$O -s -j6 vmlinux 2>&1 | grep -v "^ *$" | tail -5
ls -lh $O/vmlinux
I=$O/initramfs; rm -rf $I; mkdir -p $I/bin $I/dev $I/proc $I/newroot
cp /usr/bin/busybox $I/bin/
cat > $I/init <<'INIT'
#!/bin/busybox sh
b=/bin/busybox
$b mount -t devtmpfs dev /dev
$b mount -t ext4 -o ro /dev/vda /newroot
$b mount -t proc proc /newroot/proc
$b mount -t sysfs sys /newroot/sys 2>/dev/null
$b mount -t devtmpfs dev /newroot/dev
$b mount -t tmpfs tmp /newroot/tmp
$b ip link set lo up
$b ip addr add 10.0.2.15/24 dev eth0
$b ip link set eth0 up
$b ip route add default via 10.0.2.2
$b mount -t proc proc /proc; a=$($b tr ' ' '\n' < /proc/cmdline | $b sed -n 's/^jargs=//p' | $b tr ',' ' ')
exec $b chroot /newroot /jre/bin/java $a
INIT
chmod +x $I/init
(cd $I && find . | /usr/bin/busybox cpio -o -H newc 2>/dev/null | gzip -1 > $O/initrd.gz)
ls -lh $O/initrd.gz
