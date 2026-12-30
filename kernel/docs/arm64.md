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

## 和 x86 版的分工

`platform/x86/` 和 `platform/arm64/` 各放和处理器有关的代码，其余共用。`arch.h` 是两边的接口。

| | x86-64 | arm64 |
| --- | --- | --- |
| JVM 所在特权级 | ring 0 | EL1，用 SP_EL0；内核用 SP_EL1，异常自动换栈 |
| 启动 | PVH、multiboot2 | Linux Image 格式，设备树 |
| 中断和时钟 | APIC、kvmclock / TSC | GICv3、虚拟定时器（PPI 27） |
| 刷 TLB | 核间中断 | 硬件广播（`tlbi ...is`） |
| 启动其他 CPU | INIT-SIPI | PSCI |
| 数据页可执行 | 是（没有设 NX） | 否，按 `mprotect` 的权限设 PXN |
| 随机数 | `rdrand` | ChaCha20，种子来自设备树的 `rng-seed` |
| 系统调用号 | 原样 | `sysmap.h` 换成 x86 的号，共用一份实现 |

## 还没有的

- PCI 设备的中断（GICv3 ITS）：NVMe 只能轮询，PCI 网卡不能用。QEMU 里用 virtio-mmio。
- UEFI 启动和 ACPI。
- virtio-balloon 归还内存、快照、发布包都没有在 ARM 上试过。
- 弱内存序：在 x86 主机上模拟 ARM，不会暴露漏写的内存屏障。上真机前要重点查。

## 能不能放到 Oracle 的免费 ARM 机器（VM.Standard.A1.Flex）

没有试过。别人贴出的启动日志（FreeBSD 2021 年、NetBSD 2022 年）显示，它就是一台 QEMU/KVM 的 “virt” 机器：Neoverse-N1、GICv3 带 ITS、PL011 串口，地址和本机模拟的一样。所以 CPU、中断、时钟、串口这部分应当能直接用。缺的是：

1. **UEFI 启动**：把内核做成 EFI 程序，自己读内存表。
2. **ACPI**：那里不给设备树，GIC、CPU、PCI 的位置要从 ACPI 表里读。
3. **virtio-scsi 驱动**：启动盘接在它上面；现在只有 virtio-blk 和 NVMe。也可以把根盘放进内存，先绕过。
4. **PCI 中断（ITS）**：virtio-net 在 PCI 上，Java 驱动已有，缺中断。

这四项都可以先在本机用 UEFI 固件加 virtio-scsi 模拟出来，不需要 Oracle 账号。Oracle 文档说 ARM 机型导入的镜像只支持半虚拟化模式；格式是 QCOW2 或 VMDK。

来源：<https://people.freebsd.org/~dch/posts/2021-07-02-oci-bringup>、<https://mail-index.netbsd.org/port-arm/2022/11/16/msg007936.html>、<https://docs.oracle.com/en-us/iaas/Content/Compute/Tasks/importingcustomimagelinux.htm>
