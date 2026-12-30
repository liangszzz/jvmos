# ARM64 版

> **状态：能在 QEMU 的软件模拟里跑，没有在真实 ARM 机器上跑过，也没有在 KVM 上跑过。**

JVM 是 Linux aarch64 的 JDK 25，不改动，直接跑在 EL1。Java 内核（网卡驱动、TCP/IP）和 x86 版是同一份代码，只改了一个系统调用号。

## 构建和运行

需要 `gcc-aarch64-linux-gnu`、`qemu-system-arm`、`e2fsprogs`、JDK 25，生成 CDS 归档另要 `qemu-user-static`。

```bash
make -C platform ARCH=arm64          # -> platform/jvmos-arm64.img
java/build.sh
CDS=1 tools/mkroot-arm64.sh          # -> out/arm64/root.ext4（从 Ubuntu 下载 arm64 的 JDK 和 glibc）
tools/run-arm64.sh -cp /app Hello
tests/arm64-http-test.sh             # HTTP 应用，从虚拟机外访问
```

像云主机那样启动（UEFI 固件、只有 ACPI、启动盘在 virtio-scsi 上、网卡在 PCI 上），另要 `qemu-efi-aarch64` 和 `qemu-utils`：

```bash
tools/mkdisk-arm64.sh                                   # -> out/arm64/jvmos-arm64.qcow2，默认跑 HttpHello
FWD=18080:8080 tools/run-uefi-arm64.sh out/arm64/jvmos-arm64.qcow2
tools/mkapp.sh -o app.img my.jar && APP=app.img DATA=1G tools/mkdisk-arm64.sh   # 自己的应用，加一个保存 /data 的分区
```

这块盘有 GPT 分区：EFI 分区（内核和 `\jvmos\cmdline.txt` 里的命令行）、根文件系统、可选的应用和 `/data`。

## 和 x86 版的分工

`platform/x86/` 和 `platform/arm64/` 各放和处理器有关的代码，其余共用。`arch.h` 是两边的接口。

| | x86-64 | arm64 |
| --- | --- | --- |
| JVM 所在特权级 | ring 0 | EL1，用 SP_EL0；内核用 SP_EL1，异常自动换栈 |
| 启动 | PVH、multiboot2 | 同一个文件两种入口：Linux Image（设备树）、EFI 程序（ACPI） |
| 中断和时钟 | APIC、kvmclock / TSC | GICv3（PCI 中断走 ITS）、虚拟定时器（PPI 27） |
| 刷 TLB | 核间中断 | 硬件广播（`tlbi ...is`） |
| 启动其他 CPU | INIT-SIPI | PSCI |
| 数据页可执行 | 是（没有设 NX） | 否，按 `mprotect` 的权限设 PXN |
| 随机数 | `rdrand` | ChaCha20，种子来自设备树的 `rng-seed` 或 UEFI 的随机数接口 |
| 系统调用号 | 原样 | `sysmap.h` 换成 x86 的号，共用一份实现 |

## 还没有的

- 真实 ARM 机器和 KVM 上的测试。
- 弱内存序：在 x86 主机上模拟 ARM，不会暴露漏写的内存屏障。查过一遍锁、页表、缓存维护和设备队列的代码，没有发现漏的，但这代替不了真机测试。
- 物理内存只用 64 GiB 以下的部分。
- 没有 ITS 的机器上，virtio-net（PCI）不能用；磁盘会改成轮询。`jv.msi=0` 可以强制轮询，用来查问题。
- virtio-balloon 归还内存、快照、发布包都没有在 ARM 上试过。

## Oracle 的免费 ARM 机器（VM.Standard.A1.Flex）

没有在那里试过。启动需要的部分都已补上，并在 QEMU 里按别人贴出的启动日志（FreeBSD 2021 年、NetBSD 2022 年）摆成一样的布局测过：UEFI、ACPI、virtio-scsi 在 00:12.7 上而启动盘是 LUN 1、virtio-net 在 PCI 上、GICv3 带 ITS。导入步骤见 [arm64-oracle.md](arm64-oracle.md)。

来源：<https://people.freebsd.org/~dch/posts/2021-07-02-oci-bringup>、<https://mail-index.netbsd.org/port-arm/2022/11/16/msg007936.html>、<https://docs.oracle.com/en-us/iaas/Content/Compute/Tasks/importingcustomimagelinux.htm>
