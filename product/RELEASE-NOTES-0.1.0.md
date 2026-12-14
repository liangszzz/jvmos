# jvmos 0.1.0 — release notes

First packaged version of the two directions of the design (v4): the JVM ↔ platform memory protocol and the
embedded AI runtime. Everything here was measured before it was packaged; the experiment IDs refer to
`docs/jvm-runtime-os-design-v4.md`.

## New
- **`jvmos-agent`**: the experiment agent in package `io.jvmos.agent`; can be started in-process
  (`JvmosAgent.start(host, port)`) as well as with `-javaagent`. Protocol unchanged: `STAT` (heap, live after GC,
  `heap_max_mib`, in-flight work and what it holds, heavy units running / queued and the head unit's need, the
  application's budget fields), `RECLAIM`, `ADMIT n [queue|reject]`, `MEMBUDGET mib`, `DCMD`.
- **`jvmos-spring-boot-starter`**: auto-configuration that starts the agent, a servlet filter marking requests as
  in-flight work (E8), `@HeavyWork(needMib)` with 503 + `Retry-After` when refused, and `JvmosGate` (E10–E11).
- **`jvmos-ai`, `jvmos-ai-spring`, `jvmos-ai-langchain4j`**: the V7 runtime core and its two framework adapters,
  with Spring Boot auto-configuration (`jvmos.ai.*`). New in the core (V12):
  - KVCOST in the agent's STAT: `kv_cheap_mib` (host-tier KV droppable without making anyone wait, from the
    engine's spare prefill capacity and the users' expected return), `kv_cost_ms_per_mib`, `engine_util`;
  - `evictByReturn`: drop the host copy expected to be needed last, from observed return gaps, instead of LRU.
- **Node agent**: Kubernetes discovery by **list + watch** (was a list every 2 s in K1), relisting after errors;
  `--kv-prio services|ai` (V12); Helm chart `jvmos-nodeagent`; release image Dockerfile.

## Verified
- Starter: 4 tests (agent start and STAT over the socket, admission and release, reject → 503, filter switch).
- Node agent on Kubernetes: K1 (V10 on k3s, 9 runs) and the 0.1 end-to-end check K2 (chart, starter pods, watch,
  pod recreated under load): `bench/results/k1`, `bench/results/k2`.
- AI runtime and KVCOST: V7–V7f, V11, V12 (CPU node and GPU node): `bench/results/v11`, `bench/results/v12`.

## Known limits
See `product/README.md` ("Limits of 0.1"). Not in 0.1: Unix-socket control channel, multi-node tests, GPU memory
in the unified budget, virtual-thread `HELD`.
