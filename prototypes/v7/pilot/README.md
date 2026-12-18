# Spring AI pilot: the V7 runtime as a Spring AI `ChatModel` vs Ollama and vLLM

**Question.** Direction 2 of the design doc (a Java local AI runtime) only matters if an ordinary Java application gets
something from it without being rewritten. So: one realistic Spring AI application, three `ChatModel` backends, the
same load. Measure end-to-end TTFT (what the app sees, through `ChatClient` streaming), failures, processes, memory and
the application code that changes. Decide whether direction 2 continues as a runtime or shrinks to a KV-policy library.

## What was built
- **`src/main/java/JvmosChatModel.java`** (~150 lines): the V7 engine (jvmos mode: shared prefix, host tier, GC on KV
  pressure) behind Spring AI 2.1's `ChatModel` (`call` + `stream`), in the application's JVM, through FFM.
  Spring AI's model API is **stateless**: every call carries system + history + new message. The adapter renders ChatML
  (the model's own template, the same text Ollama and vLLM render), tokenizes, and finds the conversation whose tokens
  are already in KV (key: the first 24 tokens after the system prompt; then the longest common prefix with what the KV
  holds; a diverging tail would be rewound). Only the new tokens are fed. The system prompt is the engine's shared
  prefix (841 tokens, computed once). Tokens stream to a Reactor `Flux` (the engine thread only enqueues).
  Engine additions for this (`../src/Engine.java`): stop at end-of-generation, per-token callback, rewind.
- **`src/main/java/PilotBench.java`**: the application — `ChatClient` + system prompt (the V7 support policy and
  catalogue) + `MessageChatMemoryAdvisor(MessageWindowChatMemory(20))`, streaming `.stream().content()` — and an
  open-loop load: Poisson session arrivals, 1–3 turns, 20–60-word questions, 1–3 s think time, greedy, max 128 tokens,
  stop at EOS (real-app semantics, unlike V7's fixed lengths). A turn that does not finish in 120 s fails its session.
  `memory.clear(id)` at session end, as an app would.
- **The only backend-specific code** is `PilotBench.model()`:

| backend | app code | runs where | what else must run |
|---|---|---|---|
| `jvmos` | `new JvmosChatModel(lib, gguf, ngl, SYSTEM, slots, ctx, threads, max, idle)` (2 lines) | **in the app JVM** | nothing (native libs on the path, `--enable-native-access`) |
| `ollama` | `OllamaChatModel.builder()…` (4 lines) | Ollama server, HTTP | `ollama serve` (+1 process), model registered (`deps/Modelfile7b-chat`: GGUF, model's own template) |
| `vllm` | `OpenAiChatModel.builder()…` (4 lines) | vLLM in Docker, OpenAI API | Docker Desktop + WSL2 VM + container (+8 docker/WSL processes on Windows), ~90 s start, a second copy of the model (AWQ) |

Same model and budget as V7b: Qwen2.5-7B-Instruct (Q4_K_M GGUF for ours and Ollama, AWQ for vLLM); KV 16 × 1536 =
24 576 tokens (Ollama `num_ctx` 1536 × 16 parallel; vLLM `--kv-cache-memory-bytes` for 24 576 tokens, prefix caching
on). RTX 4070 Ti (12 GiB, Windows WDDM, desktop uses 2.7 GiB). `run.sh`, `run-all.sh`; results in `../results/pilot/`.

## Results (TTFT = first streamed chunk seen by the app, ms, p50 / p95)

| sessions/s | jvmos (in-process) | Ollama | vLLM | failed sessions (jvmos / Ollama / vLLM) |
|---|---|---|---|---|
| 1 | **29** / 69 | 87 / 178 | 47 / 68 | 0 / 0 / 0 |
| 2 | **37** / 86 | 143 / 1 107 | 52 / 81 | 0 / 0 / 0 |
| 4 | 70 / 307 | 12 241 / 31 140 | **66 / 239** | 0 / 0 / 0 |
| 8 | 2 732 / 10 880 | 65 899 / 112 321 | **134** / 11 618 | 0 / **97 of 944** / 0 |

| sessions/s | TPOT p50 ms (jvmos / Ollama / vLLM) | tokens/s delivered (jvmos / Ollama / vLLM) |
|---|---|---|
| 1 | 12.6 / 26.7 / 11.0 | 142 / 133 / 155 |
| 2 | 13.3 / 37.5 / 11.6 | 321 / 296 / 336 |
| 4 | 18.5 / 29.5 / 14.2 | 719 / 490 / 738 |
| 8 | 51.2 / 29.4 / 27.4 | 1 268 / 484 / 1 252 |

| | jvmos | Ollama | vLLM |
|---|---|---|---|
| GPU, device-wide above idle (MiB) | 5 800–6 400 (one process) | 5 100 | 7 500 |
| app JVM peak RSS (MiB), rate 1 / 2 / 4 / 8 | 5 365 / 7 339 / 11 890 / **20 712** | 184 – 308 | 222 – 283 |
| ready (model load + first reply) | 2.9 s | 4.3 s | 1.2 s (+ ~90 s container start) |
| history re-use per turn (adapter) | 79–105 tokens reused, 60 fed, **0 rewinds** | server-side prefix match | prefix caching |
| jvmos engine at rate 8 | 1 709 swap-outs, 808 swap-ins, 129 GCs triggered, max 119 resident | | |

## Findings
1. **Transparent to the application.** The same `ChatClient` code ran on all three; switching is the `ChatModel` bean.
   The stateless API costs nothing in reuse: the adapter recovered every conversation from its tokens (0 rewinds: the
   re-tokenized assistant text matched the generated tokens exactly), feeding 60 new tokens per turn instead of ~950.
2. **Against Ollama — the default local backend of Spring AI — the in-process runtime wins at every load**: TTFT 3×
   lower at 1/s, 4× at 2/s, 175× at 4/s (70 ms vs 12 s); at 8/s 0 failed sessions vs 97 and 2.6× the throughput.
   Ollama decodes slower under concurrency (TPOT 27–38 ms vs 11–13 ms) and recomputes the system prompt per slot.
3. **Against vLLM**: lower TTFT at light load (29–37 vs 47–52 ms: no HTTP/JSON hop, no container), parity at 4/s,
   **clearly worse at 8/s (p50 2.7 s vs 134 ms)**. Throughput is equal (1 268 vs 1 252 tok/s); the difference is
   scheduling under KV pressure: the runtime swaps conversations to host and back (1 709 / 808), vLLM evicts cached
   prefixes and recomputes.
4. **The stateless API defeats L3 and leaks host memory.** `memory.clear(id)` never reaches the `ChatModel`; Spring AI
   has no "conversation ended" signal. So no conversation is ever unreachable: 129 GCs triggered at 8/s freed nothing,
   every finished conversation stays in the host tier until the idle timeout (300 s), and the off-heap host tier has no
   budget: **JVM RSS 20.7 GiB at 8/s** (−Xmx2g does not cover it). In V7b, where sessions are closed, the same rate
   had p95 3.4 s; here dead conversations compete with live ones for GPU residency and swap bandwidth (finding 3).
   This is the gap to close, and it is an integration problem, not an engine one:
   - tie the conversation lifetime to the app's memory: a `ChatMemory` decorator whose `clear(id)` closes the KV
     conversation (one line in the app), or a conversation-id hint in the request context;
   - a host-tier budget with eviction to "recompute on return" (vLLM's policy) below it.
5. **Operational shape**: one process and one model copy vs a server process (Ollama) or Docker/WSL + a second model
   format (vLLM). The price is that model weights and KV share the application's failure domain and its memory
   accounting (RSS includes the mapped GGUF, ~4.7 GiB).

## V7d: conversation end wired through `ChatMemory`, host-tier budget
Two changes, both from finding 4:
- **Lifecycle** (`JvmosChatModel.memory(ChatMemory)`): a decorator over the app's `ChatMemory`. On `clear(id)` it
  finds the conversation from its first user message and closes its KV session. App change: **one line**
  (`ChatMemory memory = model.memory(window)`), on top of the 2 lines that pick the `ChatModel`.
- **Host-tier budget** (`Engine.hostBudget`, here 2 GiB): above the budget, the oldest host copies are dropped. A
  dropped conversation is recomputed from the history in its next request (`Turn.history`). The stateless API
  carries the whole conversation, so dropping never loses anything. Conversations are now keyed by the first user
  message only, which fixes a key that changed between turns when that message was shorter than 24 tokens.

TTFT p50 / p95 ms (same load and seed; vLLM and Ollama columns from the run above):

| sessions/s | jvmos V7c | **jvmos V7d** | vLLM | Ollama |
|---|---|---|---|---|
| 1 | 29 / 69 | **26 / 42** | 47 / 68 | 87 / 178 |
| 2 | 37 / 86 | **30 / 62** | 52 / 81 | 143 / 1 107 |
| 4 | 70 / 307 | **41 / 107** | 66 / 239 | 12 241 / 31 140 |
| 8 | 2 732 / 10 880 | **158 / 10 030** | 134 / 11 618 | 65 899 / 112 321 (97 failed) |

| 8 sessions/s | V7c | budget only | **V7d (lifecycle + budget)** |
|---|---|---|---|
| failed sessions | 0 | 0 | 0 |
| TTFT p50 / p95 ms | 2 732 / 10 880 | 1 195 / 19 077 | **158 / 10 030** |
| TPOT p50 ms | 51.2 | 56.4 | 42.0 |
| tokens/s | 1 268 | 1 152 | **1 311** (vLLM 1 252) |
| JVM peak RSS MiB | 20 712 | 7 178 | **6 489** |
| conversations ended by the app / missed | – | – | 945 / 0 |
| swap-out / swap-in / dropped + recomputed | 1 709 / 808 / – | 1 694 / 391 / 1 219 + 401 | 614 / 614 / 0 |
| host tier peak MiB | unbounded | 2 047 | 1 377 |

At 1–4 sessions/s, V7d does no swapping at all (max 10 / 23 / 57 conversations resident); V7c held 90–101.

6. **The gap to vLLM was the lifecycle, not the engine.** With conversation end visible, the in-process runtime
   is ahead of vLLM up to 4 sessions/s: TTFT p50 −35–45 %, p95 −40–55 %. At 8 sessions/s it matches vLLM: p50
   158 vs 134 ms, p95 10.0 vs 11.6 s, slightly higher throughput. RSS is bounded: 6.5 GiB, of which ~4.7 GiB is
   the mapped GGUF.
7. **A budget alone bounds memory but does not fix latency.** Dead conversations still occupy GPU residency, and
   the recomputes cost prefill: p95 19 s. The budget is a safety net. The lifecycle signal is what pays.
8. **The signal belongs in the framework API.** The decorator works because Spring AI's memory sees `clear(id)`.
   A conversation id (or end event) in `Prompt`/`ChatOptions` would make it zero-line and exact. That is a small,
   plausible upstream change: the same shape as LangChain4j's `@MemoryId`.

## Verdict for direction 2
Continue as a **runtime**, positioned as *the embedded local backend for Java AI frameworks*.
- Same `ChatClient` API; the app changes 3 lines.
- Better than Ollama at every load.
- Better than vLLM up to 4 sessions/s and on par at 8 sessions/s, with one process and one model copy.

The condition is lifecycle visibility (conversation end), and V7d shows that it is cheap to get. The KV-policy-only
fallback is not needed.

Not done here:
- LangChain4j adapter (needs new dependencies; same design, `@MemoryId` gives the id directly).
- Spring Boot auto-configuration.
- Several system prompts (several shared prefixes).
- Tool calls.
- CPU.

## Limits
One GPU (12 GiB, Windows WDDM), one model, greedy decoding, one system prompt per adapter (the shared prefix). Ollama
and vLLM run with V7b's settings; Ollama's parallelism (16) bounds its KV like ours. Process counts are Windows-visible
processes (the WSL VM hides the container's). No Spring Boot auto-configuration (the `ChatModel` is built by hand,
as a `@Bean` would).

## V7f: several system prompts, RAG, unified budget (see `../results/v7f/README.md`)
- **`workload=agents`** (4 assistants, 4 shared prefixes):
  - TTFT p50 31 / 44 / 240 ms at 2 / 4 / 8 sessions/s; vLLM 55 / 71 / 145, Ollama 166 ms / 15 s / 59 s.
  - 0 failures.
- **`workload=rag`** (retrieved documents added by an advisor):
  - All backends are prefill-bound from 4 sessions/s; vLLM degrades least.
  - The runtime now finds such conversations by their first generated reply and frees their KV after each turn.
- **`membudget=MiB`**: heap + host-tier KV under one budget. The host tier shrinks when the heap grows.
