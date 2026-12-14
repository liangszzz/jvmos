# V7f: "real application" workloads — several system prompts, RAG, tools; unified memory budget; LangChain4j→vLLM client path

**Question.** V7d/V7e showed the runtime works as an embedded backend of Spring AI and LangChain4j for one support
chat with one system prompt. Real applications have several assistants (system prompts), retrieval-augmented
prompts, and tool calls. Does the runtime still hold, against Ollama and vLLM, behind the same application code?
Plus two open items from V7e: off-heap KV under one budget with the heap, and the slow LangChain4j→vLLM path at 8
sessions/s.

Setup as V7d unless stated: Qwen2.5-7B (Q4_K_M; vLLM AWQ), KV 24 576 tokens, RTX 4070 Ti, open-loop multi-turn
load, 120 s per cell, greedy, ≤128 tokens; jvmos with lifecycle on and a 2 GiB host-tier budget. One run per cell.

## What was built
- **Engine: several shared prefixes** (`src/Engine.java`).
  - Each distinct system block is a refcounted `Prefix`, computed on first use into its own KV sequence.
  - Sessions copy from it. Unreferenced prefixes are evicted before any session is swapped out. The default
    prefix is pinned.
- **Core** (`src/JvmosConversations.java`).
  - **Rendering.** The system block per request, tool definitions in it (Qwen2.5/Hermes format), tool results as
    `<tool_response>`, and assistant tool calls as `<tool_call>`.
  - **Conversation index, three keys** (needed by Spring AI and by RAG):
    - (system text, first user message);
    - the first user message alone, used by `end()` when the chat memory does not store the system message,
      which Spring AI's doesn't;
    - the **first reply the runtime generated**. An advisor may rewrite the user message the model saw while
      the memory keeps the original; the reply is the one part of the history the runtime itself produced.
  - **History-rewriting conversations.** When a turn's prompt matches nothing past the system prefix, its KV is
    freed after every turn instead of kept or swapped.
  - **Unified memory budget** `memBudget(MiB, reserve)`: Java heap (committed) + host-tier KV ≤ one number. The
    host tier gets what the heap leaves. When the heap grows, the oldest host copies are dropped, and those
    conversations recompute on their next turn. Re-read every 100 ms by the engine.
- **Adapters.**
  - Spring AI: maps `ToolResponseMessage` and assistant tool calls.
  - LangChain4j: `ToolSpecification`s → JSON schema → system block; a `<tool_call>` reply becomes
    `ToolExecutionRequest`s, not streamed as text.
- **Workloads** (`pilot/.../PilotBench.java workload=`):
  - `agents`: 4 assistants (support, billing, technical, sales), each with its own ~840-token system prompt; a
    session talks to one.
  - `rag`: a 300-document corpus; a `RagAdvisor` (like Spring AI's `QuestionAnswerAdvisor`, order 0, after the
    chat-memory advisor) adds 3 retrieved documents (~250 tokens) to each question. The memory keeps the original
    question.
  - `pilot-lc4j/.../Lc4jToolsDemo.java`: an order-support AI service with two `@Tool` methods (`lookupOrder`,
    `refund`), 24 concurrent conversations.

## Results: agents (4 system prompts), TTFT p50 / p95 ms

| sessions/s | jvmos | Ollama | vLLM | failed sessions (jvmos / Ollama / vLLM) |
|---|---|---|---|---|
| 2 | **31 / 53** | 166 / 995 | 55 / 96 | 0 / 0 / 0 |
| 4 | **44 / 110** | 15 261 / 33 389 | 71 / 194 | 0 / 0 / 0 |
| 8 | 240 / 11 270 | 58 552 / 112 463 | **145** / 12 258 | 0 / **214** / 0 |

| sessions/s | TPOT p50 ms (jvmos / Ollama / vLLM) | tokens/s (jvmos / Ollama / vLLM) |
|---|---|---|
| 2 | 13.5 / 38.5 / 12.3 | 321 / 298 / 334 |
| 4 | 17.1 / 31.6 / 15.5 | 705 / 463 / 715 |
| 8 | 43.2 / 31.1 / 28.4 | 1 272 / 425 / 1 204 |

**Repeats** (agents, seeds 1–3, `pilot/run-v7f-rep.sh`, logs in `rep/`), TTFT p50 / p95 ms:

| sessions/s | jvmos runs 1 · 2 · 3 | vLLM runs 1 · 2 · 3 |
|---|---|---|
| 2 | 31/53 · 33/54 · 32/56 | 55/96 · 52/82 · 56/104 |
| 4 | 44/110 · 46/111 · 44/108 | 71/194 · 63/151 · 68/160 |
| 8 | 240/11 270 · 143/8 562 · 130/7 447 | 145/12 258 · 168/12 037 · 2 715/15 545 |

- **At 2 and 4 sessions/s the lead is stable**: p50 −35 to −42 % in every run, spread ±2 ms for jvmos.
- **At 8 sessions/s both sides vary a lot** (jvmos p50 130–240 ms; vLLM 145 ms – 2.7 s). jvmos had the lower
  p95 in all three runs; 0 failures everywhere. At this rate it is a tie, not a loss.

At every rate jvmos ran with:
- 4 prefixes; 3 computed on first use, 282 ms in all.
- 0–1 rewinds; all conversations ended by the app.
- RSS 5.3–6.5 GiB.

Same picture as the single-prompt chat (V7d: 30 / 62, 41 / 107, 158 / 10 030).

## Results: RAG, TTFT p50 / p95 ms

| sessions/s | jvmos (V7f fix) | jvmos (before fix) | Ollama | vLLM | failed sessions (jvmos fix / Ollama / vLLM) |
|---|---|---|---|---|---|
| 2 | 123 / 356 | 116 / 318 | 1 864 / 4 957 | 135 / 320 | 0 / 0 / 0 |
| 4 | 5 078 / 27 644 | 4 205 / 32 403 | 31 838 / 62 231 | **3 667 / 14 497** | 0 / 3 / 0 |
| 8 | 39 302 / 105 186 | 39 420 / 104 559 | 55 240 / 109 966 | 25 533 / 51 100 | 277 / 635 / 443 |

jvmos engine counters (fix vs before):
- at 4 sessions/s: swap-outs 239 vs 445, host peak 1.2 vs 2.0 GiB, RSS 6.3 vs 7.2 GiB;
- at 8 sessions/s: host copies dropped 431 vs 835;
- conversations freed after each turn: 394 of 430 at 4 sessions/s.

## Results: tools through LangChain4j on jvmos
24 conversations, an AI service with `@Tool lookupOrder` and `@Tool refund`:
- correct status answers 24/24; refunds executed with the right id and amount 12/12;
- 0 bad arguments, 0 failures;
- 72 model calls in 4.9 s; 0 rewinds; 24/24 conversations ended.

## Results: unified memory budget
Chat workload at 8 sessions/s. The application's heap grows by 1 200 MiB between 20 s and 60 s (a cache), is held
for 40 s, then freed (`ballast=1200`, `-Xmx2g`).

| | host-tier budget 2 GiB only | unified budget 2 560 MiB (reserve 256) |
|---|---|---|
| heap committed + host tier, peak | 3 054 MiB | **2 334 MiB** |
| JVM RSS peak | 7 472 MiB | 6 769 MiB |
| host-tier limit, lowest | 2 048 MiB | 256 MiB |
| conversations recomputed | 0 | 214 |
| TTFT p50 / p95 ms | 521 / 9 269 | 571 / 13 963 |
| failed sessions | 0 | 0 |

## Results: C1, LangChain4j → vLLM at 8 sessions/s
Same vLLM server for all five runs. Server side = vLLM's own `/metrics` (means over all requests of the run).

| client | TTFT p50 (app) | client TPOT p50 | server TTFT mean | server queue mean | server e2e mean |
|---|---|---|---|---|---|
| Spring AI `OpenAiChatModel` | 178 ms | 37.6 ms | 3.7 s | 3.5 s | 8.2 s |
| LangChain4j, default HTTP client | 2 055 ms | 61.7 ms | 5.3 s | 5.1 s | 10.3 s |
| LangChain4j, default (repeat) | 735 ms | 58.3 ms | 4.3 s | 4.1 s | 9.3 s |
| LangChain4j, JDK client + streaming backpressure | 2 403 ms | 67.4 ms | 5.2 s | 4.9 s | 10.7 s |
| **LangChain4j, JDK client on virtual threads** | **155 ms** | **28.9 ms** | 3.5 s | 3.2 s | 7.7 s |

## Findings
1. **Several system prompts cost nothing extra.**
   - Each assistant's prompt is a shared prefix, computed once on first use (~90 ms) and kept while referenced.
   - The ranking is the same as with one prompt: better than Ollama at every rate (8 sessions/s: 0 vs 214 failed
     sessions, 3× the throughput), better than vLLM up to 4 sessions/s (TTFT p50 −38–44 %).
   - At 8 sessions/s vLLM's p50 is lower (145 vs 240 ms), with p95 at the same level (11–12 s). That is the
     known attention-kernel gap (V7b #11).
2. **RAG is compute-bound for every backend, and vLLM is better at saturation.**
   - A RAG turn carries ~250 retrieved tokens. Later turns cannot reuse the conversation's KV: Spring AI's memory
     keeps the original question, so the history differs from what the model saw, right after the first user
     header. Each turn feeds ~400 tokens (chat: ~60).
   - At 2 sessions/s jvmos = vLLM (123 vs 135 ms p50), and Ollama is 15× slower.
   - From 4 sessions/s all three saturate. vLLM degrades least (p95 14.5 s vs 27.6 s), as prefill throughput is
     the engine's job.
   - The V7f fix stops paying for KV that cannot be reused: half the swaps, 0.9 GiB less RSS. Latency is
     unchanged, as the bottleneck is prefill compute.
   - The one lever only the runtime has: reuse what the model actually saw (the augmented turns) instead of
     recomputing from the rewritten history. That changes the model's input relative to other backends, so it
     must be an explicit option (see next steps).
3. **Finding a conversation needs a key the runtime owns.**
   - Spring AI's chat memory does not store the system message, so the V7e key (system + first user message)
     missed every `end()`: 31/31 misses in the first agents smoke test.
   - RAG rewrites the first user message, so lookup by it misses every later turn: 50 conversations for 31
     sessions.
   - Keying also by the first generated reply fixes both: all conversations ended, 130–295 found by reply.
   - The framework API proposal (conversation id in the request) would make this exact.
4. **Tool calling works through the stateless API with no engine change.**
   - Tools are rendered into the system block, so they are part of the shared prefix.
   - Tool rounds are ordinary turns of the same conversation: 63 tokens reused, 30 fed per call, 0 rewinds.
5. **The unified budget holds memory to one number; the cost is recompute.**
   - When the application's heap grows, the host tier shrinks (limit down to 256 MiB). Heap + host tier peaks
     at 2 334 MiB vs 3 054 MiB with separate limits (budget 2 560 minus a 256 reserve = 2 304, overshoot 30 MiB
     from the 100 ms re-read).
   - Cost: 214 conversations recomputed from history, TTFT p95 +4.7 s at 8 sessions/s. Same as V7d: the budget
     is a safety net, and the lifecycle signal is what keeps memory low.
   - This is the "one number" a node agent (V10) can give the JVM.
6. **The LangChain4j→vLLM slowdown is LangChain4j's JDK HTTP client executor, and it slows the server too.**
   - On virtual threads the same client gives 155 ms vs 2 055 / 735 ms (two default runs), the same as Spring
     AI's client (178 ms).
   - The client reads streams more slowly (TPOT 58–67 vs 29 ms), so vLLM's requests live longer: server e2e
     +1.6–2.6 s, queue +0.9–1.9 s. A slow consumer holds server KV.
   - Backpressure mode does not help. Fix for users: `JdkHttpClient.builder().httpClientBuilder(HttpClient.newBuilder().executor(Executors.newVirtualThreadPerTaskExecutor()))`.
   - Not analysed further inside LangChain4j: likely the default executor's thread handoff for each SSE chunk.
     An in-process backend has no such layer.

## Limits and next steps
- One run per cell; one GPU, one model. RAG and agents are synthetic stand-ins (deterministic retrieval, random
  words).
- vLLM ran without `--enable-auto-tool-choice`, so tools were checked on jvmos only.
- Next:
  - RAG "keep what the model saw" as an opt-in mode (reuse the augmented history), measured for quality as well
    as latency.
  - The memory id in the framework request (upstream proposal) replacing the three-key index.
  - The unified budget driven by the node agent (V10) instead of a constant.
  - Report the LangChain4j executor issue upstream.
