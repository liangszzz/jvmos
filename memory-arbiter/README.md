# memory-arbiter 0.2.1

> **Experimental research prototype.** Tested on one node with synthetic load, no external users yet. Against
> tuned static settings without arbiter (V18), admission (0.1) is what keeps the node safe; elastic caches (0.2) only
> save tuning the cache size, they do not beat a well-tuned one. See `RELEASE-NOTES-0.2.1.md`.

memory-arbiter (called `jvmos` up to 0.2.1) gives the platform what only the JVM knows: which memory is held by work in flight, what a heavy unit of work
needs before it starts, how much room its own heap has left, when a conversation ends, and what an AI runtime's
KV cache or an application cache costs to give back. A node agent uses this to reclaim at the right time, admit heavy
work instead of letting the node stall, and take elastic memory (KV, caches) back cheapest first, in one price unit. Design and measurements: `docs/jvm-runtime-os-design-v4.md`.

## Modules

| artifact | what | dependencies |
|---|---|---|
| `io.jvmos:arbiter-agent` | in-JVM agent: control channel (`STAT`, `RECLAIM`, `ADMIT`, `MEMBUDGET`, `DCMD`) and the application hints (in-flight work, heavy-work gate, budget hook). `-javaagent:arbiter-agent.jar[=port]` or started by the starter | none |
| `io.jvmos:arbiter-spring-boot-starter` | one dependency for a Spring Boot service: starts the agent, marks every request as in-flight work, `@HeavyWork(needMib)` and `ArbiterGate` for heavy work; 0.2: Spring Cache backed by elastic Caffeine caches (`arbiter.cache.enabled`) | Spring Boot 4.2 (Caffeine for the caches) |
| `io.jvmos:arbiter-ai` | embedded AI runtime core: llama.cpp through FFM, shared prefixes, KV host tier with a budget, conversation lifecycle, tool calls, KVCOST | none (native llama.cpp at run time) |
| `io.jvmos:arbiter-ai-spring` | the runtime as a Spring AI `ChatModel`, auto-configured from `arbiter.ai.*`, budget managed by the node agent | Spring AI 2.1 |
| `io.jvmos:arbiter-ai-langchain4j` | the runtime as a LangChain4j `StreamingChatModel` (tools included) | LangChain4j 1.24 |
| `k8s/helm/arbiter-nodeagent` | the node agent as a DaemonSet | Kubernetes, cgroup v2 |

## A Spring Boot service

```xml
<dependency><groupId>io.jvmos</groupId><artifactId>arbiter-spring-boot-starter</artifactId><version>0.2.1</version></dependency>
```
```java
@HeavyWork(needMib = 200)                      // fixed need: admitted by the node before it runs
@GetMapping("/api/export") String export() { ... }

@GetMapping("/api/batch")                       // need known per request
String batch(@RequestParam int mb) throws Exception { return gate.call(mb, () -> runBatch(mb)); }
```
`arbiter.agent.port=9100` (default). Without a node agent everything is admitted: the service runs as before.
The pod carries `jvmos.io/agent-port: "9100"`. Example: `examples/sbapp-starter`.

### Caches as elastic memory (0.2)
An alternative to tuning cache sizes by hand, not an improvement on a well-tuned size (V18). Off by default.
```properties
arbiter.cache.enabled=true            # @Cacheable is backed by arbiter elastic Caffeine caches (needs Caffeine + @EnableCaching)
arbiter.cache.max-mib=150             # bound of each cache, in bytes of values (arbiter.cache.sizes.NAME=MiB per cache)
arbiter.cache.min-mib=16              # the node never takes a cache below this
```
Each cache estimates its own miss-ratio curve (sampled reuse distances). It reports two things:
- its cold tail: what it can give for at most `cheap-miss-delta` (0.05) of hit ratio;
- its price: ms of extra load time per second per MiB given back.

The node agent shrinks and regrows it by that price, together with any AI runtime's KV on the node. Values are sized
by an `ArbiterCacheWeigher` bean, or else `byte[]` and `String` by their length and anything else as
`arbiter.cache.entry-bytes` (1024). The bound is only as right as the weights. Until a cache has enough samples, its
price is reported as unknown (-1), and the node takes from it last.

## An AI application (Spring AI)

```xml
<dependency><groupId>io.jvmos</groupId><artifactId>arbiter-ai-spring</artifactId><version>0.2.1</version></dependency>
```
```properties
arbiter.ai.model=/models/qwen2.5-0.5b-instruct-q8_0.gguf
arbiter.ai.lib=/opt/llama.cpp/lib
arbiter.ai.gpu-layers=99
arbiter.ai.evict=return
# optional (0.2): KV SSD tier on a node-local NVMe; host copies over the budget are read back instead of recomputed
arbiter.ai.ssd-dir=/var/lib/arbiter/kv
arbiter.ai.ssd-budget-mib=8192
```
The SSD tier writes with O_DIRECT (`arbiter.ai.ssd-direct=true`, the default). Keep it on: through the page cache the
files are charged to the pod's memory, the memory the node agent just took back (V14: batches 31 -> 13 / 36).
Wrap the application's `ChatMemory` with `ArbiterChatModel.memory(...)` so that clearing a conversation ends it in the
runtime. Run with `--enable-native-access=ALL-UNNAMED`. llama.cpp b13043 shared libraries and `v7shim`:
`research/prototypes/v7/native/build-linux.sh` (CPU), `research/prototypes/v7/native/build-linux-cuda.sh` (CUDA), `research/prototypes/v7/native/build-llama-win.bat` (Windows).

## The node agent (Kubernetes)

```
helm install arbiter-nodeagent memory-arbiter/k8s/helm/arbiter-nodeagent -n arbiter-system --create-namespace
```
Image: `memory-arbiter/k8s/image/Dockerfile` (one Python file, standard library only). The agent needs `hostPID` and a
read-only mount of the host cgroup tree; it changes no cgroup setting and acts only through the JVMs' agents. The
node limit it works under is `memory.high` of the pods' QoS slice (`cgroup` in `values.yaml`).
Elastic memory is managed when `policy.kvBudget` is `cheap` (take only what each unit reports as cheap: the better of
the two, V15-V17; see Limits) or `services` (take what heavy work needs, cheapest unit first). `policy.priceUnit` stays `rate`.

## Build

```
mvn -f memory-arbiter/pom.xml verify       # all modules, starter tests; -Pboot-jar for an executable example jar
```

## Limits of 0.2
- `kvBudget: services` was worse than no arbiter with a small static cache (V18): do not use it.
- `kvBudget: cheap` has not beaten a tuned static setting (V18, V19c). Where memory is not short it still trims an
  AI runtime's KV, which costs recomputes (V19c: AI p95 9.3 s vs 1.4 s with a generous static bound). The measured
  default is admission with sized caches and a generous AI bound. The agent's `--kv-ai-floor MiB` (V21; not a chart
  value yet, pass it through `extraArgs` with an image built after 0.2.1) keeps the AI's cap above a floor and
  removes those recomputes; with it, `cheap` matches the best static cell and runs about 2 more batches.
- G1 only in practice (V20). On ZGC, RECLAIM frees the heap but ZGC keeps it committed, so nothing is handed back
  and admission runs with less room (14–28 fewer batches of 57 on the V19 load). Without `SoftMaxHeapSize`, ZGC
  grows each heap toward `-Xmx` and the node stalls. The agent's ZGC reclaim path, which lowers `SoftMaxHeapSize`
  (V20b), hands memory back about half as often as on G1. It gains 1–11 batches but stays 13–23 below G1, and
  service heaps hit OOM in 23 of 25 runs. It is not recommended.
- On ZGC without swap, a node can freeze under `MemoryHigh`, and admission does not prevent it (V20b). The ZGC heap
  is shared memory the kernel cannot reclaim, and the throttled GC falls behind. Use G1 (swap for the slice
  might help; not tested).
- Single node tested (k3s, Docker runtime); JDK 25; G1 (the reclaim path uses `-XX:+ExplicitGCInvokesConcurrent`).
- In-flight allocation (`HELD`) is measured per platform thread; work on virtual threads counts as 0.
- The control channel is plain TCP on the pod network, without authentication: restrict it with a NetworkPolicy
  (only the node agent) or bind it to an interface (`arbiter.agent.bind`).
- The AI runtime runs llama.cpp in-process: a native crash takes the application down.
- A cache's bound is in bytes of values as weighed: provide an `ArbiterCacheWeigher` for values the default cannot size.
