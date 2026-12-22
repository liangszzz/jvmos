# Experiment E4: does returning memory hurt performance afterwards?

`bench/mem-perf.sh NAME REPORT ORDER 3` — G1, 1 GiB guest, host THP = madvise (QEMU madvises guest RAM).
Per rep: warm-up → work#1 on 300 MiB → host RECLAIM → 20 s → work#2 on 300 MiB (now re-faulting memory the host
took back). `fill` = allocate + first write of 300 MiB (page-fault bound); `Mops` = 10 s of random
read-modify-write over it (TLB/EPT bound). Guest-RAM RSS / AnonHugePages read from QEMU smaps. 3 reps each.

| config | RSS after reclaim | fill #1 | **fill #2 (after return)** | Mops #1 | **Mops #2** | host THP after #2 |
|---|---|---|---|---|---|---|
| reporting off (memory never returned) | 461 MiB | 150 ms | **130 ms** | 63.7 | **63.7** | 100 % |
| order 9 (2 MiB) | 168 MiB | 157 ms | **153 ms** (+18 %) | 63.7 | **64.4** | 100 % |
| order 3 (32 KiB) | 149 MiB | 142 ms | **158 ms** (+21 %) | 65.3 | **61.6** | ~96 % |

(means of 3; per-rep values in `*.csv`)

## Findings
1. **Re-touching returned memory costs ~25 ms per 300 MiB** (~0.08 ms/MiB): the host must fault the pages back
   in. This is the price of returning memory at all, and it is about the same for order 9 and order 3.
2. **Steady-state throughput: no clear difference.** Random-access Mops vary ±5 % between reps of the *same*
   config (60.5–65.7 before any reclaim). Order 3's post-reclaim mean is 3 % lower than off, inside that noise.
3. **Host huge pages: order 3 breaks a few.** After re-faulting, ~4 % (≈15–20 MiB) of the guest RAM mapping is
   no longer backed by 2 MiB host pages; with order 9 it stays 100 %. Too little to show in this benchmark.

## Verdict
Keep order 3 as the default: it returns ~20–140 MiB more (E3) for no measurable throughput loss here.

## Not covered
- Many reclaim cycles: THP splits may accumulate until khugepaged collapses them again. Needs a long run with
  repeated load/reclaim waves, tracking AnonHugePages over time.
- Other workloads (large-page-sensitive, latency percentiles); a busier host where faults compete for memory.
