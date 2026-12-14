# V14: an SSD tier for the AI's KV — read back instead of recompute

**Question.** In V11–V12 the KV the node takes back from the AI service is dropped. A returning conversation then
recomputes its prefix. On a CPU node that costs 430–610 ms of engine time per MiB, so the node has to choose: give
the batches their room (services first; AI returning TTFT 75–84 s) or keep the KV (AI first; batches wait). Open
SSD-KV designs (LMCache, Mooncake's store, vLLM's CPU/disk offload, FlexGen) put a disk tier under host memory. Can
a node-local NVMe tier turn "drop" into "move", at a price low enough that the choice disappears?

## What was built
- **Engine (`v7/src/Engine.java`).**
  - When the host tier is over its budget, a conversation's host copy is **demoted** to a file (`kv-<sid>.bin`)
    instead of being dropped. A returning conversation is **promoted**: its file is read into an aligned buffer and
    restored like a host copy.
  - **O_DIRECT** (`ExtendedOpenOption.DIRECT`), 4 KiB-aligned whole-block buffers (`Llama.saveSeq` now allocates
    aligned). The bytes skip the page cache, so they leave the AI's cgroup.
  - One writer thread. A copy being written still counts as held host memory until the write completes. A session
    being written is not admitted, nor freed, until then.
  - **SSD budget** (`ssdmb`, 8 GiB here), evicted by expected return (V12). An SSD copy evicted becomes a dropped
    conversation that recomputes.
  - **Price in engine milliseconds.** `KVCOST` now counts committed work as dropped conversations × prefill time
    plus SSD copies × measured read time. A candidate costs a read-back while the SSD tier has room, a recompute
    otherwise. `kv_cost_ms_per_mib` = min(SSD read, recompute).
  - Timeline and STAT add `kv_ssd_mib`, `ssd_reads`, `ssd_writes`, `ssd_evicted`, `ssd_read_ms_per_mib`.
- **Bench.** `v12.sh` takes `SSD=dir SSDMB SSDDIRECT` and samples the AI cgroup's page cache (`memory.stat file`)
  and `io.pressure`. It also stops an AI that has not finished `AIGRACE` s (900) after the load.
  - `bench/v14/v14-cpu.sh`: the V12 CPU node (server, NVMe Intel 760p), 80 users (limit 1 587 MiB) and 40 users
    (1 460 MiB).
  - `bench/v14/v14-gpu.sh`: the V12 busy-GPU node (WSL2, RTX 4070 Ti), 7B Q4_K_M, 120 users, limit 4 835 MiB. The
    SSD is the WSL virtual disk on the workstation's NVMe.
  - `bench/v14/v14-table.py`.
- Broker V12b (stall fallback) unchanged. 360 s per run, one run per cell, eviction by expected return in all runs.

## Results

| run | batches completed | AI turns | AI returning TTFT p50 / p95 s | recomputed | SSD writes / reads | SSD peak MiB | SSD read ms/MiB | price ms/MiB | AI page cache peak MiB | AI io wait s |
|---|---|---|---|---|---|---|---|---|---|---|
| CPU 80 users, services first, no SSD (V12) | 31 / 36 | 226 | 74.8 / 90.0 | 129 | – | – | – | 459 | 0 | 0 |
| CPU 80, services first, **SSD** | 32 / 36 | **359** | **0.73** / 24.1 | **0** | 331 / 267 | 394 | 1.06 | 1.0 | 0 | 125 |
| CPU 80, AI first, SSD | 32 / 36 | 360 | 0.80 / 22.7 | 0 | 312 / 248 | 396 | 1.06 | 1.0 | 0 | – |
| CPU 80, services first, SSD **buffered** (no O_DIRECT) | **13 / 36** | 360 | 0.79 / 22.0 | 0 | 335 / 271 | 398 | 0.83 | 0.9 | **398** | 2 |
| CPU 40 users, services first, no SSD (V12) | 19 / 36 | 167 | 7.37 / 33.7 | 91 | – | – | – | 386 | 0 | 0 |
| CPU 40, services first, **SSD** | 19 / 36 | **208** | **0.38 / 1.05** | **0** | 153 / 128 | 167 | 1.14 | 1.1 | 0 | 60 |
| CPU 40, AI first, SSD | 20 / 36 | 208 | 0.39 / 0.99 | 0 | 160 / 134 | 172 | 1.12 | 1.1 | 0 | – |
| GPU 7B, services first, no SSD | 36 / 36 | 946 | 0.09 / 0.25 | 232 | – | – | – | 3.0 | 673 * | – |
| GPU 7B, services first, SSD | 36 / 36 | 946 | 0.08 / 0.25 | 0 | 296 / 235 | 3 152 | 1.92 | 1.4 | 304 * | 20 |
| GPU 7B, AI first, SSD | 36 / 36 | 946 | 0.08 / 0.23 | 0 | 286 / 223 | 3 018 | 1.60 | 1.4 | 304 * | – |

All runs: 0 stall, 0 errors on the services' light requests, no SSD copy evicted (the 8 GiB budget was never
reached). \* On the GPU node the AI's page cache is CUDA libraries, flat from the start in all three runs.
The no-SSD rows were rerun with the V14 engine build; they are within run noise of V12 (33 / 36, 78 / 89 s and 20 / 36, 6.6 / 34 s).

## Findings
1. **On the CPU, the SSD tier removes the KV dilemma of V11–V12.**
   - Reading back costs ~1.1 ms of engine time per MiB; recomputing costs ~400–460. The price the AI reports
     falls by a factor of ~400.
   - 80 users, services first: returning TTFT p50 75 s → 0.73 s, AI turns 226 → 359, and the batches keep their room
     (32 vs 31 / 36). In V12 the same TTFT needed AI first, and the batches then fell to 14 / 36.
   - 40 users: p50 7.4 → 0.38 s, p95 34 → 1.05 s, AI turns 167 → 208, batches unchanged (19 / 36).
   - No conversation was recomputed in any SSD run. Everything the node took back came back from NVMe.
2. **The priority setting stops mattering.** With the SSD tier, services first and AI first give the same result
   within run noise (32 vs 32 and 19 vs 20 / 36; TTFT within 0.1 s). The AI's KV is now cheap to give back, so
   "AI first, but yield what is cheap" yields it, as V12's rule says. The operator no longer has to pick a side.
3. **O_DIRECT is required, not an optimisation.**
   - Through the page cache, the same writes leave ~400 MiB of dirty and cached file pages charged to the AI's
     cgroup — the memory the node had just taken back. The batches fall to 13 / 36, below having no SSD tier at
     all (31 / 36).
   - With O_DIRECT the AI's page cache stays at 0 MiB in every run.
   - A page-cache read is faster (0.83 vs 1.06 ms/MiB), which is why buffered I/O looks good in a micro-benchmark
     and is wrong for a memory-limited node.
4. **The cost moves to I/O wait.** The AI spent 125 s (80 users) and 60 s (40 users) of `io.pressure` "some" time,
   against 0 without SSD. That wait replaces several hundred seconds of recompute. It is also why the CPU
   AI finishes its queued turns ~100 s sooner after the load (439 vs 540 s).
5. **On a busy GPU the gain is small but free.** Recompute is ~3 ms/MiB, read-back 1.6–1.9 ms/MiB (WSL virtual
   disk). All 232 recomputes are replaced by reads, TTFT is unchanged within noise (0.08 vs 0.09 s p50), and the
   AI's mean footprint falls (2 194 vs 2 568 MiB). The SSD tier matters most where recompute is expensive: CPU
   nodes, long contexts, big models.

## Limits
- One run per cell, one host per node type. The SSD tier never filled (peak 0.4 GiB CPU, 3.2 GiB GPU against 8 GiB):
  SSD eviction and the fall-back to recompute were not exercised under load.
- One NVMe device, not shared with other I/O-heavy tenants. The read price is measured, so contention would show
  in it, but this was not tested.
- Writes are serialised on one thread. Prefetch on the user's typing (Mooncake-style) is not done: the read happens
  when the turn is admitted.
- The SSD copy is plain file I/O, not a cross-node store. A conversation that moves to another node recomputes.
- Not compared head to head with LMCache or Mooncake. Those serve vLLM, out of process. Here the tier sits under
  the same budget and price protocol as the heap and the caches (V13).

## Next
- Fill the SSD tier (small `ssdmb`) to test SSD eviction by expected return.
- Prefetch when a returning user's request arrives, before admission.
- Joint run: AI KV with SSD, Caffeine caches (V13) and batches on one node, all reporting prices.
- VRAM in the unified budget: VRAM → host → SSD → recompute as one ladder.
