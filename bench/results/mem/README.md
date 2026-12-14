# Experiment E1: does memory go back to the host after a load wave?

`bench/mem-return.sh NAME REPORT JOPTS` — microvm, 1 GiB, 2 vCPU, Linux 6.18 tiny, JDK 25.
Timeline: idle 5 s → `/load` builds a 400 MiB live set (256 KiB arrays), holds 3 s, drops it
(no `System.gc()`) → observe until 60 s. Host RSS of the QEMU process sampled every 0.5 s.

| # | GC / JVM options | free page reporting | idle | peak | after 55 s | returned | settle time* |
|---|---|---|---|---|---|---|---|
| 1 | G1 default | off | 185 | 729 | 729 | 0 | – |
| 2 | G1 default | on | 189 | 709 | 709 | 0 | – |
| 3 | G1, -Xms16m, G1PeriodicGCInterval=2000, Min/MaxHeapFreeRatio=10/20 | off | 189 | 657 | 657 | 0 | – |
| 4 | same as 3 | on | 191 | 705 | **345** | **360** | ~10 s |
| 5 | ZGC, -Xms16m, ZUncommitDelay=5 | on | 194 | 643 | 643 | 0 | – |
| 6 | same as 5 + ZCollectionInterval=5 | on | 197 | 639 | **281** | **358** | ~35 s |

All values MiB. *settle: from peak until within 10% of the final value.

## Findings
1. **Both halves are required.** JVM uncommit alone (3) frees memory inside the guest only; host-side
   reporting alone (2) has nothing to report because the JVM keeps the heap committed. Only 4 and 6 return memory.
2. **An idle JVM does not collect.** In 5 the 400 MiB of garbage stayed in the heap for the whole run: ZGC (like
   G1 without a periodic GC) only collects under allocation pressure. A timer (`G1PeriodicGCInterval`,
   `ZCollectionInterval`) is a blunt workaround — this is the gap the design's "GC-aware reclaim" targets:
   the host/guest should *ask* for a collection when it wants memory back, instead of a fixed timer.
3. **Residual ~90–150 MiB above idle** after return (345/281 vs ~190): heap floor, metaspace/code cache growth,
   reporting granularity (order 9 = 2 MiB blocks) and guest pages that were never freed. Not yet broken down.
4. Speed: G1 (periodic 2 s) returned in ~10 s; ZGC with a 5 s interval + 5 s uncommit delay took ~35 s.

## Pitfalls found on the way
- 1 MiB arrays are humongous in G1 at this heap size (region 1 MiB) and take 2 regions each → OOM at 400 MiB.
- Reporting did work in the first, discarded runs (QEMU trace `ram_block_discard_range` showed 4 MiB discards);
  the flat RSS came from the OOM, not from reporting.

## Next
- E2: replace the timer with an explicit trigger (guest agent / JMX `GC.run` + uncommit on host request) and
  compare return time and CPU cost against 4 and 6.
- Break down the residual RSS (guest /proc/meminfo, JVM NMT).

---

# Experiment E2: host-triggered reclaim instead of a GC timer

New: `agent/JvmosAgent.java`, a `-javaagent` that opens a control port (guest 9100, host 19100) independent of the
application. `RECLAIM` = `System.gc()` and hand free heap back (G1 shrinks per Min/MaxHeapFreeRatio=10/20;
ZGC uncommits after `ZUncommitDelay=1`). The host sends it once at t=12 s (`RECLAIM_AT=12`), ~2–3 s after the
load wave ends. 120 s runs, free page reporting on in all. `qemu_cpu` = QEMU utime+stime from app ready to end.

| run | policy | peak | end | settled at* | excess MiB·s** | QEMU CPU |
|---|---|---|---|---|---|---|
| e2-e | G1, no timer, no request (control) | 667 | 667 | never | 53.4k | 2190 ms |
| e2-a | G1, periodic GC every 2 s | 661 | 311 | 26.5 s | 20.5k | 2730 ms |
| e2-c | G1, **host request at 12 s** | 667 | 379 | **14.5 s** | 23.4k | **2310 ms** |
| e2-f | ZGC, no timer, no request (control) | 645 | 645 | never | 50.8k | 2830 ms |
| e2-b | ZGC, cycle every 5 s + uncommit 5 s | 643 | 289 | 42.9 s | 20.3k | 3570 ms |
| e2-d | ZGC, **host request at 12 s** | 641 | **252** | **17.7 s** | **10.0k** | 3320 ms |

*first sample within 10% of the final RSS. **integral of (RSS − idle RSS) from t=5 s: memory held × time.
Agent replies: G1 `gc_ms=11 committed 70→16 MiB`; ZGC `gc_ms=16 used 460→6 MiB`, committed 474 MiB released ~1 s later.

## Findings
1. **Return latency after the request is seconds**: G1 ~2.5 s, ZGC ~5.7 s from the request to settled host RSS
   (GC itself 11–16 ms; the rest is uncommit delay + reporting's 2 s batching). Timers settled at 26.5 s / 42.9 s.
2. **Cost**: on-demand G1 used ~120 ms more QEMU CPU than doing nothing over 115 s; the 2 s G1 timer ~540 ms.
   ZGC: on-demand +490 ms, timer +740 ms. Single runs — treat CPU numbers as ±~300 ms.
3. **ZGC on-demand is the best result so far**: lowest end RSS (252) and half the excess memory·time of a timer.
4. Without a request or timer the garbage just stays (e2-e/e2-f: 550 / 460 MiB used for 110 s) — confirms E1.
5. Open: e2-c ends ~70 MiB higher than e2-a (379 vs 311). Repeated timer GCs may leave fewer partially used
   2 MiB blocks (reporting granularity). Needs the residual breakdown.

## Caveats
- One run per configuration; the request time is fixed (12 s) instead of reacting to host pressure.
- The host side is a script, not a real memory broker; the "when to ask" policy is the next design question.
