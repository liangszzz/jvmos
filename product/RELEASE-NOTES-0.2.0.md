# jvmos 0.2.0 (2026-12-09)

> **Superseded by 0.2.1.** V18 measured 0.2 against tuned static setups without jvmos: elastic memory did not beat
> them. Read the maturity section of `RELEASE-NOTES-0.2.1.md` first.

0.1 gave the node agent what only the JVM knows about in-flight work and heavy work. 0.2 adds **elastic memory**:
memory a component can give back at a known price. The node shares one budget between all of it, cheapest first,
in one price unit:
- an application cache, through the starter;
- an AI runtime's KV, now with an SSD tier.

Measured in V13–V17 and checked end to end on k3s in K3 (`bench/results/*/README.md`).

## Spring Boot starter (jvmos-spring-boot-starter)
- **Caches as elastic memory.** With `jvmos.cache.enabled=true`, `@Cacheable` is backed by jvmos Caffeine caches,
  each registered with the agent. Needs Caffeine on the classpath and `@EnableCaching`.
  - Each cache estimates its own miss-ratio curve from sampled reuse distances. It reports its size, its cold tail
    (what can go for at most `cheap-miss-delta` of hit ratio) and its price.
  - The node shrinks and regrows it by `MEMBUDGET`, never below `jvmos.cache.min-mib` and never above its configured
    bound.
  - Bounds are in bytes: `jvmos.cache.max-mib`, or `jvmos.cache.sizes.NAME` per cache. Values are sized by a
    `JvmosCacheWeigher` bean or the default weigher.
  - Both `@Cacheable` forms are measured. With `sync = true`, the load time is measured in the loader. Without it,
    the cache measures the time from the miss to the `put` on the same thread.
  - The cache is the V13 adapter, generated from `bench/v13/JvmosCache.java`.

## AI runtime (jvmos-ai, jvmos-ai-spring)
- **KV SSD tier** (V14): `JvmosConversations.ssdTier(dir, budgetMib, direct)`; Spring `jvmos.ai.ssd-dir`,
  `jvmos.ai.ssd-budget-mib`, `jvmos.ai.ssd-direct`.
  - Host copies over the budget are written to a node-local NVMe (O_DIRECT, 4 KiB-aligned). They are read back when
    the conversation returns, instead of recomputed.
  - The tier has its own budget, evicted by expected return.
  - Measured (V14, CPU node, 80 users): returning TTFT p50 75 s -> 0.73 s with the batches unchanged (32 vs 31 / 36)
    and 0 recomputes. Through the page cache instead of O_DIRECT: 13 / 36 batches.
- **KVCOST as a rate** (V15b): STAT adds `kv_rate_ms_per_s_per_mib`, the caches' unit.
  - It is the one-off cost (SSD read or recompute) of the first conversation past the cheap part, divided by its
    expected time to return.
  - With fewer than 32 returns seen, it is `-1` (unknown).
  - `kv_cost_ms_per_mib` (one-off) stays. STAT also adds `kv_ssd_mib`, `ssd_reads`, `ssd_writes`, `ssd_evicted`,
    `ssd_read_ms_per_mib`.

## Agent (jvmos-agent)
- **Elastic memory SPI** (V13): `JvmosHints.registerElastic(Elastic)`.
  - A component reports its size, the part that is cheap to give back, a price (ms per second per MiB; `< 0` =
    unknown) and whether it is on the heap.
  - `MEMBUDGET` is split across components cheapest first, with unknown prices last. A concurrent GC runs when an
    on-heap component shrank.
  - STAT adds `elastic_*`, `fixed_mib` and `mem_budget_mib`.

## Node agent and Helm chart
- `policy.kvBudget`: `cheap` (recommended) takes only what each unit reports as cheap. `services` takes what heavy
  work needs, in three passes:
  1. cold tails;
  2. units with a known price, cheapest first;
  3. units with an unknown price, in proportion to size.
- `policy.priceUnit: rate`: every unit is sorted in ms per second per MiB.
  - GPU node, where the AI's KV is cheaper than the caches: under services first the caches keep a hit ratio of
    0.713 ± 0.008, against 0.675 ± 0.026 with the 0.1 sort (V17, 3 runs). The direction is consistent, but the effect
    is modest once cuts are spread.
  - `oneoff` keeps the 0.1 sort, for comparison only.
- A unit's cap is set from what it holds now:
  - a batch that grows its own JVM's heap no longer squeezes that JVM's cache while the node has room;
  - a cut is never charged twice (V17).
- The heap shrink takes the cold tail first, and never again while the last cut is still leaving the heap (V15b).
- **Stall fallback** (V12b): with `ai` / `cheap`, the protection ends while the node stalls. A throttled unit
  reports nothing cheap; without this rule a 7B AI service locked itself at `memory.high` for hours.
- Chart and image 0.2.0.

## Measured policy choice (V17, 3 runs per cell, mean ± sd)
- CPU server (3 cache services + 0.5B AI): cheap-only keeps a hit ratio of 0.768 ± 0.002; services first
  0.611 ± 0.013 (0.1: 0.57–0.58). GPU node (+ 7B on the GPU): 0.799 ± 0.004 against 0.713 ± 0.008. Both policies
  run every batch on both nodes.
- Services first cuts on-heap caches early, and their memory comes back to the node only after G1 uncommits it.
  Use `cheap` unless heavy work must never wait.

## Not yet in 0.2
- VRAM in the budget; multi-node; Unix socket channel; publication to Maven Central / a registry.
- A cache re-warm when its cap comes back (a cut cache refills only through misses, ~0.4 MiB/s in V15b).
