# jvmos

English | [中文](README.zh-CN.md)

Two experiments on giving the JVM more say over the machine it runs on. Both are research prototypes.

| | what | where |
|---|---|---|
| **jvmos** | the JVM as the operating system: after boot, a HotSpot in ring 0 owns memory, CPUs, network and disks, without Linux. Tested only under QEMU/KVM, never on real hardware | [`kernel/`](kernel/README.md) |
| **memory-arbiter** | on an ordinary Linux or Kubernetes node: the JVMs tell a node agent what only they know, and the node hands out memory accordingly. This is the released part (0.2.1); it was called jvmos until now | [`memory-arbiter/`](memory-arbiter/README.md) |

Earlier experiments, their raw results and benchmark scripts are in `research/`; design documents are in `docs/`.

## memory-arbiter

**Let the platform see what only the JVM knows.**

On a shared node, memory is decided by parties that do not understand the application. The kernel and cgroups see
RSS; Kubernetes sees requests and limits; an inference server sees stateless requests. The JVM knows more:
- which memory is held by work in flight;
- how much a heavy unit of work needs before it starts, and whether its own heap has room for it;
- when a conversation ends;
- what an application cache or an AI runtime's KV cache costs to give back.

memory-arbiter passes these signals to a node agent. The agent uses them to:
- **admit** heavy work instead of letting the node stall;
- **reclaim** memory at the right time;
- **share elastic memory** (caches, AI KV) under one budget, cheapest first.

> **Status: experimental research prototype (0.2.1).** One node, synthetic loads, no external users yet. Read the
> measured results below before relying on any of it.

## What has been measured

All experiments run on one node under a cgroup memory limit, each cell 3–5 times. Reports are under
`research/bench/results/*/README.md`; the full design and every conclusion are in `docs/jvm-runtime-os-design-v4.md` (Chinese).

| claim | result | evidence |
|---|---|---|
| **Admission keeps the node safe** | Without memory-arbiter, a static 300 MiB cache lost 6 of 40 batches on average (heap OOM) and once stalled the node for 1 956 s. With memory-arbiter admission, the same settings run every batch, or fail cleanly with 0 stall | V18 |
| **Elastic caches vs a tuned static size** | Under a load whose right size does not change, elastic caches only save the tuning: hit ratio 0.771 vs 0.791 for the best static size | V18 |
| **Elastic memory vs the same split, fixed** | With an AI runtime whose KV demand grows during the run, the elastic budget beats a static setting with its own mean split: AI p95 9.0 vs 40.2 s, batches 47.4 vs 45.0, hit ratio 0.761 vs 0.757 | V19b |
| **Elastic memory vs a generous static AI bound** | The static setting wins: AI p95 1.39 vs 9.30 s, hit ratio 0.761 vs 0.747, batches 45.0 vs 46.6. The V19b win came from a static AI bound set too low. Memory was never short, and the elastic budget still trimmed the AI (~35 recomputes per run). No measured load yet shows elastic memory beating a tuned static setting | V19c |
| **Elastic memory with an AI floor** | A floor under the AI's cap (`--kv-ai-floor 320`) removes the cost: recomputes 39 → 0, AI p95 6.63 → 1.17 s. The elastic budget then matches the best static cell (same hit ratio and AI tail) with 2.2 more batches (47.2 vs 45.0, sd 1.8). A smaller static cache still runs 4 more batches at a 0.027 lower hit ratio, so elastic memory does not beat both static points | V21 |
| **Elastic memory under AI peaks** | On a GPU node (7B, 7200 MiB limit) with regular AI peaks, the elastic budget beats both static points. Against a 4096 MiB AI bound: 1.6–2.4 more batches, hit ratio 0.782 vs 0.762, same AI p95 (0.34 s). Against a 2048 MiB bound: same batches, AI p95 0.34 vs 0.54 s, recomputes 430 vs 986. It gives the AI memory in peaks and the caches memory in between, which no static split can do | V22 |
| **Elastic memory under service-side overload** | On the CPU node with a 2850 MiB limit and no AI peaks, the elastic budget lands on the static frontier (39.8 batches at hit ratio 0.757, between 33.8 / 0.761 and 46.4 / 0.733), about 4 batches above the line between those points but not past any of them | V22b |
| **G1 vs ZGC** | Same load on ZGC: no stall, same hit ratio and AI tail, but 14–28 fewer batches of 57. memory-arbiter's reclaim hands back nothing on ZGC (0 MiB vs 85–134 MiB per reclaim on G1), and each JVM holds ~100 MiB more. A ZGC reclaim path through `SoftMaxHeapSize` works about half as often as on G1, gains 1–11 batches but stays 13–23 below G1, and brings service-heap OOMs (23 of 25 runs) and node freezes that admission does not prevent. memory-arbiter 0.2 stays G1-only | V20, V20b |
| **KV SSD tier** | Returning-turn TTFT p50 75 s → 0.73 s, batches unchanged, on CPU with 80 users | V14 |
| **"Services first" pricing** | Worse than no memory-arbiter with a small cache (0.559 vs 0.643). Do not use it | V18 |

In short: admission is the part with clear value today. Elastic memory pays off when demand shifts between
tenants over time: with AI peaks on a memory-short GPU node it beats every static split tried (V22). When demand
does not shift, it matches a tuned static setting (V18, V19c, V21) or lands on the static frontier (V22b). Its
reclaim path works on G1 only (V20).

## What is in it

| path | what |
|---|---|
| `memory-arbiter/` | the release: Maven modules `arbiter-agent`, `arbiter-spring-boot-starter`, `arbiter-ai`, `arbiter-ai-spring`, `arbiter-ai-langchain4j`; the node agent (`node-agent/`, one Python file), its image and Helm chart. See [`memory-arbiter/README.md`](memory-arbiter/README.md) |
| `kernel/` | jvmos, the JVM as the operating system. See [`kernel/README.md`](kernel/README.md) |
| `research/` | earlier work under its old names, kept with its results: `agent/` and `prototypes/` (the sources the released modules started from), `bench/` (experiments E8–E13, V0–V22), `k8s/` (K1–K3b), `kernel-bench/`, the shelved LKL line (`prototypes/v5/`, `prototypes/v6/`, `kernel/`, `init/`) |
| `docs/` | design documents (Chinese). `jvm-kernel-alternative.md` keeps the shelved LKL line |

## Quick start

Build (JDK 25, Maven 3.9):
```
cd memory-arbiter && mvn -q package
```

A Spring Boot service:
```xml
<dependency><groupId>io.jvmos</groupId><artifactId>arbiter-spring-boot-starter</artifactId><version>0.2.1</version></dependency>
```
```java
@HeavyWork(needMib = 200)               // admitted by the node before it runs
@GetMapping("/api/export") String export() { ... }
```
Without a node agent, every request is admitted and the service runs as before.

The node agent on Kubernetes:
```
helm install arbiter-nodeagent memory-arbiter/k8s/helm/arbiter-nodeagent -n arbiter-system --create-namespace
```

The artifacts are not yet published to a Maven repository or an image registry. Build them from source
(`mvn install`, `memory-arbiter/k8s/image/Dockerfile`).

## Reproducing the experiments
The scripts find the repository from their own location, so a clone can live anywhere. They expect a Linux node with
cgroup v2 and systemd; the JDK is `/data/jdk/current` unless `JVMOS_JDK` is set, llama.cpp is under `/data/src`
(`LIB`), and the models are in `research/prototypes/v7/models` (a symlink to `/data/models` on our nodes). See [`DEVELOPMENT.md`](DEVELOPMENT.md) for the node layout and the run loop.

## License
Apache License 2.0, see [`LICENSE`](LICENSE).
