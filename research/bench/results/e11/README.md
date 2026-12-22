# Experiment E11: admission sized by the declared need of each heavy unit

E10 found that a fixed slot must cover the largest batch (350 MiB): with mean-sized slots the system collapsed.
E11 lets the guest declare what a heavy unit will hold (`admitHeavy(needBytes)`; the service passes `mb`), and
the broker (`--admit-need`) grants the head of each VM's queue only when the free space below `memory.high`,
minus what was granted in the last 6 s (units allocate gradually), covers that need plus 64 MiB.
The queue is FIFO per VM; `STAT` adds `heavy_head_need_mib`. Otherwise the E10 queue configuration.
(Raw files: `../e8/e11-*`. A first attempt crashed the broker at start-up and ran with no broker at all; discarded.)

| limit | admission | stall | light errors | items p99 | report p99 | batches done / 26 | batch p50 / p95 | QEMU CPU |
|---|---|---|---|---|---|---|---|---|
| 2200M | none (E9, 3 runs) | 1.4–3.1 s | 0–17 | 0.38–2.0 s | 0.3–1.7 s | 26 | 6.0 / 8.0–8.4 s | 161–165 s |
| 2200M | fixed 400 MiB slots (E10) | 0.8 s | 0 | 95 ms | 63 ms | 26 | – / 14.6 s | 166 s |
| 2200M | **need-sized (E11)** | 0.1 s | 0 | **16 ms** | 48 ms | 26 | 11.5 / **32.2 s** | 161 s |
| 1900M | fixed 400 MiB slots (E10) | 0 | 0 | 8 ms | 27 ms | 4 | – / 8.9 s | 136 s |
| 1900M | need-sized (E11), 2 runs | 0 | 0 | 8 ms | 27–28 ms | **4 / 4** | – / 9.0–10.3 s | 134–138 s |

## Findings
1. **Declaring the need makes admission safe without assuming the worst case:** no run collapsed, unlike
   mean-sized fixed slots (E10, 250 MiB). At 2200M light traffic is now practically unthrottled (items p99 16 ms).
2. **But it is more conservative, not more productive.** At 2200M batches wait longer than with fixed slots
   (p95 32 s vs 14.6 s): grants also reserve the 64 MiB margin and the ramp, and a FIFO head that does not
   fit blocks smaller units behind it. At 1900M it admits the same 4 of 26 batches as fixed slots.
3. **At 1900M the binding constraint is the idle floor, not the slot policy.** Three idle services keep the
   cgroup at ~1650 MiB (≈430 MiB RSS per VM plus page cache), leaving ~250 MiB: room for at most one small batch at a time,
   whatever the policy. More batches need a lower floor per VM (smaller footprint, V0-style trimming,
   or reclaiming the guest page cache) or placement on another host.
4. Policy cost: none in CPU (134–161 s, the same as or below E9).

## Consequences for the design
- Keep the declared need (`need_bytes`) in `ADMIT`: it is what makes admission safe for heterogeneous work.
  How much each grant should reserve is a tuning choice that trades batch latency for light-traffic latency.
  The FIFO head-of-line blocking should be relaxed (admit a smaller unit that fits).
- When queues persist with an idle cgroup near the limit, the host knows the floor, not the work, is the problem:
  the signal for placement, or for shrinking the per-VM floor.

## Limits
1–2 runs per cell, one service. Need is the declared `mb` (the real live size is a bit larger). No placement.
