# V9: the semantic protocol in containers (cgroup scopes) vs microvms

**Question (design doc §4.5, §11 V9):** most of form A's measured gains come from JVM↔host semantic signals (`HELD`,
`RECLAIM`, `ADMIT`), not from the VM. Does the same protocol work when the JVMs run as containers, and what is the VM
layer worth: stability, memory, CPU?

## Setup
The E8 scenario, unchanged:
- **Service:** Spring Boot `sbapp`, 3 instances.
- **JVM:** G1 `-Xms16m -Xmx700m`, Min/MaxHeapFreeRatio 10/20, the `jvmos-agent`, concurrent-cycle `RECLAIM` (E9).
- **Traffic:** `LoadGen`, open loop and seeded: ~21.7k item and 2.7k report requests, plus 26 batches of 150–350 MiB
  held for 4–8 s, over 180 s.
- **Memory:** all instances in one user slice with `MemoryHigh`, no swap.

What changes:
- **container** (`bench/e8.sh` with `RUNTIME=container`): the same JRE (`out/jre-sb`), jar, agent and JVM options run
  as host processes. Each instance has its own systemd scope (its own cgroup) under the slice. That is the memory
  mechanism a container runtime uses. There are no namespaces; they do not change memory or CPU behaviour.
- **microvm**: as in E8–E12. A 1 GiB guest, free page reporting at 32 KiB.

Broker in both cases: the E11 configuration (`--headroom 500 --hint --max-held 32 --admit-need`), unchanged. The
`DROPCACHES` step from E12 has no container equivalent and is not used.
`bench/v9-all.sh`, `v9b.sh`, `v9c.sh`. One run per cell, except where stated.

## Idle floor of one instance (after warm-up and `RECLAIM`)
| | MiB |
|---|---|
| container: cgroup `memory.current` (anon 285, file 0) | **287** |
| microvm: QEMU, of which the JVM ~265, guest page cache 94, guest kernel ~10 (E12) | ~450 |

## Results
Unthrottled reference: items p99 4 ms, report p99 19 ms, batch p95 8.0 s, 26/26 batches. 3 × the idle floor is
0.86 GiB for containers and ~1.35 GiB for VMs. The "cg mean" column is the slice's mean `memory.current`.

| runtime | limit | policy | stall | light errors / 24.4k | items p99 | batches done / 26 | batch p95 | cg mean MiB | CPU s |
|---|---|---|---|---|---|---|---|---|---|
| container | none | none | 0 | 0 | 4 ms | 26 | 8.0 s | (RSS 1 312) | 165 |
| container | 2200M | none | **0** | **0** | 4 ms | **26** | 8.0 s | 1 238 | 168 |
| container | 2200M | timer | 0 | 0 | 4 ms | 26 | 8.0 s | 1 226 | 171 |
| container | 2200M | broker (2 runs) | 0 / 0 | 0 / 0 | 5 / 4 ms | 26 / 26 | 10.0 / 9.2 s | 1 216 / 1 242 | 179 / 177 |
| microvm | 2200M | broker (today) | 0.1 s | 0 | 10 ms | 19 (7 failed) | 40.6 s | 1 935 | 158 |
| microvm | 2200M | broker (E11) | 0.1 s | 0 | 16 ms | 26 | 32.2 s | – | 161 |
| microvm | 2200M | none (E8) | **131.7 s** | 11 069 | 31.9 s | – | 49.4 s | 2 128 | 173 |
| container | 1900M | none | **0** | **0** | 4 ms | **26** | 8.0 s | 1 235 | 170 |
| container | 1900M | timer | 0.2 s | 0 | 5 ms | 26 | 8.0 s | 1 193 | 171 |
| container | 1900M | broker (2 runs) | 0 / 0 | 0 / 0 | 4 / 4 ms | 26 / 26 | 13.1 / 11.3 s | 1 188 / 1 177 | 172 / 174 |
| microvm | 1900M | broker (today) | 0 | 0 | 8 ms | **4** (22 refused) | 8.9 s | 1 694 | 139 |
| microvm | 1900M | none (E10) | **120 s** | 13 077 | 15.9 s | 11 | 8.0 s | – | 280 |
| container | 1500M | none | **166 s** | 18 193 | 28.9 s | 5 | 8.7 s | 1 531 | 138 |
| container | 1500M | timer | 139 s | 18 371 | 15.7 s | 6 | 9.9 s | 1 515 | 199 |
| container | 1500M | broker | **108 s** | 9 948 | 7.8 s | 14 | 27.3 s | 1 413 | 174 |
| container | 1400M | none | 126 s | 19 645 | 16.6 s | 4 | 8.1 s | 1 432 | 171 |
| container | 1400M | timer | 136 s | 20 441 | 37.4 s | 3 | 15.3 s | 1 432 | 128 |
| container | 1400M | broker (headroom 400) | 123 s | 17 180 | 9.1 s | 7 | 27.6 s | 1 377 | 135 |

## Findings
1. **Containers need ~0.7 GiB less memory than VMs for the same three services.**
   - Idle floor: 287 vs ~450 MiB per instance.
   - Mean usage under traffic: 1.2 vs 1.9 GiB.

   A JVM's uncommit returns memory directly. There is no guest kernel, no guest page cache, and no free page
   reporting.
2. **At 2200M and 1900M, which were tight for VMs, containers need no protocol at all.**
   - With no policy: 0 stall, 0 errors, 26/26 batches.
   - VMs at the same limits collapse without the broker (E8: 132 s stall; E10: 120 s).
   - The VMs with the broker survive at 1900M only by refusing 22 of 26 batches.

   At the same limit, the container wins on every metric.
3. **At equivalent tightness (limit − floor about the same, 1400–1500M), containers collapse even with the broker.**
   - None / timer: 126–166 s stall. Broker: 108–123 s.
   - The broker roughly halves the errors at 1500M (9.9k vs 18.2k) and lets more batches finish, but does not
     prevent the collapse.
   - VMs with the same broker survive their tight case (1900M: 0 stall), because admission refuses batches.

   Cause, from the timeline: two batches overlap and the slice crosses `memory.high`. With no swap, anon memory
   cannot be reclaimed, so the kernel throttles every allocation in the cgroup. The JVMs cannot finish the batches
   that would free the memory, and the agents answer too slowly (the broker's `ADMIT` call timed out and crashed
   it, see below). Memory stays at ~1.6 GiB, and the stall grows for the remaining 100 s.

   A VM does not fall into this. Its 1 GiB of guest RAM is faulted in once and then recycled inside the guest, so a
   JVM that frees and reallocates does not touch the host cgroup again. The VM is a per-instance reservation.
4. **So the protocol is portable, but its container version needs a reservation and a throttle-proof control
   path.**
   - Per-container `memory.min` / `memory.low` (the equivalent of the guest's pre-faulted RAM).
   - Admission that counts committed-but-not-yet-returned heap, not only `memory.current`.
   - An agent that can answer while its cgroup is throttled (memory reserved, or answered by a node agent from
     cgroup files).
   This is the next experiment, not a reason to keep the VM.
5. **Robustness bug found.** The broker's `ADMIT` call had no timeout handling; a throttled JVM made it crash
   mid-run. The VM runs never hit this. Fixed (`broker.py`: log `admit-error` and retry next tick). The two crashed
   runs are kept as `*.crashed.summary`.
6. **CPU is the same** within noise (container 168–179 s vs VM 139–173 s for the same work; VM runs that refuse
   batches do less work).

## V9b: container-safe admission

Finding 3 left the container version collapsing at its tight limits. The fix is in the broker, with the same agent
and the same app. New options in `broker.py`:
- `--admit-factor 1.4`: reserve the unit's need × 1.4, plus the margin. G1 commits more than the batch holds live:
  a 350 MiB batch grows the process by ~460 MiB.
- `--admit-serial`: grant a heavy unit only when no heavy unit is running or ramping in the whole cgroup.
- `--stall-guard 10`: after any stall in the slice, grant nothing for 10 s.
- `--agent-timeout 1`.

A first version made "serial" wait only for the 6 s ramp timer. It still collapsed (stall 41–101 s; raw files in
`ramp-serial/`): at 105 s it granted a second batch in the same instance while the first was still growing. What
matters is that grants wait until the running unit has finished.

| runtime | limit | broker | stall | light errors | items p99 | report p99 | batches done / 26 | batch p50 / p95 | cg mean MiB | CPU s |
|---|---|---|---|---|---|---|---|---|---|---|
| container | 1500M | E11 config | 108 s | 9 948 | 7.8 s | 0.8 s | 14 | 10.2 / 27.3 s | 1 413 | 174 |
| container | 1500M | **safe, 2 runs** | **0 / 0** | **0 / 0** | 4 / 4 ms | 18 / 18 ms | **24 / 23** | 18.9 / 44.0 s, 20.6 / 46.9 s | 1 127 / 1 125 | 170 / 171 |
| container | 1400M | E11 config, headroom 400 | 123 s | 17 180 | 9.1 s | 35 s | 7 | 8.3 / 27.6 s | 1 377 | 135 |
| container | 1400M | **safe, 2 runs** | **0.4 / 0** | **0 / 0** | 4 / 4 ms | 18 / 18 ms | **20 / 20** | 31.2 / 49.0 s, 31.2 / 49.0 s | 1 112 / 1 089 | 161 / 159 |
| microvm | 1900M | E11 config | 0 | 0 | 8 ms | 30 ms | 4 | 7.1 / 8.9 s | 1 694 | 139 |
| microvm | 1900M | safe, 2 runs | 0 / 0 | 0 / 0 | 9 / 8 ms | 34 / 26 ms | 4 / 1 | 7.1 / 8.9 s, 4.5 s | 1 676 / 1 568 | 138 / 133 |

Batches that are not done were refused: they waited in the queue longer than 50 s.

7. **With serial, need-sized admission, the container version is stable at limits 400–500 MiB below the VMs'
   tight case, and does 5–20× more work there.**
   - Containers at 1400–1500M: 0 stall, 0 light errors, items p99 4 ms (the unthrottled value), 20–24 of 26
     batches.
   - VMs at 1900M, same broker: 0 stall, but 1–4 batches; their floor leaves no room.
   - The price is batch queueing: p95 44–49 s instead of 8 s.
8. **No reservation was needed.** The VM's implicit reservation (pre-faulted guest RAM) mattered only because
   admission let the cgroup cross `memory.high`. If admission never crosses it, no throttling happens, the agents
   answer in time, and the control path never has to work under throttling.

   A per-container `memory.min` / `low` would not have helped either: the throttling comes from the slice's
   `high`, and anon memory cannot be reclaimed without swap.
9. **The admission rule is the important part of the protocol in a container.** Reclaim (`RECLAIM` + `HELD`) keeps
   the floor low: 13–20 requests per run, 1–4 wasted. Admission keeps the sum of live work under the limit. Neither
   works alone.

## What the VM layer is worth (answer to §4.5)
- **Memory and density:** the container is better. About 160 MiB less per instance idle, about 0.7 GiB less for 3
  instances under load. At the limits used for VMs, no memory policy is needed at all.
- **Stability at the edge:** with the E11 broker, the VM is better, because its RAM is an implicit reservation. With
  serial, need-sized admission (V9b), the container is stable at 400–500 MiB less and does 5–20× more batch work.
- **Isolation, live migration (V3), kernel control:** the VM only. These were not measured here.

## Limits
- One run per cell, except the container broker at 2200M and 1900M (2 runs each).
- The microvm broker run at 2200M today was worse than E11 (7 failed batches). The variance across days is large.
- No per-container limits, no `memory.low`, no swap.
- Processes in cgroup scopes, not Docker (same memory controller, no image or network namespace).
