# Experiment E12: lowering the idle floor per VM

E11 showed that at `MemoryHigh=1900M` the binding constraint is not the admission policy but the idle floor:
three idle services keep the cgroup near 1650 MiB, so only 4 of 26 batches ever fit.

## Where an idle VM's memory goes (`bench/e12-floor.sh`, one VM after warm-up + reclaim)
QEMU RSS 450 MiB. In the guest (new agent command `MEM`): 372 MiB used, of which
| part | MiB |
|---|---|
| Java heap committed (live ~102) | 130 |
| G1 data structures (remembered sets, card table, …) | 39 |
| Metaspace + class space | 35 |
| Code cache + CDS archive | 30 |
| other JVM native (threads, symbols, arenas, NMT) | ~17 |
| **guest page cache** (EROFS image: JRE, jar) | **94** |
| guest kernel, slab, page tables | ~10 |
QEMU itself and pages not yet reported free account for the remaining ~80 MiB.

**JVM flags hardly move it** (`ReservedCodeCacheSize=32m`, `G1HeapRegionSize=1m`, `Min/MaxHeapFreeRatio=5/10`:
all within ±10 MiB). **Dropping the guest page cache does: −62 MiB per VM** (new agent command `DROPCACHES`;
the freed pages go back to the host through free page reporting). The cache is the system image read at start-up,
which is mostly never needed again.

## Policy run: broker `--drop-caches 20`
Under pressure, ask each VM to drop its page cache at most every 20 s. Otherwise the E11 configuration
(concurrent reclaim, headroom 500, held hint, need-sized queue admission). Raw files: `../e8/e12-*`.
The cgroup over the first 20 s sits at ~1380 MiB instead of ~1420 MiB.

| limit | configuration | stall | light errors | items p99 | batches done / 26 | batch p50 / p95 | QEMU CPU |
|---|---|---|---|---|---|---|---|
| 1900M | no admission (E10) | 120 s (collapse) | 13 077 | 15.9 s | 11 | – | 280 s |
| 1900M | need-sized admission (E11, 2 runs) | 0 | 0 | 8 ms | 4 / 4 | – / 9–10 s | 134–138 s |
| 1900M | **+ drop page cache (E12, 2 runs)** | 0.6 / 0.1 s | **0** | 15 / 9 ms | **19 / 22** | 16–18 / 49–50 s | 156–160 s |
| 2200M | need-sized admission (E11) | 0.1 s | 0 | 16 ms | 26 | 11.5 / 32 s | 161 s |
| 2200M | + drop page cache (E12) | 0.1 s | 0 | 11 ms | 24 | 11.3 / 45 s | 159 s |

## Findings
1. **The page cache is the cheapest part of the floor to remove, and it decides capacity near the limit.**
   At 1900M about 60–70 MiB per VM, ~200 MiB for three, turns "4 of 26 batches" into "19–22 of 26",
   still without collapse and with light traffic unthrottled (items p99 9–15 ms, 0 errors).
2. The batches that now run queue for a long time (p95 ~50 s; the rest time out after 50 s in the queue): 1900M is
   still below what this workload needs. That is now a placement decision, not something one host can fix.
3. At 2200M, where capacity is not short, dropping the cache brings nothing (24 vs 26 batches, p95 45 vs 32 s;
   1 run each, within the variance seen so far). It should be done only when admission is blocked.
4. The JVM's own floor (heap at live + ~25 %, G1 structures, metaspace, code) is ~265 MiB and does not respond to
   flags. Lowering it needs structural changes: sharing read-only JVM memory across VMs (CDS/code via a shared
   DAX/virtio-pmem mapping), or a smaller collector footprint.

## Consequences for the design
- Host → guest **`DROPCACHES`** (or a standing "keep page cache under N MiB" policy) belongs with RECLAIM: for a
  JVM-only guest the page cache is almost entirely start-up I/O. With an immutable EROFS image, mapping it via
  DAX would avoid the duplicate copy in each guest altogether.
- Order of host actions under pressure: reclaim garbage (RECLAIM) → drop guest caches → hold back heavy work
  (ADMIT) → placement.

## Limits
2 runs at 1900M, 1 at 2200M; one service. The first-20 s cgroup level is a rough floor estimate.
