# V22b: service-side overload on the CPU node

On the CPU node, AI peaks saturate the CPU before memory runs short (V22, `bench/results/v22/`). V22b makes memory
short from the service side instead. It runs the V21 load with no AI peaks and lowers the slice limit from 3040 to
2850 MiB, so the three caches, the batches and the AI no longer fit together in window B. It asks whether the
elastic budget, with the V21 AI floor, now beats the static frontier.

## Setup
- **Load**: the V19 / V21 load (three services with caches, the 0.5B AI on the CPU, 57 batches: 11 / 36 / 10 in
  A1 / B / A2), G1 and JDK 25, 600 s per run, no AI peaks (`AIPEAKS=none`).
- **Limit**: 2850 MiB (`MemoryHigh`, checked at 2988441600 bytes).
- **Script**: `bench/v22/v22b.sh` (a wrapper of `bench/v22/v22.sh`). Each cell ran 5 times, interleaved by round.
- **Cells**:

  | Cell | Caches | AI KV |
  |---|---|---|
  | `kv-floor320` | elastic | elastic, never below 320 MiB of host tier (V21) |
  | `kv-floor320-w10` | elastic | as above, plus `--heap-wait 10` (V19) |
  | `adm230-h320` | static 230 MiB per service | static 320 MiB host tier |
  | `adm200-h320` | static 200 MiB per service | static 320 MiB host tier |
  | `adm170-h320` | static 170 MiB per service | static 320 MiB host tier |

## Pilot (`pilot/`, one run per cell)
`adm200-h320`: 46 batches, hit ratio 0.733, AI p95 1.47 s. `kv-floor320-w10`: 38 batches, 0.757, 1.15 s. The cells
differed, so the full run started.

## Results (5 runs per cell; mean ± sd)

| Cell | Batches / 57 | Hit ratio | AI p95 | Recomputed | Slice mean / peak MiB | Stall |
|---|---|---|---|---|---|---|
| `kv-floor320` | 39.8 ± 2.9 | 0.757 ± 0.000 | 1.13 ± 0.12 s | 0 | 2348 / 2708 | 0 |
| `kv-floor320-w10` | 39.0 ± 2.2 | 0.757 ± 0.000 | 1.27 ± 0.11 s | 0 | 2336 / 2688 | 0 |
| `adm230-h320` | 33.8 ± 1.1 | 0.761 ± 0.000 | 1.18 ± 0.12 s | 0 | 2318 / 2712 | 0 |
| `adm200-h320` | 46.4 ± 0.5 | 0.733 ± 0.000 | 1.23 ± 0.11 s | 0 | 2234 / 2675 | 0 |
| `adm170-h320` | 51.4 ± 0.9 | 0.724 ± 0.000 | 1.28 ± 0.16 s | 0 | 2136 / 2565 | 0 |

- Per run, batches were 40, 36, 43, 38, 42 for `kv-floor320` and 38, 38, 38, 43, 38 for `kv-floor320-w10`.
- The AI host tier was 158–159 MiB in every cell, so the 320 MiB floor and bound never bound.
- No cell stalled and no slice peak went above 2740 MiB. The shortage shows as admission holding batches back, not
  as stalls.

### Per phase

| Cell | Batches A1 / B / A2 | Slow reads A1 / B / A2 | Mean cache per service, MiB, A1 / B / A2 |
|---|---|---|---|
| `kv-floor320` | 11.0 / 20.4 / 8.4 | 0.238 / 0.249 / 0.249 | 204 / 215 / 241 |
| `kv-floor320-w10` | 11.0 / 19.0 / 9.0 | 0.237 / 0.247 / 0.249 | 204 / 215 / 241 |
| `adm230-h320` | 11.0 / 13.8 / 9.0 | 0.227 / 0.239 / 0.257 | 229 / 229 / 229 |
| `adm200-h320` | 11.0 / 25.4 / 10.0 | 0.246 / 0.258 / 0.294 | 199 / 199 / 199 |
| `adm170-h320` | 11.0 / 30.4 / 10.0 | 0.268 / 0.277 / 0.290 | 169 / 169 / 169 |

The cache means are over the three services' cache logs, from 30 s on. Each phase offers 11 / 36 / 10 batches.

## Findings
1. **The elastic budget lands on the static frontier, not past it.**
   - The static cells trade batches for hit ratio along one line: 33.8 / 0.761, 46.4 / 0.733, 51.4 / 0.724.
   - The elastic cell runs 39.8 batches at 0.757. A straight line between the 230 and 200 MiB cells gives 35.6
     batches at that hit ratio, so the elastic cell is about 4 batches above it. That is about 1.5 sd of the
     elastic cell's batches, which vary from 36 to 43.
   - In window B the elastic caches average 215 MiB per service, between the two static cells. Its 20.4 batches
     there are close to the midpoint of 13.8 and 25.4 (19.6). In window B it behaves like a static cache of the
     same size.
2. **The elastic budget picks its own point on the frontier.** It keeps a high hit ratio and gives up batches. No
   knob sets that point; it follows from the cache prices. An operator who wants more batches still has to choose
   a smaller static cache.
3. **The caches grow back too early in A2.** In A2 the elastic caches grow to 241 MiB, above any static cell. A2
   slow reads are the lowest of all cells (0.249), but A2 batches drop to 8.4 / 10, against 9.0–10.0 for the static
   cells.
4. **`--heap-wait 10` does not help here.** Batches 39.0 against 39.8 and AI p95 1.27 against 1.13 s, both within
   the noise.
5. **The AI floor is not needed on this load.** The 0.5B AI uses about 159 MiB of host tier, and no AI peaks are
   added. The floor never binds.

## Compared with V21 (limit 3040 MiB)

| Cell | V21 batches / hit | V22b batches / hit |
|---|---|---|
| `kv-floor320` | 47.2 / 0.760 | 39.8 / 0.757 |
| `adm230-h320` | 45.0 / 0.761 | 33.8 / 0.761 |
| `adm200-h320` | 51.2 / 0.733 | 46.4 / 0.733 |

The tighter limit costs every cell batches. The large static cache loses the most (−11.2); the elastic cell loses
less (−7.4), because it gives cache back in window B. The gap to the 230 MiB cell grows from 2.2 to 6.0 batches, but
the 200 MiB cell is still 6.6 batches ahead at a 0.024 lower hit ratio.
