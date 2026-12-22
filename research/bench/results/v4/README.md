# V4: GC and vCPU on an overcommitted host

**Question (design doc §11, V4):** when vCPUs are overcommitted, how does the GC pause distribution and the
request tail (p99/p999) change, and does GC/vCPU coordination help?

**Setup** (`bench/e8.sh` with `CPUSET`, `GCLOG=1`; parser `bench/v4-parse.py`; raw `../e8/v4-*`): the E8 Spring
Boot service, 3 VMs × 2 vCPUs, light traffic only (150 item + 20 report rps per VM, no batches, no memory limit),
120 s, latency counted after a 20 s warm-up. All QEMU threads are pinned to N host CPUs with `taskset`.
(First attempt used `AllowedCPUs` on the user slice: the user manager has no cpuset controller here, the limit
was silently ignored and all settings looked identical; discarded.) Guest GC pauses and safepoints are logged at
runtime through the agent (`DCMD vmLog`); "time to safepoint" is how long the JVM waits for all threads to
stop, which is where a descheduled vCPU shows. Host run-queue wait is from `/proc/<qemu>/task/*/schedstat`.
Demand is ~2.1 host CPUs for the three VMs.

## Sweep (1 run each; 2:1 twice)
| vCPU : CPU | host CPUs | GC pause p99 / p999 | time to safepoint p99 | safepoint p99 | items p99 / p999 | report p99 | errors | run-queue wait |
|---|---|---|---|---|---|---|---|---|
| 1:1 | 6 | 11.7 / 24 ms | 0.7 ms | 16 ms | 17.6 / 31 ms | 48 ms | 0 | 10 s |
| **2:1** | 3 | **27–32 / 56–60 ms** | **7.5 ms** | **49–53 ms** | 19.7–19.8 / 41–46 ms | 59–60 ms | 0 | 104–109 s |
| 3:1 | 2 (below demand) | 80 / 105 ms | 28 ms | 121 ms | 3.6 / 5.3 s | 4.6 s | 367 | 433 s |
| 6:1 | 1 (below demand) | 263 / 305 ms | 119 ms | 345 ms | 13.5 / 29 s | 19.7 s | 17 k | 1030 s |

## Mitigations at 2:1
| | GC pause p99 | time to safepoint p99 | safepoint p99 | items p99 / p999 | report p99 | run-queue wait |
|---|---|---|---|---|---|---|
| baseline (2 runs) | 27–32 ms | 7.5–7.6 ms | 49–53 ms | 19.7–19.8 / 41–46 ms | 59–60 ms | 104–109 s |
| 1 GC worker (`ParallelGCThreads=1`, `ConcGCThreads=1`) | 24 ms | 4.7 ms | 46 ms | 20.1 / 40 ms | 58 ms | 91 s |
| 1 vCPU per VM (vCPUs = fair share) | 25 ms | 8.7 ms | 55 ms | **45.9 / 112 ms** | **115 ms** | 26 s |

## Findings
1. **Overcommit with enough capacity (2:1, ~70 % busy) hurts the GC more than the requests.** GC pauses p99 more
   than double (12 → 27–32 ms), time to safepoint grows 10× (0.7 → 7.5 ms): the classic "a thread on a
   descheduled vCPU delays the safepoint". But request p99 only moves 17.6 → 19.8 ms and p999 31 → 41–46 ms,
   because pauses this short are hidden behind queueing on the same CPUs.
2. **Below the capacity line the collapse is about capacity, not GC:** at 3:1 and 6:1 (2 and 1 CPUs for a
   2.1-CPU demand) requests queue to seconds and time out. GC pauses grow too, but they are a symptom.
3. **The static mitigations do not pay.** One GC worker trims safepoint times a little (within noise) and leaves
   latency unchanged. Giving each VM only its fair share of vCPUs cuts host queueing 4× but more than doubles
   request p99: inside the VM a GC pause now blocks the only CPU.
4. So on this workload, **GC-specific vCPU coordination has a small payoff**; the decisive host action under CPU
   overcommit is the same as under memory pressure: keep demand below capacity (admission, placement).
   Coordination could matter for services with larger heaps (longer pauses) or tighter SLOs (p999 in
   single-digit ms), which this test does not cover.

## Consequences for the design
- No new guest ↔ host message for CPU yet. The candidates (host tells the JVM its CPU share so it can size GC
  threads; host co-schedules a VM's vCPUs during a safepoint) are not justified by this data.
- The broker's admission control (E10) should get a CPU signal (run-queue wait / CPU pressure) besides memory.

## Limits
1 run per setting (2:1 baseline twice); one service, short pauses (heap ~100–200 MiB); taskset pinning, not
cpuset; LoadGen runs on other cores of the same host. No gang scheduling or pause-time CPU boost was tested.
