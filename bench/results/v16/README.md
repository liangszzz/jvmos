# V16: the 7B AI on the GPU and the caches on one node, one budget

V15 on the busy GPU node (WSL2, RTX 4070 Ti, 16 threads, 24 GiB). One `MemoryHigh` slice holds:
- 3 x V13Svc, each with a 400 MiB Caffeine cache in front of a database outside the slice, plus batch jobs (as V15);
- 1 x V12App with Qwen2.5-7B Q4_K_M on the GPU, 120 users, think time 20–60 s (as the V12/V14 gpu7b cells).

Here the AI's KV host tier is most of the elastic memory (~2.7 GiB), and a recompute is cheap (GPU prefill, ~3 ms/MiB
one-off). Users return often, so as a rate the KV is *cheaper* than the caches: 0.06–0.18 ms/s/MiB against
0.33–0.35. This is the first cell where the two price units (V15b) give a different order.
- As a one-off cost, the KV sorts after the caches (3 ms/MiB against 0.35).
- As a rate, it sorts before them.

Scripts: `bench/v16/v16-gpu.sh` (sets the AI env and calls `bench/v15/v15-all.sh`). Calibration: mean 6061 MiB, peak
8546 MiB, limit = mean + 100 = **6161M**. Each cell runs 360 s. The two `oneoff` cells are a control: the broker run
with `--price-unit oneoff` sorts as V13–V15 did.

## Results
| run | stall s | batches | hit ratio | DB req/s | cache MiB / svc | AI turns | AI returning TTFT p50 / p95 s | recomputed | SSD reads | AI host tier MiB | AI rate ms/s/MiB | cache rate ms/s/MiB | heap shrinks |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| cal (no limit) | 0 | 34 / 36 | 0.855 | 56 | 399 | 947 | 0.07 / 0.12 | 0 | 0 | 2662 | 0.18 | 0.35 | – |
| fixed (today) | **333** | **17 / 36** | 0.854 | 18 | 399 | AI stopped at the deadline | – | – | – | – | – | – | 0 |
| kv-svc (rate) | 0 | 36 / 36 | **0.700** | 117 | 178 | 946 | 0.08 / 0.23 | 119 | 0 | 2106 | 0.16 | 0.92 | 6 |
| kv-svc-oneoff (control) | 0 | 36 / 36 | 0.596 | 153 | 100 | 946 | 0.08 / 0.20 | 69 | 0 | 2319 | 0.18 | 2.56 | 3 |
| kv-cheap (rate) | 0 | 36 / 36 | 0.798 | 77 | 274 | 946 | 0.08 / 0.22 | 145 | 0 | 2017 | 0.14 | 0.33 | 2 |
| kv-cheap-oneoff (control) | 0 | 36 / 36 | 0.794 | 79 | 263 | 946 | 0.09 / 0.23 | 149 | 0 | 2040 | 0.14 | 0.35 | 1 |
| **kv-cheap-ssd** | 0 | 36 / 36 | **0.817** | 69 | 310 | 946 | 0.09 / 0.24 | **0** | 206 | 1779 | 0.06 | 0.34 | 3 |
| kv-svc-ssd | 0 | 36 / 36 | 0.716 | 109 | 210 | 946 | 0.09 / 0.21 | 0 | 132 | 2077 | 0.07 | 1.11 | 4 |

## Findings
1. **Unmanaged, the 7B's KV takes the node.**
   - `fixed`: the AI's unmanaged host tier grows into the slice (AI cgroup 3.8 GiB of 6.1). The slice stalls for 333 s and the users time out.
   - The AI does not finish its load and is stopped at the deadline (360 + 900 s). Only 17 / 36 batches run.
   - The caches keep their size (0.854), but the database sees only 18 req/s, because the services barely run.
   - As in V12 gpu7b `fixed` (1214 s stall, 17 / 36).
2. **Managed, every policy runs every batch, and the AI hardly notices.**
   - All six kv cells: 36 / 36 batches, 0 stall, 946 AI turns (calibration 947).
   - Returning TTFT p95 is 0.20–0.24 s (calibration 0.12). GPU recompute is cheap, so ~120–150 recomputes cost little.
3. **The price unit decides the split under services first.** This is the first measured case where it matters.
   - kv-svc with rates against the one-off control:

     | | rate | one-off (V15 sort) |
     |---|---|---|
     | hit ratio | 0.700 | 0.596 |
     | cache size | 178 MiB | 100 MiB |
     | database load | 117 req/s | 153 req/s (+31 %) |
     | AI host tier | 2106 MiB | 2319 MiB |

   - In the control, each cache is cut 7–8 times at the node level, against 1–3 with rates.
   - The AI pays for it with 50 more recomputes and +0.03 s of p95 (0.20 → 0.23 s). That is the exchange the prices
     describe: a recompute on the GPU is cheaper than the cache misses it saves.
   - **Revised by V17** (3 runs, after the broker stopped over-taking): rate 0.713 ± 0.008 against one-off
     0.675 ± 0.026. The direction holds, but the gap is ~0.04, not 0.10. Most of the V16 gap came from cuts that went
     too deep (results/v17).
4. **Under cheap only, the unit hardly matters** (0.798 vs 0.794).
   - Each unit gives only its own cheap part, so the order only decides who gives first among parts that are all taken
     anyway.
   - Cheap only is robust to a wrong price unit. Services first is not.
5. **The SSD tier is again the best point** (kv-cheap-ssd).
   - It has the highest hit ratio of all managed cells (0.817; calibration 0.855) and the lowest database load
     (69 req/s; calibration 56).
   - It has 0 recomputes (206 SSD reads) and the AI's smallest host tier (1779 MiB).
   - With the SSD, all of the AI's host tier is cheap, at 0.06 ms/s/MiB.
6. **The heap shrink still cuts caches first in every cell (1–6 times, 13–44 s into the run).**
   - A batch held by its own JVM's heap can only get room from that JVM's cache (V15 finding 4).
   - Early in the run the AI's host tier is also still empty: its users are still ramping up, over 120 s. So the
     caches are the only elastic memory then. The AI is first cut at 72–198 s.
   - With the cold-tail-first fix (V15b), each heap shrink takes 40–450 MiB once, not repeatedly.

## Limits
- One run per cell, one node, one model. The GPU node is the user's desktop (WSL2), and other GPU users were closed for
  the run.
- 651 MiB of the model file stays mapped and is charged to the AI's cgroup in every cell, calibration included.
- Services first still cuts the caches during the first ~45 s, before their miss curves and the AI's host tier exist
  (V15b finding 3). Rates fix the order once both are known, not before.

## Next
- Price the unknown: a cache with too few samples, or an AI whose users have not left yet, should not read as free.
- Services first: re-warm a cache when its cap comes back, or cut it no faster than it can refill.
- Repeat the svc / oneoff pair 3x to size the noise (the effect here: 0.10 hit ratio, 31 % database load).
