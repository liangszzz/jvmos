# Experiment E10: admission control when live demand exceeds the limit

E8/E9 left two cases that reclaim cannot fix, because the memory is live, not garbage: the ~2 s items p99 at
`MemoryHigh=2200M` when batches overlap, and collapse of every policy at 1900M. E10 adds a host → guest
**ADMIT** message so that the host can hold back heavy work.

**Mechanism**
- `JvmosHints.admitHeavy()/exitHeavy()`: a gate for heavy units of work. The app calls it at the start of
  `/api/batch`; light requests never pass it. In queue mode, a batch over the limit waits (up to 50 s); in
  reject mode it gets a 503 at once.
- Agent: `ADMIT n [queue|reject]` sets the limit (-1 = unlimited). `STAT` reports `heavy_running`, `heavy_queued`,
  `admit_limit`, `admitted` and `rejected`.
- Broker `--admit-free M --admit-mode queue|reject`: every 0.5 s, the free space below `memory.high` is split into
  slots of M MiB. Each VM may keep its running batches and gets at most one new slot, VMs with queued batches first.
- All runs otherwise use the E9 configuration: concurrent-cycle reclaim, headroom 500, `--hint --max-held 32`, same
  seeded traffic (26 batches of 150–350 MiB, 4–8 s each). One run per cell.

| limit | admission | stall | light errors | items p99 | report p99 | batches done / 26 | batch p95 | QEMU CPU |
|---|---|---|---|---|---|---|---|---|
| 2200M | none (E9, 3 runs) | 1.4–3.1 s | 0–17 | 0.38–2.0 s | 0.3–1.7 s | 26 | 8.0–8.4 s | 161–165 s |
| 2200M | **queue, 400 MiB slots** | 0.8 s | **0** | **95 ms** | 63 ms | **26** | 14.6 s (queueing) | 166 s |
| 2200M | reject, 400 MiB slots | 0 | 0 | 9 ms | 36 ms | 12 | 8.0 s | 149 s |
| 1900M | none | **120 s (collapse)** | 13 077 | 15.9 s | 8.7 s | 11 | 8.0 s | 280 s |
| 1900M | queue, 400 MiB slots | 0 | 0 | 8 ms | 27 ms | **4** | 8.9 s | 136 s |
| 1900M | reject, 400 MiB slots | 0 | 0 | 8 ms | 36 ms | 2 | 8.0 s | 136 s |
| 1900M | queue, 250 MiB slots | **105 s (collapse)** | 11 956 | 48.5 s | 46.5 s | 10 | 28.7 s | 233 s |

Unthrottled reference: items p99 12 ms, report p99 34 ms, batch p95 8.0 s.

## Findings
1. **Admission removes the last latency tail that reclaim left.** At 2200M, queueing makes every batch still
   complete (26/26, 0 errors), and items p99 drops from 0.4–2 s to 95 ms. The price is moved to the work that
   causes the pressure: batches wait (p95 8 → 14.6 s) instead of the light requests of all three services.
2. **Below the line, admission turns collapse into a clear trade-off.** At 1900M, without admission the cgroup
   stalls for 120 s and more than half of all requests fail. With admission, light traffic is as good as
   unthrottled (items p99 8 ms, 0 errors), but only 2–4 of 26 batches fit. The capacity is simply not there;
   admission makes the system say so instead of collapsing.
3. **The slot must cover the largest heavy unit.** With 250 MiB slots (mean batch, not max) the broker lets in
   batches that do not fit, and the system collapses as without admission. The guest should therefore
   announce how much a heavy unit needs (here: `mb`) instead of the host assuming a fixed size.
4. **Queue vs reject is a product decision:** queueing keeps all batches when the capacity exists over time
   (2200M); rejecting gives the lowest latency and pushes retry to the client. Both keep light traffic intact.
5. Queued batches are cheap to hold: they do not allocate until admitted.

## Consequences for the design
- New host → guest message **`ADMIT(limit, mode)`**, and the guest gate for heavy work. With HELD and RECLAIM it
  completes the loop: reclaim what is garbage, hold back what would become live.
- The guest should report the expected size of queued heavy work (`need_bytes`) so that slots are sized per unit.
- At this point "the VM does not fit" becomes visible to the host (persistent queues, rejections): the signal
  for placement (move or add capacity), which E10 does not test.

## Limits
One run per cell; one service; heavy work identified by the application (one endpoint). The broker uses a
fixed slot size and no fairness between VMs beyond "queued first". No placement or migration.
(At teardown the broker logs `admit-badstat` for VMs that have already exited: harmless.)
