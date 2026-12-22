# V20b: a ZGC reclaim path through SoftMaxHeapSize

V20 found that jvmos's RECLAIM hands back nothing on ZGC: `System.gc()` frees the heap, but ZGC keeps it
committed. V20b changes the agent so that a RECLAIM on ZGC also lowers `SoftMaxHeapSize`, and runs the V20 sweep
again.

## Setup
- **Agent** (`agent/JvmosAgent.java`, commit `04bb66d`; G1 path unchanged). On ZGC, a RECLAIM does four things:
  1. Runs `System.gc()`.
  2. Sets `SoftMaxHeapSize` (manageable at run time through `HotSpotDiagnosticMXBean`) to
     min(configured, max(64 MiB, live + 25 % + 16 MiB)).
  3. Waits up to 1.5 s for the committed heap to fall to the new soft max + 32 MiB.
  4. Starts a daemon thread, which raises the soft max again (up to the configured value) when the live set grows
     past it, checking once a second.
- **Flags**: same as V20 (`SoftMaxHeapSize=500m`, `-Xms16m`, `-Xmx900m` per service), but with
  `ZUncommitDelay=1` instead of 5. **The agent and the delay changed together**, so the effects below cannot be
  split between them.
- **Load and cells**: same load, limit (3040M), admission and cells as V20 / V19c, 5 runs each;
  `bench/v20/v20b.sh`.
- **Watchdog** (`bench/v15/v15.sh`, commit `7e5f5ab`):
  - The first attempt froze in r1 `adm230-h144` (below) and was stopped by hand. Its raw data is in
    `zgc-soft500-frozen/`.
  - The existing deadline sends SIGTERM to the AI 900 s after the load ends. During the freeze it fired 8 970
    times and the AI never exited.
  - Now, past that deadline, `v15.sh` lifts the slice's MemoryHigh, sends TERM to the AI, and sends KILL 30 s later.
    The run is marked in `TAG.watchdog`.
  - The sweep was then run again from the start.

## Results (5 runs per cell, mean ± sd)
| cell | batches (of 57) V20b / V20 / G1 | hit ratio V20b | AI p95 s V20b / V20 | slice mean MiB V20b / V20 / G1 | runs with a stall > 60 s |
|---|---|---|---|---|---|
| kv-cheap | **26.8 ± 3.6** / 22.4 / 46.6 | 0.730 ± 0.070 | 7.6 / 7.7 | 2622 / 2641 / 2320 | 1 (503 s) |
| adm200-h128 | **38.2 ± 9.8** / 37.0 / 51.0 | 0.731 | 36.9 / 39.9 | 2510 / 2563 / 2192 | 0 |
| adm230-h144 | **28.0 ± 6.2** / 23.8 / 45.0 | 0.732 ± 0.073 | 32.9 / 35.0 | 2672 / 2554 / 2302 | 2 (1 165 s, watchdog; 679 s) |
| adm230-h320 | **21.6 ± 2.9** / 19.0 / 45.0 | 0.769 | 1.46 / 1.67 | 2558 / 2571 / 2353 | 0 |
| adm200-h320 | **34.6 ± 5.3** / 23.8 / 50.6 | 0.740 | 1.68 / 1.60 | 2543 / 2572 / 2256 | 0 |

Batches in the batch window B (of 36): `kv-cheap` 11.0, `adm200-h128` 19.2, `adm230-h144` 12.4,
`adm230-h320` 5.2, `adm200-h320` 17.4. On G1 the window ran 24–30. Full tables are in `zgc-soft500/table.md`.

Broker events and service heaps, per run (mean):

| cell | admitted V20b / V20 | RECLAIM that handed memory back V20b / V20 | RECLAIM wasted V20b / V20 | MiB per RECLAIM that worked | service-heap OOM, runs of 5, V20b / V20 |
|---|---|---|---|---|---|
| kv-cheap | 37.4 / 33.4 | **5.4** / 0 | 57.6 / 88.4 | 121 | 5 / 3 |
| adm200-h128 | 45.8 / 42.8 | **7.4** / 0 | 54.2 / 127.0 | 138 | 4 / 0 |
| adm230-h144 | 34.8 / 40.4 | **3.4** / 0 | 48.2 / 106.2 | 137 | 5 / 1 |
| adm230-h320 | 38.2 / 37.2 | **5.0** / 0 | 58.0 / 115.0 | 132 | 4 / 1 |
| adm200-h320 | 41.6 / 38.4 | **6.8** / 0 | 58.6 / 128.4 | 125 | 5 / 1 |

Wasted RECLAIMs include those on the AI, 21–35 a run on every GC (finding 1). For comparison, G1 (V19b / V19c) admitted 52–62 per run and had 7–15 working RECLAIMs of 85–134 MiB. No G1 run
logged a service-heap OOM.

## Findings
1. **The reclaim path now works on ZGC, at about half G1's rate.** RECLAIMs on the three services, per run
   (the AI's heap is small and its memory is off-heap KV, so a RECLAIM on the AI is "wasted" on every GC: 21–35 a
   run):

   | | handed memory back | wasted |
   |---|---|---|
   | G1 (V19c) | 12.0 | 8.8 |
   | ZGC, V20 | 0 | 80.8 |
   | ZGC, V20b | 5.6 | 20.7 |

   - A RECLAIM that works returns 96–130 MiB (median per service), as much as on G1.
   - Of the services' wasted RECLAIMs, three in four uncommit nothing within the call. The rest uncommit 1–63 MiB,
     below the broker's 64 MiB minimum. A GC frees 22–158 MiB (median), but the committed heap does not fall. The
     likely reasons are a soft max that is no lower than the committed heap (live + 25 % is close to it), or an
     uncommit that ends after the 1.5 s wait. The data does not tell these apart.
2. **Batches rise in every cell, but stay far below G1.**
   - The gain over V20 is 1–11 batches. Only `adm200-h320` (23.8 → 34.6) is well clear of the spread.
     `kv-cheap`, `adm230-h144` and `adm230-h320` gain about one sd (2.6–4.4). `adm200-h128` is within noise: it ran
     21–45 batches.
   - Every cell is still 13–23 batches below G1.
   - Hit ratio and AI p95 are unchanged from V20 except where a run stalled.
3. **ZGC can freeze the node, and admission does not prevent it.**
   - Across 30 runs, `adm230-h144` froze once in each attempt, and a third run there stalled 679 s. `kv-cheap`
     stalled 503 s once.
   - The freeze goes like this:
     1. The slice passes MemoryHigh. Most of what it holds is ZGC heap backed by shared memory, which the kernel
        cannot reclaim without swap.
     2. The kernel throttles every process in the slice, including the GC threads.
     3. Garbage piles up: `svc2` held a 229 MiB cache with 860–900 MiB of heap in use, then threw "Java heap
        space".
     4. The slice never comes back under the limit. The first attempt sat at 3 760 MiB against 3 040 MiB for
        1 h 43 min, and the processes could not even exit on SIGTERM until MemoryHigh was lifted.
   - On G1 the same cells never stalled.
4. **Service-heap OOMs are far more frequent: 23 of 25 runs, against 6 of 25 in V20 and none on G1.**
   - Service heaps touch `-Xmx` (900 MiB) during batches on both GCs: every G1 service peaks at 900 MiB. G1
     copes; ZGC throws OOM.
   - The lower soft max (live + 25 %) or the 1 s uncommit delay makes this worse. They changed together, so which
     one is not known.
5. **The slice is no smaller than in V20 (2510–2672 vs 2554–2641 MiB).** The memory handed back is taken again by
   more admitted batches (35–46 vs 33–43 a run), and ZGC's per-JVM overhead outside the heap stays.

## What this changes
- **Design doc v4.14**: conclusions #79–82.
- **jvmos 0.2 stays G1-only.** The ZGC reclaim path stays in the agent but is not recommended. It returns memory
  sometimes, but it does not close the gap to G1, and it comes with more OOMs.
- **On ZGC without swap, a node can freeze under MemoryHigh**, and admission does not stop it. The product docs say
  so.
- **Untested ideas for ZGC**:
  - Count memory uncommitted after the call: the broker reads the committed heap again a few seconds later.
  - Set the soft max target below the committed heap, not at live + 25 %.
  - Give swap to the slice, so that shmem can leave memory.

  None of these is measured.

## Limits
- One node, one synthetic mix, 5 runs per cell.
- One soft max (500m), and one setting each for the soft-max target (live + 25 %) and the wait (1.5 s).
- The agent and `ZUncommitDelay` changed together.
- G1 columns come from V19b / V19c, run one to two days earlier on the same node.
- The OOM count is read from the services' stderr. Batches lost to an OOM are not counted separately.
