# V13: application caches as elastic memory — a Caffeine cache reports its price

**Question.** V11–V12 made an AI service's off-heap KV elastic, with a price. An application cache is the same kind
of memory: it can be dropped, and what is dropped is loaded again from the database later. Today the cache's size is
fixed at configuration time, and the node sees the cache only as live heap; RECLAIM (a GC) cannot free it. Can a
Caffeine cache report what part of it is cheap to give back, and does the node then get room for heavy work without
paying for it in hit ratio?

## What was built
- **Agent: an elastic-memory SPI (`JvmosHints.Elastic`).**
  - A component reports bytes held, the part that is cheap to give back, a price (ms per s per MiB) and whether
    its bytes are on the heap, and accepts a new limit.
  - On `MEMBUDGET` the agent splits the budget across registered components, cheap parts first and cheapest
    component first. When an on-heap component shrank, it starts a GC so that the memory reaches the OS.
  - STAT appends `elastic_mib`, `elastic_cheap_mib`, `elastic_onheap_mib`, `elastic_cost_ms_per_mib`, `fixed_mib`
    (the heap without the cache) and `mem_budget_mib`.
- **Caffeine adapter (`bench/v13/JvmosCache.java`).**
  - A weight-bounded Caffeine cache (bytes). The agent moves the bound with
    `policy().eviction().setMaximum()`, never above the configured maximum.
  - **Price from a miss-ratio curve.**
    - Reuse distances are taken from 1 in 16 keys (SHARDS-style): the bytes of distinct sampled keys touched since
      the key's last access, scaled by 16. The histogram halves every 60 s.
    - HR(c) is an LRU curve. W-TinyLFU should do at least as well, but see Finding 5.
    - **Cold tail** = size − c\*, where c\* is the smallest size whose hit ratio is within 5 points of the hit ratio
      at the configured maximum.
    - **Price** = hit ratio lost per MiB below c\* × requests/s × load ms.
  - Warm-up seeds the sampled history in warm order. Without that, a key reused once in 20 minutes looks like a
    compulsory miss for a whole run, and the curve comes out flat: the first estimate called 383 of 400 MiB cheap.
  - Before 300 samples nothing counts as cheap.
- **Broker.**
  - Units reporting `elastic_*` get a budget like the AI's KV (V11), with the cheapest unit first.
  - **Heap shrink.** When the heap check holds a heavy unit in a JVM whose heap holds an elastic cache, the broker
    asks that JVM to give back what the unit needs: all of it with `--kv-prio services`, only the cold tail with
    `--kv-prio cheap`.
  - **Pending release.** Memory ordered released but still in the unit's RSS (on-heap memory leaves only after a GC)
    counts as coming. Without that, the broker cut again while the GC ran and overshot.
- **Service (`V13Svc`).**
  - The E8 service (light reads, reports, batch jobs admitted by the agent) on the JDK HTTP server, `-Xmx900m`.
  - Adds `/api/product?id=` behind a 400 MiB Caffeine cache (products 2–10 KiB, 200 000 keys), started warm.
- **Database (`V13Db`).** Outside the slice: 4 workers, 5 ms + 0.3 ms CPU per lookup.
- **Load.** LoadGen as V10–V12 (items, reports, batches 150–350 MiB) plus 150 product reads/s per service, Zipf
  0.9. The product stream comes from its own random stream, so the other schedules are unchanged.
- **Node.** 3 services in one `MemoryHigh` slice (CPU server, CPUs 8–15), broker V10b (parallel admission + heap
  check). Limit = calibration mean + 100 = 2 605 MiB. 360 s per run, one run per cell.

## Results

| run | batches completed | hit ratio | DB requests/s mean / p95 | cache MiB / service | product p99 ms | cgroup peak MiB | heap holds | heap shrinks |
|---|---|---|---|---|---|---|---|---|
| calibration, no limit | 34 / 36 | 0.855 | 62 / 77 | 399 | 8 | 2 827 | – | – |
| fixed 400 MiB (today) | 14 / 36 | 0.855 | 58 / 78 | 399 | 8 | 2 555 | 0 | – |
| small: sized down to 100 MiB by hand | 36 / 36 | 0.641 | 162 / 195 | 99 | 8 | 1 702 | 12 | – |
| soft values, 400 MiB | 33 / 36 | 0.669 | 148 / 210 | 195 | 9 | 2 539 | 11 | – |
| elastic, services first (take as needed) | 36 / 36 | 0.596 | 183 / 216 | 85 | 9 | 2 285 | 25 | 22 |
| **elastic, cheap (cold tail only)** | **36 / 36** | **0.766** | **106 / 123** | 206 | 8 | 2 370 | 11 | 0 |

All runs: 0 stall, 0 errors on light requests (items p99 2–3 ms). Product p50 < 1 ms everywhere: a miss costs the
DB's 5 ms, and the DB was never saturated (≤ 220 requests/s of ~750).

Earlier runs, kept in `first/` and `second/`:
- First run, before the two fixes. Cheap was measured from the current size and ratcheted down; the broker
  overshot while the GC ran. Both elastic modes ended near 85–89 MiB and a hit ratio of 0.59–0.61, worse than
  sizing by hand.
- Second run, without the minimum-sample rule: hit ratio 0.753, DB 111/s.

## Findings
1. **An unmanaged cache takes the batches' room.**
   - With caches at 400 MiB, only 14 / 36 batches complete. The node is stable (0 stall), but the heaps are full of
     cache: the heap check holds batches that would not fit, and the node has no room for others.
   - The node sees the cache as live data. RECLAIM frees nothing, as with V11's off-heap KV.
2. **Sizing by hand trades hit ratio for room; reporting the price does better on both.**
   - 100 MiB by hand: all 36 batches, but DB load ×2.8 (162 vs 58 requests/s) and hit ratio 0.64.
   - Cold tail only: all 36 batches, hit ratio 0.77, DB load ×1.8 (106/s). The cache settles at ~206 MiB per
     service, not 100, because the node takes only what the cache itself says is cheap.
   - Of the hit ratio a 400 MiB cache has over a 100 MiB one, about half is kept.
3. **"Services first" over-takes, as with V11's KV.**
   - Taking as needed shrinks the caches to ~85 MiB: hit ratio 0.60, DB load ×3.2. It is worse than sizing by hand.
   - Re-growing is slow: a cache refills only from misses, at ~0.4 MiB/s per service. It is back to ~145 MiB after
     5 minutes.
   - Giving cache memory back is fast and getting it back is slow. That asymmetry is why a cache should report a
     floor (c\*) and not just a size.
4. **Soft references are the wrong tool.** 33 / 36 batches, hit ratio 0.67. The GC clears soft values under heap
   pressure, regardless of their value. The cache halved to ~195 MiB, but the hit ratio fell to 0.67 — worse than
   the cold-tail policy's 0.77 at a similar size. The GC does not know which entries are cheap.
5. **The estimate is optimistic and needs history.**
   - At the size it settled at, the curve predicted a hit ratio of ~0.86. The measured one is 0.77, so the cache
     lost ~9 points, not the 5 it was configured to accept.
   - Likely causes:
     - the warm-order seeding is a best case;
     - LRU and W-TinyLFU differ;
     - the sampled history is short (minutes, against reuse distances of tens of minutes).
   - The price is right in direction and order of magnitude, not in its last points. A production version needs a
     longer history, for example persisted across restarts, or a ghost list for the evicted keys.
6. **The two mechanisms are needed together.**
   - The node-level budget (`MEMBUDGET`) gives room in the slice.
   - The heap shrink lets a batch run in a JVM whose own heap is full of cache. In services-first mode it took 22
     cuts; in cheap mode, none after the node-level cut.
   - Both use the same protocol as V11–V12, so the broker needs no cache-specific rule.

## Limits
- One run per cell, one host. One cache per service, one key distribution (Zipf 0.9), a database that never
  saturated.
- The DB's own capacity is not in the price. The price counts the service's extra load time, not the shared DB's
  queueing as several services miss at once.
- The service is the JDK HTTP server, not Spring. The 0.2 starter would wrap Spring's `CaffeineCacheManager` the same
  way.

## Next
- Combine with the AI's KV in one node, both reporting prices, to test that the broker's cheapest-first order
  splits one budget across different kinds of elastic memory.
- A longer-lived estimate (ghost entries, persisted histogram), and a price that includes the DB's spare capacity.
- Starter integration: an `Elastic` wrapper for Spring Cache / Caffeine, registered automatically.
