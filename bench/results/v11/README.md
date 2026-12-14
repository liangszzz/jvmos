# V11: the node agent and an AI service's off-heap KV — one memory budget across both directions

**Question.** Direction 1 (V10) manages Java services' heaps on a node. Direction 2 (V7f) keeps an AI service's KV
host tier under a budget inside its JVM. On one node, the AI service's off-heap KV is invisible to the node agent
except as RSS, and RECLAIM (a GC) cannot shrink it. If the node agent can set the AI service's budget
(`MEMBUDGET`), can the node take that memory back when the services need it, and at what cost?

## What was built
- **Agent.**
  - `MEMBUDGET <MiB>` calls a hook the application registers (`JvmosHints.registerBudget`).
  - `STAT` appends the application's budget state: `kv_host_mib`, `mem_budget_mib`, `heap_committed_mib`,
    `kv_recomputed`, `kv_dropped`.
- **AI service `V11App`** (`bench/v11/V11App.java`).
  - The V7 runtime core on CPU: Qwen2.5-0.5B Q8_0, 8 threads, 8 × 1024 KV cells.
  - Its hook calls `JvmosConversations.memBudget`: heap + host tier ≤ budget, the oldest host copies are dropped,
    and their conversations recompute from history on return.
  - Workload: long-lived chat users. The first message carries ~300 tokens of pasted context, then 15–30-word
    questions and 32-token answers. Users think 30–90 s and stay for up to 12 turns, then end the conversation;
    a new user takes the slot. Idle conversations live in the host tier (≈ 12 KiB per token).
  - Run with `MALLOC_MMAP_THRESHOLD_=65536` so that freed host copies return to the OS. RSS follows the host
    tier down (1 387 → 1 068 MiB in the calibration).
- **Broker `--kv-budget`.**
  - Units that report `kv_host_mib` get a budget, which the broker shrinks when free memory under
    `memory.high` is short of `--kv-free` (300 MiB) + the next queued heavy unit's need.
  - The budget is cut to no less than heap + `--kv-min` of host tier. It grows by `--kv-step` when there is
    more than `--kv-hyst` to spare.
- **Node.** One `MemoryHigh` slice, no swap:
  - 3 × E8 Spring Boot service in Docker (V10 profile a, `-Xmx700m`), CPUs 8–15, with the V10b broker (parallel
    admission + heap check);
  - the AI service as a host process in a child cgroup of the same slice, CPUs 0–7.
- **Policies.**
  - `none`: no broker.
  - `fixed`: broker for the services; the AI's host tier is not managed.
  - `kv`: + `--kv-budget`.
  - `nohost`: the AI keeps no host tier.
- Scripts: `bench/v11/{build.sh,v11.sh,v11-all.sh}`. 360 s per run.

## Results (80 users; limit = calibration mean + 100 = 1 587 MiB)

| policy | stall s | service items errors | batches completed | AI host tier peak MiB | AI returning TTFT p50 / p95 | AI turns |
|---|---|---|---|---|---|---|
| calibration, no limit | 0 | 0 | 36 / 36 | 435 | 0.6 / 19.4 s | 371 |
| none | 408.7 | 28 628 | 8 / 36 | – | 83 / 293 s (69 users failed) | 87 |
| fixed | 0 | 0 | 12 / 36 | 433 | 0.67 / 20.6 s | 367 |
| fixed (repeat) | 0 | 0 | 12 / 36 | 431 | 0.76 / 22.3 s | 363 |
| kv, floor 300 MiB | 0 | 0 | 11 / 36 | 323 | 11.3 / 67.1 s | 319 |
| kv, floor 150 MiB | 0 | 0 | 21 / 36 | 172 | 76 / 103 s | 228 |
| kv, floor 32 MiB | 0 | 0 | **31 / 36** | 55 | 84 / 101 s | 220 |
| kv, floor 32 MiB (repeat) | 0 | 0 | 31 / 36 | 55 | 84 / 99 s | 221 |
| nohost | 0 | 0 | 34 / 36 | 0 | 85 / 99 s | 219 |

Light AI load (40 users; limit 1 460 MiB):

| policy | batches completed | AI returning TTFT p50 / p95 | recomputed | AI turns |
|---|---|---|---|---|
| calibration, no limit | 36 / 36 | 0.36 / 0.91 s | 0 | 209 |
| fixed | 9 / 36 | 0.37 / 0.83 s | 0 | 209 |
| kv, floor 32 MiB | 18 / 36 | 11.1 / 27.7 s | 104 | 157 |

AI first-turn TTFT p50 is 5–8 s at 80 users in every run: the CPU engine is near capacity even before anything
is dropped. At 40 users it is 1.25 s.

## Findings
1. **Without coordination, the AI service's off-heap KV takes the services' room.** The broker keeps the node
   stable (0 stall vs 409 s with no broker). But with the AI's host tier unmanaged, only 9–12 of 36 batches
   complete, against 36 with no limit. The node agent sees the AI only as RSS, and RECLAIM (a GC) frees nothing
   off-heap.
2. **With `MEMBUDGET` the node can take that memory back.** The policy that gives the KV first gets the batches
   back: 31 / 36 at 80 users (2 runs), 18 / 36 at 40 users, 0 stall. The budget mechanism works end to end:
   agent → hook → engine → host copies dropped → RSS down.
3. **But KV is not free memory: its price is recompute, and on a busy engine that price is very high.**
   - At 80 users every dropped conversation recomputes ~800 tokens on a CPU engine that is already near capacity.
     The recompute queue explodes: returning TTFT 0.7 → 84 s, AI turns −40 %.
   - A floor is no middle way. At 300 MiB the AI is 17× slower and the batches gain nothing (11 / 36); at 150 MiB
     it is 113× slower for 21 / 36. The response is a cliff, not a slope.
   - Even at 40 users, with spare compute, giving the KV back costs 30× on returning TTFT for 9 more batches.
   - In V7d/V7f on a GPU the same recompute was cheap (p95 +4.7 s at 8 sessions/s). The price depends on the
     engine and its load.
4. **So the protocol must carry the price, and the choice is a priority, not a rule.** "KV first" is right only
   when the engine has spare compute. On a saturated engine the KV is as live as a running request's heap (the
   `HELD` idea applied to KV). The AI service should report:
   - how much of its host tier it can drop cheaply now, e.g. conversations idle beyond their expected return,
     or recompute that fits spare capacity;
   - the cost of the rest (ms of engine time per MiB).

   The node then decides by priority (services vs AI). When neither can yield, it is a placement decision, the
   same as E11–E12.
5. **Two smaller lessons.**
   - The broker cut the budget to the floor within 10 s and never raised it: with batches always queued, there
     was never enough to spare. A shared resource needs a fairness rule, not only "shrink when short".
   - Dropping the oldest host copy (LRU) is the worst order for this workload: users return after 30–90 s, so
     the longest-idle conversation is the next to come back.

## Repeats of V10b (parallel admission + heap check), moderate limit 2 452 MiB
Batches completed (a + b, of 49): parallel + heap check 46, 47, 46, 44 (4 runs); serial 31, 31, 31 (3 runs). 0
stall and 0 items/report errors in all seven. The +40–50 % of V10b holds.

## Limits
- One host, one run per cell (two for fixed and floor-32 kv), CPU inference only, 0.5B model. On a GPU the recompute
  price is far lower and the balance shifts towards giving KV back.
- The AI service is a host process in a child cgroup of the slice, not a container (the CPU llama.cpp build needs
  glibc; the local JRE image is musl). The memory accounting is the same.
- The model file's page cache was charged to whichever cgroup first read it, so the AI cgroup holds mainly the
  JVM, the KV context and the host tier.
- The services' batch need is declared by the app (as in V9b–V10).

## Next
- AI service reports `kv_cheap_mib` (droppable within spare engine capacity) and `kv_cost_ms_per_mib`; the broker
  takes only the cheap part automatically and the rest by an operator-set priority.
- Eviction order by expected return time (per-conversation idle statistics), not LRU.
- Repeat on a GPU node (cheap recompute), where "KV first" should be close to free.
