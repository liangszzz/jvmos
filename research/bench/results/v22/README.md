# V22: AI peaks on a node whose memory is short

V21 left one question open. Its load never made memory short, so the AI never had to give KV back. V22 builds a
load where the AI's demand comes in peaks, and asks two questions:
- Does the elastic budget beat static settings that must pick one AI bound for the whole run?
- With a static bound, the node must choose between a low bound (AI recomputes in peaks) and a high bound (less room
  for batches). Does the elastic budget avoid that choice?

## Setup
- **Load generator** (`bench/v12/V12App.java`, commit `6095dda`): new `peaks=S:E[,S:E...]`. Each window adds
  `peakusers` AI users, who arrive over its first `peakramp` s (30). At E they end their conversations, which frees
  their KV, and leave. `turns.csv` has a `peak` column. In `v15.sh` this is `AIPEAKS`, `AIPEAKUSERS`, `AIPEAKRAMP`.
- **Peaks**: 60–180 s, 240–380 s and 440–560 s. The second one overlaps the batch window B (200–400 s).
- **Everything else**: the V19 load (three services with caches, 57 batches: 11 / 36 / 10 in A1 / B / A2), G1 and
  JDK 25, 600 s per run. The script is `bench/v22/v22.sh`; the GPU wrapper is `bench/v22/v22-gpu.sh`.

## CPU node: the peaks do not make memory short (`pilot-p40/`, `pilot-p20-l2700/`)
The CPU node runs Qwen2.5-0.5B on the CPU. Two pilots, one run per cell:

| Pilot | Peak users | Limit | Result |
|---|---|---|---|
| `pilot-p40` | 40, arriving over 30 s | 3040 MiB | `adm230-h320` 44 batches, AI p95 73.9 s; `kv-floor320` 46 batches, AI p95 71.8 s. Engine util 0.95 and TTFT up to 47 s; the AI host tier stayed ≤ ~320 MiB and the slice peaked at 2786 MiB |
| `pilot-p20-l2700` | 20, arriving over 60 s | 2700 MiB | 14–15 / 57 batches and AI p95 14–15 s in every cell; no difference between cells |

On this node, prefill saturates the CPU before KV fills memory. KV per token is fixed, so on a 0.5B CPU model
memory and compute rise together, and compute runs out first. AI peaks on this node test the CPU, not the memory
budget. The CPU node was therefore used for service-side overload instead (V22b, `bench/results/v22b/`), and the
AI peaks moved to the GPU node.

## GPU node (`gpu-cal/`, `gpu/`)
- **Node**: WSL, RTX 4070 Ti (16 GB), 16 threads, 24 GiB. The AI runs Qwen2.5-7B Q4_K_M with all layers on the GPU
  (`NGL=99`); its KV host tier is in the slice. The AI load is 120 users with 20–60 s think time, plus 60 users in
  each peak. The run used root on WSL, because creating the slice needs root there.
- **Calibration** (`gpu-cal/`, no limit, one run): TTFT p50 0.08 s, p95 0.17 s, engine util 0.4–0.85. The AI host
  tier grew to about 6.9 GiB, and each peak added 1–1.3 GiB. The slice's mean was 7135 MiB and its peak 10426 MiB,
  and only 16 / 57 batches ran (no broker). So on the GPU, memory is short while compute is not. The limit was set
  to 7200 MiB.
- **Cells** (5 runs each, interleaved by round):

  | Cell | Caches | AI KV |
  |---|---|---|
  | `kv-cheap` | elastic | elastic (`--kv-budget --kv-prio cheap`) |
  | `kv-floor2048` | elastic | elastic, never below 2048 MiB of host tier (`--kv-ai-floor 2048`) |
  | `adm230-h2048` | static 230 MiB per service | static 2048 MiB host tier |
  | `adm230-h4096` | static 230 MiB per service | static 4096 MiB host tier |

## Results (GPU, 5 runs per cell; mean ± sd)

| Cell | Batches / 57 | Hit ratio | AI p95 | Recomputed | AI host tier MiB | Slice mean / peak MiB | Stall |
|---|---|---|---|---|---|---|---|
| `kv-cheap` | 49.6 ± 0.5 | 0.782 ± 0.002 | 0.342 ± 0.013 s | 430 ± 14 | 3074 | 5640 / 6913 | 0 |
| `kv-floor2048` | 50.4 ± 1.5 | 0.783 ± 0.002 | 0.344 ± 0.009 s | 420 ± 18 | 3090 | 5652 / 6938 | 0 |
| `adm230-h2048` | 50.8 ± 0.8 | 0.762 ± 0.000 | 0.538 ± 0.034 s | 986 ± 11 | 1778 | 4228 / 5591 | 0 |
| `adm230-h4096` | 48.0 ± 0.0 | 0.762 ± 0.000 | 0.336 ± 0.011 s | 365 ± 12 | 3222 | 5583 / 7096 | 0.02 s |

- The AI host tier is the mean over the run. The slice peak is the mean of the 5 runs' peaks.
- `adm230-h4096` reached 7199 MiB, 1 MiB under the limit, in r3 and r5, and stalled for 0.1 s in r5.
- Per run, batches were 50, 50, 49, 50, 49 for `kv-cheap`, 53, 50, 50, 50, 49 for `kv-floor2048`, 51, 51, 52, 50,
  50 for `adm230-h2048`, and 48 in every run for `adm230-h4096`.

### Peak windows against quiet time
Peak windows are 60–180, 240–380 and 440–560 s; quiet time is the rest. The cache is the mean per service over the
5 runs.

| Cell | Cache per service, peak / quiet | AI host tier, peak / quiet (max) | TTFT p95, base users / peak users |
|---|---|---|---|
| `kv-cheap` | 263 / 285 | 3541 / 2070 (4079) | 0.34 / 0.28 s |
| `kv-floor2048` | 265 / 288 | 3552 / 2085 (4076) | 0.35 / 0.30 s |
| `adm230-h2048` | 229 / 229 | 1970 / 1295 (2073) | 0.54 / 0.45 s |
| `adm230-h4096` | 229 / 229 | 3674 / 2240 (4095) | 0.33 / 0.27 s |

### Per phase

| Cell | Batches A1 / B / A2 | Slow reads A1 / B / A2 |
|---|---|---|
| `kv-cheap` | 11.0 / 28.6 / 10.0 | 0.177 / 0.237 / 0.242 |
| `kv-floor2048` | 11.0 / 29.4 / 10.0 | 0.174 / 0.237 / 0.241 |
| `adm230-h2048` | 11.0 / 29.8 / 10.0 | 0.222 / 0.243 / 0.255 |
| `adm230-h4096` | 11.0 / 27.0 / 10.0 | 0.222 / 0.236 / 0.255 |

## Findings
1. **With AI peaks on a memory-short node, the elastic budget beats both static points.**
   - Against `adm230-h4096` it is better or level on every measure but recomputes: 1.6–2.4 more batches, a hit
     ratio 0.02 higher, the same AI p95 (0.34 s), and a slice peak about 180 MiB lower, with no stall. It has
     about 60 more recomputes per run (430 against 365).
   - Against `adm230-h2048` it runs the same batches (49.6–50.4 against 50.8, within the sd), has a hit ratio 0.02
     higher, an AI p95 36 % lower (0.34 against 0.54 s) and less than half the recomputes (430 against 986).
   - V18–V21 never showed this: there the elastic budget at best matched the best static point. This is the first
     load where total demand goes over the limit at times, which is the case the elastic budget is built for.
2. **The budget moves memory with the AI's demand.** In peaks the AI host tier rises to about 3.5 GiB and the caches
   give about 20 MiB per service back. In quiet time the AI drops to about 2.1 GiB and the caches grow to about 285
   MiB, above the 230 MiB a static cell can afford. The higher hit ratio comes from quiet time: slow reads in A1 are
   0.175 against 0.222. A static setting must size for the peak all the time.
3. **A static setting must pick its loss.** A 2048 MiB AI bound caps the AI in every peak (max 2073 MiB) and
   recomputes 986 times with a 0.54 s AI p95. A 4096 MiB bound protects the AI but leaves less room for batches
   in window B (27.0 against 29.8) and comes within 1 MiB of the limit.
4. **The floor did not bind.** The AI's host tier stayed above 2048 MiB in the elastic cells even in quiet time
   (mean about 2.1 GiB), so `kv-floor2048` behaved like `kv-cheap`. On this load the floor is not needed, but it
   costs nothing.

## Limits
- Only two static points were run. A static cell between them (for example a 3072 MiB AI bound) or one with a larger
  cache could come closer; the static frontier on this load is not mapped.
- One node, one model and one peak pattern. The peaks are regular and the elastic budget has no foresight; it only
  reacts to them.
- The elastic cells still recompute (about 425 a run): in peaks the budget cuts the AI below what it would use
  unbounded (about 6.9 GiB in calibration). The AI tail stays low because the 7B model on the GPU recomputes quickly.
