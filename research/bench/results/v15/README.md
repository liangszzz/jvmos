# V15: one node, three kinds of elastic memory under one budget

**Question.** V11–V14 made each kind of memory elastic on its own: an AI service's KV (V11–V12), an application cache
(V13), the KV's SSD tier (V14). Each reports how much it can give back and at what price. On one node, with all of
them and batch jobs in one memory limit, does the broker's single rule — take what is cheap, cheapest unit first —
split the budget well? And does the split move when a price changes (the AI gets an SSD tier)?

## Setup
- **Node.** The CPU server (16 threads, NVMe), one `MemoryHigh` slice (`jvmosv15.slice`):
  - 3 × V13Svc: E8 service (light reads, reports, batch jobs 150–350 MiB) + a 400 MiB Caffeine product cache,
    `-Xmx900m`, CPUs 8–13. 150 product reads/s per service, Zipf 0.9.
  - 1 × V12App: the embedded AI runtime, Qwen2.5-0.5B Q8_0 on CPU (6 threads, CPUs 0–5), 40 simulated users, think
    30–90 s, eviction by expected return. Optional SSD tier (V14, O_DIRECT, NVMe).
  - Outside the slice: the database (V13Db, CPUs 6–7), load generator and broker (CPUs 14–15).
- **Broker** V10b (parallel admission + heap check) + V12b (stall fallback) + V13 (elastic units, heap shrink).
- **Limit** = calibration mean + 100 = 3 040 MiB (mean 2 940, peak 3 336). 360 s per run, one run per cell.
- Scripts: `bench/v15/v15.sh`, `v15-all.sh`, `v15-table.py`.

| cell | broker | caches | AI KV |
|---|---|---|---|
| cal | none, no limit | fixed 400 MiB | managed by the AI alone |
| fixed (today) | admission only | fixed 400 MiB | not in the node's budget |
| kv-svc | budget, services first (take what the batches need, cheapest unit first) | elastic | in the budget |
| kv-cheap | budget, cheap only (each unit gives what it reports as cheap) | elastic | in the budget |
| kv-cheap-ssd | as kv-cheap | elastic | + SSD tier |
| kv-svc-ssd | as kv-svc | elastic | + SSD tier |

## Results

| run | batches completed | batch p95 s | hit ratio | DB req/s | cache MiB / svc | AI returning TTFT p50 / p95 s | AI recomputed | AI SSD reads | AI host tier mean MiB | AI KV price ms/MiB | heap shrinks | cgroup mean / peak MiB |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| cal, no limit | 35 / 36 | 8.0 | 0.855 | 53 | 399 | 0.50 / 1.96 | 0 | – | 93 | 441 | – | 2 925 / 3 336 |
| fixed (today) | **12 / 36** | 47.0 | 0.855 | 53 | 399 | 0.47 / 2.60 | 0 | – | 94 | 475 | – | 2 777 / 2 929 |
| kv-svc | 36 / 36 | 13.8 | 0.570 | 150 | 67 | 0.51 / 3.05 | 2 | – | 88 | 493 | 9 | 1 670 / 2 686 |
| kv-cheap | 36 / 36 | 15.9 | **0.769** | 83 | 213 | 0.56 / 6.14 | 9 | – | 87 | 494 | 0 | 2 268 / 2 740 |
| **kv-cheap-ssd** | **36 / 36** | 10.8 | **0.769** | 84 | 213 | **0.49 / 2.31** | **0** | 54 | 65 | **1** | 0 | 2 207 / 2 809 |
| kv-svc-ssd | 36 / 36 | 8.8 | 0.592 | 147 | 84 | 0.50 / 2.41 | 0 | 2 | 87 | 1 | 8 | 1 703 / 2 556 |

All runs: 0 stall, 0 errors on light requests and product reads (product p99 9–12 ms), AI 199–205 turns, 0 failed.
The caches report a price of 1.5–2.7 ms per second per MiB (hit ratio lost × requests/s × load ms).

## Findings
1. **Unmanaged, the caches take the batches' room, as in V13.** `fixed`: 12 / 36 batches (cal 35 / 36). The AI is
   unaffected; it is the services' heaps, full of cache, that hold the batches back.
2. **"Cheap only" works across kinds: every unit gives what is cheap for it, and that is enough.**
   - `kv-cheap`: 36 / 36 batches at a hit ratio of 0.77, against 0.57 for services first. DB load is ×1.6 the
     calibration's, against ×2.8.
   - The caches gave their cold tails (~186 MiB each). The AI's KV on CPU costs ~490 ms/MiB to recompute, so it
     reported almost nothing as cheap and gave little.
   - The same policy, the same messages and no rule per kind of memory. Only the reported prices differ.
3. **When a price changes, the split follows.** With the SSD tier the AI's price falls from ~490 to 1 ms/MiB:
   - The AI now gives first: its host tier mean falls 87 → 65 MiB. Its KV goes to NVMe and comes back by 54 reads,
     with 0 recomputes.
   - Returning TTFT p95 6.14 → 2.31 s, close to calibration (1.96). Batch p95 15.9 → 10.8 s.
   - The caches keep the same size and hit ratio (213 MiB, 0.769).
   - `kv-cheap-ssd` is the only run that is at or near calibration on every axis: batches, hit ratio, AI latency.
4. **Services first over-takes the caches, and the reason is structural.**
   - `kv-svc` and `kv-svc-ssd`: caches at 67–84 MiB, hit ratio 0.57–0.59, DB ×2.8. The slice runs ~1.3 GiB below
     its limit.
   - The AI is barely cut (budget back to its maximum at the end), even when its KV is the cheapest memory on the
     node (`kv-svc-ssd`: 2 SSD reads).
   - The cuts come from the **heap shrink** (8–9 per run), not from the node budget. A batch held by the heap check
     needs room in *its own* JVM's heap, and only that JVM's cache can give it. The AI's KV, in another process,
     cannot. Price order can arbitrate the node's memory; it cannot arbitrate a JVM's heap.
   - Taking all that is needed from a cache is fast; refilling it takes minutes (V13 finding 3). So the caches stay
     small long after the batch.
   - With cheap only, the heap shrink took nothing after the node-level cut (0 shrinks): the cold tails had already
     made room in each heap.
5. **The prices are in different units, and the order was right only because the magnitudes were far apart.**
   - A cache reports a rate: ms of extra load time per second, per MiB given. The AI reports a one-off cost: ms of
     recompute (or read) per MiB, paid when the conversation returns.
   - As a rate the AI's KV costs about one-off ÷ mean return gap: ~490 / 60 ≈ 8 ms/s/MiB without SSD and ~0.02 with
     SSD, against the caches' 1.5–2.7. The broker compared 490 and 1 against ~2 and got the same order — by luck of
     magnitude, not by design.
   - A KV whose recompute cost were ~100 ms/MiB would sort after the caches as reported but before them as a rate.
     The protocol needs one unit. `KVCOST` should report a rate, using the return-gap distribution the engine
     already measures for eviction by return.

## Limits
- One run per cell, one host, one AI model on CPU, 40 users. The AI's host tier is small here (~90 MiB). The AI is
  CPU-bound and its working set is in its slots, so the node had little KV to take.
- The node never ran short enough to test the price order under a deficit larger than all cheap parts together.
- The price-unit mismatch (finding 5) is not fixed in this run.

## Next
Findings 4 and 5 are addressed in V15b (results/v15b): `KVCOST` as a rate and a cold-tail-first heap shrink.
- `KVCOST` as a rate (ms per second per MiB) from the measured return gaps; then a cell where the order differs
  between the two units.
- Services first with a cap on the heap shrink (cold tail first, then the rest only if the batch still does not fit).
- A heavier AI (7B on the GPU node, ~5 GiB host tier) with the caches, where the AI holds most of the elastic memory.
