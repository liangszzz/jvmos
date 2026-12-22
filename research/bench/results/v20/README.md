# V20: the V19 load on ZGC

Every run up to V19c used G1. V20 runs the same load, limit and cells on ZGC (JDK 25, generational ZGC) and asks two
questions: does what V18–V19c found hold on ZGC, and how does ZGC compare with G1 cell for cell?

> **Correction (V20b, 2026-12-19).** Three things below need a qualification:
> - **Service-heap OOMs** ("Java heap space" in the services' stderr) occurred in 6 of these 25 runs, none on G1.
>   The table and findings did not count them.
> - **The ~500 MiB heap commit in finding 2 is a mean.** During batches, service heaps peak near `-Xmx` (900 MiB)
>   on both GCs.
> - **The wasted RECLAIMs in finding 3 include 32 a run on the AI.** The AI's memory is off-heap KV, so a RECLAIM
>   on it is wasted on G1 too. On the services alone: G1 12.0 worked and 8.8 wasted a run, ZGC 0 and 80.8.
>
> See `../v20b/README.md`.

## Setup
- Same load (A1 / batch window B / A2, 600 s), limit (3040M) and admission as V19–V19c; `bench/v20/v20.sh`.
- `bench/v15/v15.sh` has a GC switch: `GC=g1` (default, as before) or `GC=zgc`, which runs the services and the AI
  with `-XX:+UseZGC -Xms16m -XX:+ZUncommit -XX:ZUncommitDelay=5` (the default delay, 300 s, is longer than a run)
  and `-XX:SoftMaxHeapSize=$ZSOFT`.
- Cells (G1 results from V19b / V19c, same load): `kv-cheap`, `adm200-h128`, `adm230-h144`, `adm230-h320`,
  `adm200-h320`; 5 runs each.

### First pilot: no SoftMaxHeapSize (`zgc-nosoft/`)
Without a soft max, ZGC let each service heap grow to 700–770 MiB (`-Xmx900m`) whatever its cache held: in
`kv-cheap` the broker cut the caches to 34–107 MiB and the heap stayed there. ZGC's heap is backed by shared memory
(the slice showed 2.5 GB `shmem`), which the kernel cannot reclaim without swap. The slice stayed above the limit:
`kv-cheap` stalled 3 130 s, ran 4 / 57 batches and took ~3 500 s instead of 600; `adm200-h128` went the same way and
was stopped. The AI JVM crashed (SIGSEGV, truncated `hs_err`) while being torn down after the stalled run. The sweep
below uses `ZSOFT=500m`, about what a service heap commits on G1 on this load.

## Results (ZGC, SoftMaxHeapSize 500m; 5 runs per cell, mean ± sd; G1 from V19b / V19c)
| cell | batches (of 57) ZGC / G1 | hit ratio ZGC / G1 | AI p95 s ZGC / G1 | slice mean MiB ZGC / G1 | stall s |
|---|---|---|---|---|---|
| kv-cheap | **22.4 ± 5.3** / 46.6 | 0.758 / 0.747 | 7.7 / 9.3 | 2641 / 2320 | 0 |
| adm200-h128 | **37.0 ± 0.0** / 51.0 | 0.730 / 0.730 | 39.9 / 40.7 | 2563 / 2192 | 0 |
| adm230-h144 | **23.8 ± 2.4** / 45.0 | 0.758 / 0.757 | 35.0 / 40.2 | 2554 / 2302 | 0 |
| adm230-h320 | **19.0 ± 2.0** / 45.0 | 0.762 / 0.761 | 1.67 / 1.39 | 2571 / 2353 | 0 |
| adm200-h320 | **23.8 ± 3.2** / 50.6 | 0.733 / 0.733 | 1.60 / 1.38 | 2572 / 2256 | 0 |

Batches by phase on ZGC (A1 / B / A2, of 11 / 36 / 10): `kv-cheap` 11 / 6.4 / 5.0; `adm200-h128` 11 / 17.8 / 8.2;
`adm230-h320` 11 / 1.4 / 6.6. On G1 the window ran 24–30 of 36. Full tables: `zgc-soft500/table.md`.

Broker events per run (mean), G1 → ZGC:

| cell | admitted | refused, heap full | RECLAIM that handed memory back | RECLAIM wasted | MiB handed back per RECLAIM |
|---|---|---|---|---|---|
| kv-cheap | 52.8 → 33.4 | 149 → 0 | 15.0 → **0** | 24 → 88 | 134 → 0 |
| adm200-h128 | 62.0 → 42.8 | 12 → 0.8 | 6.8 → **0** | 13 → 127 | 133 → 1 |
| adm200-h320 | 58.8 → 38.4 | 17 → 0.8 | 8.0 → **0** | 26 → 128 | 88 → 0 |

## Findings
1. **On ZGC every cell runs far fewer batches; cache hit ratio and AI tail are unchanged.**
   - Batches fall by 14–28 of 57, almost all in the batch window. Hit ratio matches G1 to ±0.01 in every cell, and
     AI p95 is within 0.3 s (large bound) or a little better (small bound).
   - No stall in any run: with a soft max and admission the node stays safe on ZGC too.
2. **The slice runs 250–370 MiB fuller on ZGC, all of it in the service JVMs.**
   - The AI cgroup is the same (551 vs 562 MiB in `adm200-h320`). The three services hold ~100 MiB more each.
   - Their reported heap commit is only 35–40 MiB higher (about 500 vs 460–485 MiB). The rest, ~65 MiB a JVM, is
     outside the heap: ZGC's own structures (inferred from slice − AI − heap; not broken down by NMT).
3. **jvmos's reclaim path does nothing on ZGC.** `System.gc()` frees the heap, but ZGC keeps it committed. It
   collects only near the soft max and uncommits only pages idle for `ZUncommitDelay`. On G1 a RECLAIM handed back
   85–134 MiB, 7–15 times a run. On ZGC it handed back 0–1 MiB, 88–128 times a run, all counted as wasted. With
   less room and none recovered, admission holds batches back (admitted 33–43 vs 52–62).
4. **The order of the static cells turns over.**
   - On G1 a generous AI bound cost nothing (V19c). On ZGC the two h320 cells run the fewest batches (19.0 and 23.8),
     and `adm200-h128` runs the most (37.0): memory the AI holds is memory the batches cannot get.
   - `kv-cheap` is the most variable (17–29).
5. **The V19c comparison holds on ZGC for hit ratio and AI tail.** The generous static bound still beats the elastic
   budget on AI p95 (1.6 vs 7.7 s) at the same hit ratio. On batches no cell is close to its G1 result.

## What this changes
- Design doc v4.13: conclusions #74–78.
- jvmos 0.2 is G1-only in practice: its reclaim path relies on G1 shrinking the heap at a collection. On ZGC,
  admission still keeps the node safe, but nothing jvmos does gives memory back. Product docs say so.
- Next, V20b (`bench/v20/v20b.sh`): the agent's RECLAIM on ZGC also lowers `SoftMaxHeapSize` (a manageable flag) to
  the live set + 25 %, waits up to 1.5 s for the uncommit, and raises the soft max again as the live set grows. On
  a test program on WSL this took committed heap 476 → 338 MiB within the call and to 66 MiB 10 s later; when the
  live set grew to 360 MiB the soft max followed to 466 MiB. V20b runs with `ZUncommitDelay=1`, so it changes the
  agent and the delay together.
- ZGC's off-heap overhead (~65 MiB per JVM here) is memory no RECLAIM can return. A node of many small JVMs pays it
  per JVM.

## Limits
One node, one synthetic mix, 5 runs per cell, one soft max (500m) and one uncommit delay (5 s). The G1 columns
come from V19b / V19c, run a day earlier on the same node and commit level of the load. The off-heap split in
finding 2 is inferred, not measured with NMT.
