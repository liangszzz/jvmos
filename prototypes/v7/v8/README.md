# V8: LoRA-style training in the serving process vs a separate training deployment

**Question (design doc §8.4 J4, §11 V8):** if inference and fine-tuning share one process — one copy of the base
weights, one device memory budget, a broker that decides who runs — how do **GPU memory** and **interference with
inference latency** compare with the usual separate deployment, where a training service has its own copy of the model
and publishes new weights to the serving process?

## What was built (in `prototypes/v7/`, reusing the V7 engine)
- **Training through the same FFM binding** (`src/Llama.java` `Trainer`, `native/v7shim.c`): a second llama.cpp context
  on the *same* `llama_model` (`v7_new_train_context`: n_ctx = n_batch = n_ubatch = 256, F32 KV, no flash attention),
  `llama_opt_init` + `llama_opt_epoch` (AdamW, lr 5e-5, no weight decay). Weights are loaded writable (no mmap), so an
  optimizer step updates the tensors the inference context reads: **the update is visible to the next decode step**.
- **What is trained.** llama.cpp b13043 cannot train LoRA adapters (only F32 model tensors, in place). The stand-in is
  LoRA-sized: `attn_q.weight` and `attn_v.weight` of the last two layers (22–23), **1.83 M parameters** (a LoRA on q/v
  of all 24 layers is 1.1 M at rank 16, 2.2 M at rank 32). `v8/make_train_gguf.py` writes `qwen-v8-train.gguf`: the F16
  Qwen2.5-0.5B-Instruct with `output.weight` and layers 22–23 converted to F32 (the CUDA backward pass needs F32
  `OUT_PROD`; with F16 the step falls back to the CPU: 15.7 s instead of 0.14 s). The same file is used by every variant.
- **The job** (`src/V8Data.java`): online learning of a fact the base model cannot know — *"The ACME support hotline is
  0120-555-777"* — from chat turns in the V7 format (6 question templates). **320 sequences × 256 tokens**, submitted
  10 s into the load. The **probe** asks a question that is not in the training set, after the V7 system prompt; the
  base model answers "1-800-234-2345", the trained one "0120-555-777".
- **`src/V8Bench.java`** runs the V7 chat workload on the V7 engine (jvmos mode: shared prefix, host tier, L3) and one of:

| variant | weights | who runs training | update reaches the service |
|---|---|---|---|
| `none` | 1 copy | – | – |
| `naive` | **1 copy**, shared | a training thread next to the engine thread, no coordination (what "just run both in one JVM" gives) | immediately |
| `broker` | **1 copy**, shared | the engine thread, between inference steps, 1 sequence per chunk, only when no turn is waiting or prefilling, and at most `duty` (0.2) of the time while turns are decoding; idle time is used fully. When the job ends, the runtime recomputes the shared prefix KV (it knows the weights changed) | immediately |
| `separate` | **2 copies** | a second JVM process (`src/V8Trainer.java`) with its own model and runtime, same device | after the trainer saves the GGUF and the server reloads it (both measured) |

  Device memory on the GPU is sampled with `nvidia-smi` (device-wide: on Windows/WDDM each CUDA process sees only its
  own allocations). Latency is split into turns that overlap the training job and turns outside it.
- Scripts: `v8-gpu.sh` (local), `v8-cpu.sh server|local`, `v8/summarize8.py`. Raw results: `results/v8-gpu/`,
  `results/v8-cpu/` (server), `results/v8-cpu-local/` (`*.txt` RESULT lines, `*-turns.csv`, `*-train.csv` loss per
  step, `*-probes.csv` what the service answered every 10 s).

## Setup
As V7: Qwen2.5-0.5B-Instruct, llama.cpp b13043, JDK 25, chat workload (841-token shared system prompt, Poisson
session arrivals, 1–3 turns, 16–128 generated tokens), greedy, 120 s of arrivals on GPU (rates 4 / 8 / 16 sessions/s,
KV 16 × 1536 cells), 480 s on CPU (0.3 sessions/s, KV 8 × 1536 cells, 8 inference threads + 8 training threads,
server pinned to CPUs 0–7 — the trainer process inherits the pinning, like a second deployment on the same machine).
The CPU job is 32 sequences (a training step is 3.3 s per sequence on the 2700X): it measures memory and
interference; whether the fact is learned is shown by the GPU runs. One run per configuration.

## Results

### 1. Memory (GPU, device-wide peak above the idle desktop; CPU, peak RSS)
| | none | naive / broker (shared weights) | separate (2 processes) |
|---|---|---|---|
| GPU MiB | 2 116 | **2 663** (+547: training context 160, optimizer state and gradients/compute ~390) | **4 100** (+1 984: second model 1 260, its CUDA runtime, training buffers) |
| CPU RSS MiB (server) | 2 006 | **2 669** (+663) | **2 010 + 2 339 = 4 349** (+2 343) |

Two co-located GPU runs read 3 142–3 146 MiB once: the desktop shares the GPU (other runs of the same variant: 2 652–2 675).
**Co-location costs ~0.55 GiB for this 0.5 B model, a separate deployment ~2 GiB — 3.6× more**, and the gap is the
second copy of the weights plus a second runtime: it grows with the model (a 7 B model in F16 would be +13 GiB for the
copy alone, while the LoRA-sized training state stays in the hundreds of MiB).

### 2. Interference with inference while the job runs (GPU; TTFT / TPOT p50 / p95 in ms)
| sessions/s | none | naive | **broker** (duty 0.2) | separate |
|---|---|---|---|---|
| 4 | 12 / 18 · 4.7 / 5.6 | 24 / 34 · 8.0 / 9.4 | **14 / 42 · 6.3 / 7.7** | 26 / 35 · 9.8 / 11.3 |
| 8 | 14 / 24 · 5.7 / 7.4 | 26 / 41 · 11.0 / 16.9 | **15 / 45 · 7.5 / 11.7** | 27 / 41 · 13.3 / 20.3 |
| 16 | 30 / 452 · 14.3 / 22.5 | 42 / 115 · 24.9 / 32.5 | **33 / 93 · 18.6 / 24.6** | 47 / 113 · 28.4 / 35.1 |
| job duration (s) at 4 / 8 / 16 | – | 15.5 / 14.6 / 14.8 | 50.7 / 55.3 / 65.3 | 19.7 / 17.8 / 16.3 (+ 2.1–2.3 save + reload) |
| failed sessions | 0 | 0 | 0 | 0 |

Duty sweep at 8 sessions/s (broker): duty 0.1 → job 105 s, TPOT 6.6 / 10.3; 0.2 → 55 s, 7.5 / 11.7;
0.5 → 24 s, 13.5 / 20.9. Naive (unbounded) → 15 s, 11.0 / 16.9.

### 3. Freshness: when does the service answer with the new fact?
| | naive | broker | separate |
|---|---|---|---|
| update visible after (job start → service uses it) | = job, 15 s | = job, 51–65 s (duty 0.5: 24 s) | job + save 1.4–1.6 s + reload 0.7 s = 18.5–21.8 s, **plus** a restart / re-prefill of every cache in a real server |
| service answer at the end | "The support hotline is 0120-555-777, open 24 hours." | same | still the base model's "1-800-…" until redeployed; after reload: the new number |

All three variants train the same 320 sequences to the same loss (1.1–1.35 → 0.36–0.38).

### 4. CPU (server, Ryzen 7 2700X, 0.3 sessions/s, job 32 sequences)
| | none | naive | broker | separate |
|---|---|---|---|---|
| TTFT p50 / p95 during job (ms) | 340 / 578 | 686 / 1 204 | 409 / **3 531** | 787 / 1 516 |
| TPOT p50 / p95 during job (ms) | 65 / 92 | 142 / 195 | 80 / 158 | 167 / 225 |
| job (s) | – | 139 | 470 (31 of 32 sequences: did not finish) | 139 (+2 s save/reload) |

Local PC, CPU only (CUDA hidden; 16 hardware threads, so 8 inference + 8 training threads do not have to share cores):

| | none | naive | broker | separate |
|---|---|---|---|---|
| TTFT p50 / p95 during job (ms) | 197 / 279 | 220 / 317 | 217 / **1 860** | 217 / 326 |
| TPOT p50 / p95 during job (ms) | 52 / 61 | 61 / 70 | 51 / 81 | 62 / 69 |
| job (s) | – | 122 | 184 | 122 (+1.3 s save/reload) |
| peak RSS MiB | 2 201 | 2 865 (+664) | 2 864 | 1 947 + 2 528 (+2 274) |

## Findings
1. **Sharing the weights is the memory win, and it is large.** Co-located training adds only the LoRA-sized state
   (training context, gradients, AdamW moments, compute buffers: +0.55 GiB GPU, +0.65 GiB RSS); a separate deployment
   adds a second model and a second runtime (+2.0 GiB GPU, +2.3 GiB RSS) — 3.6× more for a 0.5 B model, and the ratio
   grows with the model. This is J4's premise, confirmed.
2. **Sharing the device without a broker hurts inference as much as a separate process does.** Naive co-location and
   a separate process both raise TTFT p50 1.4–2.2× and TPOT 1.7–2.3× while the job runs (TPOT 4.7 → 8–10 ms at 4/s, 14 → 25–28 ms
   at 16/s): the GPU is time-sliced between two streams of work whether they are in one process or two. Co-location
   by itself buys memory, not isolation.
3. **The broker buys isolation with job time.** Training in 1-sequence chunks only when no turn is waiting or
   prefilling, and at most 20 % of decode time, keeps TTFT p50 within 1–3 ms of the baseline and TPOT +1.6–4.3 ms,
   at the price of a 3.3–4.4× longer job (51–65 s instead of 15 s). `duty` is the knob between the two (table 2): it
   is a priority policy that only something that sees both workloads can apply — which is the point of an
   in-process broker. (TTFT p95 stays higher, 42–45 ms vs 18–24: a turn that arrives during a 35 ms chunk waits for it.)
4. **Freshness: in-process updates are visible at the next token; a separate deployment must publish and reload.**
   Here save + reload is only 2.2 s (0.5 B, local disk) and was not the bottleneck; with larger models, real model
   servers (restart, re-warm, re-prefill) and a training job that publishes often, it grows, and the serving process
   holds stale weights in between. The broker's longer job is the opposite trade: fresher than it looks only if the
   inference load leaves slack.
5. **Weights and KV must be versioned together.** After the weights change, the shared prefix KV in the cache was
   computed with the old weights. In calibration runs the service path (stale prefix KV) and a fresh recomputation
   gave different answers for the same model (e.g. lr 1e-4, 160 sequences: fresh "0120-555-777", service
   "1-800-ACME-Cloud"). The broker knows when the job ends and recomputes the shared prefix (20–23 ms on GPU); new
   sessions link the fresh copy, old sessions keep the old cells until they end. A runtime that owns both the weights
   and the KV objects can do this; an engine with a separate trainer cannot even know it should.
6. **On CPU the broker is not enough: the training step is not preemptible.** One 256-token sequence is 3.3 s of
   training on 8 cores; a turn that arrives during a chunk waits for it (TTFT p95 3.5 s vs 0.6 s), and with the duty
   limit the job did not finish in 470 s. Naive / separate halve inference throughput instead (TPOT ×2.2–2.6). On CPU
   co-located training needs either smaller steps (llama.cpp pads the training context to 256 tokens, so the chunk
   cannot shrink) or dedicated cores — i.e. CPU partitioning, the E-series resource broker, not time-sharing. The
   local run shows the second case: with spare hardware threads for the trainer, naive and separate cost only
   +17–19 % TPOT, while the broker (which time-shares the engine thread) still adds 1.9 s to TTFT p95. On CPU the
   right broker decision is *where* to train (free cores), not *when*.
7. **Training is not "set and forget".** Without a fixed job, continuous training on the same fact over-fits within
   ~800 sequences and the service answers garbage (first trial, lr 5e-5); lr 1e-4 and 2e-4 were unstable. Online
   learning in the serving process needs the same guard rails as offline fine-tuning (bounded jobs, evaluation before
   publishing) — co-location makes updates fast, so it makes bad updates fast too.

## Limits
Not real LoRA: llama.cpp b13043 trains only full F32 tensors in place, so the trained parameters (1.83 M) are
LoRA-sized but the update is not a separate adapter (no hot-swap between adapters, no multi-tenant L7). The
co-located variants also need the trained layers in F32 and the weights loaded writable (no mmap). One model (0.5 B),
one synthetic job, one run per configuration, GPU shared with the Windows desktop. The separate deployment's reload
is measured as a model load into a fresh context, not a full server restart. In `naive` the training thread writes
weights while the engine reads them (no torn-read protection); in `broker` they never overlap.
