# 开发记录（原 formbc / jkern）

> 按时间写成的记录，保留原文。里面的名字和路径是当时的：`jkern` 现在叫 jvmos，`formc/`、`kernel/`、`rootfs/` 现在是 `java/`、`platform/`、`tools/`、`tests/`，启动参数 `jk.*` 现在是 `jv.*`；形态 B（链接 LKL）已经删除，对照脚本在 `research/kernel-bench/`。现状见 [../README.md](../README.md)。


对应 `/data/jvmos/docs/jvm-runtime-os-design-v3.md` 的 4.3（形态 B：JVM 即内核）与 M8（形态 C：内核 Java 化、语言级隔离）。

两者共用同一个自写裸机平台层 **jkern**：KVM 上的单 vCPU 客户机内核，ring 0 单地址空间。

- **形态 B**：真实的 HotSpot（Temurin 25.0.5.1，经 `ld.so` 加载的普通 Linux 二进制）跑在 ring 0；文件系统、TCP/IP 和 virtio 驱动由链接进内核的 LKL（Linux 作为库）提供。
- **形态 C**：同一平台上，**网络关键路径改用 Java 编写**，包括 virtio-net 驱动、以太网/ARP/IPv4/TCP 和 HTTP 分发。它通过 FFM 直接读写 MMIO 和 DMA 内存（恒等映射，虚拟地址即物理地址）。应用放在各自的模块层里，只拿到能力对象；**隔离由语言机制保证**（JPMS 强封装 + 受限本地访问）。

```text
            形态 B                                       形态 C
  应用 (V6Server, java.net)                 app.items / app.evil（各自 ModuleLayer）
  HotSpot（ring 0, glibc, ld.so）              │ 只能拿到 jkern.api.Caps（能力对象）
     │ SYSCALL（CPL0→CPL0）                  jkern.kernel 模块（唯一允许 native access）
  jkern 平台层（C+asm，约 3 000 行）              ├─ NetStack：Eth/ARP/IPv4/TCP/HTTP（Java）
     ├─ 启动/分页/中断/调度/futex/信号           ├─ VirtioNet：virtio-mmio 驱动（Java, FFM）
     ├─ x86_64 syscall → 自管 或 转发 LKL          │ FFM → syscall 1000–1003（DMA 内存、中断等待）
  LKL（ring 0）：ext4 · TCP/IP · virtio      jkern 平台层（同左；LKL 仍负责 ext4 根文件系统）
  ─────────────── QEMU microvm / KVM（1 vCPU，virtio-mmio，TAP + vhost-net）───────────────
```

## 目录

| 路径 | 内容 |
| --- | --- |
| `kernel/` | jkern 平台层：`entry.S`（PVH 启动、32→64 位、ISR、SYSCALL 入口、上下文切换）、`mm.c`（物理页、VMA、按需分页、mmap/mprotect/mremap/brk）、`sched.c`（抢占式调度、futex、定时器）、`irq.c`（IDT/IST、IOAPIC、信号）、`time.c`（kvmclock、x2APIC TSC-deadline）、`lklhost.c`（LKL 宿主接口）、`syscall.c`（约 150 个 x86_64 系统调用）、`exec.c`（ELF 加载、auxv）、`javadev.c`（形态 C 的 Java 设备接口） |
| `lkl/` | LKL 源码（`git clone --shared /data/src/lkl`，642b93a78），按 `-mgeneral-regs-only` 编译 |
| `patches/lkl-x86-barriers.patch` | 给 LKL 加 x86 内存屏障（见“修复的问题”第 1 条） |
| `rootfs/mkroot.sh` | 生成 ext4 根盘：jlink 出的 JRE（java.base、jdk.httpserver、java.logging、jdk.management）、glibc、`/app`、`/formc` |
| `apps/` | 形态 B 的应用：`Hello.java`、`V6Server.java`（与 V6 相同的 HTTP 服务，仅加了 `-Dv6.debug` 诊断输出） |
| `formc/` | 形态 C：`kernel/`（模块 `jkern.kernel`）、`apps/app.items`、`apps/app.evil`、`build.sh`、`aot.sh` |
| `run.sh` | 启动 QEMU microvm。环境变量：`SMP MEM NET NETDEV IP STATS VERBOSE TRACE EXTRA PIDFILE PERSIST DISK JAVADEV` |
| `bench/` | `bench-b.sh`、`bench-c.sh`、`bench-a.sh`（V6 测试框架，形态 A 1 vCPU 对照）、`results/` |

## 构建与运行

```bash
cd /data/formbc && . ../env.sh
# LKL（一次性；patches/ 已应用在 lkl/ 里）
(cd lkl && make ARCH=lkl -j16 KCFLAGS=-mgeneral-regs-only && \
           make ARCH=lkl KCFLAGS=-mgeneral-regs-only install INSTALL_PATH=$PWD/../out/lkl)
(cd kernel && make)                 # -> kernel/jkern.elf
formc/build.sh && rootfs/mkroot.sh  # -> out/root.ext4

./run.sh -cp /app Hello                                   # 形态 B：Hello World
NET=jktap0 ./run.sh -cp /app V6Server jdk 8080            # 形态 B：HTTP 服务，10.98.0.2:8080
JAVADEV=1 NET=jktap0 ./run.sh --module-path /formc/mods --enable-native-access=jkern.kernel \
  --illegal-native-access=deny "-Djkern.grant=app.items=8080;app.evil=8081" \
  -m jkern.kernel/jkern.kernel.Kernel                     # 形态 C
formc/aot.sh                                              # 形态 C 的 AOT cache（在 jkern 内训练和生成）
```

内核命令行开关：

- `jk.ncpu=N`：启动的 CPU 数，必须和 QEMU 的 `-smp` 一致（`run.sh` 用 `SMP=N` 同时设置两者，默认 1）。
- `jk.stats=1..4`：统计信息、线程转储、设备状态；多 CPU 时附带巨锁、IPI、TLB shootdown 的计数。
- `jk.trace=1`：syscall 跟踪。
- `jk.sigtrace=1`：信号跟踪。
- `jk.javadev=net`：把第一个 virtio-net 交给 Java。
- `jk.irqwd=<µs>`：LKL 中断看门狗间隔。
- `jk.lklmem=`、`jk.lkllog=`、`jk.env=K=V`。

## 实测结果

测试环境：

- 测试框架与 V6 相同：`V6Load`，每档 15 s、前 3 s 预热；服务端 QEMU 绑定宿主 CPU 2,3，负载发生器在 8–15。
- 客户机为 **1 vCPU**、512 MiB 内存，TAP + vhost-net。
- 每个配置跑两轮，取值范围列出。原始数据在 `bench/results/{jkern,formc,forma-1vcpu}-r{1,2}.txt`。

| | 形态 A（jvmos microvm，Linux 客户机） | 形态 B（jkern + LKL） | **形态 C（jkern + Java 网络路径）** |
| --- | --- | --- | --- |
| 1 连接：rps / p50 / p99 | 7.3–10.2 k / 95 µs / 0.14–1.1 ms | 9.9–10.1 k / 97–98 µs / 121–132 µs | **21.2–22.3 k / 45–47 µs / 65–69 µs** |
| 8 连接：rps / p99 | 37.0–39.1 k / 0.49–0.63 ms | 29.9–30.2 k / 0.41–0.45 ms | **80.9–81.0 k / 132–147 µs** |
| 32 连接：rps / p99 | 46.0–51.9 k / 2.0–2.5 ms | 35.0–37.3 k / 1.6 ms | **94.7–95.3 k / 0.47–0.53 ms** |
| 空闲 QEMU RSS | 166 MiB | 176 MiB（按需缺页前 238） | 192 MiB（按需缺页前 240） |
| 启动到首个响应 | 287–367 ms | 382 ms（页缓存冷时 1.3 s） | 650–800 ms；AOT cache 后 ≈ 706 ms |

对照：V6（2 vCPU）中形态 A 为 9.0 k / 43 k / 77 k，在宿主上直接跑为 31–38 k / 125 k / 117 k。

结论：

1. **形态 C 在同样 1 vCPU 下，吞吐是形态 B 的 2.1–2.7 倍，约为形态 A 的 2 倍（1.8–3.0），延迟也最低。** 单连接 p50 为 45 µs，比形态 A 低 52%。32 连接达到 95 k rps，超过 V6 里 2 vCPU microvm 的 77 k。
   - 原因是每个请求恰好 1 帧进、1 帧出，在 Java 里一次跑完（run-to-completion）。
   - 没有 syscall、没有内核与用户态之间的拷贝，也没有 LKL 的线程交接。
   - 协商了 `EVENT_IDX` 后，通知约每 8 帧 1 次。
2. **形态 B 解决了 V6 的扩展性问题，但每请求成本高于形态 A。**
   - V6 中形态 B（用户态 LKL）从 1 连接到 32 连接一直卡在 13.5 k。现在 LKL 在 ring 0、由自己的调度器驱动，1 → 32 连接从 10 k 升到 37 k。
   - 但它仍低于 Linux 客户机（形态 A）：每个请求约 11 次线程切换（LKL 的 irq / softirq / 用户线程交接）。
   - 单连接 p99 比形态 A 稳定（121 vs 139–1135 µs）。
3. **内存：文件 mmap 改为按需缺页后，形态 B/C 空闲 RSS 为 176 / 192 MiB，比形态 A 高 10–26 MiB**（之前为 238 / 240 MiB）。剩余差距主要来自 LKL 自己的 96 MiB 内存预留。
4. **启动：形态 C 慢在 FFM 初始化。** Java 驱动的 `Linker` / `MethodHandle` 冷启动约 140–190 ms。JDK 25 的 AOT cache 可减少约 10%（`formc/aot.sh`）。应用模块位于自定义模块层，不进 AOT cache。

注意：本机同期还有其他基准在跑（v18，`java` 约 5 核，加 k3s），绝对值有噪声。B/C/A 是交替跑的。

### 形态 C 的隔离演示（`app.evil`）

同一 JVM、同一 ring 0 地址空间内，恶意应用的每次越权都被语言机制拦截，内核和其他应用不受影响：

| 尝试 | 结果 |
| --- | --- |
| 在未授权端口 8080 上提供服务 | `SecurityException`：没有该端口的能力 |
| 反射进入内核 NIC 驱动（`VirtioNet.regs`） | `InaccessibleObjectException`：`jkern.kernel` 没有 `opens` |
| 反射调用内核的 DMA 分配 `Sys.dmaAlloc` | `InaccessibleObjectException` |
| `MemorySegment.ofAddress(0xfeb00c00).reinterpret()` 伪造物理地址 | `IllegalCallerException`：模块未获本地访问（`--illegal-native-access=deny`） |
| `Linker.nativeLinker()` 查找 libc `syscall` | `IllegalCallerException` |
| 伪造另一个应用的能力对象（`Kernel$AppCaps`） | `IllegalAccessException`：包未导出 |
| 处理函数抛异常（`/crash`） | 只有这一个请求失败（返回 `{"error":...}`），内核计数 |

边界（如实记录）：

- 语言级隔离不管资源。同一个堆里，`/oom` 这类分配风暴会拖累所有应用。
- CPU 占用和 `System.exit` 也拦不住，因为 JDK 已移除 SecurityManager。
- 这一层需要配额（堆分区、按应用计费）或回到硬件边界（形态 A）。

## 修复的问题（按影响排序）

1. **LKL 没有真实内存屏障**（导致高并发挂起）。
   - LKL 用的是 asm-generic 的 `mb()`，只是编译器屏障。用户态 LKL 通过 TAP 收发时没暴露问题；在 ring 0 直接驱动真实的 virtio 设备（vhost 线程在别的 CPU 上并发读写）时，store-load 重排会丢失 virtio 的 event-index 通知。
   - 表现：`virtio_net ... TX timeout`，32 连接时整机网络卡死。
   - 修复：给 LKL 加 x86 的 `arch/lkl/include/asm/barrier.h`（`mfence` / `lock add`），见 `patches/`。
   - 注意：Kbuild 的依赖用 wildcard 记录，新增头文件不会触发重编，需要 touch `asm-generic/barrier.h` 强制全量重编。
2. **I/O 唤醒不抢占**（尾延迟 3.5 ms）。
   - 中断唤醒的线程要等当前线程（C2 编译线程等）用完 10 ms 时间片。
   - 修复：设备中断唤醒时，把线程放到运行队列头并立即抢占（`wake_preempt`，相当于 Linux 的 wakeup preemption）。
   - 形态 B 单连接 p99 从 0.3–0.9 ms 降到 0.12–0.16 ms。
3. **IOAPIC 由 QEMU 用户态模拟**（形态 C 慢 4 倍）。
   - 电平触发加“处理期间屏蔽”，每个中断要 6 次以上用户态退出。
   - 改为边沿触发后，睡眠前只写一次 `INT_ACK` 再复查环。
   - 形态 C 单连接从 3–6 k 提升到 21 k rps，p50 从 170 µs 降到 45 µs。
4. **边沿中断丢失**：LKL 设备偶发收不到中断。保留一个 5 ms 的中断看门狗兜底：检查设备 ISR，有挂起的中断就重新投递。
5. **同步信号信息是全局的**：线程在缺页与信号投递之间可能被抢占，另一个线程的 SIGSEGV 会覆盖 `si_addr` / `si_code`。现在改为每线程保存；tgkill 设置 `SI_TKILL`。
6. **空指针不缺页**（形态 B 首次并发断 1 个连接，`errors=2`）。
   - 现象：新线程第一次 `ThreadLocal.get` 时抛 `ArrayIndexOutOfBoundsException: Index 626627285 out of bounds for length 0`。
   - 根因：HotSpot 的隐式空检查依赖“读 null+小偏移会触发 SIGSEGV”。jkern 在 ring 0 把物理 0–4 GiB 恒等映射，0 页可读，所以 C2 代码读 `null.table` 不会出错，而是读到物理 0 页上的数据，把它当成一个长度为 0 的数组。
     - 新线程的 `threadLocals` 实际是 null（反射读取证实）。宿主上这一步会走 `ThreadLocal.get` 的 uncommon trap（bci 7，`ifnull`）；客户机里没有缺页，所以走错了分支。
     - `-Xint`、仅 C1、`PerMethodTrapLimit=0` 能绕过，是因为它们不生成这种隐式空检查路径。
   - 0 页上的数据：`xsave_area_init()` 在 `pmm_init()` 之前调用，`pmm_alloc` 返回了物理页 0，FPU 初始状态模板一直写在 0 页。
   - 修复：在 exec 用户程序前把 0–64 KiB 设为不存在（对应 Linux 的 `mmap_min_addr`）；`xsave_area_init` 移到 `pmm_init` 之后；`pmm_alloc` 在初始化前调用时直接 panic。
   - 之前很难定位，是因为复现依赖负载发生器的 JDK：系统 PATH 上的 `java` 不复现，`env.sh` 里的 JDK 25 稳定复现。
   - 修复后连续 6 次突发 0 断连接；B/C 基准 `errors=0`。
7. **文件 mmap 改为按需缺页**（降低 RSS）。
   - 原来 `mmap` 文件时立即读入整个私有副本，libjvm、CDS 归档、模块镜像等没用到的部分也全部占用内存。
   - 现在文件 VMA 只记录（dup 出的）LKL 文件描述符与偏移，首次访问时一次读入 16 页（fault-around）。
   - LKL 不可重入，所以缺页时不能在 LKL 内部读文件：转发给 LKL 的 syscall 先预取（prefault）参数指向的用户缓冲区（read/write/readv/sendmsg 等按长度，其他指针参数预取 2 页）。
   - 空闲 RSS：形态 B 238 → 176 MiB，形态 C 240 → 192 MiB（形态 A 为 166 MiB）。代价是首个 Hello 运行从约 306 ms 变为 370–415 ms。
8. 其他：文件 mmap 改为每 64 页一次 `pread`（启动从 442 ms 降到 306 ms）；用 QEMU `-pidfile` 管理进程（避免 `pkill -f` 误杀自己的 shell）。

## SMP（`SMP=N ./run.sh ...`，N ≤ 8）

做法是一把"巨锁"，加上每 CPU 的状态和 TLB shootdown。

- **巨锁**：`cli()` 等于关中断并加锁，`sti()` 等于解锁并开中断，所以原来单处理器代码里每一段"关中断"的区域，现在在多个 CPU 间互斥。不变式是：CPU 的 IF=0 当且仅当它持有锁。
  - 上下文切换时锁从旧线程交给新线程（两者都在这样的区域里）；中断和系统调用入口在被打断的上下文 IF=1 时加锁，`ret_to_frame` 在返回 IF=1 的上下文前解锁。
  - 用户代码（JVM）、LKL 在 `lkl_sys` 里 `sti()` 之后的部分，是不持锁、并行跑的。LKL 自己的 CPU 锁用我们的 sem/mutex 实现，所以 LKL 的并发语义不变。
- **AP 启动**：BSP 把 16→32→64 位的 trampoline 拷到物理 0x10000，发 INIT 和两次 SIPI（x2APIC ICR）；AP 用自己 idle 线程的内核栈，开 x2APIC、kvmclock、TSC-deadline 定时器后进入 idle。必须在 `mm_guard_null` 之前完成（低 64 KiB 之后不可映射）。
- **每 CPU**：GS 基址指向 `struct percpu`（当前线程、syscall 栈、need_resched、定时器）、TSS 和 IST3 栈、kvmclock 页、idle 线程。运行队列仍是全局一条（由偷取延迟抑制跨 CPU 迁移，见下）。
- **唤醒**：入队后，如果已有轮询中的 idle CPU（`poll_mask`）够取，就不发 IPI；否则给休眠的 idle CPU（`idle_mask`）发 `VEC_RESCHED`；都没有则由本 CPU 的时间片定时器轮转。`tgkill` 对正在别的 CPU 上运行的线程发 IPI，让它在中断返回时递送信号。
- **TLB shootdown**：用户页被 unmap、降权或搬走时，先清 PTE，再让所有其他 CPU 刷新 TLB 并确认，之后才释放物理页（`mm.c` 里按批释放）。IPI 向量走 `entry.S` 里不加锁的专用入口；正在自旋等巨锁的 CPU 在等待循环里自己响应请求，避免发送者持锁等待、对方关中断等锁的死锁。idle 的 CPU 不发 IPI，只记 `tlb_flush_pending`，运行下一个线程前再刷。
- **可见性**：`sched_getaffinity` 返回在线 CPU 的掩码，`getcpu` 返回当前 CPU，所以 JVM 的 `availableProcessors()` 是 N。

测试（`apps/Stress.java`，`apps/Scale.java`，QEMU 绑在宿主 CPU 2-9）：

| | 1 vCPU | 2 | 4 | 8 |
| --- | --- | --- | --- | --- |
| 固定总量计算（8 亿次迭代，N 线程）| 345 ms | 177 ms | 89 ms | 45 ms |

- **Stress**（8 类并发负载：计算、GC 搅动、synchronized、并行文件读写校验、direct buffer 的 mmap/munmap、线程创建销毁、SynchronousQueue 乒乓、定时器）在 1、2、3、4、8 个 vCPU 上各跑多轮，全部通过，没有 panic 和校验失败。
- **形态 C**（Java 网络路径）在 1、2、4 个 vCPU 上吞吐相同（1 连接约 15 k rps，32 连接约 70 k rps，`errors=0`，用 QEMU 用户态网络测得）：网络路径是一个 run-to-completion 线程，多出来的 CPU 帮不上它，但 JIT、GC 等线程可以挪走。
- **形态 B 的 HTTP 服务在多 CPU 下曾经更慢，现已修复。** 测量用 `bench/bform.sh`（QEMU 用户态网络，每个 VM 给 N+2 个宿主核，V6Server，`errors=0`）。

  | 8 连接 / 32 连接（rps） | 1 vCPU | 2 | 4 |
  | --- | --- | --- | --- |
  | 修复前 | 37 k / 43 k | 约 12 k / 14 k（4 vCPU）| 12 k / 14 k |
  | 修复后 | 36 k / 42–52 k | 35 k / 31–50 k | 34 k / 33–46 k |

  32 连接的数字在多次运行间波动 ±30 %，上面给的是范围。多核**不比单核更快**：LKL 内部只有一个"CPU"（所有系统调用经 `lkl_cpu_get` 串行），请求路径本来就是一条串行链，所以 HTTP 小请求的吞吐上限就是单核。多核对 JVM 里的计算、GC、JIT 线程才有用。
  原因和修法（按贡献排序）：
  1. 巨锁被 LKL 的 `sem`/`mutex` 主机接口占满：每个请求约 65 次加锁，其中 LKL 的 mutex/sem 的 lock/unlock 占了大半（5 秒约 600 万次）。改成无锁快速路径（原子 CAS，futex 式的 0/1/2 状态；信号量先宣告等待者再做最后一次检查），只有真正要阻塞或唤醒时才进内核。加锁次数降到约 1/2，争用降到 1 %；单核也受益。
  2. 每次线程交接都被别的 CPU 抢走（IPI + 缓存行搬家 + 冷 TLB）。现在 idle CPU 先轮询（`jk.idlepoll=`，SMP 默认 2 ms，之后才 HLT），而且**只偷等待超过 `jk.steal=`（默认 50 µs）的线程**；唤醒时若已有轮询的 CPU 够用就不发 IPI。短的交接链留在原 CPU 上做完，长时间排队的线程才会迁移。
  3. 测量方法本身：QEMU 自己的线程也要 CPU，和 vCPU 抢同样的宿主核会让 4 vCPU 的尾延迟变差。
- 仍然没做：每 CPU 运行队列、把设备中断分散到多个 CPU、缩小巨锁的范围（现在 5 秒约 320 万次加锁，争用很低）。

## Spring Boot（目标：硬件启动后，所有资源交给 JVM，加载运行一个最小 Spring Boot web 项目）

形态 B 已经满足这个目标：jkern 启动后只有 HotSpot 在 ring 0 管内存、线程和中断，从根盘里读 jar 并启动。

- 项目：`sbmin/`（Spring Boot 4.2.0，`spring-boot-starter-webmvc`，Tomcat 11，一个 `GET /hello`）。构建：`cd sbmin && mvn -o package`（依赖已在本机 Maven 仓库）。
- 镜像：`IMG=out/root-sb.ext4 SIZE=1200M JRE=out/jre-sb REJLINK=1 APP_JARS=sbmin/target/sbmin.jar MODULES=<Spring 需要的模块> rootfs/mkroot.sh`，模块清单同 `/data/jvmos/sbapp/build-sb.sh`（java.desktop、java.naming、java.sql、java.xml、jdk.localedata、jdk.charsets 等）。
- 运行：`DISK=out/root-sb.ext4 SMP=2 MEM=1G NET=user IP=10.0.2.15 NETDEV="user,id=n0,hostfwd=tcp:127.0.0.1:18090-:8080" ./run.sh -Xshare:auto -jar /app/sbmin.jar`。

**第一次运行就能起来，但慢了 10 倍**：`Started Hello in 13.9 s`（宿主 Linux 上 1.4 s）。排查：
1. `jk.stats=3` 每 5 秒有 2800 万到 6300 万次系统调用，新增的系统调用直方图显示全是 `clock_gettime`（228），再按线程分，全部来自 `SeedGenerator Thread`。
2. 原因：根镜像里没有 `/dev/random` 和 `/dev/urandom`（`debugfs mknod` 在 `mke2fs -d` 之后没有生效，`/dev/null`、`/dev/zero` 也一样缺）。Java 的 `SecureRandom` 打不开 `/dev/random`，退回到 `ThreadedSeedGenerator`，用线程互相计时来攒熵，空转烧 CPU。
3. 修法：平台层自己提供这四个伪设备（`syscall.c` 的 `dev_open/dev_read`）：`open` 时在 LKL 里占一个占位 fd，之后对这个 fd 的 read、pread、write、close 都由 jkern 处理，随机数用平台层的 `rnd64`（和 `getrandom` 同源）。不再依赖镜像里的设备节点。`RndTest` 里 `generateSeed` 从 2041 ms 降到 39 ms。

修复后：`Started Hello in 3.4 s`（1 vCPU）、`1.77 s`（2 vCPU），启动到首个响应 4.6 s 和 2.6 s。负载（Java `HttpClient`，客户端本身是瓶颈，所以只看稳定性）：1、8、32 连接约 1.8 k、5.7 k、7.6 k rps，12 万个请求 0 错误，日志里没有 exception。

## 形态 C 不带 Linux：原生文件层（`jk.nolkl=1`、`jkern-c.elf`）

形态 C 的网络早就是 Java 写的，但文件、块设备、VFS 和 ext4 一直靠 LKL（Linux 内核库）。现在平台层自己带了一套，形态 C 启动时不再启动 LKL，也不再链接它。

| | 含 LKL 的 `jkern.elf` | 形态 C 的 `jkern-c.elf` |
| --- | --- | --- |
| 内核镜像 | 15 MB | **120 KB** |
| 根文件系统就绪 | LKL 启动 56 ms，再挂载 | **2–4 ms** |
| 为 LKL 预留的内存 | 96 MiB | 0 |
| 符号表里的 Linux 代码 | 整个内核 | 无（只有几个桩函数，调用即报错） |

**平台层新增**（`kernel/`，合计约 1400 行 C）：
- `blk.c`：virtio-blk 驱动（virtio-mmio legacy）。页粒度（4 KiB）的分散/聚集请求，一次最多 16 页，线程睡眠到设备完成；中断先确认再回收，另有 2 ms 超时兜底，防止边沿中断丢失。
- `ext4.c`：只读 ext4（mke2fs 产出的那一类）：extent 映射、目录（线性扫描，htree 目录也适用）、快慢符号链接；不支持日志回放、inline data、大于 4 KiB 的块。上面是 4 KiB 页缓存（96 MiB 上限，时钟淘汰），未命中时连续预读最多 16 页，同一页的并发读者等同一次加载。
- `fs.c`：VFS 和 fd 表。根 = ext4（只读）；`/tmp` = 内存文件系统（建、写、截断、改名、删除、符号链接、稀疏文件，全部可用）；`/dev` = `null`、`zero`、`random`、`urandom`、`console`。路径解析处理符号链接（上限 40 层）、`..`、挂载点和 `*at` 系列的相对目录 fd。约 70 个文件相关系统调用（open、read、pread、readv、stat、statx、getdents64、readlink、rename、mkdir、fcntl、poll、dup、mmap 的文件后端等）都在这里。
- `lklstub.c` 和 `make jkern-c.elf`：不链接 LKL 的内核镜像；`run.sh` 在形态 C（`JAVADEV=1`）下默认使用它，`NOLKL=0` 可改回带 LKL 的内核。

**不再提供**（调用返回 `ENOSYS`，或由存根应付 JDK 的探测）：pipe、eventfd、epoll、真正的 socket（JDK 初始化时探测用的 AF_INET 和 AF_UNIX 存根 socket、`socketpair` 能创建，但不能收发；形态 C 的网络走 `NioProvider`）、`flock`、`/proc`、`/sys`。根文件系统只读，`/tmp` 在内存里，重启即丢。形态 B 仍用 LKL（它的 TCP 和文件都靠 LKL）。

**验证**（`formc/test/fs-test.sh`）：
- 在虚拟机里遍历整个根目录（138 个文件、47 个目录、69 个符号链接、158 MB），对每个文件算 SHA-256，再对整体算摘要，与宿主机对同一份 staging 目录算出的摘要**逐字节一致**；读取约 330 MiB/s。
- `/tmp`：写 40 MiB 再读回；稀疏写、截断；改名文件和目录树；符号链接；追加；复制；8 线程各写各的；非空目录删除被拒。
- 只读根上写和 mkdir 返回 `Read-only file system`；缺失文件、非目录等错误类型正确；`/dev/*`；文件 mmap 与 read 内容一致；6 线程并发读同一个文件。
- 形态 C 的 Spring Boot 全套（20 项检查）在 `SMP=1`、2、4 通过；配额测试通过；`Stress`（SMP=1、4、8）在 LKL 和原生两种文件层下都通过。

**途中发现并修掉的问题**
1. `openat` 的 `dirfd` 是 32 位的 -100，寄存器里是零扩展的 `0xffffff9c`，按 64 位比较认不出 `AT_FDCWD`，结果 JVM 清理 perfdata 时 `open(".")` 失败，`fchdir` 后再也回不到原目录，`user.dir` 变成 `/tmp/hsperfdata_root`。所有目录 fd 参数统一转成 `int`。
2. JDK 的 `UnixDispatcher` 初始化需要 `socketpair(AF_UNIX)`，补上存根，否则 Tomcat 的连接器起不来。
3. `mkroot.sh` 里 `debugfs mknod /dev/null` 实际建出了名字就叫 `/dev/null`（带斜杠）的根目录项，早就没用了，删掉。
4. 150 个并发连接的测试偶发卡 25–60 秒。排查后确认**与新代码无关**：形态 B（Linux 协议栈）和带 LKL 的形态 C 同样出现，把建连错开 10 ms 后两种形态都不再出现；原因是 QEMU 用户态网络的端口转发在连接突发时丢 SYN。测试改为错开建连（`formc/test/par.sh` 可单独复现）。
5. 把 `NioProvider` 的有效 accept 队列取为 `max(backlog, 1024)`，和 Linux 的 `somaxconn` 一致，避免突发时因为 Tomcat 只要了 100 就丢 SYN。

**还没有交给 JVM 的**：CPU 调度、内存管理、块设备驱动和 ext4 现在都是平台层的 C 代码，网络协议栈和驱动才在 Java 里。把存储也搬进 Java 有一个引导问题（JVM 自己要从文件系统加载），需要把最小的一段留在平台层。

## Spring Boot 跑在形态 C 的 Java 网络栈上（`NioProvider`）

目标：不改 Spring Boot 和 Tomcat，让它们的网络走 Java 写的 `NetStack`，而不是 LKL 的 socket。做法是用 `java.nio` 的 SPI 换掉底层：`-Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider`。

- **`NioProvider`**（`formc/kernel/jkern/kernel/NioProvider.java`）：`ServerSocketChannel`（阻塞和非阻塞 accept）、`SocketChannel`、`Selector`（OP_ACCEPT / OP_READ / OP_WRITE）、`Socket` 和 `ServerSocket` 适配器、主动连接、UDP（`DatagramChannel`）。不支持 pipe、组播。
- **线程模型**：`NetStack` 只在包循环线程上运行。Tomcat 的线程通过每连接的有界缓冲和命令队列（`Kernel.post`）与它交互：
  - 接收：循环把 `c.in` 搬进 128 KiB 的 `rx`，放不下的留在栈里，通告窗口随之缩小（反压）；应用读走数据后发一个命令让循环继续搬并发窗口更新。
  - 发送：写入先进 256 KiB 的 `out`，循环按窗口移进 TCP 发送缓冲，发送缓冲排到低水位时通知"可写"。
  - 选择器的就绪状态由这些缓冲计算；任何状态变化都递增版本号并唤醒等待者。
  - 循环睡眠时用平台调用 1006 `jk_kick` 唤醒（`Sys.kick`）；`loopSleeping` 标志加命令队列的双重检查避免丢唤醒。
- **启动方式**：`-Djkern.main=org.springframework.boot.loader.launch.JarLauncher -cp /app/sbmin.jar --add-modules ALL-SYSTEM -Djkern.apps=/none`，`Kernel` 先起网卡和包循环，再在线程 `jkern-main` 里调用应用的 `main`。LKL 没有网络（日志里 `net none`），所有 TCP 都走 Java。
- **出站连接**：`NioProvider.openSocketChannel()` 现在可用，`SocketChannel.connect`（阻塞和非阻塞，`OP_CONNECT`、`finishConnect`）走 `NetStack.connect` 的主动打开。`java.net.http.HttpClient`（Netty、Jetty 客户端同理）直接可用。需要 `-Djkern.gw=10.0.2.2` 之类的下一跳才能出本网段（`jkern.mask` 默认 255.255.255.0），无路由时 `connect` 抛 `ConnectException`。策略：`-Djkern.main.connect=10.0.2.2:18555,10.0.2.3:*`（`ip:端口`，端口可为 `*`，单独的 `*` 表示任意，空值表示都不许，不设表示不限）；被拒绝的 `connect` 抛 `ConnectException: Permission denied`，日志里有 `connect denied`；出站连接计入 `conns` 配额。测试 `formc/test/connect-test.sh`：Spring 里的 `/fetch` 用 HttpClient 去拉宿主机上的服务：小响应、3 MB（长度和 SHA-256）、1.5 MB 随机体、24 路并发、对端拒绝连接（`ConnectException`）、策略放行与拒绝。限制：只有 IPv4；域名解析见下面的 DNS 一节；`java.net.Socket`/`HttpURLConnection` 走的是 JDK 自己的 NioSocketImpl，不经过 provider，所以仍然连不出去（内核里的 socket 系统调用只是桩）；`bind` 到本地地址、`SO_*` 选项都是空操作。
- **隔离：不是靠给 Spring 套一层 JPMS，而是靠收紧模块图，有实测。** Spring Boot 是 fat jar，拆成自动模块放进子层后自动模块会读取所有模块，层本身不增加隔离；类路径上的未命名模块同样读取一切。真正划边界的是：内核包（`jkern.kernel`）不导出，只有 `jkern.api` 导出，强封装挡住反射和 `privateLookupIn`；`--illegal-native-access=deny` 挡住 FFM 的 `downcallHandle`、`MemorySegment.reinterpret` 和 `System.load`；还有模块图本身。`formc/test/escape-test.sh` 以普通类路径应用的身份（`formc/test/Escape.java`）实测 19 个探针：裸内存（`Unsafe`、`ofAddress().reinterpret()`）、原生代码（FFM 下调 libc、`System.load/loadLibrary`）、内核内部（`Sys.syscall`、`Kernel` 字段、`privateLookupIn`）、JDK 内部（`jdk.internal.misc.Unsafe`、线程内部、`DirectBuffer.address`）、attach、`/dev/mem`、`/proc/self/mem`、写只读根盘、起进程、绑未授权端口。**默认的 `--add-modules ALL-SYSTEM` 下有两个口子是开的：`sun.misc.Unsafe`（任意读写内存，在单地址空间的 ring 0 里就是能写内核）和 `sun.reflect.ReflectionFactory`（不跑构造函数就实例化），都来自 `jdk.unsupported`。** 现在所有形态 C 的启动改用 `formc/modules.sh` 里的 `JK_MODS`（Spring Boot 需要的模块，不含 `jdk.unsupported`、`java.rmi`、`java.scripting`、`jdk.attach`），审计 0 个 open，Spring 套件、配额、授权、存储、出站测试在这个图上全部通过（Tomcat 需要 `java.instrument`，只是引用它的异常类，没有 agent 就没有 `Instrumentation`）。
- **应用把共享资源吃光时内核怎么办**（堆和 CPU；`formc/test/abuse-test.sh`）：
  - 基线（实测）：应用把堆占满，再来 120 个并发下载，内核的主线程抛出未捕获的 `OutOfMemoryError` 死掉，网络从此不通，连把泄漏清掉也恢复不了。现在有两道防线（`Guard`）。**限流**：每 50 ms 看一次上次 GC 之后的存活数据，超过最大堆的 `heap`%（`-Djkern.main.quota=heap:N`，默认 90）就拒绝新连接（RST），降到低 10 个百分点才恢复，已建立的连接照常服务。**紧急储备**：内核预留 6 MiB，自己撞上 OOM 时释放，包循环记一行日志、丢掉这一帧（缓冲照常还回环里）、继续跑；堆恢复后补回储备。`heap-probe.sh` 三种配置都通过：默认和 `heap:80` 时爆发被拒绝、长连接照常服务、清掉泄漏后 0.2 s 内恢复；`heap:100`（关掉限流，让内核自己撞 OOM）时内核记了一次“储备释放”、继续运行、恢复。限制：丢帧发生在 TCP 状态更新中间时那条连接可能状态不一致（靠重传和超时收尾）；限流只管新连接，应用自己的线程照样可以把堆占满。
  - **CPU**：`-Djkern.main.quota=cpu:N` 让整个应用（`jkern-main` 线程和它创建的所有线程）共享 N% 个 CPU（所有 CPU 加在一起），周期 10 ms。调度器里一个“组”：新增系统调用 1007（设置）、1008（加入）、1009（统计），`clone` 继承成员关系，JVM 自己的服务线程（GC、JIT、VM 线程等，按线程名前缀排除）不受限，否则它们被冻结会让整个 VM 在安全点停住。额度按“预留”发放：线程切入或续期时先从组预算里预扣一个时间片，用不完退还，所以多个 CPU 上同时跑的线程合计不会超预算（第一版按事后记账，四个线程同时跑时实测超量约 4 倍，改成预留后每秒的实际占用是 25%/25%/25%… 和 100%/100%/100%…）。`cpu-test.sh`：无配额时 4 个自旋在 4 个 CPU 上并行；`cpu:100` 时 4 个自旋合计恰好一个 CPU（4.0 倍）；`cpu:25` 时变慢 6.6 倍（理论 4 倍，多出来的是时钟中断开销，它也计入额度，所以限的是“占用 CPU 的墙钟时间”，宁少勿多）；限速期间 TCP 建连 0.2 ms，说明内核的包循环不受影响。**组内公平**：被限速的线程都在周期末醒来抢预算，后来的请求线程永远排在自旋线程后面，实测几个自旋线程能让同一个应用的 `/hello` 等到秒级。现在线程被节流时按本周期已用 CPU 量排序醒来（用得越少醒得越早，每 16 ns 用量晚 1 ns，上限 0.5 ms），A/B 对照：同样 3 秒内，有排序服务了 55 个请求，关掉排序只服务了 3 个。限制：只有一个组；公平是“用得少的先走”，不是按权重分配。
  - **小请求不再和占满 CPU 的线程抢预算**：`cpu:25` 每周期 2.5 ms，按 1.25 ms 一份预留，一个周期只够两份；用得少的线程原来只靠早醒不到 0.5 ms 去抢，唤醒路径变快后（7971140）更常抢输，每输一次多等一个周期，实测 `/hello` 出现 300~1100 ms。现在近期用量按周期减半（不再清零），近期用量低于配额 1/8 的线程在预算用完后可以预支下一周期的预算，合计不超过 1/4，下一周期扣回，总量仍不超配额。KVM 上 4 台机器各 4 次启动，最慢的请求从 301~541 ms 降到 50~80 ms（7971140 之前为 180~264 ms）。测试门槛从 1000 ms 收紧到 300 ms，对比工具 `tests/fair-probe.sh`。
  - **自旋循环会冻住整个 VM，包括内核（限速之外的更大问题，实测）**：HotSpot 用 Serial GC 时默认不在计数循环里放安全点轮询，所以应用一个线程的紧循环会让所有安全点（GC、去优化……）一直等下去，而包循环也是一个 Java 线程，一起停。实测 4 个线程自旋时 `System.gc()` 要等 1.99 s（没有配额），`cpu:25` 时 34 s，因为限速把循环拉长了 4 倍以上。形态 C 的所有 JVM 现在带 `-XX:+UseCountedLoopSafepoints -XX:LoopStripMiningIter=100`（在 `formc/modules.sh` 的 `JK_JVMFLAGS` 里）：同样的场景到达安全点是 47 µs（无配额）和 20 ms（cpu:25），`System.gc()` 0.08 s 和 0.14 s。`formc/test/safepoint-test.sh` 断言带参数时快、不带参数时仍然慢（防止以后有人去掉参数而测试不再证明什么）。限制：参数只覆盖 JIT 编译的计数循环；一个很长的 `System.arraycopy`/`Arrays.fill` 之类的内部操作、或者一个卡在 JNI 里的线程，仍然会让安全点等到它结束。
  - **看门狗：对付参数覆盖不了的卡死**（`formc/test/stall-test.sh`）：包循环是 Java 线程，安全点期间它和任何 Java 看门狗线程一起被停住，所以看门狗必须在 JVM 之外。HotSpot 的 VM 线程是原生线程，安全点期间照常运行：`-XX:+SafepointTimeout -XX:SafepointTimeoutDelay=N`（`JK_STALL_MS`，默认 3000）在安全点 N ms 还没到达时，点名没到达的线程（线程名、内核 tid、已用 CPU），再配合 `-XX:+AbortVMOnSafepointTimeout` 中止整台 VM。这是唯一的出路：一个到不了安全点的线程不能被安全地停掉（JVM 认为它还在 Java 里，安全点永远等它），只能失败停机；`formc/test/supervise.sh` 在 VM 以非零状态退出时重启，持久存储（`jkern.api.Store`）里的数据重启后还在。端到端实测（`/wedge`：一个 int 计数循环，循环体里是 `Math.sin`，关掉计数循环参数后 JIT 不放轮询）：4 个线程卡住，之后任何 GC 请求都等不到安全点；看门狗 2 s 后点名 `http-nio-8080-exec-*` 并中止；监督脚本重启；新 VM 在卡死开始后 8.3 s 恢复服务，卡死前写入的值还在。以上三个参数都在 `formc/modules.sh`（`JK_LOOPFLAGS`、`JK_WATCHDOG`、`JK_JVMFLAGS`）。限制：中止是整台 VM 的失败停机，所有连接断开，正在处理的请求丢失，应用要做成崩溃安全的（有 `Store` 可用）；只管“到达安全点”这一种卡死，一个线程死循环地占着一个锁而别的线程都在等它，看门狗看不到；没有 JIT 的情况下（解释器）循环总是有轮询。**注意长整型循环**：C2 会把 `long` 计数循环拆成嵌套的 int 循环，每约 2^31 次迭代才轮询一次，所以不带计数循环参数时典型的 `long` 自旋最多让安全点等约 2 s，不是无限；真正长时间不轮询的是循环体很贵的 int 计数循环（`/wedge`，约 55 s），这也是看门狗阈值不能设得比正常的几秒更小的原因。
  - 测试内核自己是否响应，用的是包循环的“投一个命令到它跑起来”的延迟（`-Djkern.looplat=true` 的内核探针）：限速期间最长 14.5 ms。之前我用过“TCP 建连时间”，那是无效指标：QEMU 的端口转发在宿主侧立刻接受连接，之后才去连客户机，测的不是内核。
  - **没有挡住的**：任何类路径代码都能 `System.exit`/`Runtime.halt` 停掉整个内核（没有 SecurityManager 了）；堆是共享的，应用能把堆占满（内核现在不会因此死，见上，但应用自己的请求会失败）；`jdk.management` 提供的 `HotSpotDiagnosticMXBean` 可以改可管理的 VM 选项；Spring 和内核在同一个 JVM、同一个地址空间里，隔离靠的是语言层，不是硬件。所以这里要承认的结论是：对 fat jar 应用，能保证的是“不能碰硬件和内核内部”，不是“不能互相影响”；要后一种保证，应用得写成 `jkern.apps` 的模块（独立层、Caps 对象、可停机配额）。
- **持久存储 `jkern.api.Store`**（Java 管理的第二块盘）：`DATA=file ./run.sh ...` 给虚拟机挂第二块 virtio-blk（不做 snapshot），平台层把它整块交给 Java（不进 C 的块层）。`VirtioBlk` 是 Java 写的 virtio-mmio 驱动（同步、一次一个请求、支持 flush），`LogStore` 是日志结构的 KV 存储：盘分两个半区，活动半区有头扇区（代数、起始序号、CRC）加一串扇区对齐的记录（魔数、类型、序号、CRC）。`put`/`delete` 先写记录、再 flush、再返回，所以返回后的数据在掉电后一定还在；挂载时重放到第一条撕裂、损坏或序号不连续的记录为止。日志满了做压缩：把活数据写进另一个半区，flush 后才写那个半区的头，在此之前旧半区一直是权威。应用代码（包括 Spring）用 `Store.system().put/get/delete/keys`，样例 `sbmin` 的 `/kv/{key}` 就是这样。策略：`-Djkern.main.store=off` 禁止主类使用（`SecurityException`），`-Djkern.main.quota=store:50k` 限制活数据字节数。
  - 测试：`formc/test/store-unit.sh`（宿主机，内存盘加故障注入：3000 次在随机写入处掉电、未 flush 的扇区随机保留一部分，其中约 500 次发生在压缩之后；每次恢复后已确认的写入全在、没有凭空多出的内容、恢复后还能继续写）；`formc/test/store-test.sh`（VM）：重启后数据一致，3 轮对整台虚拟机 `kill -9`（每轮约 1200 次已确认写入全部完好），`store=off` 和 `store:50k` 的策略。
  - 数字：每次持久写 4 KiB 约 2.5 ms（NVMe 上；单次 4 KiB 写加 fsync 在宿主机 sda2 上就要 38 ms，用该盘时 Store 同样 38 ms，说明耗时全在宿主机），读 1.1 ms（经过 HTTP），挂载 5 ms。
  - 限制：键最长 255 字节，值最长 16 MiB，值整个读进内存；一次一个请求，没有队列深度；单写者全局锁；压缩期间写会阻塞；只实现 virtio-mmio 传统接口；盘没有版本迁移，换格式要重建；元数据在内存里，键数受堆限制；没有事务（只有单个键的原子性）。
- **UDP 和 DNS**（`NetStack` 的 UDP 层、`NioProvider.Dgram`、`DnsProvider`；测试 `formc/test/dns-test.sh`，宿主机上起假的 DNS 服务器和回显服务器）：
  - **UDP**（`NetStack.udpBind/udpSend`，`NioProvider.openDatagramChannel`）：`DatagramChannel` 的 `bind`、`send`/`receive`、`connect`/`read`/`write`、`Selector`（OP_READ/OP_WRITE），阻塞和非阻塞。收到的数据报按通道排队（128 KiB、512 个，满了丢，和真网卡一样），发出的数据报去 ARP 解析下一跳，没解析出来的最多排 8 个等 ARP 回复。UDP 校验和收发都做；一个端口没人监听时回 ICMP 端口不可达。不分片（负载上限 1472 字节，超过抛 `SocketException: Message too long`，收到的分片丢弃）。策略沿用现有的：`connect=` 约束 `send`/`connect` 的目的地（`SocketException: Permission denied`），`grant=` 约束 `bind` 的端口（`BindException`，TCP 和 UDP 共用同一份端口清单）；`-Djkern.main.udp=N` 限制同时打开的 UDP 通道数（默认 64）；内核侧 UDP 端口表上限 512，发送路径上每通道最多 256 个在途数据报（再多就丢，不堆积内存）。测试：1、512、1472 字节回显逐字节一致，已连接通道的回显，入站数据报（QEMU `hostfwd=udp`）和回给发送者的应答，关闭后端口可再绑，对一个没人监听的端口灌 30000 个数据报后 VM 仍然服务。
  - **DNS**（`DnsProvider`，注册为 JDK 的 `InetAddressResolverProvider`，`module-info` 里 `provides`）：`InetAddress.getByName`、`HttpClient`、JDBC 驱动等不经过 glibc 就能解析域名。`-Djkern.dns=10.0.2.3,10.0.2.2:5353` 指定服务器（`ip[:端口]`，按顺序试，不设则整个解析走 JDK 自带的、在形态 C 上上不了网的解析器）；`-Djkern.main.dns=off` 不让应用解析域名（`connect=`/`grant=` 对解析出的地址照常生效）。只查 A 记录；在一个应答里跟随 CNAME 链（记录顺序无所谓）；每台服务器试两次（1 s、2 s）；SERVFAIL 换下一台；事务号和源端口随机，应答必须来自被问的服务器地址和端口、重复同一个问题，否则忽略（测试里有伪造应答：错事务号、错问题）；缓存按 TTL（夹在 5 s 到 5 min），NXDOMAIN 缓存 5 s，服务器全部不应答不缓存。没有点的名字（`localhost`、主机名）交给 JDK 自带的解析器，行为不变。测试：A 记录、多地址、20 个地址、CNAME 链倒序、NXDOMAIN、丢第一个查询后重试（1 s）、伪造应答、第一台 SERVFAIL 第二台应答、TTL 过期后重新查询、无效域名、`HttpClient` 用域名取一个 5000 字节的页面、UDP 发到域名、策略（`connect=`/`grant=`/`dns=off`），以及用 slirp 的解析器（10.0.2.3）解析 `example.com`。
  - 限制：只有 IPv4（不发 AAAA；只要 IPv6 的查询得到 `UnknownHostException`）；反向解析不支持（`getHostName()` 返回地址本身）；应答被截断（TC）时没有 TCP 回退；没有搜索域；`java.net.DatagramSocket`/`MulticastSocket` 走 JDK 自己的实现，不经过 provider，所以用不了（`DatagramChannel.socket()` 抛 `UnsupportedOperationException`）；JDK 在解析器之上还有自己的地址缓存（默认 30 s），所以改 DNS 记录后应用最长要 30 s 才看到（`-Dsun.net.inetaddr.ttl`）。
- **PCIe 和 NVMe 磁盘**（`Pci.java`、`Nvme.java`，平台调用 1010；测试 `formc/test/nvme-test.sh`）：持久存储（`jkern.api.Store`）的数据盘现在可以是 PCIe 上的 NVMe 控制器，驱动全在 Java 里。
  - **PCI 枚举**（`Pci`）：通过 ECAM（`-Djkern.pci.ecam`，默认 0xe0000000，QEMU microvm 的位置；真机上它来自 ACPI 的 MCFG 表，还没解析）扫描总线 0，按类代码找设备（`0x010802` = NVMe）。微命令行启动没有固件，没有人分配过 BAR，所以 `Pci.enable` 自己探测 BAR 大小并从主桥的内存窗口（`-Djkern.pci.mmio`，默认 0xc0000000:0xe0000000）分配地址，已经分配过的 BAR 原样保留；然后打开内存解码和总线主控。
  - **MSI-X**：平台新增 `jk_msi_alloc`（调用 1010）：分配一个中断向量（0x80 起），登记成一个没有 MMIO 基址的 jdev，返回 `{设备序号, MSI 地址 0xfee00000, MSI 数据 = 向量}`；Java 把它写进设备的 MSI-X 表第 0 项并打开 MSI-X。等中断的方式和 virtio 一样（`Sys.irqWait`）。设备没有 MSI-X 时驱动退回轮询。
  - **NVMe 驱动**（`Nvme`）：控制器复位和初始化（CAP.TO 超时）、admin 队列、Identify（MDTS、易失写缓存、命名空间 1 的块数和 LBA 大小）、一对 I/O 队列（深度 64）、读/写/Flush，PRP 数据传输（超过两页用 PRP 列表），按 MDTS 和 256 KiB 缓冲拆分；LBA 512 和 4096 字节都支持（4096 时 512 字节粒度的写做读-改-写）。同一时刻只有一条命令在飞。`-Djkern.store.dev=nvme|virtio|auto` 选数据盘（auto：有 virtio-blk 数据盘就用它，否则找 NVMe）。
  - **QEMU 上的机器**：QEMU 8.2 的 microvm 只有在 `acpi=on` 时才有 `pcie=on`。`run.sh` 里 `DATABUS=nvme`（`NVME_LBA=4096` 给 4 KiB 块）会换成这个机器；ACPI 机器不再把 `virtio_mmio.device=` 放进内核命令行，所以平台层（`fs.c`）在命令行里没有设备时按固定地址探测 24 个 virtio-mmio 传输（0xfeb00000 + 0x200·i）。**一个坑**：开了 PCIe 之后 QEMU 把这些传输接到 IOAPIC 的 GSI 16+i 而不是 5+i（`run.sh` 传 `jk.virtio_irq_base=16`），猜错了网络中断一个都收不到，系统靠超时轮询照样能跑，只是每个请求慢 20 ms（我先是在存储测试里看到“读一个 4 KiB 要 21 ms”才查到的），所以 `nvme-test.sh` 专门断言 `/hello` 在这台机器上 < 6 ms。
  - **测试**：自测（`-Djkern.nvme.selftest=true`，会破坏盘内容，只能用于专用盘）：600 次 512 字节到 1.5 MiB 的随机读写对照内存副本（覆盖 PRP 列表、传输上限拆分、4 KiB 块的读-改-写），再逐字节比对整个 16 MiB 区域；223 MiB 约 3.5 s（约 60 MiB/s，单命令在飞，主要是仿真开销），4 KiB 顺序读 80 µs 一次，每个命令一次 MSI-X 中断；512 和 4096 字节块各跑一遍。然后在 NVMe 上跑完整的 `store-test.sh`（重启后数据一致、3 轮 kill -9 的整机崩溃每轮一千多个已确认写入全部完整、store=off 拒绝、配额）：每次持久写入（带 Flush）2.6 ms，读 1.0 ms。
  - 限制：只有 QEMU 的 NVMe 上验证过，没有在真盘上试过；队列深度 1、一对 I/O 队列、命名空间 1、超时后不做控制器复位（报错，之后的命令可能还会失败）；总线 0 以外的设备（桥后面的）不扫描也不配置；真机上还需要：MCFG 解析、BAR 区域不能和固件分配的冲突、给 MMIO 页设成不可缓存（QEMU/KVM 下由 EPT 保证，真机要在页表里设 PCD）、IOMMU 打开时的 DMA 映射。根文件系统也可以放在 NVMe 上，见下一条。
- **从 NVMe 启动根文件系统**（`kernel/pci.c`、`kernel/nvme.c`；测试 `formc/test/nvme-boot-test.sh`）：平台层有自己的一份 PCI 枚举和 NVMe 驱动（只读，页粒度，最多 32 条命令在飞，MSI-X 向量 0x70，PRP 列表，512 和 4096 字节块），`blk_read_pages` 在 NVMe 启用时转给它，上面的 ext4 和页缓存不变。选盘：`jk.root=nvme` 强制用 NVMe（这时 virtio-blk 盘都归 Java）；不带它时没有 virtio 根盘才找 NVMe。`run.sh` 里 `ROOTBUS=nvme`。
  - **两个驱动分工**：内核先扫总线 0 并给**所有**设备分配 BAR，Java 的 `Pci` 只看到已分配的 BAR（两个分配器不会撞）；内核用第一个 NVMe 控制器，系统调用 1011 告诉 Java 是哪一个，Java 驱动跳过它，用下一个控制器做存储。
  - **测试**：512 和 4096 字节块，数据盘分别在 virtio 和 NVMe 上：内核根盘是 NVMe、Spring 提供服务、存储可用、两个控制器时内核用 00:01.0 而 Java 用 00:02.0；整个根镜像逐文件摘要（`fs-test.sh`）、Spring 套件、存储测试（含 kill -9）都在 NVMe 根盘上通过。
  - 限制：只读；仍然是靠 QEMU 的直接内核启动（`-kernel`）把 jkern 装进内存，**不是从 NVMe 盘上引导内核**（那需要引导扇区或 UEFI 应用）；只在 QEMU 上验证过。
- **数据盘保护**（`formc/test/disk-guard-test.sh`）：存储层以前把任何没有 jkern 头部的盘当成空盘直接格式化；在真机上这会毁掉它找到的第一块盘。现在只在盘是空的时候才创建存储（首 1 MiB、中点起 1 MiB、末 1 MiB 全零，覆盖分区表、文件系统超级块和备份 GPT），否则拒绝写入；`-Djkern.store.format=true` 显式覆盖。NVMe 自测同样只在空盘上运行。测试：带 ext4、GPT、只有末尾有数据的盘在 virtio 和 NVMe 上都逐字节不变。限制：这是启发式检查，数据只在其他位置的盘仍会被当成空盘，所以真机上应当只给 jkern 专用的盘。
- **UEFI 启动**（`run-uefi.sh`，`formc/test/uefi-test.sh`）：OVMF 固件 → GRUB（EFI）→ multiboot2 装载 jkern，根文件系统作为引导模块整个放在内存里，不接任何盘。CPU 列表和 PCI 配置空间地址从 ACPI（MADT、MCFG）读，不再写死；设备寄存器映射到用户空间之上的非缓存窗口。新增 Java 的 virtio-net PCI 驱动（1.0 接口，MSI-X），和 virtio-mmio 驱动共用收发环。q35 机器上 Stress（1/4/8 CPU）和 Spring Boot 全套检查通过。限制：只在 QEMU/OVMF 里验证过；没有真机网卡（RTL8168）驱动。
- **真机前置：时钟、屏幕、U 盘镜像**（`mkusb.sh`，`formc/test/usb-test.sh`）：
  - 没有 kvmclock 时用 ACPI PM 定时器（或 PIT）校准 TSC，时间取自 CMOS（按 UTC 解释）；支持没有 x2APIC 的 CPU（xAPIC 模式，Ryzen 2700X 就是这一类）；修掉了 TSC 时间换算约 80 分钟后溢出的问题。
  - multiboot2 帧缓冲上的文本控制台（24/32 位，写合并映射），串口输出同时显示在屏幕上；多个 CPU 同时崩溃时只让第一个打印。
  - `./mkusb.sh [java 参数]` 生成 `out/jkern-usb.img`（GPT + FAT32 EFI 分区，约 300 MiB，不需要 root 和 mtools）。用任意“按原始镜像写入”的工具（Windows 上 Rufus 的 DD 模式）写进 U 盘，关闭 Secure Boot，从 U 盘启动。默认跑 Stress 自检，结束后停在屏幕上，按电源键关机。整个过程不访问机器上的任何盘和网络。
  - 只在 QEMU/OVMF 里验证过（含“无 kvmclock、无 x2APIC、无 TSC-deadline”的虚拟 CPU 和模拟 U 盘），没有在任何真机上启动过。最多用 32 个 CPU。
- **PCI 桥、多核、IOMMU**（`formc/test/uefi-test.sh`、`iommu-test.sh`）：沿 PCI 桥扫描后面的总线（总线号和 BAR 用固件配好的，不自己改）；有固件时只配置驱动实际要用的设备；CPU 上限 8 → 32（QEMU 测到 16）。启动时从 ACPI 找到 Intel / AMD IOMMU，固件开着就关掉（`jk.iommu.test=1` 仅供测试：先把它开成全部拦截）。测试：网卡、根盘、数据盘各在一个根端口后面；两种 IOMMU 开着时能关掉并启动，对照组（不关）读不到盘。
- **仍缺**（真机方面）：RTL8168 网卡驱动（QEMU 没法验证）；物理内存上限 64 GiB；多 PCI 段和热插拔不支持。以上全部只在 QEMU 里验证过。
- **4 GiB 以上的内存**（`formc/test/mem-test.sh`）：用户地址空间起点从 4 GiB 挪到 64 GiB，下面全部恒等映射物理内存（4 GiB 以上用 1 GiB 大页，CPU 不支持则仍只用 4 GiB），"虚拟地址 = 物理地址"的前提不变；最多用到 64 GiB。测试：12 GiB 虚拟机（直接启动和 UEFI）可用 12 GiB 左右，8 GiB Java 堆写满后逐字校验无错。代价：Java 堆不能再放在 32 GiB 以下，压缩指针改用非零基址。
- **网络库和框架兼容**（`netcompat/`，`formc/test/netcompat-test.sh`）：Netty（服务端、客户端、UDP）、Vert.x、Jetty、Undertow、Reactor Netty（Spring WebFlux 底层）、JDK HttpServer/HttpClient/HttpURLConnection、`java.net.Socket`/`DatagramSocket`、H2 的 JDBC over TCP，客户机内自测 15 项全过，外部可访问。为此补了：回环（127.0.0.0/8 和本机地址）、`java.net.Socket`/`ServerSocket`/`DatagramSocket`（经 JDK 的实现工厂接到 Java 协议栈，端口授权和配额照样生效）、`Pipe`、`DatagramChannel.socket()`、`NetworkInterface`（SIOCGIF* ioctl）、绑定 127.x 的端口拒绝外部连接；修了非阻塞连接在 `finishConnect()` 前就报 `isConnected()` 的问题（Netty 客户端因此收不到数据）；应用的空闲长连接从 120 秒改为 1 小时（`jkern.tcp.idleSec`），否则连接池会被切断。自动设置 `io.netty.transport.noNative=true`。限制：IPv6、组播不支持；回环连接看到的对端地址是 127.0.0.1。
- **常用库的平台需求**（`appcompat/`，`formc/test/appcompat-test.sh`）：文件、文件锁、mmap、WatchService、HTTPS、GBK/多语言、管理接口和 `/proc`、Logback 滚动日志、H2、SQLite（运行时解包的 JNI 库）、Hibernate、Lucene、Caffeine、Disruptor 等 23 项，在普通 Linux 和 jkern 上都通过。为此补了：可写的 `/data`（工作目录和 `user.home`）、tmpfs 文件的共享 mmap、inotify、pipe/socketpair 和可阻塞的 poll、进程/线程 CPU 时间、合成的只读 `/proc`、`flock`；修了一个启动子进程会让整个 JVM 崩溃的问题（现在 `ProcessBuilder` 正常报错，没有多进程）。运行时镜像增加 `jdk.localedata`、`jdk.charsets`。
- **`/data` 持久化**（`formc/test/persist-test.sh`）：给虚拟机一块扇区 0 以 `JKDATA01` 开头的 virtio 盘（`printf JKDATA01 | dd of=data.img conv=notrunc`，`VOL=data.img ./run.sh ...`），`/data` 的内容就能跨重启保留。盘上是日志，内存里是缓存：每次提交是带 CRC 的完整事务，`fsync`/`fdatasync`/`msync`/`sync`、每秒一次的后台线程和正常关机都会提交；盘分两半，一半写满就向另一半写全量快照。验证过：`kill -9` 后已 fsync 的数据不丢，H2、SQLite、改名、删除、截断、符号链接、mmap 写入都正确，小盘上反复压缩正确；没有标记的盘不会被读写（仍可给 Java 键值存储用，两块盘可同时挂）。限制：容量受内存和半块盘限制；fsync 是整个 `/data` 的提交，写得多时延迟较高；只支持 virtio-blk，还没有 NVMe 数据盘。
- **`/data` 的容量**：有数据盘时是盘的一半减去约 1/16 的余量（`df`/`getUsableSpace` 按此报告，写满返回 `ENOSPC`），不再受内存限制。没改过的页在内存紧张时丢掉，用到时从盘上读回；写得比盘快的一方会等提交。`formc/test/bigdata-test.sh`：1 GiB 内存的虚拟机写 1.2 GiB，随机读写、截断、删除打开中的文件、日志整理、重启后校验。**仍常驻内存的**：被 `mmap` 过的文件、目录和文件名、没有数据盘时的全部内容、`/tmp`。旧格式的盘能读，第一次提交时改写成新格式（之后旧内核读不了）。
- **服务端软件**（`serverapps/`，`formc/test/serverapps-test.sh`）：嵌入式 Kafka（KRaft，生产和消费）、ZooKeeper、gRPC、Tomcat、RocksDB、HSQLDB、Quartz、JFR 录制、Jackson，9 项全过。为此模块清单加了 `java.rmi`、`java.scripting`、`java.compiler`、`java.security.sasl`、`jdk.security.auth`、`jdk.net`（`jdk.unsupported` 仍排除），镜像加了 JNI 库常用的 `libstdc++`、`libgcc_s`、`libz`。修了一个丢数据的问题：两端都关闭连接后，还没被应用读走、超出缓冲上限的数据会丢失或让读方卡住。
- **GC、监控代理、停机**：G1、Parallel、Serial、Shenandoah、ZGC（补了 `memfd_create`）都能用；`-javaagent` 可用，OpenTelemetry Java agent 2.21 不改任何东西就能采到各框架的追踪。`GRACEFUL=1` 时串口按 Ctrl-C，内核给应用发 `SIGTERM`，shutdown hook 会执行、`/data` 落盘后停机，再按一次强制停。
- **并发连接与长时间运行**：阻塞读写改为按连接唤醒（原来是全局唤醒，建连耗时随连接数平方增长），连接表上限 4096 → 65536（`jkern.tcp.maxConns`）；`formc/test/many-test.sh` 量得 10000 条同时打开的连接 0.7 秒建完、3 轮往返 0.9 秒。`formc/test/soak-test.sh` 反复建连、读写文件、mmap、监视、起线程，查出并修了一个内核泄漏（退出的线程从不释放），修后内核占用稳定。
- **`/data` 放在哪里**：virtio 或 NVMe 磁盘，整盘或 GPT 的一个分区。整盘/分区开头 8 字节是 `JKDATA01` 才会使用，读写被限制在这个范围内，其他内容只读不写（`formc/test/vol-test.sh` 逐字节比对分区外的数据，含 UEFI + PCIe 桥后面的 NVMe）。NVMe 默认不探测，要加内核参数 `jk.data=nvme`（`run.sh` 用 `VOL=文件 VOLBUS=nvme`；USB 镜像用 `EXTRA=jk.data=nvme ./mkusb.sh …`）。没有标记的 NVMe 控制器会停掉后交给 Java。给分区打标记会覆盖该分区开头，务必先确认分区号：`printf JKDATA01 | dd of=/dev/<分区> conv=notrunc`。
- **作为服务器运行**（`formc/test/server-test.sh`）：
  - `-Djkern.ip=dhcp`：地址、掩码、网关、DNS 来自 DHCP（手工给的 `jkern.gw/mask/dns` 优先），到期前续租。运行中不能换地址：服务器拒绝续租时只记日志，需要重启。
  - `-Djkern.ntp=ip[:port]`（或 DHCP 下发）：启动时和之后每 10 分钟校时，直接跳变，不做平滑调整。
  - 管理端口（默认关闭）：`-Djkern.admin.port=9900 -Djkern.admin.token.sha256=$(printf %s "$TOKEN" | sha256sum | cut -c1-64)`。`GET /health` 不需要 token；其余要 `Authorization: Bearer $TOKEN`：`/info /threads /histogram /log`、`POST /gc /shutdown`，`/heapdump` 另需 `-Djkern.admin.heapdump=true`。只传哈希，应用读得到哈希但推不出 token。**是明文 HTTP**：只放在内网，token 用长随机串。`/log` 只含 JVM 里的输出，不含平台层的 `kprintf`。
  - `jk.reboot=1`（内核参数）：异常退出（含 panic）后 3 秒重启整机；正常退出仍然停机。真机上还没有硬件看门狗，死锁不会触发重启。
- **内存归还宿主机**：`BALLOON=1`（virtio-balloon 空闲页上报）。客户机里空闲超过一轮扫描（约 2 秒）的 64 KiB 块交给宿主回收，不用任何指令；`formc/test/balloon-test.sh` 里 VM 占用在释放 1.2 GiB 后从约 1570 MiB 降到 230 MiB，没有该设备时不下降。JVM 自己什么时候把堆还回来取决于 GC 参数（`System.gc()`、`-XX:G1PeriodicGCInterval=…`）。目前只支持 virtio-mmio。
- **和 jvmos 一起用**（`formc/test/jvmos-test.sh`）：`/data/jvmos` 的客户机 agent 原样加 `-javaagent` 即可，`STAT`/`MEM`/`RECLAIM`/`DCMD` 从宿主经端口转发可用，`RECLAIM` 后内存经 balloon 回到宿主。节点代理 `broker.py` 本身还没有接上试过。
- **启动期开端口的 Java agent**（如 `jmx_exporter`、jvmos agent）：`run.sh`/`run-uefi.sh` 发现命令行里有 `-javaagent` 时自动在最前面加 `-javaagent:/formc/jkern-net.jar`，先把网络拉起来。
- **组播（IPv4，IGMPv2）**：`MulticastSocket` 和 `DatagramChannel.join`，多个套接字可以共享端口。`formc/test/multicast-test.sh` 起两台 jkern VM，JGroups 和 Hazelcast 用默认配置各自组成两节点集群。不支持按来源过滤（`block`、带 source 的 `join`）。QEMU 的 user 网络不转发组播，跨 VM 要用桥接或 socket 网络。
- **IPv6**（默认开启，`-Djkern.ip6=off` 关闭）：链路本地地址、邻居发现、ICMPv6 ping；全局地址取自路由器通告（SLAAC），或 `-Djkern.ip6=fd00::1/64 -Djkern.gw6=…` 手工指定；TCP/UDP 与 IPv4 共用同一套状态机（机内用 `240.0.0.0/4` 的代号表示对端，只在收发帧时转换）。监听端口同时接受 IPv4 和 IPv6（**管理端口也一样**）。DNS 在有全局地址时同时查 AAAA。`formc/test/ipv6-test.sh`：两台 jkern 互通，以及经 QEMU user 网络与宿主机通信。没做：扩展头和分片（丢弃）、应用层 IPv6 组播、隐私地址、`NetworkInterface` 不列出 IPv6 地址（容器里会列出，见「容器里的 IPv6」）；不同的对端地址超过 4096 个后会复用没有连接的代号。RDNSS 不支持。
- **部署与配置注入**（`mkapp.sh`，`formc/test/deploy-test.sh`）：应用不用做进根镜像。`./mkapp.sh -o app.img -c application.properties -s token -e env app.jar -- -Xmx512m` 生成**应用盘**（一个 ustar 包：`jkern.conf` 是 Java 参数文件，加 jar、`config/`、`secrets/`、`env`），`APP=app.img ./run.sh ...` 接上；启动时解到内存里的 `/deploy`。换版本或改配置 = 换一张应用盘再重启，根镜像不变。整盘或 GPT 分区；NVMe 加 `APPBUS=nvme`（内核参数 `jk.app=nvme`）。`env` 里的行成为环境变量，不像命令行那样打印到启动日志；盘上是明文，要当密钥保管。包损坏时停机，不启动。没做：从网络上传新版本、签名校验、UEFI 引导模块方式。
- **GC 停顿对网络的影响**（实测，`formc/test/gc-test.sh [秒]`；对照的 Linux 客户机用 `formc/test/linux-guest.sh` 构建）：同一个回显服务、同样的 JVM 参数和虚拟网卡，2 vCPU，每组压 60 秒，在网卡处抓包算 ACK / 握手等待时间。单位 ms，都是最大值，格式为 jkern / Linux：

  | GC（存活数据） | 停顿 | 数据 ACK | SYN 应答 | 请求往返 | 新连接 |
  |---|---|---|---|---|---|
  | ZGC（300M） | <1 | 4 / 12 | 2 / 0 | 66 / 64 | 65 / 36 |
  | G1（100M） | 22 / 19 | 18 / 24 | 17 / 0 | 19 / 64 | 24 / 19 |
  | G1（500M，jkern 三次） | 158–180 / 179 | 188–225 / 70 | 139–221 / 0 | 206–227 / 219 | 141–225 / 186 |
  | Parallel（500M） | 166 / 175 | 167 / 48 | 150 / 1 | 167 / 179 | 152 / 159 |
  | Serial（900M） | 368 / 379 | 371 / 59 | 361 / 1 | 372 / 382 | 364 / 353 |
  | Serial（1.7G） | 681 / 696 | 680 / 77 | 652 / 0 | 683 / 699 | 655 / 680 |

  - 应用层看到的延迟两边一样：请求和新连接都要等应用线程，应用在停顿时谁的协议栈都帮不上。
  - 差别在传输层：jkern 的 ACK 和握手应答跟着停顿走，Linux 内核在停顿期间照常应答（数据 ACK 的几十毫秒是延迟 ACK）。
  - 超过 200 ms（Linux 对端的最小重传超时）的停顿，在真实网络上预计会引起对端重传和拥塞窗口收缩。**没有测到**：这里的对端是 QEMU slirp，不是真的 Linux 协议栈，重传数全是 0。真网卡接收环写满丢包、高带宽接收同样没测。
  - 结论：暂不把收包/ACK 挪到 C。停顿敏感的应用显式选 G1 或 ZGC（HotSpot 在少于 2 个 CPU 或内存小于约 1.8 GB 时默认选 Serial）。
  - 实验顺带发现并修掉一个缺陷：堆保护把 Young GC 后的占用当成存活数据，G1 下会误拒新连接（g1-large 每分钟约 20 个 RST）。现在超过阈值时先另起线程做一次 Full GC 核实（最多每 10 秒一次）。
- **端口授权和连接配额**（只约束主类走 `NioProvider` 的网络）：`-Djkern.main.grant=8080,9090` 只允许绑这些端口（空值：一个也不允许；不设该属性：不限制，保持原行为）；`-Djkern.main.quota=conns:N` 限制同时存活的 TCP 连接数，超出的 SYN 回 RST（与 `Service` 的配额一致；accept 队列满仍是静默丢 SYN）。被拒绝的 `bind` 抛 `BindException`，内核日志里有一行 `bind denied`。`formc/test/grant-test.sh`：未授权端口时 Tomcat 起不来；授权 8080 加 `conns:4` 时 8 个连接恰好服务 4 个、拒绝 4 个，连接关闭后名额归还。暂不支持 `rate`、`cpu` 等其他配额键（给了会在日志里提示未生效）。

**测试**（`formc/test/spring-run.sh c|b [SMP]`，同一套检查对形态 B 和形态 C 都跑）：`/hello`；0 到 1 MiB 共 7 种大小的下载逐字节校验；32 MiB 下载 SHA 匹配（约 90 MiB/s，形态 B 约 75 MiB/s）；0 B 到 24 MiB 的 POST，服务端算出的长度与 SHA 匹配（约 150 MiB/s）；单连接 2000 个 keep-alive 请求；客户端停读 1.5 s 的 6 MB 下载；20 个客户端中途 RST；150 个并发连接各下载 200 KB；50 个空闲连接不影响服务。SMP=1、2、4 都通过，SMP=1 连跑 8 次、SMP=2 连跑 3 次无失败。

| Spring Boot `/hello`（Java `HttpClient`，2 vCPU） | 1 连接 | 8 连接 | 32 连接 |
| --- | --- | --- | --- |
| 形态 B（Tomcat 走 LKL socket） | 1.8 k rps | 5.5 k | 7.1 k |
| **形态 C（Tomcat 走 NioProvider + NetStack）** | 1.7 k | **14.6 k** | **16.7 k** |

启动：`Started Hello in 1.7 s`（2 vCPU），首个响应约 2.6 s，两种形态一致，宿主 Linux 上是 1.4 s。客户端本身也占 CPU，所以只作相对比较。

**途中发现并修掉的问题**
1. **每个请求多出 22 ms**：响应命令在循环里排在 `nic.flushTx()` 之后，帧排进了发送队列却要等下一轮（`irqWait` 的 20 ms 超时）才通知网卡。用事件时间戳（`-Djkern.nio.trace=true`）定位到 `flushed` 到下一个请求之间正好 20.5 ms；命令执行完立即 `flushTx()`。单连接 keep-alive 延迟 p50 从 21.6 ms 降到约 1.1–1.8 ms。
2. **Nagle**：栈里有一条"有数据在途时不发小段"的规则，遇到 Linux 客户端的延迟 ACK 会停顿；Tomcat 本来就设 `TCP_NODELAY`，所以去掉了（这条规则不是 22 ms 的原因，但它是一个真实的隐患）。
3. **accept 队列满时回了 RST**：150 个同时到达的连接超过 Tomcat 的 `acceptCount`（100）时，多出来的 SYN 被我们 RST，客户端看到 `ConnectionReset`（`SMP=1` 下 6 次里出现 1 次）。改成和 Linux 一样悄悄丢弃 SYN，让客户端重传；配额拒绝仍然回 RST。
4. 测试里原来的"4 KiB 接收缓冲"慢读者在 Linux 回环（MSS 64 KB）上会因糗窗口避免卡在持续定时器上，与本栈无关，已改成 64 KiB 缓冲加停读。

## 形态 C 的 TCP 与资源配额

### TCP（`NetStack.java`）

- 握手带 MSS 与窗口缩放；完整的关闭状态机（ESTABLISHED / CLOSE_WAIT / LAST_ACK / FIN_WAIT_1/2 / CLOSING / TIME_WAIT，2 s）；TIME_WAIT 中收到新 SYN 可复用。
- 发送：受对端窗口和拥塞窗口限制；初始 cwnd 10 MSS；慢启动、拥塞避免；3 个重复 ACK 触发快速重传，NewReno 快速恢复（含部分 ACK）；RFC 6298 的 RTT/RTO（最小 200 ms，指数退避，Karn 规则）；RTO 超时后回退重发（go-back-N）；零窗口探测。
- 接收：256 KiB 接收缓冲，通告窗口随缓冲占用变化；乱序段进有界队列（64 段）并在空洞补上后合并；重叠和重复段裁剪；窗口外数据裁剪；RST 按窗口校验。
- 校验：IP 头和 TCP/ICMP 校验和都验证；ICMP 回显应答；连接表上限 4096，半开连接上限 256，空闲 120 s 回收。
- HTTP：管线化请求按序回答；发送缓冲超过 1 MiB 时暂停解析，等发送排空；`Connection: close` 与对端半关闭都在发完响应后关闭；请求头超过 8 KiB 返回 431。
- **测试**：`formc/test/run-tcp-tests.sh clean|lossy` 把 NetStack 接到一个 tap 设备上，在临时网络命名空间（`unshare -n`，脚本结束即消失）里让 Linux 自己的 TCP 栈当对端。`lossy` 用 `tc netem`（延迟 5±2 ms、丢包 2 %、乱序 10 %、重复 0.5 %、损坏 0.1 %）再加 Java 侧的丢包 2 %、乱序 3 %、重复 0.5 %。两种模式各 14/11 项全部通过：1 500 个 keep-alive 请求、管线化、逐字节发送请求、半关闭、32 MiB 下载（干净链路 105 MiB/s，有损链路 8 MiB 完整、1.1 MiB/s）、客户端 4 KiB 接收缓冲加停读 1.5 s（零窗口探测）、200 并发连接、RST、431、连接表回收。
- **主动连接**：`NetStack.connect(ip, port, Listener)`，回调 `connected/data/peerClosed/closed`（都在包循环线程上，不能阻塞），再配 `send/close/abort`。包含 ARP 请求与应答、ARP 缓存、按子网掩码和网关（`mask`/`gw`）选下一跳；SYN 带 MSS 和窗口缩放，收到 SYN-ACK 后协商；SYN 和 ARP 丢了按 RTO 指数退避重试，5 次后以 `closed(error)` 结束；对端 RST（端口关闭）以 `closed(error)` 结束。测试（`tcp_client_tests.py`，Linux 上的 Python 当服务端）：下载 0/100 B/20 MiB、上传 10 MiB 并校验内容、40 个并发外连、连关闭的端口、连不存在的主机；干净链路 7/7，有损链路 7/7（干净链路下载约 83 MiB/s、上传约 129 MiB/s）。
- 在 jkern 里（QEMU 用户态网络）吞吐没有退步：1 / 8 / 32 连接约 15 k / 52 k / 66 k rps，错误数为 0。

### 资源配额（`Quotas.java`、平台调用 1004/1005）

`-Djkern.quota="app.evil=conns:4,rate:2000,cpu:25,req_ms:400,req_alloc:48m,restarts:2;..."`

| 键 | 含义 | 怎么执行 |
| --- | --- | --- |
| `conns` | 并发连接数 | 超过的 SYN 回 RST |
| `rate` | 每秒请求数 | 令牌桶，超过回 503 |
| `cpu` | 占一个 CPU 的百分比 | 隔离的应用：**平台调度器**对其 worker 线程限带宽（调用 1004，每 10 ms 周期内用完配额就睡到周期结束）；所有应用：按请求计 CPU 时间的令牌桶 |
| `alloc` | 每秒分配字节数 | 按请求计线程分配量的令牌桶 |
| `req_ms`、`req_alloc` | 单个请求的墙钟时间、分配量上限 | 仅隔离的应用：超过就**隔离封存** |
| `isolate` | 在专用 worker 线程上运行处理函数 | 设了 `cpu`/`req_ms`/`req_alloc` 时默认开 |
| `restarts`、`restart_ms` | 封存后重启次数与延迟 | 默认 3 次、1 s |

封存：包队列线程只等 worker 完成，到点就把 worker 冻结（100 µs / 10 ms 的 CPU 配额；最初用 1 µs，线程走不到安全点，下一次 GC 会让整台虚拟机停住），丢弃它并在 `restart_ms` 后换一个新的 worker；用完 `restarts` 后一直回 503。这时包循环和其他应用不受影响。
没设 `isolate` 的应用（受信任的代码）仍在包循环里直接运行：会被计量和限速，但**停不下来**。

**测试**（`formc/test/quota-test.sh`、`quota-test2.sh`，jkern 里，`app.evil` 新增 `/spin`、`/burn`、`/alloc`、`/ping`）：处理函数抛异常只影响该请求；`/alloc` 分配 64 MiB 超过 48 MiB 上限被封存，期间 `app.items` 照常服务；`/spin` 死循环 415 ms 后回 503；两次重启后不再重启；`cpu:25` 时 3 ms 的请求稳定在约 100 req/s（无配额时 312 req/s）；`rate:100` 约 125 ok/s；`conns:3` 时 8 个客户端中 5 个被拒；冻结的 worker 让 QEMU 的 CPU 占用为 0 %。

## 已知问题

- SMP 用一把巨锁（见下一节），内核代码在多个 CPU 上仍是串行的，只有用户代码和 LKL 内部在并行。设备中断固定发给 CPU 0。最多 8 个 CPU（`MAX_CPUS`）；CPU 的 x2APIC ID 假定等于序号（QEMU 默认拓扑如此）。
- 形态 B 的 HTTP 服务在多 CPU 下反而更慢，原因见 SMP 一节。
- 形态 C 的 TCP 没有 SACK、时间戳、延迟 ACK，IP 分片直接丢弃，仅 IPv4。
- 形态 C 的资源配额只能**限制**，不能做到堆的硬分区：所有应用共用一个 Java 堆；失控的 worker 线程无法被终止（Java 没有 `Thread.stop`），只能冻结并放弃，其已分配的内存不会回收。
- 形态 C 仍用 LKL 提供 ext4 根文件系统（JVM 自身的文件）。只有网络路径是 Java。
- 文件 mmap 按需读入但仍是每进程私有副本（不与 LKL 页缓存共享页面）。没有 vDSO（时钟走 syscall）。`flock` 返回 ENOSYS（hsperfdata 警告）。

### 软件模拟（TCG）下 JVM 启动偶发出错：不是 jvmos 的问题

现象：第一次 GC 之后，`Bad operand type when invoking <init>` 之类不可能的异常，或 SIGSEGV。崩溃报告里，内存中的编译代码已是 GC 更新过的对象地址，执行用的却是旧地址。KVM 下 7672 次启动没有出现过。

让每次 GC 都搬动对象（`-Xmn3m -XX:SurvivorRatio=1 -XX:MaxTenuringThreshold=15 -XX:TargetSurvivorRatio=100`）后，同一条 JVM 命令的对比：

| 环境 | 出错 / 启动次数 |
| --- | --- |
| jvmos，TCG 多线程 | 3 / 23 |
| jvmos，TCG 单线程 | 2 / 70 |
| Linux 6.8 客机，TCG 多线程 | 1 / 21 |
| Linux 6.8 客机，TCG 单线程 | 3 / 146 |
| 真实 CPU 上的 Linux（无虚拟机） | 0 / 1180（GC 5900 次） |

Linux 上的 4 次和 jvmos 上的 4 次崩在同一条指令（`DefNewGeneration::copy_to_survivor_space+0x4e`），另一次是上面的异常。

多线程模式的一个原因已单独复现：`tests/tcg-smc.c`，不需要 JVM 和 jvmos，QEMU 8.2.2 和 10.2.1 在 Linux 客机里都会继续执行改动前的指令。单线程模式下这个程序不出错，那里的具体原因没有查到。

## jvmos 对 Docker 容器和 Linux 客户机（Spring Boot，2026-12-25）

`tests/spring-bench.sh`，CI 的 KVM 机器，版本 `591b705`。每组 3 轮取中位数，每种 CPU 数各用一台机器，只能在同一行里比较。

| CPU | 负载 | 每秒请求 jvmos / 容器 / Linux 客户机 | p99 ms | 每请求宿主 CPU µs（含压测程序） |
| --- | --- | --- | --- | --- |
| 1 | 小响应，1 连接 | 6957 / 18713 / 3442 | 12.8 / 45.5 / 1.6 | 180 / 58 / 317 |
| 1 | 小响应，32 连接 | 49707 / 38824 / 9400 | 16.7 / 46.1 / 42.4 | 30 / 33 / 137 |
| 1 | 带计算，8 连接 | 2719 / 2850 / 2211 | 5.4 / 51.8 / 9.9 | 385 / 369 / 483 |
| 1 | 64 KB，8 连接 | 5237 / 6448 / 3333 | 3.4 / 48.5 / 8.7 | 308 / 185 / 400 |
| 2 | 小响应，1 连接 | 8232 / 23983 / 5645 | 0.28 / 0.39 / 0.41 | 249 / 59 / 324 |
| 2 | 小响应，32 连接 | 50930 / 62812 / 24029 | 3.3 / 4.8 / 4.0 | 43 / 43 / 87 |
| 2 | 带计算，8 连接 | 5441 / 6057 / 4385 | 2.7 / 14.4 / 5.6 | 379 / 344 / 447 |
| 2 | 64 KB，8 连接 | 4543 / 7916 / 5314 | 3.3 / 11.6 / 3.9 | 485 / 291 / 382 |
| 4 | 小响应，1 连接 | 7075 / 19284 / 6521 | 0.34 / 0.10 / 0.35 | 525 / 53 / 409 |
| 4 | 小响应，32 连接 | 58666 / 92300 / 38975 | 2.1 / 1.8 / 2.8 | 64 / 35 / 87 |
| 4 | 带计算，8 连接 | 8220 / 10140 / 6606 | 1.8 / 4.0 / 3.9 | 480 / 357 / 487 |
| 4 | 64 KB，8 连接 | 5845 / 15861 / 8407 | 2.6 / 2.3 / 2.1 | 581 / 214 / 363 |

| 2 CPU | jvmos | 容器 | Linux 客户机 |
| --- | --- | --- | --- |
| 启动到首个响应，10 次中位数 | 4.59 s | 3.45 s | 7.72 s |
| 其中 Spring 自己报告的 | 2.88 s | 2.43 s | 3.02 s |
| 每个实例占宿主内存，6 个并存，两轮 | 267 / 274 MiB | 143 / 143 MiB | 343 / 343 MiB |

读数时注意：

- CI 机器本身是虚拟机，客户机是嵌套虚拟化，每次退出到宿主都更贵，容器没有这笔开销。在物理机上差距应该更小，小多少没有测。
- 容器按 Pod 的方式用 `--cpus` 限额。1 CPU 时 45–52 ms 的 p99 像是用完限额后被暂停；不设限额会怎样没有测。
- 虚拟机的 CPU 数只限 vCPU，宿主的 vhost 和 QEMU 线程可以多用一些，所以 1 CPU 的吞吐对虚拟机有利，看“每请求宿主 CPU”更公平。

## 替代容器里的 JVM：Docker 和 K8s（2026-12-31）

节点仍是 Linux，容器里的 `java` 启动一台 QEMU 虚拟机，由 jvmos 运行应用（`container/README.md`）。对应待做清单里的 K2、K3、K4。

**做法**

- 一个静态的 Go 程序有三个名字：`java` 读容器限额、环境变量和命令行，拼出虚拟机；`jvmos` 查看运行中的虚拟机；`jvmos-runc` 是包了一层的 runc，把前两个挂到镜像的 `java` 上，所以镜像不用改。
- 应用看到的是容器自己的文件：内核里新写了 virtio-9p 客户端，路径和容器里一样。JRE 和 glibc 来自 jvmos 的只读根盘。
- 标准输出和标准错误各走一个 virtio 控制台，内核日志走串口。应用监听端口后才转发，所以就绪前端口是关的。

**功能**：在 CI 的 KVM 机器上，Docker 28 有 87 项检查，K8s 1.37（containerd 2.3，kind）和 1.30（containerd 1.7，kind）各 73 项，K8s 1.34（containerd 2.2，k3s）71 项，全部通过。逐项状态在 `container/README.md`。

**代价**：`tests/container-bench.sh`，版本 `493038a`。同一个镜像（`eclipse-temurin:25-jre` 加 Spring Boot 示例，不加 JVM 参数），`--cpus 2 -m 1g`，3 轮取中位数，Intel Xeon 8573C，4 个宿主 CPU，压测程序用其中 2 个。

| 普通容器 / jvmos 默认网络 / jvmos `tap` | 每秒请求 | p99 ms | 每请求宿主 CPU µs（含压测程序） |
| --- | --- | --- | --- |
| 小响应，1 连接 | 23982 / 3567 / 5793 | 0.44 / 0.66 / 0.56 | 65 / 576 / 353 |
| 小响应，32 连接 | 61958 / 26595 / 36420 | 5.4 / 2.7 / 3.9 | 41 / 85 / 64 |
| 带计算，8 连接 | 4972 / 4063 / 4475 | 14.8 / 3.9 / 3.3 | 440 / 523 / 484 |
| 64 KB，8 连接 | 9246 / 1885 / 3535 | 11.0 / 7.8 / 5.0 | 257 / 1071 / 596 |

| | 普通容器 | jvmos 默认网络 | jvmos `tap` |
| --- | --- | --- | --- |
| `docker run` 到首个响应，5 次中位数 | 2.83 s | 4.06 s | 4.16 s |
| 压测后占用内存，不含页缓存 | 165 MiB | 441 MiB | 482 MiB |

读数时注意：

- CI 是嵌套虚拟化，虚拟机每次退出到宿主都更贵；物理机上没有测。
- 容器的 p99 高，像是用完 CPU 限额后被暂停；虚拟机受同样的限额。原因没有单独验证。
- 虚拟机以外（QEMU、启动程序、内核）只占 24–33 MiB，500 个连接时最多 43 MiB。启动程序从限额里留出 96 MiB，留得偏多。

**顺带查出的问题**（都已修）

- QEMU 用户态网络给每个转发端口的监听队列只有 1：32 个连接同时到达时握手被丢，客户端要等 0.8 秒以上。预载一个小库改掉（`container/backlog.c`），p99 从 822 ms 降到 2.6 ms。
- 它在接收缓冲区重新有空间时不通知虚拟机：客户端读得慢时，大响应每次停 200 ms。改为 10 ms 后就去问。
- 自己的网络栈：网卡队列满时，SYN+ACK 和 ACK 直接丢掉，新连接要等 1 秒重传。和容器无关，以前就有。现在一有空位就发。`tests/run-tcp-tests.sh full` 让网卡拒收 30 % 的帧：300 次连接里最慢的从 5.1 秒降到 3 毫秒。

## 容器里的 IPv6（2026-12-31）

容器或 Pod 有 IPv6 地址时自动启用。用法和限制在 `container/README.md`。

**做法**

- `tap`：启动器把接口上的 IPv6 地址和默认路由一起交给虚拟机（`container/launcher/ip6.go`）。只有 IPv6 时，虚拟机和容器之间另用一对 `169.254.75.x` 地址，`jvmos` 命令和 `localhost` 转发走它。
- `user`：QEMU 只会转发 IPv4 端口。预载的小库（`container/backlog.c`）把它的监听套接字换成同时收 IPv4 和 IPv6 的，IPv6 客户端以 `198.18.0.0/15` 里的代号出现；应用外连时虚拟机里走的是真正的 IPv6。
- `NetworkInterface` 能看到地址：平台层从内核参数 `jv.ip6=` 生成 `/proc/net/if_inet6`。
- 网络栈补上：不是 /64 的前缀、MLDv1 报告（交换机开了组播侦听时邻居发现才不会断）、`Packet Too Big`、超过 4096 个对端之后的主动连接。校验和改为换算，不再对每个 IPv6 包多算两遍。

**功能**，都在 CI 的 KVM 机器上，全部通过：

| 环境 | 检查项 |
| --- | --- |
| Docker 28，双栈、纯 IPv6、仿 Calico 的 /128 地址加链路本地网关，两种用法 | 233 |
| K8s 1.37（kind）双栈 / 纯 IPv6 | 109 / 81 |
| K8s 1.34（k3s）双栈 | 107 |
| 原有的只有 IPv4 的测试：Docker / kind 1.37 / kind 1.30 / k3s 1.34 | 87 / 77 / 77 / 75 |

**吞吐**：IPv6 和 IPv4 没有明显差别。`tests/container-bench.sh`，版本 `9c5f078`，AMD EPYC 9V74，3 轮取中位数，每秒请求，IPv4 / IPv6：

| | 普通容器 | jvmos 默认网络 | jvmos `tap` |
| --- | --- | --- | --- |
| 小响应，32 连接 | 47276 / 47561 | 26379 / 26299 | 35538 / 34379 |
| 带计算，8 连接 | 5239 / 5248 | 4123 / 4139 | 4351 / 4377 |
| 64 KB，8 连接 | 6099 / 6034 | 1363 / 1410 | 3081 / 3016 |

IPv4 没有变慢：同一台机器上和改动前的版本（`d0204c3`）比，AMD EPYC 7763，5 轮，小响应、带计算、64 KB 三种请求的中位数相差都在 2 % 以内，启动时间和内存也没有差别。完整回归（`tests/run-all.sh`）31 项全过。

**顺带查出的问题**（都已修）

- `tap` 下，路由表把同网段也指向网关时（kindnet、Calico），虚拟机仍直接去找对方，IPv4 也一样。现在按路由表走。旧版本在这些环境里是否真的连不上没有单独验证。
- 搜索域的 DNS 服务器报错时，整个查询就失败了。现在和 glibc 一样继续试下一个名字。

## 与设计文档的对照

| 设计文档中的问题 | 原型给出的答案 |
| --- | --- |
| HotSpot 依赖 libc / pthread，需要迷你平台层 | 不必重写：让 HotSpot 和 glibc 原样运行，平台层实现约 150 个 x86_64 syscall（SYSCALL 从 CPL0 进入），其中文件和 socket 类转发给 LKL |
| 停顿期间中断与驱动须照常运行 | LKL 设备中断由内核线程 `lkl-irq` 处理，不受 JVM safepoint 影响；形态 C 的包循环本身就是 Java 线程，GC 停顿时网络也停（10 ms 级 Serial 停顿可见于 max 延迟） |
| 应用与驱动同在 ring 0、无硬件隔离 | 形态 B 确实如此。形态 C 用 JPMS 加受限本地访问，把能触达硬件的代码限制在一个模块里，演示中 6 类越权全部被拦截。资源隔离仍缺 |
| 形态 B 受 LKL 单处理器所限（V6 封顶 13.5 k） | ring 0 内由自己的调度器驱动后，1 vCPU 可达 37 k；瓶颈转为 LKL 内部的任务交接 |
| 形态 C 是否值得 | 网络关键路径用 Java 写、run-to-completion，同样 1 vCPU 下吞吐约为 Linux 客户机的 2 倍、延迟减半。这是本轮最强的正面结果，前提是只实现服务需要的协议子集 |
