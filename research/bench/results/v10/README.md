# V10: node agent for real Docker containers, several services, serial vs parallel admission

**Question.** V9b showed that the broker's rules hold for containers launched by our own scripts. Does it work as a
node agent (a DaemonSet-like process) next to ordinary Docker containers it discovers itself, across several
services with different memory profiles? And can heavy work be admitted in parallel instead of one unit at a time
for the whole node?

## What was built
- **Discovery (`broker.py --discover-label jvmos.agent`).** The broker lists `docker ps` by label every
  `--discover-s`, reads each container's main PID and its agent port from the label, and manages whatever is
  running. Containers come and go without restarting the broker. Nothing is launched by the broker.
- **Image `jvmos-sbapp:v10`.** The Spring Boot app + `jvmos-agent.jar` on `eclipse-temurin:25-jre-alpine`. Each
  container runs with `--cgroup-parent=jvmosv10.slice`, `--label jvmos.v10=1 --label jvmos.agent=PORT`.
  The slice gets `MemoryHigh` = the limit under test, `MemoryMax=6000M`, `MemorySwapMax=0`.
- **Two services (profile `ab`).**
  - Service a: 3 containers, default heap. Items + reports, batch every 30 s.
  - Service b: 3 containers, `-Xmx500m`, report-heavy. LoadGen seed 2: items 20 rps, reports 15 rps, batch gap 20 s,
    period 40 s.
- **Parallel admission (`--admit-parallel`).** A heavy unit is granted when its need (× `--admit-factor 1.4`) fits
  the budget under `memory.high`. The grant stays reserved, minus what its JVM has already grown, until the unit
  finishes. Several units may run at once in different containers.
- **V10b, per-JVM heap check (added after the first matrix).** The agent's STAT now reports `heap_max_mib`. A
  parallel grant must also fit the target JVM's own heap: live after the last GC + this JVM's open grants + the
  head unit's need ≤ 90 % of `-Xmx`.
- Scripts: `bench/v10/v10.sh POLICY [dur]` (env `MEMHIGH`, `PROFILE`, `TAG`), `bench/v10/v10-all.sh`.

## Limits under test
Calibration with no limit: cgroup mean 2 021 MiB, peak 2 883 MiB.
- moderate = (mean + peak) / 2 = **2 452 MiB**
- tight = mean + 100 = **2 121 MiB**

## Results (180 s each; batches completed = successful batches out of those requested, a + b)

| run | stall s | items/report errors | batches completed | batch p50 a / b (s) | cgroup mean / peak MiB |
|---|---|---|---|---|---|
| calibration, no limit | 0 | 1 / 0 | 43 / 49 | 6.0 / 7.0 | 1 995 / 2 883 |
| moderate, none | 97.2 | 27 984 / 9 272 | 5 / 49 | – | 2 369 / 2 459 |
| moderate, serial | 0 | 0 / 0 | 31 / 49 | 36.4 / 19.0 | 1 758 / 1 997 |
| moderate, serial (repeat) | 0 | 0 / 0 | 31 / 49 | 36.5 / 19.4 | 1 749 / 1 972 |
| moderate, parallel (V10, no heap check) | 0 | **1 543 / 1 116** | 40 / 49 | 26.0 / 14.7 | 1 863 / 2 367 |
| moderate, parallel + heap check | 0 | 0 / 0 | **46 / 49** | 29.8 / 15.9 | 1 879 / 2 237 |
| moderate, parallel + heap check (repeat) | 0 | 0 / 0 | **47 / 49** | 26.0 / 20.8 | 1 901 / 2 259 |
| tight, none | 123.7 | 30 650 / 10 211 | 0 / 49 | – | 2 097 / 2 126 |
| tight, serial | 0 | 0 / 0 | 30 / 49 | 33.4 / 20.1 | 1 736 / 1 908 |
| tight, serial (repeat) | 0 | 0 / 0 | 31 / 49 | 38.6 / 20.0 | 1 745 / 1 908 |
| tight, parallel (V10) | 0 | 0 / 0 | 31 / 49 | 37.9 / 19.8 | 1 746 / 2 050 |
| tight, parallel (V10, repeat) | 0 | 0 / 0 | 31 / 49 | 39.2 / 19.8 | 1 746 / 1 914 |

Items p99 with a policy: 6–10 ms for service a and 118–547 ms for service b (the report-heavy one), except the
parallel run without the heap check (a: 141 ms). With no limit (calibration): a 10 ms, b 257 ms.

## Findings
1. **The broker works as a node agent.** It discovers labelled containers, reads their agent port from the label and
   applies the V9b rules unchanged. With no policy, both limits collapse (97 / 124 s of stall, ≤ 5 batches). With a
   policy, both give 0 stall and 0 errors for interactive traffic.
2. **Parallel admission is worth it when there is room for it.**
   - At the moderate limit it completes 46–47 of 49 batches vs 31 for serial: +50 %, and more than with no limit
     at all (43: 6 of service b's 23 batches fail even then; the cause was not analysed).
   - At the tight limit there is room for only one unit at a time, and parallel = serial (31 / 49) by itself: the
     reservation does the serialising. No extra rule is needed.
3. **The cgroup budget is not enough: a grant must also fit the JVM's heap.** The first parallel run let two
   heavy units into the same 500 MiB container (limit 2) because the cgroup had room. That JVM stopped answering
   for 80 s (60 s client timeouts, then 2 663 failed requests). There was no OOM kill: the JVM was alive and its
   agent still answered. With the heap check (V10b), 28 grants were held back in one run and 0 in the other. In
   both: 0 errors and the best batch throughput.
   - Node memory and heap memory are two budgets. A node agent that only sees cgroups (kubelet, systemd) cannot
     know the second one; the in-JVM agent can.

## Limits
- One host, 6 containers, 2 services, 180 s per run, 1–2 runs per cell.
- `docker` with a cgroup parent slice, not Kubernetes. A DaemonSet version needs the same discovery through the
  kubelet or CRI API, and pod cgroups under the kubepods slice. The rules do not change.
- The heap check uses the agent's `heavy_head_need_mib`, i.e. the app's own declared need, as in V9b.

## Repeats (after V11)
Batches completed at the moderate limit (a + b, of 49): parallel + heap check 46, 47, 46, 44 (4 runs); serial 31,
31, 31 (3 runs). 0 stall and 0 items/report errors in all seven runs. Parallel admission with the heap check
completes 40–50 % more heavy work than serial admission.
