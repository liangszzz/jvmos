# V17: services first without over-taking, unknown prices, and 3 runs per cell

V15b and V16 left the services-first hit ratio low and measured each cell once. V17 fixes the broker and repeats
every cell 3 times. The mixes and limits are V15's (CPU server, 3040M) and V16's (GPU node, 7B, 6161M).
`bench/v17/v17.sh cpu|gpu`; `v17-table.py` gives mean ± sd over the repetitions.

## Fixes (found during V17; the first two runs were stopped and restarted)
1. **An unknown price is no longer free.**
   - Before: a cache with too few samples for its miss curve, or an AI that had seen fewer than 32 returns, reported
     0, which sorts as the cheapest.
   - Now they report -1. The broker and the agent sort unknown prices last.
2. **Services first spreads a cut it cannot price.**
   - Run 1, kv-svc, at 12 s: every price was still unknown, so the whole deficit (~256 MiB) came from the first
     cache in the list (331 → 32 MiB, into its hot set). The other two caches kept 399 MiB.
   - `services_plan` now takes in three passes:
     1. every unit's cold tail;
     2. units with a known price, cheapest first;
     3. units with an unknown price, in proportion to what each can give.
3. **A cap is set from what a unit holds now.**
   - The cap covers heap + cache. Under an older, lower cap, a batch that grew its own JVM's heap was charged to that
     JVM's cache again, though the batch's room was already in the deficit. Caches fell to ~60 MiB in run 2.
   - Cuts and growth now start from the unit's current size.
4. (Probe, one cell before the full run: kv-svc hit ratio 0.613.)

## Results (3 runs per cell, mean ± sd)
**CPU server** (3 cache services + 0.5B AI on CPU, 3040M)

| run | batches | hit ratio | DB req/s | cache MiB / svc | AI returning p95 s | recomputed | heap shrinks |
|---|---|---|---|---|---|---|---|
| kv-svc | 36 / 36 | **0.611 ± 0.013** | 136 ± 6 | 86 ± 11 | 3.14 ± 1.03 | 3.7 ± 4.0 | 0.7 ± 0.6 |
| kv-cheap | 36 / 36 | **0.768 ± 0.002** | 84 ± 1 | 212 ± 3 | 3.96 ± 0.06 | 6.0 ± 0.0 | 0 |
| (V15 / V15b kv-svc, 1 run each) | 36 / 36 | 0.570 / 0.581 | 150 / 154 | 67 / 86 | 3.05 / 2.05 | 2 / 0 | 9 / 1 |

**GPU node** (3 cache services + 7B on the GPU, 6161M)

| run | batches | hit ratio | DB req/s | cache MiB / svc | AI returning p95 s | recomputed | AI host tier MiB | heap shrinks |
|---|---|---|---|---|---|---|---|---|
| kv-svc (rate) | 36 / 36 | **0.713 ± 0.008** | 110 ± 5 | 172 ± 8 | 0.223 ± 0.015 | 118 ± 8 | 2112 ± 25 | 5.3 ± 0.6 |
| kv-svc-oneoff (control) | 36 / 36 | **0.675 ± 0.026** | 120 ± 11 | 153 ± 17 | 0.197 ± 0.006 | 106 ± 10 | 2181 ± 31 | 3.0 ± 0 |
| kv-cheap | 36 / 36 | **0.799 ± 0.004** | 77 ± 2 | 275 ± 9 | 0.217 ± 0.006 | 137 ± 5 | 2024 ± 16 | 1.0 ± 0 |
| (V16, 1 run each: svc / oneoff / cheap) | 36 / 36 | 0.700 / 0.596 / 0.798 | 117 / 153 / 77 | 178 / 100 / 274 | 0.23 / 0.20 / 0.22 | 119 / 69 / 145 | | 6 / 3 / 2 |

All 15 cells: 0 stall, every batch, no AI stopped. Prices on the GPU: AI 0.17–0.20 ms/s/MiB, caches 0.34–1.07.

## Findings
1. **Cheap only is the stable best on both nodes.**
   - Hit ratio 0.768 ± 0.002 on CPU and 0.799 ± 0.004 on GPU; database load the lowest; every batch.
   - Its sd is the smallest of all cells: each unit gives only its own cold tail, so the outcome hardly depends on
     timing.
2. **The fixes help services first, but it stays well below cheap only.**
   - CPU: 0.611 ± 0.013 against 0.570 / 0.581 before (V15, V15b), 2–3 sd above.
   - The early cut is now spread. What is left is the policy itself: heavy work gets its room at once. On-heap memory
     a cache frees returns to the node only when G1 uncommits it, so the deficit persists for a while and the cut
     continues.
   - A cut cache refills only through misses.
3. **The price unit still points the right way on the GPU node, but V16 overstated its effect.**
   - With the fixes: rate 0.713 ± 0.008 against the one-off control 0.675 ± 0.026. The difference is +0.04, about
     1.4 sd of the difference with n = 3. Database load is 110 against 120 req/s.
   - The AI pays 12 more recomputes and +0.026 s of p95.
   - In V16 (one run each, before the fixes) the gap was 0.10. Most of it came from over-taking (fixes 2–3): the
     one-off sort sent the early cuts deep into the caches, and the old cap logic made each cut larger.
   - Once cuts are spread and sized right, the order decides less. Cold tails go first in either unit, and only pass
     2 uses the price order.
4. **The noise is small where it matters for the policy choice.** The sd of the hit ratio is 0.002–0.026 across
   cells. The cheap vs services gap (0.09–0.16) is many sd; the rate vs one-off gap is not.

## Limits
- 3 runs per cell, one host per node type, one workload mix each.
- The rate vs one-off result needs more runs (or a mix where the AI holds less of the cheap memory) to be firm.
- Services first could be softened further by re-warming a cache when its cap comes back, or by cutting no faster
  than G1 returns on-heap memory. Not done: `cheap` is the recommended policy in 0.2.0.
