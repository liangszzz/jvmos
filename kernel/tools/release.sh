#!/usr/bin/env bash
# Build what a release publishes, boot it, and pack it: out/release/ gets the USB stick image, checksums and release notes.
# The image that is tested is the file that is packed; if it does not boot from the stick and pass, nothing is made.
#   tools/release.sh VERSION        e.g. 0.1.0
set -euo pipefail
V=${1:-}; [[ $V =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?$ ]] || { echo "not a version: '$V' (wanted 1.2.3 or 1.2.3-rc1)" >&2; exit 2; }
KROOT=$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd); export KROOT; cd "$KROOT"
. ../env.sh
R=out/release; rm -rf $R; mkdir -p $R
make -C platform clean all > $R/build.log 2>&1 && java/build.sh >> $R/build.log 2>&1 &&
  IMG=$KROOT/out/root-fs.ext4 tools/mkroot.sh >> $R/build.log 2>&1 || { tail -20 $R/build.log; exit 1; }
tests/usb-test.sh | tee $R/test.log # makes out/jvmos-usb.img from that root image
grep -q '^FAILURES: 0$' $R/test.log
N=jvmos-kernel-$V-usb.img
size=$(stat -c %s out/jvmos-usb.img)
xz -T0 -c out/jvmos-usb.img > $R/$N.xz
[ "$(xz -dc $R/$N.xz | sha256sum)" = "$(sha256sum < out/jvmos-usb.img)" ]
(cd $R && sha256sum $N.xz > SHA256SUMS)
cat > $R/notes.md <<N
可启动的 U 盘镜像：UEFI → GRUB → jvmos，根文件系统在内存里。启动后运行自检程序 Stress，屏幕上出现 \`PASS\` 即成功。

> **研究原型。** 这个镜像在发布前于 QEMU/KVM 中以 U 盘方式启动并通过自检；**从未在真实硬件上验证过**。它不使用网络，也不使用本机磁盘。

**使用**

1. 下载 \`$N.xz\`，校验：\`sha256sum -c SHA256SUMS\`
2. 解压：\`xz -d $N.xz\`（得到 $((size >> 20)) MiB 的 \`.img\`）
3. 按“原始镜像”写入 U 盘，**U 盘上原有内容会全部丢失**。启动时关闭 Secure Boot（引导程序没有签名）。

在 QEMU 里试：

\`\`\`
qemu-system-x86_64 -enable-kvm -cpu host -machine q35 -smp 4 -m 4G -serial stdio -device VGA \\
  -drive if=pflash,format=raw,readonly=on,file=/usr/share/OVMF/OVMF_CODE_4M.fd \\
  -device qemu-xhci -drive if=none,id=stick,format=raw,file=$N -device usb-storage,drive=stick
\`\`\`

**包含的第三方软件**（各自的许可证；JDK 各模块的许可证文本在镜像的 \`/jre/legal\`）

- $("$JAVA_HOME/bin/java" -version 2>&1 | sed -n 2p)，源码见 <https://github.com/adoptium/temurin-build> 与 <https://github.com/openjdk/jdk25u>
$(dpkg-query -W -f '- ${source:Package} ${source:Version}（Ubuntu 源码包：<https://launchpad.net/ubuntu/+source/${source:Package}/${source:Version}>）\n' grub-efi-amd64-bin libc6 libstdc++6 zlib1g 2>/dev/null | sort -u)

源码：提交 \`$(git rev-parse HEAD)\`
N
rm $R/build.log $R/test.log; ls -l $R
