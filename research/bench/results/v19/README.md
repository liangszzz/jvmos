# V19: a nightly batch window, looking for a load where elastic memory wins

V18 found that elastic memory (0.2) does not beat a well-tuned static cache: one cache size was right for the whole
run. V19 builds a load where the right size should change: a large cache pays off during the day, but in a batch
window the batches are so large that a static cache must stay small for them to fit the heap.

## Setup
- Mix and limit as in V18: 3 cache services (900 MiB heaps, product cache in front of a 5 ms database), 0.5B AI on
  CPU (40 users), one slice at `memory.high` 3040M. 600 s per run.
- Load (`LoadGen`: `B_START` / `B_END`, plus `BATCH_GAP_B`, `PRODUCT_RPS_B`, `BATCH_MB_MIN_B` / `BATCH_MB_MAX_B`):

  | phase | time | product reads per svc | batches per svc |
  |---|---|---|---|
  | A1 | 0–200 s | 250/s | one of 150–350 MiB every 60 s |
  | B (window) | 200–400 s | 40/s | one of 350–500 MiB every 15 s |
  | A2 | 400–600 s | 250/s | one of 150–350 MiB every 60 s |

  57 batches in all (11 / 36 / 10).
- Cells (`bench/v19/v19.sh`, 5 runs each):

  | cell | what it is |
  |---|---|
  | `adm100/200/300/400` | jvmos 0.1: admission only, static cache of S MiB, AI host tier 128 MiB. V18 showed that without admission large static caches stall the node, so the static baseline here has admission |
  | `kv-cheap` | jvmos 0.2: elastic caches (bound 400 MiB) and AI KV under one budget, `cheap` priority |
  | `kv-cheap-wait` | as `kv-cheap`, with the broker's new `--heap-wait 10` |

### The mechanism added after the pilot
The pilot (one run per cell, kept apart in `pilot/` and not counted) showed `kv-cheap` at 46 / 57 batches: `cheap`
only ever takes a cache's cold tail, so in the window the batches waited behind full heaps (161 holds, 0 shrinks).
`--heap-wait S` lets the broker, once a heavy unit has been held by its own JVM's heap check for S seconds, shrink
that JVM's cache beyond the cold tail (event `heapshrink-wait`). The parameter was fixed at 10 s after one smoke run
(kept as r1) and not tuned further. To check that it does not hurt elsewhere, it was also run on V18 as a holdout.

## Results (5 runs per cell, mean ± sd)
| cell | batches (of 57) | hit ratio | DB req/s | cache MiB / svc | AI host MiB | AI p95 s | recomputed | stall s |
|---|---|---|---|---|---|---|---|---|
| adm100 | 55.4 ± 0.9 | 0.624 ± 0.001 | 163 ± 2 | 99 | 96 | 41.6 ± 6.8 | 53.6 | 0 |
| adm200 | 51.0 ± 0.0 | 0.730 ± 0.001 | 115 ± 3 | 199 | 96 | 44.0 ± 10.3 | 54.8 | 0 |
| adm300 | 26.0 ± 2.6 | 0.809 ± 0.003 | 74 ± 8 | 299 | 97 | 39.7 ± 4.5 | 57.4 | 0 |
| adm400 | 5.0 ± 0.7 | 0.850 ± 0.000 | 65 ± 1 | 399 | 96 | 38.8 ± 1.3 | 55.8 | 0 |
| kv-cheap | 46.8 ± 1.8 | 0.761 ± 0.002 | 110 ± 1 | 230 ± 3 | 139 | 10.3 ± 4.6 | 34.0 | 0 |
| kv-cheap-wait | 52.0 ± 2.3 | 0.731 ± 0.027 | 125 ± 13 | 201 ± 24 | 141 | 6.8 ± 1.9 | 29.6 | 0 |

Batches per phase (A1 / B / A2): adm200 11 / 30 / 10, adm300 11 / 7.2 / 7.8, kv-cheap 11 / 25.8 / 10,
kv-cheap-wait 11 / 31.0 / 10. Slow product reads (≈ miss ratio) A1 / B / A2: adm200 0.247 / 0.260 / 0.294,
kv-cheap-wait 0.235 / 0.279 / 0.300.

`--heap-wait` fired 10 times in 5 runs (2 per run); heap-check holds (`admit-heapfull`) fell from 702 to 221 against `kv-cheap`.

V18 holdout (`bench/results/v18/cpu/table.md`): kv-cheap-wait 40 / 40 batches, hit ratio 0.762 ± 0.020 (kv-cheap
0.771 ± 0.004, adm250 0.791 ± 0.000), AI p95 5.5 ± 1.1 s; `--heap-wait` fired once in 5 runs. No harm to batches;
the hit ratio is within noise of `kv-cheap` but more variable.

## Findings
1. **On the cache, elastic memory still does not beat the static frontier.**
   - `kv-cheap-wait` lands on `adm200`: 52.0 ± 2.3 vs 51.0 batches, 0.731 ± 0.027 vs 0.730 hit ratio.
   - `kv-cheap` (46.8, 0.761) lies above a straight line between `adm200` and `adm300`, but the frontier between them
     is a cliff (the window's batches stop fitting somewhere between 200 and 300 MiB) and was not measured. A static
     size around 220–250 MiB may match it. No win can be claimed.
   - `--heap-wait` moves `cheap` along the frontier (+5 batches, −0.03 hit ratio), not past it.
2. **Elastic caches did not recover faster after the window.** Slow reads rise from A1 to A2 in every cell, static
   ones too (adm200 0.247 → 0.294, kv-cheap-wait 0.235 → 0.300): the window's batches push hot entries out whatever
   the policy, and the elastic caches gain nothing in A2.
3. **The one large difference is on the AI side, and it is not yet attributable to elasticity.**
   - Under one budget the AI gets the memory the caches leave: 139–141 MiB host KV against 96 in the static cells.
     AI p95 6.8–10.3 s against 39–44 s; recomputes 30–34 against 54–57.
   - The static cells cap the AI host tier at 128 MiB, as in V18. A static setting with a larger AI tier was not
     tested, so this may only show that 128 MiB was a poor static choice for the AI.
4. **`--heap-wait` stays off by default** and is not exposed in the chart: it gives a different point on the
   frontier, not a better one, and makes the hit ratio more variable.

## What this changes
Nothing in 0.2.1's recommendation (admission with sized caches). The next experiment is the baseline that finding 3
lacks: admission + caches 200–250 MiB with the AI host tier at 192 / 256 MiB. If a static split of cache and AI
memory matches `kv-cheap` on both sides, elastic memory has no measured win on one node, and the product's weight
should move to admission.

**Follow-up (V19b, `bench/results/v19b/README.md`):** with the AI host tier sized in the static cells, elastic memory
beats the static setting with its own mean split (AI p95 9.0 vs 40.2 s, batches and hit ratio not worse). The gain
comes from the AI's demand growing during the run, not from the window.

## Limits
One node, one synthetic mix, one window shape, 5 runs per cell. The `--heap-wait` mechanism was added after the
pilot on this load (its value was fixed before the 5-run sweep, and V18 served as a holdout).
