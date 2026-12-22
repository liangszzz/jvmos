# V21: a floor under the AI in the elastic budget

In V19c the elastic budget (`--kv-budget --kv-prio cheap`) cut the AI runtime's KV cap whenever a batch was
queued, even though memory was never short. That cost about 35 recomputes a run and an AI p95 of 9.3 s, against
1.4 s for a static 320 MiB AI bound at the same batches and hit ratio. V21 adds a floor under the AI's cap and asks
whether elastic caches plus a generous AI floor beat the best static settings.

## Setup
- **Broker** (`broker/broker.py`, commit `5bc21af`): new `--kv-ai-floor MiB`. With `--kv-prio ai` or `cheap`, the
  AI's cap never goes below heap + that much host tier, unless the slice stalls. A stall is the same exception a
  static bound has. Above the floor the AI stays elastic. The caches are elastic as before. `0` (the default) keeps
  the old rule. In `v15.sh` the flag is set through `KVFLOOR`.
- **Load, limit, admission**: same as V19 / V19b / V19c. G1, a 3040 MiB slice, and a 600 s run. Phase A1 is 0–200 s,
  the batch window B is 200–400 s, and phase A2 is 400–600 s. The script is `bench/v21/v21.sh`. Each cell ran 5
  times, interleaved by round.
- **Cells**:

  | Cell | Caches | AI KV |
  |---|---|---|
  | `kv-cheap` | elastic | elastic (jvmos 0.2 rule; control, run again on the same day) |
  | `kv-floor320` | elastic | elastic, but never below 320 MiB of host tier (`--kv-ai-floor 320`) |
  | `adm230-h320` | static 230 MiB per service | static 320 MiB host tier; the best static cell in V19c |
  | `adm200-h320` | static 200 MiB per service | static 320 MiB host tier; the most batches in V19c |

  In the `admNNN-hMMM` names, NNN is the static cache per service and MMM is the AI's host-tier bound, both in
  MiB. All four cells use the same admission.

## A failed first version (`pilot-headroom/`)
The first version had no MiB floor. Instead it kept the AI's cap unchanged as long as free memory, minus what
running batches had been granted but not yet allocated (`held`), stayed above `--kv-free` (300 MiB).

In window B that condition was false for almost the whole window. Parallel admission keeps several grants
outstanding, and their `held` total pushes `free − held` below 300 MiB even when the slice has spare room. So the
AI was still frozen or cut. In r1 it did worse than the control:

| r1 | Batches | Hit ratio | AI p95 | Recomputed |
|---|---|---|---|---|
| `kv-cheap` | 46 | 0.760 | 7.44 s | 45 |
| headroom rule | 47 | 0.760 | 29.86 s | 53 |

The run was stopped after r1 and replaced by the MiB floor. The lesson: a rule based on free memory cannot tell
"memory is short" apart from "memory is promised to batches that have not yet allocated it". A fixed floor does not
depend on that signal.

## Results (5 runs per cell; mean ± sd)

| Cell | Batches / 57 | Hit ratio | AI p95 | Recomputed | AI host tier MiB | Slice mean / peak MiB | Stall |
|---|---|---|---|---|---|---|---|
| `kv-cheap` | 47.0 ± 2.2 | 0.761 ± 0.001 | 6.63 ± 0.76 s | 39.0 ± 4.0 | 138 | 2377 / 2791 | 0 |
| **`kv-floor320`** | **47.2 ± 1.8** | **0.760 ± 0.002** | **1.17 ± 0.07 s** | **0** | 159 | 2385 / 2745 | 0 |
| `adm230-h320` | 45.0 ± 0.0 | 0.761 ± 0.000 | 1.32 ± 0.18 s | 0 | 159 | 2350 / 2751 | 0 |
| `adm200-h320` | 51.2 ± 1.3 | 0.733 ± 0.000 | 1.20 ± 0.09 s | 0 | 159 | 2260 / 2737 | 0 |

The peak is the mean of the 5 runs' peaks. One `adm200-h320` run (r1) peaked at 3034 MiB, 6 MiB below the
limit. Per run, `kv-floor320` had batches 46, 46, 48, 50, 46 and an AI p95 between 1.05 and 1.24 s, with no
recompute in any run.

V21 reproduces V19c's control and static cells:

| Cell | V19c | V21 |
|---|---|---|
| `kv-cheap` (batches / hit / p95 / recomputed) | 46.6 / 0.747 / 9.30 s / 35.4 | 47.0 / 0.761 / 6.63 s / 39.0 |
| `adm230-h320` | 45.0 / 0.761 / 1.39 s | 45.0 / 0.761 / 1.32 s |
| `adm200-h320` | 50.6 / 0.733 / 1.38 s | 51.2 / 0.733 / 1.20 s |

V19c's `kv-cheap` hit ratio included one outlier run; without it the two days agree.

### Per phase

| Cell | Batches A1 / B / A2 | Slow reads A1 / B / A2 | Mean cache per service, MiB, A1 / B / A2 |
|---|---|---|---|
| `kv-cheap` | 11.0 / 26.0 / 10.0 | 0.226 / 0.247 / 0.248 | 228 / 215 / 243 |
| `kv-floor320` | 11.0 / 26.2 / 10.0 | 0.232 / 0.248 / 0.248 | 216 / 215 / 243 |
| `adm230-h320` | 11.0 / 24.0 / 10.0 | 0.227 / 0.241 / 0.257 | 229 / 229 / 229 |
| `adm200-h320` | 11.0 / 30.2 / 10.0 | 0.245 / 0.260 / 0.294 | 199 / 199 / 199 |

- Each phase offers 11 / 36 / 10 batches. All the differences in batches are in window B.
- The cache means are over the three services' cache logs, from 30 s on.

## Findings
1. **The floor removes the cost of elastic KV.** In all 5 runs `kv-floor320` had 0 recomputes, against
   33–44 for `kv-cheap`. AI p95 fell from 6.63 to 1.17 s. That is as good as the static 320 MiB bound or slightly
   better (1.32 and 1.20 s). Batches and hit ratio stayed the same as the control. The slice peak was 46 MiB lower
   than the control's, and no run stalled.
2. **With the floor, the elastic budget matches or slightly beats the best static cell.** Against `adm230-h320` it
   has the same hit ratio and AI tail, and +2.2 batches, all in window B (26.2 vs 24.0). In B the elastic caches
   give back about 14 MiB per service (215 vs 229 MiB). In A2 they grow back to 243 MiB, so their A2 slow-read rate is
   lower than any static cell's (0.248 vs 0.257 and 0.294). This is the first measured load where the elastic
   budget is ahead of a tuned static setting on one measure and level on the others. The margin is small: +2.2
   batches with an sd of 1.8.
3. **It does not beat both static points.** `adm200-h320` runs 4 more batches (51.2) but has a hit ratio 0.027
   lower (0.733). The elastic caches never go down to 200 MiB. They give back only what the budget finds cheap,
   about 14 MiB per service in B. So the trade between batches and hit ratio is still set by the cache size, and
   the elastic budget sits next to the 230 MiB point rather than above both.
4. **Only the static-bound problem is fixed.** The floor is a static number (320 MiB, the bound that worked in
   V19c). It is not derived from the AI's demand. On this load memory is never short. A test where memory is
   short, so the AI has to give back KV, is direction 2 (below).

## What this changes
- The V19c verdict "elastic memory has not beaten a tuned static setting" is now: with an AI floor, it matches
  the best static cell and gains about 2 batches. It still does not beat a static cell that trades hit ratio for
  batches.
- `--kv-ai-floor` is in `broker/broker.py`, which is also the node agent's image entry point, so the product gets
  it through the chart's `extraArgs` once an image is built from this commit. It is not yet a chart value and is
  not in a release.
- Next (direction 2): a load whose total demand exceeds the limit at times, so AI peaks and batch windows overlap.
  On such a load, static settings must either set the AI bound low or risk batches, and the floor stops being free.
