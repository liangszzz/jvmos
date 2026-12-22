# Experiment E9: concurrent "shrink to live" instead of a full GC

E8 left one cost: every broker RECLAIM was `System.gc()`, a stop-the-world full GC of ~120 ms in a busy JVM,
+8 % QEMU CPU over the timer. E9 changes only the reclaim action: the guest JVMs run with
`-XX:+ExplicitGCInvokesConcurrent`, so the same RECLAIM starts a G1 concurrent cycle and waits for it; G1 resizes
(uncommits) the heap at Remark. Everything else is the best E8 policy, unchanged: same service, same seeded traffic,
`MemoryHigh=2200M`, broker `--headroom 500 --hint --max-held 32`.
(`bench/e8.sh` with `EXTRA_JOPTS=-XX:+ExplicitGCInvokesConcurrent`; raw files in `../e8/head-held-conc-*`.
The agent now also reports `pause_ms`, the STW share, from the GC MXBeans.)

| reclaim action | runs | stall | errors / 24.4k | items p99 | batch p95 | cgroup mean MiB | QEMU CPU | reclaims ok / wasted | GC wall (sum) | **STW pause (sum)** | MiB handed back |
|---|---|---|---|---|---|---|---|---|---|---|---|
| full GC (E8) | 3 | 2.8 / 0.9 / 3.0 s | 10 / 0 / 2 | 2.1 / 0.14 / 2.0 s | 8.0–8.4 s | 1754 / 1739 / 1784 | 179 s | 15–18 / 2–5 | 2.4–2.5 s | **2.4–2.5 s** | 5.0–6.0 GiB |
| **concurrent cycle (E9)** | 3 | 2.4 / 1.4 / 3.1 s | 6 / 0 / 17 | 1.2 / 0.38 / 2.0 s | 8.0–8.4 s | 1785 / 1791 / 1796 | **161–165 s** | 18–19 / 2–3 | 3.8–4.2 s | **0.21–0.22 s** | 5.3–5.7 GiB |

Timer reference (E8): 165 s CPU, 1 collapse in 3 runs.

## Findings
1. **Same memory back, ~11× less stop-the-world.** A concurrent cycle hands back as much per run as the full GC
   did (5.3–5.7 GiB vs 5.0–6.0), but the STW part is ~11 ms per request instead of ~120 ms.
2. **The broker no longer costs CPU:** 161–165 s, the timer's 165 s, instead of 179 s. Predictive, hint-aware
   reclaim is now no more expensive than the policy it replaces, and it still never collapsed.
3. **Latency and stall unchanged within noise.** The residual p99 of 0.4–2 s is still the overlapping-batch
   capacity limit found in E8, not the reclaim.
4. Costs: each request takes longer to complete (wall ~200 ms instead of ~120 ms; the broker waits for it), and
   mean usage is ~30 MiB higher (memory comes back at Remark, a little later). Neither mattered here.
5. A single unloaded VM is the wrong test bed: G1 shrinks after the batch on its own there and neither action has
   much to do (`bench/e9-single.sh`).

## Consequence for the design
RECLAIM_REQUEST should mean "start a concurrent cycle and resize at Remark", not a full GC. The prototype uses a
JVM flag that turns explicit GCs concurrent; a real implementation should be a dedicated agent command that
triggers the cycle without changing what an application `System.gc()` does.

## Limits
3 runs, one service, G1 only. `ExplicitGCInvokesConcurrent` is global: an application that calls `System.gc()`
itself also gets concurrent cycles.
