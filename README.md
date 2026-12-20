# jvmos

English | [中文](README.zh-CN.md)

**Let the platform see what only the JVM knows.**

On a shared node, memory is decided by parties that do not understand the application. The kernel and cgroups see
RSS; Kubernetes sees requests and limits; an inference server sees stateless requests. The JVM knows more:
- which memory is held by work in flight;
- how much a heavy unit of work needs before it starts, and whether its own heap has room for it;
- when a conversation ends;
- what an application cache or an AI runtime's KV cache costs to give back.

jvmos passes these signals to a node agent. The agent uses them to:
- **admit** heavy work instead of letting the node stall;
- **reclaim** memory at the right time;
- **share elastic memory** (caches, AI KV) under one budget, cheapest first.

> **Status: experimental research prototype (0.2.1).** One node, synthetic loads, no external users yet. Read the
> measured results below before relying on any of it.

## What has been measured

All experiments run on one node under a cgroup memory limit, each cell 3–5 times. Reports are under
`bench/results/*/README.md`; the full design and every conclusion are in `docs/jvm-runtime-os-design-v4.md` (Chinese).

| claim | result | evidence |
|---|---|---|
| **Admission keeps the node safe** | Without jvmos, a static 300 MiB cache lost 6 of 40 batches on average (heap OOM) and once stalled the node for 1 956 s. With jvmos admission, the same settings run every batch, or fail cleanly with 0 stall | V18 |
| **Elastic caches vs a tuned static size** | Under a load whose right size does not change, elastic caches only save the tuning: hit ratio 0.771 vs 0.791 for the best static size | V18 |
| **Elastic memory vs the same split, fixed** | With an AI runtime whose KV demand grows during the run, the elastic budget beats a static setting with its own mean split: AI p95 9.0 vs 40.2 s, batches 47.4 vs 45.0, hit ratio 0.761 vs 0.757 | V19b |
| **Elastic memory vs a generous static AI bound** | The static setting wins: AI p95 1.39 vs 9.30 s, hit ratio 0.761 vs 0.747, batches 45.0 vs 46.6. The V19b win came from a static AI bound set too low. Memory was never short, and the elastic budget still trimmed the AI (~35 recomputes per run). No measured load yet shows elastic memory beating a tuned static setting | V19c |
| **Elastic memory with an AI floor** | A floor under the AI's cap (`--kv-ai-floor 320`) removes the cost: recomputes 39 → 0, AI p95 6.63 → 1.17 s. The elastic budget then matches the best static cell (same hit ratio and AI tail) with 2.2 more batches (47.2 vs 45.0, sd 1.8). A smaller static cache still runs 4 more batches at a 0.027 lower hit ratio, so elastic memory does not beat both static points | V21 |
| **Elastic memory under AI peaks** | On a GPU node (7B, 7200 MiB limit) with regular AI peaks, the elastic budget beats both static points. Against a 4096 MiB AI bound: 1.6–2.4 more batches, hit ratio 0.782 vs 0.762, same AI p95 (0.34 s). Against a 2048 MiB bound: same batches, AI p95 0.34 vs 0.54 s, recomputes 430 vs 986. It gives the AI memory in peaks and the caches memory in between, which no static split can do | V22 |
| **Elastic memory under service-side overload** | On the CPU node with a 2850 MiB limit and no AI peaks, the elastic budget lands on the static frontier (39.8 batches at hit ratio 0.757, between 33.8 / 0.761 and 46.4 / 0.733), about 4 batches above the line between those points but not past any of them | V22b |
| **G1 vs ZGC** | Same load on ZGC: no stall, same hit ratio and AI tail, but 14–28 fewer batches of 57. jvmos's reclaim hands back nothing on ZGC (0 MiB vs 85–134 MiB per reclaim on G1), and each JVM holds ~100 MiB more. A ZGC reclaim path through `SoftMaxHeapSize` works about half as often as on G1, gains 1–11 batches but stays 13–23 below G1, and brings service-heap OOMs (23 of 25 runs) and node freezes that admission does not prevent. jvmos 0.2 stays G1-only | V20, V20b |
| **KV SSD tier** | Returning-turn TTFT p50 75 s → 0.73 s, batches unchanged, on CPU with 80 users | V14 |
| **"Services first" pricing** | Worse than no jvmos with a small cache (0.559 vs 0.643). Do not use it | V18 |

In short: admission is the part with clear value today. Elastic memory pays off when demand shifts between
tenants over time: with AI peaks on a memory-short GPU node it beats every static split tried (V22). When demand
does not shift, it matches a tuned static setting (V18, V19c, V21) or lands on the static frontier (V22b). Its
reclaim path works on G1 only (V20).

## What is in it

| path | what |
|---|---|
| `product/` | the release: Maven modules `jvmos-agent`, `jvmos-spring-boot-starter`, `jvmos-ai`, `jvmos-ai-spring`, `jvmos-ai-langchain4j`; the node agent's image and Helm chart. See [`product/README.md`](product/README.md) |
| `agent/` | the in-JVM agent (control channel: `STAT`, `RECLAIM`, `ADMIT`, `MEMBUDGET`, `DCMD`) and the application hints |
| `broker/` | the node agent (one Python file, standard library only) |
| `prototypes/` | earlier prototypes, kept with their results: `v7/` the embedded AI runtime (llama.cpp through FFM, KV host tier, conversation lifecycle; the source of the `jvmos-ai*` modules), `v5/` and `v6/` the shelved JVM-as-kernel line (LKL) |
| `bench/` | experiments (E8–E13, V0–V20): load generator, scripts, raw results and a report per experiment |
| `k8s/` | Kubernetes experiments K1–K3b |
| `docs/` | design documents (Chinese). `jvm-kernel-alternative.md` keeps the earlier JVM-as-kernel line (`prototypes/v5/`, `prototypes/v6/`, `kernel/`, `init/`), shelved |

## Quick start

Build (JDK 25, Maven 3.9):
```
cd product && mvn -q package
```

A Spring Boot service:
```xml
<dependency><groupId>io.jvmos</groupId><artifactId>jvmos-spring-boot-starter</artifactId><version>0.2.1</version></dependency>
```
```java
@HeavyWork(needMib = 200)               // admitted by the node before it runs
@GetMapping("/api/export") String export() { ... }
```
Without a node agent, every request is admitted and the service runs as before.

The node agent on Kubernetes:
```
helm install jvmos-nodeagent product/k8s/helm/jvmos-nodeagent -n jvmos-system --create-namespace
```

The artifacts are not yet published to a Maven repository or an image registry. Build them from source
(`mvn install`, `product/k8s/image/Dockerfile`).

## Reproducing the experiments
The scripts find the repository from their own location, so a clone can live anywhere. They expect a Linux node with
cgroup v2 and systemd; the JDK is `/data/jdk/current` unless `JVMOS_JDK` is set, llama.cpp is under `/data/src`
(`LIB`), and the models are in `prototypes/v7/models` (a symlink to `/data/models` on our nodes). See [`DEVELOPMENT.md`](DEVELOPMENT.md) for the node layout and the run loop.

## License
Apache License 2.0, see [`LICENSE`](LICENSE).
