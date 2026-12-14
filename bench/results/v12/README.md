# V12: KVCOST — the AI service reports the price of its KV; eviction by expected return; V11 on a GPU node

**Question.** V11 showed that the node agent can take an AI service's off-heap KV back with `MEMBUDGET`. But the
price is recompute: on a busy CPU engine, returning TTFT went from 0.7 s to 84 s. Three questions follow:
- Can the AI service report which part of its KV is cheap to drop and what the rest costs?
- Can the broker then decide by priority instead of by one fixed rule?
- Does the balance shift on a GPU node, where recompute is cheap?

## What was built
- **Engine (`v7/src/Engine.java`).**
  - **Return statistics.** Each conversation records when its turn ended. When it comes back, the engine
    stores the idle gap in a ring of 2 048 gaps.
  - **Eviction by expected return (`evict=return`).** Over a host-tier budget, the engine drops first the host
    copy whose expected time to return is longest, E[G − a | G > a]:
    - G is the observed gap distribution and a is how long this conversation has been idle.
    - It is a Belady-like estimate from the gaps observed so far. With fewer than 32 gaps it falls back to LRU.
    - A conversation whose next turn is already queued has expected return 0.
    - A conversation idle longer than every observed gap has infinite expected return. It is dropped first.
  - **Engine utilisation.** Decode and sync time in each step, kept as an EWMA. Also EWMAs of prefill
    ms/token (steps with ≥ 64 tokens) and of bytes per token.
  - **`kvCost()` every 500 ms.**
    - The spare recompute rate is (1 − util) / prefill ms per token × 0.7.
    - Load already committed comes first: the conversations that were dropped and have not returned yet.
    - Then host copies are taken in order of longest expected return. Each adds tokens / expected return
      (tokens/s) until the spare rate is used up.
    - Published values:
      - `kv_cheap_mib`: KV that can be dropped and recomputed within spare capacity;
      - `kv_cost_ms_per_mib`: engine ms to recompute one MiB;
      - `engine_util`.
- **Agent STAT** appends `kv_cheap_mib`, `kv_cost_ms_per_mib`, `engine_util` (via `JvmosConversations.budgetStat`).
- **Broker `--kv-prio services|ai`.**
  - `services` (as V11): when short, cut the AI's budget down to heap + `--kv-min`.
  - `ai`: when short, take at most `kv_cheap_mib` from the AI's host tier; otherwise let the budget grow by
    `--kv-step`. The rest of the deficit stays with the services: their heavy work waits.
  - Bug fixed during V12: the first `ai` version pinned the budget at its first cut. Those runs are kept in
    `pinned/`.
- **Engine fixes found by the first runs** (kept in `first/`):
  1. A conversation whose next turn was queued counted as "never returning". It was dropped first and its KV
     counted as cheap.
  2. Recompute already committed by earlier drops was not counted. The cheap estimate shrank the host tier step
     by step.
- **Bench.**
  - `bench/v12/` holds `V12App`: V11App plus `ngl`, `evict=lru|return` and the new STAT and timeline columns.
  - `v12.sh` supports `SVC=docker|proc`. In proc mode the services run as plain JVMs in the slice through
    systemd-run, for WSL, which has no Docker engine.
  - Other scripts: `v12-cpu.sh`, `v12-gpu.sh`, `v12-table.py`.
- **Nodes.**
  - **CPU**: the V11 server (16 threads, 24 GiB). AI on CPUs 0–7, 8 threads; services on CPUs 8–15.
  - **GPU**: WSL2 on the workstation (16 threads, RTX 4070 Ti, CUDA 12.4, llama.cpp b13043 CUDA build).
    - AI with all layers on the GPU, 4 threads.
    - The 3 services as plain JVMs in the same `MemoryHigh` slice.
    - The limit is calibration mean + 100 = 3 010 MiB (mean 2 910, peak 3 567). It is higher than on CPU because
      the CUDA context and the cuBLAS workspaces sit in the AI's RSS.
- Model Qwen2.5-0.5B Q8_0 and workload as V11. 360 s per run, one run per cell.

## Results

GPU node, 80 users, limit 3 010 MiB:

| run | stall s | batches completed | AI returning TTFT p50 / p95 s | recomputed | dropped | AI turns | host tier peak MiB | engine util | kv_cheap MiB (mean) | cost ms/MiB |
|---|---|---|---|---|---|---|---|---|---|---|
| calibration, no limit | 0 | 36 / 36 | 0.03 / 0.05 | 0 | 0 | 444 | 491 | 0.11 | 268 | 4 |
| fixed (host tier unmanaged) | 0 | 10 / 36 | 0.03 / 0.05 | 0 | 0 | 444 | 489 | 0.11 | 268 | 3 |
| kv, services first, LRU (= V11) | 0 | 31 / 36 | 0.04 / 0.08 | 359 | 424 | 444 | 33 | 0.12 | 27 | 4 |
| kv, services first, by return | 0 | **36 / 36** | 0.04 / 0.08 | 334 | 399 | 444 | 226 | 0.11 | 41 (34) | 4 |
| kv, AI first, by return | 0 | 34 / 36 | 0.04 / 0.08 | 335 | 400 | 444 | 225 | 0.12 | 45 (39) | 4 |
| nohost | 0 | 33 / 36 | 0.04 / 0.08 | 363 | 431 | 444 | 9 | 0.12 | 4 | 4 |

Busy GPU (`gpu7b-*`): Qwen2.5-7B Q4_K_M on the same GPU node, 120 users, think 20–60 s, limit = calibration mean
+ 100 = 4 835 MiB (mean 4 735, peak 7 322). The host tier is now GiBs, and the engine is half busy:

| run | stall s | batches completed | AI returning TTFT p50 / p95 s | recomputed | dropped | AI turns | host tier peak MiB | engine util | kv_cheap MiB (mean) | cost ms/MiB |
|---|---|---|---|---|---|---|---|---|---|---|
| calibration, no limit | 0 | 36 / 36 | 0.08 / 0.14 | 0 | 0 | 946 | 4 950 | 0.57 | 1 484 | 4 |
| fixed (host tier unmanaged) | 1 214 | 17 / 36 (19 errors) | collapsed | – | – | – | – | – | – | – |
| kv, services first, LRU (= V11) | 0 | 36 / 36 | 0.15 / 0.37 | 535 | 601 | 945 | 2 580 | 0.63 | 366 | 3 |
| kv, services first, by return | 0 | 36 / 36 | 0.09 / 0.26 | 233 | 297 | 946 | 2 607 | 0.59 | 519 | 3 |
| kv, AI first, by return, first broker | 5 563 | collapsed | – | – | – | – | ~3 900 | – | – | – |
| **kv, AI first, by return, stall fallback (V12b)** | **0** | **36 / 36** | **0.09 / 0.26** | **201** | 271 | 946 | 2 858 | 0.59 | 491 | 3 |
| nohost | 0 | 36 / 36 | 0.17 / 0.43 | 823 | 934 | 944 | 52 | 0.64 | 3 | 3 |

The two collapsed runs had the AI throttled at `memory.high` for hours. `fixed` was stopped by hand, the first
AI-first run after ~4 h (`gpu7b-ai-nofallback/`). `v12.sh` now stops an AI that has not finished 120 s after the
load ends.

CPU node (limits as V11: 1 587 MiB at 80 users, 1 460 MiB at 40). The V11 LRU rows are copied for comparison:

| run | batches completed | AI returning TTFT p50 / p95 s | recomputed | AI turns | host tier peak MiB | host tier mean MiB | engine util | kv_cheap MiB | cost ms/MiB |
|---|---|---|---|---|---|---|---|---|---|
| 80 users, fixed | 13 / 36 | 0.64 / 20.1 | 0 | 368 | 426 | – | 0.74 | 8 | 595 |
| 80, services first, LRU (V11) | 31 / 36 | 84 / 101 | – | 220 | 55 | – | – | – | – |
| 80, services first, by return | 33 / 36 | 78 / 89 | 127 | 222 | 33 | 26 | 0.84 | 0 | 498 |
| 80, **AI first**, by return | 14 / 36 | **1.50** / 34.6 | 18 | **339** | 387 | 184 | 0.75 | 1 | 613 |
| 40 users, fixed (V11) | 9 / 36 | 0.37 / 0.83 | 0 | 209 | – | – | – | – | – |
| 40, services first, LRU (V11) | 18 / 36 | 11.1 / 27.7 | 104 | 157 | – | – | – | – | – |
| 40, services first, by return | 20 / 36 | 6.55 / 34.3 | 92 | 167 | 33 | 21 | 0.61 | 1 | 480 |
| 40, **AI first**, by return | 12 / 36 | **1.58** / 4.5 | 46 | 195 | 167 | 62 | 0.49 | 2 | 434 |

All runs: 0 stall, 0 errors on the services' light requests. A batch counted as not completed waited past the load
generator's timeout in the admission queue. No run failed a request in another way.

## Findings
1. **The price of KV differs by more than two orders of magnitude between nodes, and the AI service can measure
   it.**
   - Recompute costs ~4 ms of engine time per MiB on the GPU and 430–610 ms per MiB on the CPU.
   - Engine utilisation is 0.11 on the GPU and 0.5–0.85 on the CPU.
   - So `kv_cheap_mib` is nearly the whole host tier on the GPU (mean 39 of 40 MiB in the AI-first run) and
     ≈ 0 on the CPU at both loads.
   - The AI service can tell from its own counters whether giving memory back hurts. The node cannot.
2. **On the GPU, giving the KV back is almost free.** With services first and eviction by return, all 36 batches
   complete (as with no limit). Returning TTFT goes 0.03 → 0.04 s p50 and 0.05 → 0.08 s p95, against 10 / 36
   batches without the budget. This is the case where V11's "KV first" rule is right.
3. **With the price reported, one priority setting does the right thing on both nodes.** The setting is "AI
   first, but yield what is cheap".
   - GPU: cheap ≈ everything, so the broker takes it. 34 / 36 batches, the same TTFT as services first.
   - CPU: cheap ≈ 0, so the AI keeps its KV.
     - 80 users: returning TTFT p50 is 1.5 s against 78 s with services first, and AI turns 339 against 222.
       The batches stay where they were without the budget (14 vs 13 / 36).
     - 40 users: 1.58 s against 6.55 s p50 and 4.5 s against 34 s p95; 12 vs 20 / 36 batches.
   - The operator chooses which side wins when KV is expensive. The protocol makes sure KV that is cheap is never
     held for nothing.
4. **Eviction by expected return beats LRU, most where recompute is cheap.**
   - GPU, services first: 36 vs 31 / 36 batches at the same TTFT. Fewer drops (399 vs 424) and recomputes (334 vs
     359) for the same memory.
   - The host tier is used: peak 226 vs 33 MiB. It keeps conversations that will come back soon and drops those
     idle past their expected return.
   - CPU, services first: 33 vs 31 / 36 (80 users) and 20 vs 18 / 36 (40 users). Returning TTFT p50 is 78 vs 84 s
     and 6.6 vs 11.1 s.
   - The CPU engine is saturated by recompute either way, so the order helps less there.
5. **The cliff of V11 is a CPU phenomenon.** On the GPU, dropping the whole host tier (nohost) costs +10 ms p50
   for 33 / 36 batches. On the CPU, the same drop costs 84 s. The cost has to be decided per node from measured
   numbers, not as a rule fixed in the protocol.
6. **The estimate needs both sides of the ledger.** The first engine version gave two estimates that looked
   right and were wrong:
   - It counted a conversation whose turn was already queued as never returning.
   - It ignored recompute already committed by earlier drops.

   Both made the AI look cheaper than it was and let the broker erode the host tier on the CPU (`first/`). The
   first `ai` broker cut the budget once and never let it grow, so it acted like services first (`pinned/`).
   These are the kind of errors a production version needs tests for.
7. **On a busy GPU the KV is worth keeping, and the order of eviction matters most.**
   - With a 7B model and 120 users the host tier reaches ~5 GiB. Without a budget the node collapses (`fixed`,
     1 214 s of stall, 17 / 36 batches).
   - All managed runs complete all 36 batches at 0 stall. They differ in what the AI pays.
   - By return against LRU: returning TTFT 0.09 vs 0.15 s p50 and 0.26 vs 0.37 s p95; 233 vs 535 recomputes.
   - Nohost: 823 recomputes, 0.17 / 0.43 s. On the busy GPU, dropping everything costs about twice the TTFT of
     keeping the conversations that will return.
8. **"AI first" needs a floor: it must end when the slice stalls.**
   - The first AI-first run collapsed. The AI's host tier grew past the limit before its cheap part was large enough
     to cover the deficit. The AI is inside the slice, so `memory.high` throttled it. Its turns slowed, its spare
     compute and so its cheap part fell to 0, and the broker never took anything: a self-sealing loop that ran
     for ~4 h.
   - V12b: once the slice stalls (the V9b stall guard), AI-first takes what is needed, as services first. With that
     rule the stall guard fired 5 times on brief pressure, and the run's stall rounds to 0.0 s. It completes 36 / 36 batches and has the fewest recomputes of all managed runs (201).
   - The general rule: a price the unit reports about itself cannot be trusted when the unit is being starved.
     The node must keep the final word.

## Limits
- One run per cell, one host per node type. The 0.5B GPU rows show the cheap end (util 0.11). The 7B rows show a
  half-busy GPU (util 0.57–0.64), where recompute is still only ~3 ms/MiB: the price stays small, and the
  difference between policies shows in TTFT, not in batches.
- The GPU node runs the services as plain JVMs, not containers (no Docker engine inside WSL). The memory
  accounting is the same (one slice, the same `MemoryHigh`).
- The cost model is linear: spare recompute = (1 − util) × prefill rate × 0.7. It does not model the queueing delay
  that recompute adds to other users' turns.
- KV in GPU memory is not yet in the unified budget; only the host tier is.

## Next
- An SSD tier between host memory and recompute (V14): read back costs ~1 ms/MiB on NVMe, against 430–610 on CPU.
- A fairness rule for the shared slice: with batches always queued, services first holds the AI's budget at the
  floor (V11).
- VRAM in the unified budget.
