# V19c: a static setting with a large AI bound

V19b found that the elastic budget (`kv-cheap`) beats a static setting with its own mean split (`adm230-h144`):
AI p95 9.0 vs 40.2 s, with batches and hit ratio no worse. Its open question (finding 4) was whether a static
setting with a much larger AI host bound would match it. A static bound is a cap, not a reservation, so a large
cap lets the AI grow as the elastic budget does. What a static setting lacks is a way to take KV back when a
batch needs memory. V19c tests the largest case from V19b's range, h320.

## Setup
- Same load, limit (3040M), admission and 600 s runs as V19 / V19b; `bench/v19/v19c.sh`, run at `d5c3466`,
  with the model page cache evicted from the slice before every run (V19b fix).
- Cells, 5 runs each:

  | cell | why |
  |---|---|
  | `kv-cheap` | jvmos 0.2 elastic budget; anchor against V19b |
  | `adm230-h320` | the cache size of `kv-cheap`'s mean split, AI bound 320 MiB |
  | `adm200-h320` | V19's best admission cell, AI bound 320 MiB |

## Results (5 runs per cell, mean ± sd)
| cell | batches (of 57) | hit ratio | AI p95 s | recomputed | AI host MiB mean | slice peak MiB | stall s |
|---|---|---|---|---|---|---|---|
| kv-cheap | 46.6 ± 1.3 | 0.747 ± 0.027 | 9.30 ± 1.76 | 35.4 ± 3.8 | 138 | 2686–3072 | 0.06 |
| **adm230-h320** | 45.0 ± 0.0 | **0.761 ± 0.000** | **1.39 ± 0.13** | **0** | 159 | 2720–2775 | 0 |
| **adm200-h320** | **50.6 ± 0.9** | 0.733 ± 0.000 | **1.38 ± 0.11** | **0** | 159 | 2636–2751 | 0 |

- **`kv-cheap` r1 is an outlier.** The slice touched the 3072 MiB peak, a stall-freeze fired, and the caches were
  cut to 75 MiB: 49 batches, hit ratio 0.698, AI p95 11.3 s. Without r1, `kv-cheap` is 46.0 ± 0 / 0.759 ± 0.001 /
  8.8 s, which matches V19b's anchor (47.4 / 0.761 / 9.0 s). The conclusions below hold with or without r1.
- The static cells repeat almost exactly: sd 0 for batches and hit ratio in `adm230-h320`.

Per phase (A1 0–200 s / B window 200–400 s / A2 400–600 s), means over the 5 runs. The AI p95 here is per phase
and is computed from the turn logs, so it differs slightly from the whole-run figure.

| cell | batches | AI KV host MiB | AI host max | AI budget MiB | recomputes | AI p95 s |
|---|---|---|---|---|---|---|
| kv-cheap | 11 / 25.6 / 10 | 40 / 134 / 234 | 299 | 116 / 208 / 310 | 8.8 / 18.4 / 8.2 | 3.8 / 7.8 / 10.9 |
| adm230-h320 | 11 / 24.0 / 10 | 43 / 160 / 264 | 309 | (bound 320) | 0 / 0 / 0 | 2.6 / 1.0 / 1.0 |
| adm200-h320 | 11 / 29.6 / 10 | 43 / 160 / 263 | 309 | (bound 320) | 0 / 0 / 0 | 2.7 / 1.0 / 1.1 |

Full table: `cpu/table.md`.

## Findings
1. **A static setting with a large AI bound beats the elastic budget on the AI tail, and matches it on batches
   and hit ratio.**
   - `adm230-h320` vs `kv-cheap`: AI p95 1.39 vs 9.30 s (about 7×), hit ratio 0.761 vs 0.747 (0.759 without r1),
     batches 45.0 vs 46.6 (1–2 fewer).
   - `adm200-h320` runs 4 more batches than `kv-cheap` at the same AI tail as `adm230-h320`, with a hit ratio
     0.03 lower.
   - The two static cells and `kv-cheap` sit on one batches-vs-hit-ratio line. `kv-cheap` is not above it, and it
     is far behind on the AI tail.
2. **V19b's elastic win came from a static AI bound set too low, not from elasticity.**
   - V19b compared against bounds of 144 and 192 MiB. The AI's KV reaches ~300 MiB by the end of the run, so those
     bounds forced drops and recomputes in A2.
   - With a 320 MiB bound the AI never reaches the cap (max 309), never recomputes, and its p95 in A2 is 1.0 s.
3. **The memory was never short, and the elastic budget still took KV from the AI.**
   - The static cells peak at 2636–2775 MiB, under the 3040 MiB limit, with 0 stall. Caches 3 × 230 MiB plus
     the AI's full KV fit on this node.
   - `kv-cheap` trimmed the AI 16–27 times per run (lowest host limit 34–53 MiB) and dropped ~35 conversations,
     each one recomputed on the user's next turn. 8.8 of these fell in A1, where the AI used 40 MiB of a 116 MiB
     budget. Short dips in the budget, below the 2 s sampling, did this.
   - The tail difference comes from these recomputes, not from a lack of memory.
4. **What a static setting lacks did not matter on this load.**
   - A static setting cannot take KV back when a batch needs memory, but here no batch needed it: the batch
     window fits next to the AI's full KV.
   - A load where it matters needs total demand above the limit at some time. That load has not been built.

## What this changes
- Design doc v4.12: conclusions #70–73; #66 is withdrawn as a claim about elasticity. It stands only as a
  comparison with a static split of the same size.
- The measured case for elastic memory over a tuned static setting is now empty. Of V13–V19c, the result that holds
  against every baseline is admission (V18).
- **Product recommendation:** admission with sized caches and a generous AI bound. `kvBudget: cheap` should not
  be recommended where memory is not short, because it trims the AI when nothing needs the memory.
- Two follow-ups for the elastic path, each a design change rather than a new run of the same load:
  - the broker should not trim KV while the slice has headroom (a floor at the AI's current use when pressure is
    low);
  - a load whose total demand exceeds the limit at times, where a static setting must either cap the AI low or
    risk the batch.

## Limits
One node, one synthetic mix, 5 runs per cell, one large bound (320). Per-phase p95 is approximate (index-based on
the turn logs). The budget dips behind finding 3 are inferred from the AI's `host_limit_min_mib` and
`host_trimmed` counters; the 2 s timeline does not show them directly.
