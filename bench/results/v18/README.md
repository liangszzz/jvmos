# V18: jvmos against external baselines, under a load that shifts phase

V13–V17 compared jvmos policies with each other. A review pointed out that this never shows whether jvmos beats a
node without it, with its parameters set well. V18 tests exactly that.

## Setup
- Mix and limit as in V15b / V17 (CPU server):
  - 3 cache services (900 MiB heaps; product cache in front of a 5 ms database);
  - 0.5B AI on CPU (40 users);
  - one slice at `memory.high` 3040M.
- **The load shifts phase** (`LoadGen` `B_START` / `B_END`). A static setting can be tuned for one phase only.

  | phase | time | product reads per svc | batch gap per svc |
  |---|---|---|---|
  | A1 | 0–120 s | 150/s | 60 s |
  | B | 120–240 s | 40/s | 10 s |
  | A2 | 240–360 s | 150/s | 60 s |

- **Cells** (5 runs each; `bench/v18/v18.sh`):

  | cell | what it is |
  |---|---|
  | `static100/200/300` | **no jvmos at all**: no broker, a plain size-bounded Caffeine of S MiB (pre-warmed), the AI host tier bounded at 128 MiB. A static partition: what per-component requests/limits give. |
  | `adm200/250/300` | **jvmos 0.1**: the broker's admission only (need, heap check); caches and AI as above |
  | `kv-cheap`, `kv-svc` | **jvmos 0.2**: elastic caches (bound 400 MiB) and AI KV under one budget |

## Results (5 runs per cell, mean ± sd)
| cell | batches (of 40) | hit ratio | DB req/s | cache MiB / svc | stall s |
|---|---|---|---|---|---|
| static100 | 40.0 ± 0 | 0.643 ± 0.002 | 89 ± 3 | 99 | 0 |
| static200 | 39.8 ± 0.4 | 0.760 ± 0.000 | 62 ± 0 | 199 | 0 |
| static300 | **34.0 ± 6.8** | 0.723 ± 0.194 | 37 ± 18 | 299 | **396 ± 872** |
| adm200 | 40.0 ± 0 | 0.760 ± 0.001 | 62 ± 2 | 199 | 0 |
| **adm250** | **40.0 ± 0** | **0.791 ± 0.000** | 54 ± 1 | 249 | 0 |
| adm300 | 38.0 ± 0 | 0.817 ± 0.001 | 48 ± 1 | 299 | 0 |
| kv-cheap | 40.0 ± 0 | 0.771 ± 0.004 | 60 ± 1 | 217 ± 7 | 0 |
| kv-svc | 40.0 ± 0 | 0.559 ± 0.014 | 117 ± 5 | 58 ± 11 | 0 |
| kv-cheap-wait (V19 holdout) | 40.0 ± 0 | 0.762 ± 0.020 | 63 ± 5 | 210 ± 18 | 0 |

Per phase:
- **Slow product reads** (≥ 5 ms, a database read, ≈ the miss ratio) are flat across A1 / B / A2 for every static and
  admission cell: kv-cheap 0.209 / 0.236 / 0.241, adm250 0.212 / 0.207 / 0.213.
- **static300:** `OutOfMemoryError: Java heap space` in the services when batches overlapped. The cache plus
  overlapping batches overflow the 900 MiB heap with nothing to hold them back.
  - Per run: 38, 36, 22, 38 and 36 batches.
  - Run 3 stalled the slice for 1 956 s.
- **adm300:** loses 2 batches per run in phase B. With a 300 MiB cache, the heap check holds them until their
  60 s timeout.

The AI's returning-turn p95 varies too much between runs to rank the cells (sd 1.5–20 s). Columns not shown are in
`table.md`.

`kv-cheap-wait` is `kv-cheap` with `--heap-wait 10`, a mechanism added in V19 and run here afterwards as a
holdout (`bench/results/v19/README.md`). It did not hurt: every batch ran, hit ratio within noise of `kv-cheap`.

## Findings
1. **Admission (0.1) is what makes the node safe.**
   - Without it, a static cache of 300 MiB lost 6 of 40 batches on average and once stalled the node for half an
     hour. Even 200 MiB lost a batch.
   - With admission, the same sizes run every batch (200, 250) or fail cleanly (300: 2 batches time out, 0 stall).
2. **Elastic memory (0.2) does not beat a well-tuned static cache here.**
   - Admission plus a 250 MiB cache: 0.791. `kv-cheap`: 0.771 ± 0.004, between the 200 and 250 MiB settings.
   - What `cheap` gives is that nobody has to tune the cache size: it found ~217 MiB by itself and ran every batch.
   - It does not use memory better than a person who tuned the size on this load.
3. **The phase shift did not create the gap it was designed for.**
   - The batches' heap peaks fit beside a 250 MiB cache in both phases, so one size was right for the whole run.
   - A load where the right size really changes, beyond what fits in one heap and slice, is still to be found. So is
     a node with many more services per node. Without one, elastic memory has no measured win.
4. **Services first is worse than no jvmos with a small cache.**
   - 0.559 ± 0.014 against static100's 0.643.
   - It also has 9.6 heap shrinks per run and twice the database load of `cheap`.
   - It should not be offered as a policy.

## What this changes
- **0.2.1 release notes:** a maturity section. The recommendation is admission with sized caches; `kvBudget: cheap`
  is an alternative to tuning by hand, and `services` should not be used.
- **Design doc:** the central claim ("pricing memory across components beats local policies") is not supported. The
  measured value is admission plus not having to tune.

## Limits
One node, one synthetic mix, one shift pattern, 5 runs per cell. The static sweep was tuned on this exact load, which
favours the baselines, as a careful operator would.
