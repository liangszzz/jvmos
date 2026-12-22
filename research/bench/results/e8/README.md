# Experiment E8: a real service under continuous, overlapping traffic

E5–E7 used a synthetic square wave (`/load`: 400 MiB, 3 s, then nothing for 20 s). E8 asks whether the conclusions
survive a realistic heap shape and traffic.

**Service** (`sbapp/`): Spring Boot 4.2.0 on JDK 25, platform request threads, booted in jvmos
(`sbapp/build-sb.sh` → `out/system-sb.erofs`, 81 MB; own jlink JRE 93 MB; ready in ~2.7 s, live heap ~102 MiB,
idle RSS ~430 MiB). Long-lived in-memory catalogue (300k items), `/api/items` (light JSON), `/api/report`
(~2 MiB short-lived garbage each), `/api/batch` (150–350 MiB held for 4–8 s). Every request passes the
`JvmosHints` servlet filter.

**Traffic** (`bench/LoadGen.java`): open loop and seeded, so every policy sees the identical schedule. Latency is
measured from the scheduled send time. Per VM: items 40 rps and reports 5 rps, each modulated ±60 % over a 60 s
period and phase-shifted per VM; batches arrive as a Poisson process with a 30 s mean gap. Over 180 s that is
~21.7k item requests, 2.7k report requests and 26 batches across 3 VMs.
Requests overlap all the time: a VM is practically never idle.

**Setup** (`bench/e8.sh`): three 1 GiB VMs, G1 `-Xms16m -Xmx700m Min/MaxHeapFreeRatio=10/20`, agent, reporting
order 3, all in one user slice with `MemoryHigh` and no swap (as E7).

## Calibration (no limit)
| | mean total RSS | p50 | p90 | max | items p99 |
|---|---|---|---|---|---|
| none | 1778 | 1775 | 2085 | 2433 | 12 ms |
| timer (G1 periodic 2 s) | 1753 | 1723 | 2104 | 2509 | 11 ms |

**Under continuous traffic the periodic GC timer does nothing.** The traffic itself triggers young GCs all
the time, so "no GC for 2 s" never happens, and G1 shrinks the heap only after a full GC or a marking cycle.
The idle floor is ~1290 MiB (3 × 430), so ~490 MiB on average is reclaimable but not reclaimed.

## Results at MemoryHigh = 2200 MiB (raw: `*.csv`, `*.req.csv`, `*.events.csv`, `*.latency.txt`)
| policy | runs | stall | errors / 24.4k | items p99 | report p99 | batch p95 | cgroup mean MiB | QEMU CPU | RECLAIM ok / wasted |
|---|---|---|---|---|---|---|---|---|---|
| none | 1 | **131.7 s** | 11 069 | 31.9 s | 26.1 s | 49.4 s | 2128 | 173 s | – |
| timer | 3 | 4.3 / **71.2** / 5.3 s | 155 / **9 252** / 348 | 3.1 / **48.2** / 3.1 s | 2.3 / 45.6 / 3.1 s | 9.6 / 32.3 / 8.0 s | 1800 / 1991 / 1804 | 165 s | – |
| broker headroom 500 + **idle hint** (E6) | 1 | 12.3 s | 1 070 | 7.2 s | 7.6 s | 19.2 s | 1846 | 162 s | **0 / 0** |
| broker headroom 500, no hint | 3 | 2.9 / 3.8 / 4.2 s | 7 / 148 / 105 | 2.0 / 3.1 / 3.1 s | 1.8 / 2.3 / 3.1 s | 8.6 / 9.5 / 10.6 s | 1786 / 1805 / 1800 | 175 s | 6–9 / **19–21** |
| **broker headroom 500 + held ≤ 32 MiB** | 3 | **2.8 / 0.9 / 3.0 s** | **10 / 0 / 2** | **2.1 / 0.14 / 2.0 s** | **1.6 / 0.11 / 2.0 s** | **8.0 / 8.0 / 8.4 s** | **1754 / 1739 / 1784** | 179 s | 15–18 / 2–5 |

Unthrottled reference (calibration): items p99 12 ms, report p99 34 ms, batch p95 8.0 s (the batch holds for 4–8 s by design).

Broker cost per run: with the held hint, 20 full GCs, 2.4–2.5 s GC in total (0.2–0.6 s of it wasted), and 5.1–6.1 GiB
handed back. Without a hint, 26–28 full GCs, 3.5–4.2 s GC (2.6–3.4 s wasted), and only 1.7–2.8 GiB handed back.

At **1900 MiB** (archived in `mh1900/`) the limit is below what the three services keep live at once when batches
overlap, and every policy collapses (tens of thousands of errors, 130–170 s stall). That range needs placement or
admission control, not reclaim.

## Findings
1. **The E6 idle hint does not transfer to continuous traffic.** "No request in flight for 300 ms" never
   happened: the broker found no candidate in 180 s, made 0 requests, and the run was nearly as bad as having no
   policy for batches (p95 19 s). The hint has to describe how much the work holds, not whether work exists.
2. **A held-memory hint does.** The agent reports `inflight_alloc_mib`: bytes allocated by the threads of the
   requests now in flight, since each started. That is an upper bound of what in-flight work can hold live. With
   only light requests in flight it is a few MiB, and a full GC is then as good as on an idle JVM. A running batch
   shows hundreds of MiB, and the broker skips that VM. Result over 3 runs: lowest stall (0.9–3.0 s), ≈0 errors,
   batches at their unthrottled latency (p95 8.0–8.4 s), lowest memory, 2–5 wasted requests out of ~20.
3. **Without a hint, the broker still keeps the service alive but pays for blindness.** About 75 % of its
   requests are wasted (a full GC that frees nothing because a batch is live), 1.4–1.7× the GC time of the hinted
   broker, and only a third to a half of the memory handed back. Latency p99 is about the same as the hinted
   broker in 2 of 3 runs. Under continuous traffic the hint's value is mostly efficiency; on square waves (E7) it was
   decisive.
4. **The timer is unreliable.** It is a no-op until pressure itself slows the traffic down; after that, whether
   it catches up is luck: 2 of 3 runs were acceptable, and 1 collapsed (71 s stall, 9.3k errors). "None"
   collapses every time. Predictive, hint-aware reclaim is the only policy without a collapse in 3 runs.
5. **The residual p99 of ~2 s is not caused by reclaim.** In every surviving policy the slice still touches
   `high` (peaks 2242–2264 MiB) when two batches overlap: 2 × 350 MiB live plus the floor is above the limit,
   whatever is reclaimed. Above that point the problem is capacity, not garbage. The run where batches happened not
   to overlap (held-2) shows the policy at its best: items p99 144 ms and report p99 111 ms.
6. **Cost:** +8 % QEMU CPU over the timer (179 vs 165 s for 3 VMs over 180 s) for 15–18 full GCs of ~120 ms in busy JVMs.
   That buys the absence of collapse and ~50–250 MiB lower mean usage. Full GC is the expensive tool; a
   concurrent "shrink to live" request (a G1 concurrent mark followed by uncommit) would be cheaper and is the
   obvious next step.

## Consequences for the design
- `IDLE(inflight, idle_ms)` (5.4) becomes **`HELD(inflight, held_bytes)`**: in-flight work and an upper bound of
  what it holds. It needs per-request allocation accounting in the framework filter, using per-thread allocated
  bytes. **Virtual threads are not covered yet** (`getThreadAllocatedBytes` is per platform thread), so E8 runs with
  platform threads. With virtual threads this would need a JVM-side per-continuation counter.
- The reclaim request should become a concurrent operation (mark + uncommit) rather than `System.gc()`.
- Below the "simultaneous live demand" line, reclaim cannot help: the host must use placement or admission
  control. The broker should detect that case: pressure with every candidate holding live work.

## Limits
- One service, one traffic shape, 3 runs for the main policies and 1 run for none / idle hint. The variance
  is large (timer: 5 s vs 71 s stall), so differences of less than ~2× are not significant.
- Platform threads only (see above). G1 only. No swap.
- LoadGen runs on the same host and CPU as the VMs, and QEMU CPU includes the service's own work (~165 s of 180 s × 3).
