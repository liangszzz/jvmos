# V7: LLM inference with the KV cache owned by the Java runtime (L1–L3) vs standard Java binding / Ollama / vLLM

**Question (design doc §11, V7):** if the JVM runtime (not the inference engine, not the application) owns the KV
cache — sessions are Java objects that reference KV blocks, a shared prefix is one object referenced by many
sessions, memory pressure triggers the GC, and idle sessions can move to host memory — how do **KV/VRAM
utilisation, concurrent sessions and time to first token (TTFT)** compare with how Java calls local models today?

## What was built (`prototypes/v7/`)
- `src/Llama.java` — FFM bindings to llama.cpp (tag **b13043**, same source on both machines); no JNI.
  `native/v7shim.c` (≈60 lines) only wraps the two constructors whose parameter structs are passed by value.
- `src/Engine.java` — continuous-batching engine on one llama.cpp context (chunked prefill ≤ 512 tokens/step,
  one decode token per running turn, greedy). Four KV policies at the **same KV budget**:

| mode | KV layout | prefix | who frees a session's KV | under pressure |
|---|---|---|---|---|
| `static` | `n_seq_max` = slots, each a fixed stream of `n_ctx/slots` cells, held for the session's life (= llama-server, java-llama.cpp, Ollama `NUM_PARALLEL`) | every session prefills it | `close()`, or the Cleaner after a GC | wait for a slot |
| `unified` | one pool, cells allocated per token; running turns reserve prompt + `max_tokens` | every session prefills it | same | wait |
| `shared` | = unified | **L1**: computed once (seq 0), referenced by every session (`seq_cp`, no copy, no compute) | same | wait |
| `jvmos` | = unified | L1 | same | **L3**: trigger a GC (unreachable sessions' Cleaners return their cells), then **host tier**: copy the LRU idle session's *own* tokens to off-heap host memory and drop them from KV; on its next turn restore and re-link the prefix |

  **L2** (zero-copy tensors) is measured separately where a binding has a choice: logits read in place through a
  `MemorySegment` vs copied into a `float[]` per token (`test=l2`).
- `src/Workload.java` — multi-turn chat: 841-token shared system prompt (policy + catalogue), Poisson session
  arrivals, 1–3 turns, user turn 20–60 words (≈55 tokens), reply 16–128 tokens (generated exactly, EOS ignored),
  think time 1–3 s, `max_tokens`=128. Same seed ⇒ same tokens for every engine.
- `src/HttpBench.java` — the same workload against **vLLM** (`/v1/completions` with token ids, `ignore_eos`,
  automatic prefix caching; each turn sends the whole history) and **Ollama** (`/api/generate`, raw prompt, how
  Spring AI / LangChain4j run local models).

Scripts: `v7-cpu.sh` (server), `v7-gpu.sh ours|vllm|ollama` (local), `run-server.sh`, `run-local.sh`,
`native/build-linux.sh`, `native/build-win.bat`. Raw results: `results/cpu/`, `results/gpu/`
(`*.txt` summary, `*-turns.csv` per turn, `*-timeline.csv` every 100 ms).

## Setup
| | CPU (192.168.0.13) | GPU (local PC) |
|---|---|---|
| hardware | Ryzen 7 2700X, engine pinned to CPUs 0–7, 8 threads | RTX 4070 Ti 12 GB (Windows 11, WDDM; desktop apps use ~2.5 GB) |
| model | Qwen2.5-0.5B-Instruct **Q8_0** GGUF | Qwen2.5-0.5B-Instruct **F16** GGUF; vLLM: same model, safetensors, fp16 |
| llama.cpp | b13043, built from source (CPU) | b13043 official CUDA 12.4 build + CUDA 12.6 runtime (CUDA 12.6 nvcc rejects VS 2026) |
| KV budget | 8 × 1536 = 12 288 cells = **144 MiB** (f16, 12 KiB/token) | 16 × 1536 = 24 576 cells = **288 MiB**; vLLM `--kv-cache-memory-bytes 301989888` (24 576 tokens); Ollama `NUM_PARALLEL=16`, `num_ctx=1536` |
| JDK | 25.0.5.1 (Temurin) | OpenJDK 25 |

1536 cells per slot is the workload's worst-case session (841 + 3 × (≈64 + 128) = 1459, rounded up): what a static
slot must reserve because it cannot know how long a conversation will get.

## Results
Tables are generated from the RESULT lines by `summarize.py` (full tables: `results/gpu-tables.md`,
`results/cpu-tables.md`). One run per configuration.

### 1. Concurrent sessions at a fixed KV budget (`test=capacity`)
Sessions are opened one after another (one turn each, then kept open and idle) until the next cannot start.

| | static | unified | shared (L1) | jvmos (L1+L3+host tier) |
|---|---|---|---|---|
| GPU, 288 MiB KV | 16 | 25 | 181 | **600** (limit; 186 in KV + 414 in 634 MiB host memory) |
| CPU, 144 MiB KV | 8 | 12 | 89 | **400** (limit; 85 in KV + 315 in 482 MiB host memory) |
| KV actually used when full | 63 % | 99 % | 99 % | 99 % |
| first-turn TTFT p50 (GPU / CPU) | 24 / 3206 ms | 24 / 3104 ms | 10 / 282 ms | 11 / 317 ms |
| oldest session's next turn (from host tier) | – | – | – | 16 ms GPU / 424 ms CPU |

The static slot reserves the worst case (1536 cells) and the typical session uses ~970: 37 % of KV is reserved and
never used. Sharing the 841-token system prompt is the big lever (×7 over unified); the host tier removes the limit
(only own tokens are copied out, ~1.5 MiB per session; the prefix stays in KV and is re-linked on return).
**Correctness**: after swap-out + restore + re-link, turn-2 tokens are identical to a session that never left KV
(5/5 GPU, 5/5 CPU). Shared vs non-shared prefix is identical on GPU (5/5); on CPU 1 of 5 diverges from token 2 —
the prefix computed in a different batch shape rounds differently (greedy tie), the swap itself is exact.

### 2. Load: TTFT and failures vs session arrival rate (GPU, 288 MiB KV; vLLM 24 576 tokens; Ollama 16 × 1536)
120 s of Poisson arrivals, client gives up after 120 s. TTFT in ms (p50 / p95); "failed" = sessions that timed out.

| sessions/s | static | Ollama | unified | shared | **jvmos** | vLLM |
|---|---|---|---|---|---|---|
| 2 | 56 / 10 789 | 30 / 1 597 | 22 / 38 | 11 / 15 | **11 / 14** | 16 / 21 |
| 4 | 100 / 96 588 | 54 / 1 684 | 233 failed | 11 / 15 | **11 / 15** | 16 / 23 |
| 8 | 598 failed | 366 / 1 265 | 713 failed | 12 / 22 | **12 / 21** | 16 / 24 |
| 16 | 1 625 failed | 33 346 / 57 796 | 1 668 failed | 1 361 failed | **27 / 200**, 0 failed | 20 / 30 |
| 32 | 3 596 failed | 1 837 failed | 3 786 failed | 3 347 failed | **1 771 / 15 923**, 0 failed | 33 / 62 |
| gen tok/s at 16 / 32 | 161 / 143 | 774 / 632 | 92 / 39 | 311 / 254 | **2 215 / 3 644** | 2 241 / 4 448 |

CPU (144 MiB KV, sessions/s 0.15 / 0.3 / 0.6): static TTFT p50 3.1 s / 3.8 s / 66 failed; shared and jvmos
0.28 / 0.32 / 0.49 s, 0 failed (`results/cpu-tables.md`).

### 3. Sessions dropped without `close()` (20 % abandoned)
| | static | shared (no L3) | jvmos |
|---|---|---|---|
| GPU, 4 sessions/s, 240 s | 858 failed sessions; 16 abandoned slots freed by GC only late | 108 failed, TTFT p95 113 s | **0 failed, TTFT p95 16 ms**; 2 GCs triggered by KV pressure freed 145 sessions |
| CPU, 0.3 sessions/s, 300 s | 67 failed | 0 failed | 0 failed (no pressure: L3 never ran) |

### 4. L2: reading logits (16 sessions × 256 steps GPU; 8 × 128 CPU)
| | view (`MemorySegment`) | copy (`float[]` per token) |
|---|---|---|
| GPU tok/s | **3 361–3 531** | 2 725–2 777 (−20 %) |
| GPU heap allocated / GCs | 0 / 0 | 2 374 MiB / 11–12 |
| CPU tok/s | 175–180 | 173–175 (no difference: the CPU step is ~45 ms) |

## Findings
1. **Static slots are the dominant waste.** Reserving the worst-case length per session (what java-llama.cpp,
   llama-server and Ollama do) caps concurrency at the slot count (16 here) and leaves 30–37 % of the KV reserved
   but unused. At the same budget the runtime-owned KV holds 11× (shared prefix) to ≥37× (with host tier) the
   sessions; TTFT of the first turn drops from a full 900-token prefill to ~60 tokens (10–25 ms GPU, 0.3 s CPU).
2. **Allocating on demand without a way to evict is worse than static.** `unified` and `shared` collapse
   (thousands of timeouts) at 4 resp. 16 sessions/s: idle sessions in think time hold cells, every running turn
   then waits for cells held by sessions whose next turn is itself waiting. Static never deadlocks because it
   over-reserves. Something must be able to take memory from idle sessions — here the host tier (L1's tiering),
   in vLLM the evictable prefix cache. **The host tier is not an optimisation, it is what makes on-demand KV safe.**
3. **L3 (GC on KV pressure) matters when code forgets `close()`.** Without it the abandoned sessions' KV is freed
   only when an unrelated heap GC happens (heap barely moves while KV is full: 1–3 GCs in 4 minutes); with KV
   pressure triggering the GC, 2 GCs released 145 sessions and nothing failed. The cost when nothing is
   unreachable is a wasted GC (rate-limited to 1/s; ~5 ms with this small heap). Same lesson as E2/E6:
   *the GC must be triggered by the resource that is short, not by the heap.*
4. **vs vLLM:** up to 8 sessions/s the Java runtime on llama.cpp matches vLLM (TTFT p50 11–12 vs 16 ms,
   same tok/s). At 16–32 sessions/s vLLM is better (p95 30 vs 200 ms; 4.4k vs 3.6k tok/s at 32): llama.cpp's
   unified KV attends over the whole used cache each step (TPOT 22 vs 5 ms), vLLM has PagedAttention and CUDA graphs.
   This is an engine limit, not a memory-policy one: the policy (sessions as GC-managed objects, shared prefix,
   host tier) is what lets it sustain 32 sessions/s with 0 failures at all. vLLM keeps no session state (each turn
   resends the history; 86–92 % prefix-cache hits).
5. **vs Ollama** (the standard way Spring AI / LangChain4j run local models): Ollama saturates between 8 and 16
   sessions/s (p50 33 s at 16, 1 837 failed sessions at 32) with the same static slot design; jvmos serves 3–6×
   the tokens/s at those rates with p50 27 ms at 16. (Ollama also uses q8_0 KV — 153 MiB for the same cells — and
   cannot ignore EOS, so it generated 64 % of the requested tokens; it still saturates first.)
6. **L2 is real but only on GPU:** reading logits in place instead of copying a 600 KB `float[]` per token is
   +20–30 % tokens/s at 16 sessions on GPU and removes 2.4 GB of heap churn; on CPU the step dominates.
7. **GPU memory:** the context allocates 594–640 MiB for 288 MiB KV (compute buffers for 512-token batches and
   logits); the KV share is what the modes differ in. vLLM loaded 0.93 GiB weights + 0.28 GiB KV.

## Limits
One run per configuration; one model (0.5B, 2 KV heads: 12 KiB/token — larger models make KV, and the gains,
larger); one synthetic chat workload with a long shared system prompt (the sharing gain scales with it); greedy
decoding, EOS ignored; sampling in Java (`argmax` over 151 936 logits, 40–50 µs/token GPU). Our engine runs
on the host, not in a jvmos microvm (V7 is about the runtime layer; form A/B placement is V0–V6). "VRAM utilisation"
is KV cells in use / KV allocated, sampled every 100 ms; vLLM reports its own `kv_cache_usage_perc`. The local
GPU also drives the desktop (WDDM). The CUDA build is the official b13043 binary, not built from source here.

## V7b: the same test with a 14× larger model (Qwen2.5-7B-Instruct)
**Question:** V7 used a 0.5 B model whose KV is only 12 KiB/token. Do the KV-policy gains hold, or grow, when KV is a
real share of device memory? Everything is the same as V7 (workload, seeds, cell budgets, modes, harness) except the model:

| | V7 | V7b |
|---|---|---|
| model (ours / Ollama) | Qwen2.5-0.5B F16 (GPU), Q8_0 (CPU) | **Qwen2.5-7B-Instruct Q4_K_M** (4 460 MiB), GPU and CPU |
| model (vLLM) | same, fp16 safetensors | Qwen2.5-7B-Instruct-AWQ (4-bit; different quantization than the GGUF — noted) |
| KV per token | 12 KiB | **56 KiB** (28 layers × 4 KV heads × 128 × 2 × f16) |
| KV budget GPU (16 × 1536 cells) | 288 MiB | **1 344 MiB** (vLLM `--kv-cache-memory-bytes 1409286144` = 24 576 tokens) |
| KV budget CPU (8 × 1536 cells) | 144 MiB | **672 MiB** |
| CPU speed (2700X, 8 threads) | 841-token prefix 1.4 s | **32 s**; TPOT ~330 ms → CPU load at 0.03 / 0.06 sessions/s, 600 s |

Scripts: `v7b-gpu.sh ours|vllm|ollama`, `run-7b-all.sh` (local driver), `v7b-cpu.sh` (server). Results:
`results/gpu-7b/`, `results/cpu-7b/`, tables `results/gpu-7b-tables.md`, `results/cpu-7b-tables.md`. One run per configuration.

### 1. Capacity at a fixed KV budget
| | static | unified | shared (L1) | jvmos |
|---|---|---|---|---|
| GPU, 1 344 MiB KV: sessions | 16 | 25 | 181 | **600** (limit; 186 in KV + 414 in **2 957 MiB** host memory, 7.1 MiB each) |
| GPU first-turn TTFT p50 | **135 ms** | 139 ms | **19 ms** | 24 ms (oldest session back from host tier: 53 ms) |
| CPU, 672 MiB KV: sessions | 8 | 12 | 89 | **200** (limit; 87 + 113 in 801 MiB host memory) |
| CPU first-turn TTFT p50 | **38.8 s** | 37.5 s | **2.8 s** | 3.0 s |
| KV used when full | 63 % | 99 % | 99 % | 99 % |

Session counts are the same as V7: the budget is in cells and the workload is the same. What changes is what they
are worth: the static slots' unused 37 % is now **~500 MiB** of device memory (V7: 107 MiB); one shared copy of the
841-token prefix saves **46 MiB per session** (V7: 9.9 MiB); and not recomputing it saves 7× TTFT on GPU (V7: 2.4×)
and **14× on CPU (38.8 s → 2.8 s)**, because prefill cost grows with the model while the per-session suffix stays ~60 tokens.

### 2. Load (GPU; TTFT p50 / p95 ms; failed = sessions that timed out after 120 s)
| sessions/s | static | Ollama | unified | shared | **jvmos** | vLLM (AWQ) |
|---|---|---|---|---|---|---|
| 1 | 243 / 16 957 | 64 / 119 | 139 / 300 | 23 / 38 | **23 / 34** | 48 / 62 |
| 2 | 71 failed | 132 / 505 | 160 / 1 750 | 28 / 46 | **29 / 54** | 52 / 70 |
| 4 | 319 failed | **6 172 / 11 573** | 233 failed | 37 / 80 | **37 / 79** | 57 / 85 |
| 8 | 825 failed | 50 286 / 86 609 | 530 failed | 263 failed | **98 / 3 351, 0 failed** (38 GCs, 368 swap-outs) | 93 / 169 |
| gen tok/s at 4 / 8 | 71 / 62 | 393 / 404 | 123 / 240 | 512 / 378 | **512 / 1 006** | 513 / 1 069 |
| TPOT p50 at 4 / 8 (ms) | 120 / 119 | 37 / 37 | 19 / 23 | 16 / 26 | **16 / 37** | 14 / 24 |

### 3. Abandoned sessions (20 % dropped without `close()`, GPU, 4 sessions/s, 240 s)
| | static | shared (no L3) | jvmos |
|---|---|---|---|
| failed sessions | 894 | 208 | **0** |
| TTFT p50 / p95 | 466 ms / 67.7 s | 60 ms / **111.7 s** | **46 / 130 ms** |
| freed by GC / GCs triggered by KV pressure | 15 / 0 | 134 / 0 | 144 / **3** |

At 2 sessions/s (first run) the KV never filled: shared and jvmos both had 0 failures and L3 had nothing to do
(`results/gpu-7b/leak2-*`) — L3 matters only under KV pressure.

### 4. L2 and correctness
- Logits in place vs copied (16 sessions × 256 steps): **1 149–1 152 vs 1 049–1 059 tok/s (+9 %)**, heap 0 vs 2 376 MiB,
  12 vs 0 GCs. Smaller than V7's +25 %: the 7B step is longer, the 600 KB copy per token is the same.
- Swap-out + restore + re-link is **exact: 5/5 GPU, 3/3 CPU** identical turn-2 tokens. The shared prefix vs a prefix
  recomputed together with the question gives identical tokens in only 1/5 (GPU) and 1/3 (CPU): with Q4 weights the
  quantized kernels round differently for different batch shapes and greedy decoding diverges from the first ties.
  The swap check now reports the two separately (`swap_exact`, `prefix_shared_vs_recomputed`).

### 5. CPU load (server, 2700X, 672 MiB KV, 600 s; TTFT p50 / p95)
| sessions/s | static | shared | jvmos |
|---|---|---|---|
| 0.03 | 8 turns, **10 of 18 sessions failed**, 59 s / 133 s | 2.6 s / 3.9 s, 0 failed | 2.6 s / 3.8 s, 0 failed |
| 0.06 | 2 turns, **27 of 29 failed** | 3.1 s / 4.9 s, 0 failed | 3.0 s / 5.1 s, 0 failed |
| TPOT p50 | 819–822 ms | 239–371 ms | 240–372 ms |

On CPU a static slot's first turn is a full 900-token prefill (~35 s for 7B) and llama.cpp's per-sequence KV streams
decode at 820 ms/token vs 240 ms unified: the standard design cannot serve even 0.03 sessions/s here. At these rates
the KV never fills, so shared and jvmos are identical (L3 and the host tier have nothing to do).

### Findings (V7b)
1. **The policy gains are per cell, so they scale with KV bytes.** Same session counts as V7, but 4.7× the memory
   behind each: static slots waste ~500 MiB, a shared prefix saves 46 MiB per session, the host tier holds 414
   sessions in 3 GiB. On a model where KV matters, these are the difference between fitting and not.
2. **Prefix sharing is worth more as the model grows**: first-turn TTFT ×7 (GPU) and ×14 (CPU) vs ×2.4 for 0.5 B.
3. **Everything saturates at a lower rate, and the order of collapse is the same as V7**: static first (2/s; V7 8/s),
   unified at 4/s, shared at 8/s (V7: 16/s), Ollama degrades to 6 s TTFT at 4/s; jvmos has 0 failures at every rate.
   With a bigger model, sessions stay resident longer, so on-demand KV without eviction deadlocks earlier — the host
   tier (and the GC trigger) is needed at lower load.
4. **vs vLLM: better below saturation, worse at it.** At 1–4 sessions/s jvmos has lower TTFT (p50 23–37 vs 48–57 ms;
   the session keeps its KV, vLLM re-matches the prefix every turn) at the same throughput. At 8/s, where the KV is
   62–91 % full, vLLM keeps p95 at 169 ms while jvmos reaches 3.4 s (swapping 368 sessions in and out; TPOT 37 vs
   24 ms): the engine gap of V7 appears at a lower rate. Different quantization (Q4_K_M vs AWQ) also differs in speed.
5. **L3 behaves as in V7**: with forgotten `close()` and KV pressure, 3 GCs freed 144 sessions and nothing failed,
   while without L3 TTFT p95 reached 112 s. Without pressure it costs nothing and does nothing.
6. **L2 is smaller with a bigger model** (+9 % vs +25 %): the copy cost is per token and fixed, the step grows.
7. **On CPU the standard design is unusable for a 7B model; prefix sharing makes it usable.** Static slots fail
   10 of 18 sessions at 0.03 sessions/s (first turn 59 s+); with the shared prefix every turn starts in 2.6–3 s.
   The same pattern as the GPU (static: per-sequence KV streams decode 3–9× slower than the unified cache).

## V7c: Spring AI pilot
The V7 engine as a Spring AI 2.1 `ChatModel` (in-process) vs `OllamaChatModel` and `OpenAiChatModel` + vLLM, behind the
same `ChatClient` application, Qwen2.5-7B, 1–8 sessions/s. See [`pilot/README.md`](pilot/README.md): the app changes
2–4 lines; the in-process runtime beats Ollama at every load and vLLM at light load, falls behind vLLM at 8 sessions/s
because Spring AI never signals the end of a conversation (L3 cannot free anything; the host tier grows to 20.7 GiB RSS).
**V7d** (same page): with conversation end wired through a `ChatMemory` decorator (one more app line) and a 2 GiB
host-tier budget, TTFT p50/p95 is 26/42, 30/62, 41/107 and 158/10 030 ms at 1/2/4/8 sessions/s (vLLM 47/68, 52/81,
66/239, 134/11 618), RSS is bounded at 6.5 GiB, and there are 0 failures.

## V7e: LangChain4j pilot
The same core (`src/JvmosConversations.java`) behind a LangChain4j 1.24.1 `StreamingChatModel`, with the same app,
load and seed. See [`pilot-lc4j/README.md`](pilot-lc4j/README.md). TTFT p50/p95 is 26/41, 29/47, 46/122 and
171/11 733 ms at 1/2/4/8 sessions/s, the same as through Spring AI, with 0 failures. Ollama fails 253 sessions at
8 sessions/s. Note that `evictChatMemory` does not delete the stored messages; the app must `clear()` to end a
conversation.
