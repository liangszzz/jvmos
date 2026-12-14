# V15b: one price unit, and a services-first heap shrink that takes the cold tail first

V15 left two problems (results/v15, findings 4 and 5). V15b fixes both and re-runs the four elastic cells of V15 on the
same server, at the same limit (3040M, V15 calibration). The raw files are in `bench/results/v15b` on the server.

## Changes
1. **`KVCOST` reports a rate.** The engine now publishes `kv_rate_ms_per_s_per_mib`, in the caches' unit (ms of extra
   work per second per MiB given back).
   - It is priced at the first conversation past the cheap part, in the engine's drop order. Its one-off cost (SSD
     read, or recompute) is divided by the expected time until its user returns. That time comes from the return-gap
     distribution the engine already keeps for eviction by return.
   - A conversation past every observed gap costs 0. If the whole host tier is cheap, the marginal rate is 0.
   - The broker sorts every elastic unit with `price()`: `elastic_cost_ms_per_mib` (cache) or `kv_rate_ms_per_s_per_mib`
     (AI). The one-off `kv_cost_ms_per_mib` is now only a fallback for an older engine.
   - The V12App timeline has a new `rate_ms_per_s_per_mib` column.
2. **Services-first heap shrink takes the cold tail first.**
   - `heap_shrink` takes the cache's cheap part first. It takes the rest only when the tail is gone and the batch still
     does not fit.
   - It never takes while the last cut is still leaving the heap (`PEND`). Before this fix, `live_after_gc` lagged the
     cut by a GC, so the broker cut again before the first cut had shown up.

## Results (limit 3040M, 360 s, one run per cell)
| run | batches | hit ratio | DB req/s | cache MiB / svc | AI returning TTFT p50 / p95 s | recomputed | SSD reads | AI host tier MiB | AI one-off ms/MiB | **AI rate ms/s/MiB** | **cache rate ms/s/MiB** | heap shrinks |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| kv-svc | 36 / 36 | 0.581 (V15 0.570) | 154 | 86 (67) | 0.48 / 2.05 (3.05) | 0 | 0 | 94 | 446 | 11.9 | 2.24 | **1 (9)** |
| kv-cheap | 36 / 36 | 0.768 (0.769) | 84 | 211 | 0.51 / 4.01 (6.14) | 7 | 0 | 86 | 436 | 11.1 | 0.32 | 0 (0) |
| kv-cheap-ssd | 36 / 36 | 0.768 (0.769) | 84 | 212 | 0.50 / 2.38 (2.31) | 0 | 53 | 64 | 1 | 0.000 | 0.32 | 0 (0) |
| kv-svc-ssd | 36 / 36 | 0.554 (0.592) | 157 | 66 (84) | 0.49 / 2.44 (2.41) | 0 | 15 | 78 | 1 | 0.000 | 2.33 | **1 (8)** |

All cells: 0 stall, 0 failed AI turns. Values in brackets are from V15.

## Findings
1. **As a rate, the AI's KV on CPU costs 11–12 ms/s/MiB. Its one-off cost is ~440 ms/MiB.**
   - V15 estimated the rate at ~8 (one-off ÷ a mean return gap of ~60 s). Measured at the marginal conversation, it is
     somewhat higher.
   - The caches cost 0.3 ms/s/MiB at their cold tail and 2.2–2.3 once cut deep (services first).
   - The order is the same as in V15, so the results of the cheap cells did not move. It is now right by unit, not by
     the luck of magnitudes.
   - With the SSD tier, all of the AI's host tier is cheap, so its marginal rate is 0. Its KV is the first memory
     given, as in V15.
2. **The heap-shrink fix works: 8–9 shrinks became 1, and no cache is cut twice for one batch.**
   - In kv-svc the AI's p95 went 3.05 → 2.05 s.
3. **But the services-first hit ratio hardly moves (0.58 / 0.55), and the cause is not the heap shrink.**
   - The timeline of svc1 in kv-svc shows one node-level cut in the first 30 s: cache 399 → 15 MiB, cap 16 MiB. The
     first batches arrived then, and the AI's host tier was still empty, so the caches were the only elastic memory on
     the node.
   - It happened before the caches had enough samples for a miss curve (cheap = 0, as designed: nothing counts as cheap
     before 300 samples). So the cold-tail-first rule had nothing to choose from.
   - The cap is back at 400 MiB by t = 62 s, but a cache refills only through misses: ~0.4 MiB/s, 141 MiB at the end of
     the run.
   - Services first does what it says (the batches get their room at once). What it costs is set by how slowly a
     cache refills, not by how much the broker took.
4. **Cheap only stays the best point on every axis.** As in V15: 36 / 36 batches at a hit ratio of 0.77, and with SSD
   the AI's latency is close to calibration.

## Limits
- One run per cell. The svc cells differ from V15 by about the noise between runs (0.554 vs 0.592).
- No cell where the two units give a different order: on this node the AI's KV is either much dearer than the caches
  (no SSD) or free (SSD), whatever the unit. V16 (7B on the GPU, where recompute is cheap) is the test for that.
- A cache whose curve is still unknown reports a price of 0. That is "cheapest", where "unknown" would be the honest
  answer. It did not matter here, because nothing else could give at that moment.

## Next
- For services first: re-warm a cache when its cap comes back, or cut it in steps no faster than it can refill.
- V16: the same mix with the 7B on the GPU node.
