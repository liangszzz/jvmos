# Experiment E5: reclaim only when the host needs memory (broker)

`bench/multi-vm.sh POLICY 900 90` — three 1 GiB VMs (G1, agent, reporting order 3) on one host, a shared
**budget of 900 MiB** total QEMU RSS. VM1/VM2/VM3 each get a 400 MiB wave (held 3 s) at t = 5 / 25 / 45 s.
`broker/broker.py` watches total RSS (or host PSI / MemAvailable) and sends `RECLAIM` to one JVM at a time.

| policy | mean total RSS | peak | end | time over budget | excess MiB·s | QEMU CPU (3 VMs) | requests (wasted) |
|---|---|---|---|---|---|---|---|
| none | 1563 | 1972 | 1972 | 74 s | 54.4k | 2430 ms | – |
| timer (G1 periodic GC 2 s, every VM) | 752 | 1121 | 626 | 22 s | 4.4k | 3810 ms | – |
| broker v1 (RSS-only victim choice) | 728 | 1099 | 634 | 18 s | **3.1k** | **2700 ms** | 8 (3) |
| broker v3, 3 runs | 787–797 | 1064–1127 | 612–622 | 30–32 s | 4.7–6.0k | 3050–3240 ms | 6 (3) |

(v2 was worse and is in the git history; v3 is the code in `broker/`.)

## Findings
1. **Pressure-driven reclaim matches a timer on memory with less CPU.** Compared with every JVM running a 2 s
   periodic GC, the broker kept the same end state (~620 MiB) and similar excess with 15–30 % less QEMU CPU
   (2700–3240 vs 3810 ms), because idle VMs are never collected. Doing nothing costs 12× the memory·time.
2. **The broker is blind to live vs garbage — this is the limit, not the tuning.** Every wave produced one
   wasted request: right after RSS grows, the 400 MiB are still live (the 3 s hold), a full GC frees nothing
   (`uncommitted 0`, 53–69 ms GC), and the VM is backed off 8 s before the request that works. From outside the
   VM, "RSS stopped growing" looks the same for a held live set and for garbage. Heuristics (busy = RSS rising,
   regrowth since last reclaim) moved the waste around but could not remove it (v1 → v3).
3. **Consequence for the design:** the guest must tell the host what is reclaimable. Candidates, cheapest first:
   - live-set estimate from the last GC/mark (`used after last GC` vs `used now`) in `STAT` — a lower bound of garbage;
   - an app/framework phase hint ("batch done", "request idle") through the agent;
   - the design's `USAGE` / `GARBAGE_RANGES` messages from the GC itself.
   This is E6.

## Bugs found on the way
- `/load` held its live set in a local that was never read after the sleep; the JIT can treat it as dead, so a
  GC during the "hold" collected it. Fixed by reading the list after the sleep. E1–E4 requested reclaim only
  after the hold had ended, so their numbers are unaffected; the first E5 run was discarded.
- Broker v2 counted "used freed" as success even when nothing was uncommitted; only memory actually handed back
  (`committed` drop) counts now.

---

# Experiment E6: the guest tells the host what is reclaimable

New: `agent/JvmosHints.java` — the application (or its framework) marks units of work with `enter()/exit()`;
for `com.sun.net.httpserver` this is one `httpFilter()` per context (a servlet filter or Spring interceptor
would be the same idea). The agent's `STAT` now reports `inflight`, `idle_ms` and `live_after_gc_mib`.
`broker.py --hint` asks each candidate and only sends `RECLAIM` to a JVM with no work in flight for ≥ 300 ms.
Same setup as E5 (3 VMs, budget 900 MiB, waves at 5/25/45 s).

| policy | mean total RSS | time over budget | excess MiB·s | QEMU CPU | requests (wasted) |
|---|---|---|---|---|---|
| none | 1563 | 74 s | 54.4k | 2430 ms | – |
| timer (G1 periodic 2 s) | 752 | 22 s | 4.4k | 3810 ms | – |
| broker v3, RSS heuristics (3 runs) | 787–797 | 30–32 s | 4.7–6.0k | 3050–3240 ms | 6 (3) |
| **broker + guest hint (3 runs)** | **694–718** | **15 s** | **2.3–2.9k** | **2820–2950 ms** | **3 (0)** |

Events (run 3): one `RECLAIM` per wave at t = 9.0 / 29.1 / 49.3 s — ~0.3 s after each 3 s hold ended — each
handing back 564–654 MiB in a 15–16 ms GC.

## Findings
1. **One request per wave, none wasted.** The hint removes exactly the failure mode of E5: the broker no longer
   collects a JVM whose memory is live.
2. **Best policy on every memory metric**: half the excess memory·time of a 2 s GC timer, half the time over
   budget, lowest mean RSS — and 23–26 % less CPU than the timer. The cost over doing nothing is ~0.4–0.5 s CPU
   for 3 VMs × 90 s, i.e. three 15 ms GCs plus re-faulting.
3. **The hint is application knowledge, not GC knowledge.** `live_after_gc_mib` alone cannot do this: garbage
   created by dropping references is invisible until the next GC. "No work in flight" is cheap, exact for
   request-driven services, and needs one line of framework integration. This supports the design's split:
   the GC owns *how* to reclaim; the runtime/framework says *when* memory is safe to reclaim.

## Limits
- Assumes memory held between units of work is small (caches, sessions are long-lived live data: a reclaim
  then frees little and the broker backs off — correct, but a wasted GC). Background threads doing work
  outside the filter are not counted.
- Budget signal only; PSI / MemAvailable modes are implemented but not exercised (host was not under pressure).

---

# Experiment E7: real memory pressure (cgroup MemoryHigh + PSI) instead of a synthetic budget

Same workload as E5/E6 (three 1 GiB VMs, 400 MiB waves at 5/25/45 s, 90 s), but the three QEMUs run in one
systemd user slice with `MemoryHigh=1200M`, `MemorySwapMax=0` (`MEMHIGH=1200M bench/multi-vm.sh ...`). Above
`high` the kernel really reclaims and throttles the VMs: the pressure is now a cost the workload pays, measured
as cgroup memory stall seconds (`memory.pressure` some) and `/load` latency (3.3 s unthrottled: 3 s hold + fill).
Broker signals are read from the slice (`--cg`): `--psi P` = stall share over the last 1 s above P %;
`--headroom H` = `memory.current` above `memory.high - H` (predictive).

| policy | cgroup mean / peak MiB | stall | /load latency vm1 / vm2 / vm3 (s) | excess MiB·s* | QEMU CPU | requests (wasted) |
|---|---|---|---|---|---|---|
| none | 1163 / 1342 | **58.6 s** | 3.3 / **>120 (timeout)** / **>100 (timeout)** | 28.2k | 15490 ms | – |
| timer (G1 periodic 2 s), 2 runs | 830–888 / 1155 | 0.0–0.4 s | 3.3 / 3.3–3.7 / 3.4 | 6.1–7.8k | 3900–3940 ms | – |
| broker, PSI 5 % | 1054 / 1238 | 4.0 s | 3.3 / 6.6 / 5.6 | 14.0k | 3830 ms | 2 (0) |
| broker, PSI 5 % + hint | 1081 / 1252 | 8.2 s | 3.3 / 7.0 / 8.9 | 13.4k | 3680 ms | 2 (0) |
| broker, headroom 150 + hint | 958 / 1241 | 3.9 s | 3.3 / 8.0 / 3.3 | 11.7k | 3140 ms | 2 (0) |
| broker, headroom 500, no hint | 819 / 1130 | 0.0 s | 3.3 / 3.3 / 3.4 | 5.3k | 3090 ms | 6 (3) |
| **broker, headroom 500 + hint**, 2 runs | **752–778** / 1100–1171 | **0.0 s** | **3.3 / 3.3 / 3.3–3.4** | **2.5–2.8k** | **2870–2890 ms** | **3 (0)** |

*integral of (total QEMU RSS - 900) as in E5, kept for comparability.

## Findings
1. **Under a real limit, not reclaiming does more than use extra memory: it stops the service.** With no reclaim the
   slice sits above `high`, the kernel throttles every allocation, and waves 2 and 3 do not finish in 120 s
   (58.6 s of stall in 90 s). Even teardown hangs (see pitfalls). Under pressure, uncollected garbage costs
   latency, not only memory.
2. **Reactive signals fire too late.** PSI (or a small headroom) fires only when the next wave is already
   allocating, i.e. when the VMs are already throttled. The RECLAIM then runs in a throttled guest (GC
   264–776 ms instead of 12–24 ms) and the wave still pays 2–6 s extra latency and 4–8 s stall. Only 2 of the 3
   VMs got reclaimed in time. PSI is the right *alarm* for the host, but the wrong *trigger* for reclaim.
3. **Predictive headroom + guest hint does best.** Keep about one wave of headroom free
   (`memory.current > high - 500 MiB` → reclaim an idle JVM). The garbage is returned while VMs are idle,
   before the next wave needs the space: **zero stall, unthrottled latency on every wave, 3 requests / 0 wasted,
   excess memory·time 2.5–2.8k vs 6.1–7.8k for the timer (-60 %), QEMU CPU -27 %.**
4. The hint still matters: the same headroom without it wastes every first request (GC during the 3 s hold:
   `uncommitted 0`), doubling excess memory·time (5.3k). The E5/E6 conclusion holds under real pressure.
5. Consequence for the design: the host contract should be "keep H MiB of headroom below the hard limit, with
   H ≈ the expected next allocation burst". PSI stays as a safety alarm (escalate: reclaim harder, migrate,
   refuse placements), not as the reclaim trigger. H can be learned per VM from past burst sizes.

## Limits
- One slice of 3 VMs, one wave shape, 1–2 runs per policy. No swap (`MemorySwapMax=0`): with swap or zswap the
  "none" case turns into swapping instead of livelock. That is slower, but still not fixed.
- The timer also avoided stall here because waves are 20 s apart, longer than its 2 s period. Denser bursts would
  hurt it.

## Pitfalls found on the way
- A slice left above `MemoryHigh` throttles its guests so hard they cannot shut down after `/exit`; the first
  batch hung for 27 min. `multi-vm.sh` now lifts `MemoryHigh` before teardown and sends SIGKILL after 10 s.
