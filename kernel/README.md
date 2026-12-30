# jvmos kernel：让 JVM 直接当操作系统

机器启动后，内存、CPU、网卡和磁盘都交给一个 JVM。没有 Linux，没有进程，没有用户态：一层很小的平台代码（C + 汇编）加上跑在 ring 0 的 HotSpot，网络协议栈用 Java 写。目标是跑一个服务（例如 Spring Boot），不是做通用操作系统。

> **状态：研究原型。** 全部只在 QEMU/KVM 里测过（直接启动和 UEFI + GRUB），**从未在真实硬件上运行过**。

## 目录

| 路径 | 内容 |
| --- | --- |
| `platform/` | 平台层 `jvmos.elf`：启动、内存、线程与中断、`x86_64` syscall、virtio-blk / NVMe、只读 ext4 根盘、`/tmp`、`/data` |
| `java/` | Java 内核（模块 `jvmos.kernel`）：virtio-net 驱动、TCP/IP、`NioProvider`、DNS、配额、持久存储；应用只看得到 `jvmos.api` |
| `tools/` | 启动和打包脚本：`run.sh`（QEMU microvm）、`run-uefi.sh`、`mkroot.sh`（根盘）、`mkapp.sh`（应用盘）、`mkusb.sh`（U 盘镜像）、`release.sh`（发布包） |
| `container/` | 在 Docker 和 K8s 里替代容器的 JVM：基础镜像、`runtimeClassName: jvmos` 运行时、部署清单，见 `container/README.md` |
| `tests/` | 回归测试和测试用应用 |
| `docs/history.md` | 开发记录与历次实测（用的是旧名字 jkern） |
| `docs/todo.md` | 待做清单：想法、要查的问题，以及决定不做的事 |

## 构建与运行

需要 Linux、KVM、QEMU、gcc、JDK 25、Maven；控制台字体 `/usr/share/consolefonts/Lat15-VGA16.psf.gz`（构建时生成点阵，不入库）。仓库根目录的 `env.sh` 指定 JDK。

```bash
. ../env.sh
make -C platform        # -> platform/jvmos.elf
java/build.sh           # -> out/java-root/
tools/mkroot.sh         # -> out/root.ext4（jlink 出的 JRE、glibc、测试应用）
tools/run.sh -cp /app Hello
tests/run-all.sh        # 全量回归；TESTS="fs uefi" 只跑指定项
tests/ab.sh main .       # 同一台机器上交替跑多个版本，比较各阶段耗时（工作分支改平台层时 CI 自动跑）
tests/spring-bench.sh   # Spring Boot 的吞吐、延迟、启动时间和内存：jvmos 对 Docker 容器和 Linux 客户机（要 root、Docker 和 LINUX=vmlinuz；CI 里由 kernel-spring-bench 跑）
tests/container-test.sh # jvmos 替代容器里的 JVM：Docker；tests/k8s-test.sh 是 K8s（kind 或 k3s），tests/container-bench.sh 和普通 Java 容器比性能
tests/fair-probe.sh main .  # CPU 配额下小请求要等多久：应用自己的 4 个线程占满配额时的延迟分布，慢请求附抓包时间
```

部署应用不用重做根盘：

```bash
tools/mkapp.sh -o app.img -c application.properties app.jar -- -Xmx512m
APP=app.img tools/run.sh ...
```

## 发布

在 `main` 的提交上推送标签 `kernel-vX.Y.Z`，CI（`.github/workflows/kernel-release.yml`）构建 U 盘镜像，以 U 盘方式启动并通过自检后，公开发布到 GitHub Releases。带后缀的版本（`kernel-v0.1.0-rc1`）标为预发布。也可以不推标签：在 GitHub 的 Actions → kernel-release → Run workflow 里选 `main` 并填版本号，标签由 CI 建；版本号留空只构建和自检，不发布。`vX.Y.Z` 是 memory-arbiter 的版本号，不触发内核发布。

```bash
git tag kernel-v0.1.0 main && git push origin kernel-v0.1.0
```

## 启动参数

`jv.ncpu=N`、`jv.stats=1..4`、`jv.trace=1`、`jv.javadev=net`（网卡交给 Java）、`jv.data=`、`jv.app=`、`jv.root=`、`jv.env=K=V`、`jv.iommu=keep`。`tools/run.sh` 的环境变量见脚本开头。

## 限制

- 只支持 virtio-net 网卡；磁盘是 virtio-blk 或 NVMe。真实服务器的网卡没有驱动。
- 单进程：不能 `fork` / `exec`，应用启动子进程会失败。
- 应用和内核同在 ring 0，没有硬件隔离；隔离靠 Java 模块系统和禁用原生访问（`tests/escape-test.sh`），资源只能限制，堆不能硬分区。
- SMP 用一把巨锁。裸机上按票号公平交接；虚拟机里（CPUID 的 hypervisor 位）允许插队，否则 vCPU 多于宿主 CPU 时，每次交接都可能等一个没在运行的 vCPU。会退出到宿主的操作（唤醒 IPI、写定时器）在持锁时只登记，放锁后才做。
- 要用 KVM。在 QEMU 的软件模拟（TCG）下，JVM 启动偶尔会出错或崩溃；同一个 JVM 在 Linux 客机里也会，不是本内核的问题（`tests/tcg-smc.c`，依据见 `docs/history.md`「已知问题」）。
- 多 CPU 时，空闲 CPU 先轮询 50 µs 再休眠（`jv.idlepoll=` 微秒，0 为不轮询）。更长的轮询会占住宿主收发包要用的 CPU。

与 memory-arbiter 的关系：它的 JVM 内代理可以不加修改地跑在这里（`tests/arbiter-test.sh`），回收的内存经 virtio-balloon 还给宿主。
