# jvmos

[English](README.md) | 中文

两个让 JVM 对所在机器有更多发言权的实验，都是研究原型。

| | 做什么 | 位置 |
|---|---|---|
| **jvmos** | 让 JVM 直接当操作系统：启动后由跑在 ring 0 的 HotSpot 管内存、CPU、网络和磁盘，不带 Linux。只在 QEMU/KVM 里测过，从未上过真机 | [`kernel/`](kernel/README.md) |
| **memory-arbiter** | 在普通的 Linux / Kubernetes 节点上：各个 JVM 把只有自己知道的事告诉节点代理，节点据此分配内存。这是已发布的部分（0.2.1），此前就叫 jvmos | [`memory-arbiter/`](memory-arbiter/README.md) |

早期实验、原始结果和压测脚本在 `research/`；设计文档在 `docs/`。

## memory-arbiter

**让平台看见只有 JVM 知道的东西。**

在共享节点上，内存由不懂应用的一方决定：内核和 cgroup 只看见 RSS，Kubernetes 只看见 requests 和 limits，推理服务只看见无状态的请求。JVM 知道得更多：
- 哪些内存被正在进行的工作占着；
- 一个重任务开始前需要多少内存，自己的堆还放不放得下；
- 一段对话什么时候结束；
- 应用缓存或 AI 运行时的 KV 缓存，让出来要付出多少代价。

memory-arbiter 把这些信号交给节点代理，节点代理用它们来：
- **准入**重任务，而不是让节点卡死；
- 在合适的时机**回收**内存；
- 把**弹性内存**（缓存、AI 的 KV）放在同一个预算下分配，代价低的先让。

> **状态：实验性研究原型（0.2.1）。** 只在一台机器上用合成负载测过，还没有外部用户。使用前请先看下面的实测结果。

## 实测结果

所有实验都在一个节点、一个 cgroup 内存上限下进行，每格重复 3–5 次。各实验的报告在 `research/bench/results/*/README.md`；完整设计和全部结论见 `docs/jvm-runtime-os-design-v4.md`。

| 结论 | 结果 | 证据 |
|---|---|---|
| **准入保住节点** | 不用 memory-arbiter 时，静态 300 MiB 缓存平均丢 6 / 40 个批任务（堆 OOM），一次让节点卡死 1 956 s。有 memory-arbiter 准入时，同样的设置全部跑完，或者干净地失败、0 卡死 | V18 |
| **弹性缓存 vs 调好的静态大小** | 负载的合适大小不随时间变化时，弹性缓存只是省去了调参：命中率 0.771，最好的静态大小 0.791 | V18 |
| **弹性内存 vs 同样的划分、固定不变** | 节点上有一个 KV 需求随运行增长的 AI 运行时时，弹性预算胜过按它自己的平均划分设定的静态配置：AI p95 9.0 vs 40.2 s、批任务 47.4 vs 45.0、命中率 0.761 vs 0.757 | V19b |
| **弹性内存 vs 宽松的静态 AI 上限** | 静态配置胜出：AI p95 1.39 vs 9.30 s、命中率 0.761 vs 0.747、批任务 45.0 vs 46.6。V19b 的胜出来自静态 AI 上限设得太低。内存从未紧张，弹性预算仍在裁剪 AI（每次运行约 35 次重算）。目前还没有一个实测负载显示弹性内存胜过调好的静态设置 | V19c |
| **AI 高峰下的弹性内存** | GPU 节点（7B、上限 7200 MiB）上有周期性 AI 高峰时，弹性预算同时胜过两个静态点。对 AI 上限 4096 MiB：批任务多 1.6–2.4 个，命中率 0.782 vs 0.762，AI p95 相同（0.34 s）。对 2048 MiB：批任务持平，AI p95 0.34 vs 0.54 s，重算 430 vs 986。高峰时把内存给 AI，平时给缓存，这是任何静态划分都做不到的 | V22 |
| **服务侧超载下的弹性内存** | CPU 节点上限 2850 MiB、无 AI 高峰时，弹性预算落在静态前沿上（批任务 39.8、命中率 0.757，介于 33.8 / 0.761 与 46.4 / 0.733 之间），比两点连线高约 4 个批任务，但没有越过任何一个静态点 | V22b |
| **给 AI 设下限的弹性内存** | 给 AI 上限设下限（`--kv-ai-floor 320`）后代价消失：重算 39 → 0，AI p95 6.63 → 1.17 s。弹性预算与最好的静态设置持平（命中率和 AI 尾延迟相同），批任务多 2.2 个（47.2 vs 45.0，标准差 1.8）。更小的静态缓存仍多跑 4 个批任务、命中率低 0.027，弹性内存没有同时胜过两个静态点 | V21 |
| **G1 vs ZGC** | 同一负载换 ZGC：不卡死，命中率和 AI 尾延迟不变，但 57 个批任务少跑 14–28 个。memory-arbiter 的收回在 ZGC 上什么也还不回来（G1 上每次 85–134 MiB，ZGC 上 0 MiB），每个 JVM 还多占约 100 MiB。改成经 `SoftMaxHeapSize` 收回后，成功率约为 G1 的一半，批任务多 1–11 个但仍比 G1 少 13–23 个，还带来服务堆 OOM（25 次运行中 23 次）和准入挡不住的节点冻结。memory-arbiter 0.2 仍只适用于 G1 | V20、V20b |
| **KV 的 SSD 层** | CPU、80 用户，回访 TTFT p50 75 s → 0.73 s，批任务不降 | V14 |
| **"服务优先"定价** | 比不用 memory-arbiter、只给小缓存还差（0.559 vs 0.643），不要使用 | V18 |

简单说：准入是目前价值明确的部分。弹性内存在各方需求随时间换位时才有回报：内存紧张的 GPU 节点上有 AI 高峰时，它胜过所有测过的静态划分（V22）。需求不换位时，它与调好的静态配置持平（V18、V19c、V21），或落在静态前沿上（V22b）。它的收回路径只在 G1 上有效（V20）。

## 仓库内容

| 路径 | 内容 |
|---|---|
| `memory-arbiter/` | 发布版：Maven 模块 `arbiter-agent`、`arbiter-spring-boot-starter`、`arbiter-ai`、`arbiter-ai-spring`、`arbiter-ai-langchain4j`；节点代理（`node-agent/`，一个 Python 文件）及其镜像和 Helm chart。见 [`memory-arbiter/README.md`](memory-arbiter/README.md) |
| `kernel/` | jvmos，让 JVM 当操作系统。见 [`kernel/README.md`](kernel/README.md) |
| `research/` | 早期工作，保留旧名字和结果：`agent/`、`prototypes/`（发布模块最初的源码）、`bench/`（实验 E8–E13、V0–V22）、`k8s/`（K1–K3b）、`kernel-bench/`，以及搁置的 LKL 路线（`prototypes/v5/`、`prototypes/v6/`、`kernel/`、`init/`） |
| `docs/` | 设计文档（中文）。`jvm-kernel-alternative.md` 记录搁置的 LKL 路线 |

## 快速开始

构建（JDK 25、Maven 3.9）：
```
cd memory-arbiter && mvn -q package
```

Spring Boot 服务：
```xml
<dependency><groupId>io.jvmos</groupId><artifactId>arbiter-spring-boot-starter</artifactId><version>0.2.1</version></dependency>
```
```java
@HeavyWork(needMib = 200)               // 运行前由节点准入
@GetMapping("/api/export") String export() { ... }
```
没有节点代理时，所有请求都被放行，服务照常运行。

在 Kubernetes 上部署节点代理：
```
helm install arbiter-nodeagent memory-arbiter/k8s/helm/arbiter-nodeagent -n arbiter-system --create-namespace
```

构件还没有发布到 Maven 仓库或镜像仓库，需要从源码构建（`mvn install`、`memory-arbiter/k8s/image/Dockerfile`）。

## 复现实验
脚本从自身所在位置找到仓库，克隆放在哪个目录都可以。实验需要一台带 cgroup v2 和 systemd 的 Linux 节点；JDK 默认 `/data/jdk/current`（可用 `JVMOS_JDK` 指定），llama.cpp 在 `/data/src`（可用 `LIB` 指定），模型放在 `research/prototypes/v7/models`（我们的节点上是指向 `/data/models` 的软链接）。节点布局和运行流程见 [`DEVELOPMENT.md`](DEVELOPMENT.md)。

## 许可证
Apache License 2.0，见 [`LICENSE`](LICENSE)。
