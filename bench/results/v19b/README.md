# V19b: the static baseline V19 lacked (AI host tier sized)

> **Follow-up (V19c):** a static setting with a 320 MiB AI bound beats `kv-cheap` on the AI tail (1.39 vs 9.30 s)
> with batches and hit ratio matched. Finding 1 holds only against a static split of the same size; it is not
> evidence for elasticity. See `bench/results/v19c/README.md`.

In V19 the elastic cells gave the AI the memory the caches left (139–141 MiB host KV, AI p95 6.8–10.3 s). Every static
cell had capped the AI host tier at 128 MiB (p95 39–44 s), so the AI gain could just mean 128 MiB was a poor static
choice. V19b gives the static cells more AI memory, at and above the elastic cells' mean split.

## Setup
- Same load, limit (3040M), admission and 600 s runs as V19 (`bench/results/v19/README.md`); `bench/v19/v19b.sh`.
- Cells, 5 runs each. `admS-hH` = jvmos 0.1 (admission only), static cache S MiB per service, AI host tier bound
  H MiB:

  | cell | why |
  |---|---|
  | `kv-cheap` | jvmos 0.2, rerun as an anchor against V19 |
  | `adm200-h128` | V19's `adm200`, rerun as an anchor |
  | `adm230-h144` | `kv-cheap`'s mean split (cache 230 MiB, AI ~140 MiB) as a static setting |
  | `adm200-h144` | `kv-cheap-wait`'s mean split |
  | `adm200-h192`, `adm250-h192` | more AI memory than the elastic cells' mean |

- **Fix before the sweep.** The first attempt was thrown away. After the nodes were recloned, the AI's first read
  of the model charged ~0.66 GiB of page cache to the experiment slice, where it stayed across runs. The slice mean
  was 2697 vs 2194 MiB, and `adm200` ran 8 / 57 batches vs 51. `bench/v15/v15.sh` now evicts the model's cache and
  reads it back outside the slice before every run. Both anchors then matched V19:
  - `kv-cheap`: 47.4 ± 1.9 batches vs 46.8 ± 1.8, hit ratio 0.761 vs 0.761;
  - `adm200-h128`: 51.0 ± 1.4 vs 51.0, 0.730 vs 0.730.

## Results (5 runs per cell, mean ± sd)
| cell | batches (of 57) | hit ratio | AI p95 s | recomputed | AI host MiB mean | stall s |
|---|---|---|---|---|---|---|
| **kv-cheap** | 47.4 ± 1.9 | **0.761 ± 0.001** | **9.0 ± 2.9** | 37.8 ± 4.7 | 137 | 0 |
| adm200-h128 | 51.0 ± 1.4 | 0.730 ± 0.000 | 40.7 ± 2.8 | 56.4 ± 0.5 | 96 | 0 |
| adm200-h144 | 51.2 ± 2.2 | 0.731 ± 0.000 | 40.4 ± 3.5 | 48.2 ± 1.8 | 106 | 0 |
| adm200-h192 | 50.8 ± 0.4 | 0.732 ± 0.001 | 28.4 ± 8.2 | 27.8 ± 2.8 | 130 | 0 |
| adm230-h144 | 45.0 ± 0.0 | 0.757 ± 0.001 | 40.2 ± 2.4 | 51.0 ± 1.7 | 107 | 0 |
| adm250-h192 | 38.2 ± 3.7 | 0.782 ± 0.005 | 25.3 ± 4.4 | 29.0 ± 2.3 | 130 | 0 |

Per phase (A1 0–200 s / B window 200–400 s / A2 400–600 s), means over the 5 runs:

| cell | batches | AI KV host MiB | AI host max | AI p95 s |
|---|---|---|---|---|
| kv-cheap | 11 / 26.4 / 10 | 41 / 131 / 228 | 293 | 4.5 / 8.2 / 9.0 |
| adm200-h192 | 11 / 29.8 / 10 | 43 / 155 / 184 | 191 | 2.8 / 2.1 / **33.0** |
| adm230-h144 | 11 / 24.0 / 10 | 43 / 132 / 138 | 143 | 2.6 / 15.0 / **45.3** |

Full table: `cpu/table.md`.

## Findings
1. **The elastic cell beats its own mean split set statically.** `kv-cheap` vs `adm230-h144`:
   - batches 47.4 vs 45.0, hit ratio 0.761 vs 0.757, AI p95 9.0 vs 40.2 s, recomputes 37.8 vs 51.0;
   - it is better or equal on every metric.
   - This is the first measured case in V13–V19 where the same average memory split does better elastic than fixed.
2. **No static cell tested matches it on all three of batches, hit ratio and AI tail.**
   - `adm200-h192` runs 3.4 more batches and recomputes less, but its hit ratio is 0.03 lower and its AI p95 is
     3× worse (28.4 ± 8.2 s).
   - `adm250-h192` has a higher hit ratio, but runs 9 fewer batches.
3. **Where the win comes from: the AI's demand grows during the run, and the elastic budget follows it.**
   - Conversations accumulate: the AI's host KV is ~40 MiB in A1, ~130 in the window, and 230–290 in A2.
   - A static bound stops it there: 191 MiB and 143 MiB at the top. That is where the static cells' AI tail
     comes from: their p95 in A2 is 33 and 45 s, against 9 s elastic.
   - In the window, a static cell's AI p95 is as good or better (2.1 s at h192). The window is not where elasticity
     pays here.
4. **Still open: a static setting with a much larger AI bound** (e.g. h256–h320).
   - A static bound is a cap, not a reservation, so a large cap would let the AI grow in A2 as the elastic budget
     does.
   - What it would lack is a way to take the memory back if a batch needs it: there is no reclaim of KV without
     jvmos.
   - Whether that matters on this load is untested. Until it is, finding 1 shows that elastic beats a static split
     of the same size, not that it beats every static split.

## What this changes
- Design doc v4.11: conclusions #66–69. The claim narrows to elastic memory following a component whose demand
  grows (the AI's conversations here). The batch window, which was meant to make the cache's right size change,
  is not where the gain came from.
- Product recommendation unchanged until finding 4 is tested: admission with sized caches. `kvBudget: cheap`
  is now measured better than the matching static split when an AI runtime shares the node.

## Limits
One node, one synthetic mix, 5 runs per cell. The static grid has 4 points plus the V19 anchor. AI p95 is the
returning-turn TTFT tail over 40 users. Its sd is large in some static cells (8.2 s at h192).
