# V3: GC-aware live migration

**Question (design doc §11, V3):** how much data, total time and downtime does a live migration of a jvmos VM
cost, and how much can JVM cooperation save?

**Setup** (`bench/v3-migrate.py`, raw `summary.csv` + logs here): one sbapp VM (1 GiB, 2 vCPUs, G1 with the E9
settings, free page reporting order 3) migrated over QMP to a second QEMU process on the same host
(`-incoming tcp`). Bandwidth capped at **1 Gbit/s** (125 MiB/s), downtime limit 300 ms. After switchover the
source quits and the port forwards move to the destination (`hostfwd_add`), so traffic follows the VM.
microvm migrates fine (virtio-mmio state included); the JVM keeps running on the destination in every run.
Cases: idle; under E8-style light traffic (40 item + 5 report rps, migration at t = 30 s); during a
300 MiB batch (held 20 s, migration 4 s after it starts, while it is still building its live set).
Each case 2 runs.

| case | cooperation | total time | downtime | transferred | zero pages | dirty syncs |
|---|---|---|---|---|---|---|
| idle | none | 2.63–2.72 s | 17–19 ms | 343–359 MiB | 171–175 k | 3 |
| idle | free-page-hint | 2.43–2.63 s | 23–28 ms | 332–350 MiB | 14–15 k | 3–4 |
| idle | pre: RECLAIM + DROPCACHES | 2.42–2.43 s | 14–27 ms | 313–333 MiB | 181–183 k | 3 |
| idle | pre + free-page-hint | **2.23–2.33 s** | 20–25 ms | **302–308 MiB** | 21–23 k | 3–4 |
| traffic | none | 3.33 s | 24–28 ms | 441–448 MiB | 164–166 k | 4 |
| traffic | free-page-hint | 3.32–3.33 s | 17–25 ms | 442 MiB | 11–13 k | 4 |
| traffic | pre | 2.93–2.94 s | 25–34 ms | 393–398 MiB | 176–177 k | 4 |
| traffic | pre + free-page-hint | **2.84–2.94 s** | 29–30 ms | **386–398 MiB** | 21–23 k | 4 |
| traffic | pre + fph + GC before switchover | 3.34–3.43 s | 27–28 ms | 446–457 MiB | 22–24 k | 6 |
| batch 300 MiB | none | **7.03–7.24 s** | 29 ms | **910–933 MiB** | 111–121 k | 6 |
| batch 300 MiB | pre + free-page-hint | 5.63–5.93 s | 25–26 ms | 730–768 MiB | 7–10 k | 5–6 |

Light requests under traffic: p99 8–10 ms, 0–5 errors out of ~4.1k per run (the port switch).

## Findings
1. **Live migration of a jvmos VM is cheap and short:** 2.2–3.3 s for a 1 GiB VM at 1 Gbit/s, downtime 14–34 ms,
   in every case, with no visible effect on light-request latency. Downtime is set by the last round, which is
   tiny, and no cooperation changes it.
2. **Free page reporting already does what free-page-hint is for.** Pages the guest has freed are already
   discarded on the host and travel as zero pages (≈ free on the wire). The hint only removes the zero-page
   scan (170 k → 14 k pages), not bytes or time. Not worth the extra iothread.
3. **Pre-migration cooperation (RECLAIM + DROPCACHES) saves 10–15 %** of bytes and time (~45–55 MiB less: the
   heap garbage and the page cache). What remains is the floor (JVM native + live heap + guest kernel), again.
4. **A GC right before switchover does not help** (it even adds dirty pages: 6 sync rounds instead of 4).
   With a small young generation, dirtying during the final rounds is not the bottleneck.
5. **When to migrate matters more than how:** migrating during a batch costs 2.1–2.7× the bytes and time,
   because the batch dirties its growing live set while it is being copied. Reclaim helps there (−18 %) but
   cannot remove live data. **The useful GC-aware action is timing: migrate when the HELD hint is small**,
   exactly the condition the broker already uses for RECLAIM (E8).

## Consequences for the design
- The migration hook is: wait for low `HELD` (bounded wait), then RECLAIM + DROPCACHES, then migrate.
  No special JVM mode during the copy is needed. Drop free-page-hint from the design; free page reporting covers it.
- Migration is a cheap response to the capacity problems found in E10–E12 and V4 (seconds, tens of ms
  downtime): placement by live migration is viable for this class of VM.

## Limits
2 runs per case; same-host migration (no real network, bandwidth capped by QEMU); one service; 1 GiB VMs.
Post-copy and compression were not tried.
