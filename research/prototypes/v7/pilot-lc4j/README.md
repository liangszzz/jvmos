# LangChain4j pilot: the V7 runtime as a LangChain4j `StreamingChatModel` vs Ollama and vLLM

**Question.** The Spring AI pilot (`../pilot/README.md`, V7c/V7d) showed that the runtime works as an embedded backend
of one Java AI framework once the end of a conversation is visible. Does the same hold for the other major
framework, LangChain4j, with the same core and no framework-specific engine work?

## What was built
- **`../src/JvmosConversations.java`** (new, framework-neutral). The adapter core, moved out of the Spring AI
  adapter:
  - ChatML rendering;
  - finding a conversation from its tokens (first user message, longest common prefix, rewind);
  - the shared system prefix, the host tier with a budget, and `end(history)`.

  The Spring AI adapter (`../pilot/.../JvmosChatModel.java`) is now a ~60-line layer over it; re-checked at 2
  sessions/s (0 failures, 0 rewinds, 31/31 conversations ended).
- **`src/main/java/JvmosLc4jChatModel.java`** (~60 lines). LangChain4j 1.24.1 `StreamingChatModel` over the same
  core. `store(ChatMemoryStore)` wraps the app's store so that `deleteMessages(id)` ends the conversation in the
  runtime.
- **`src/main/java/Lc4jBench.java`.** The same support-chat app, written the LangChain4j way:
  - an AI service `interface Support extends ChatMemoryAccess { TokenStream chat(@MemoryId String id, @UserMessage String q); }`;
  - `systemMessageProvider`, and a `MessageWindowChatMemory(20)` per id on an `InMemoryChatMemoryStore`;
  - `TokenStream` streaming;
  - at the end of a session, `getChatMemory(id).clear()` and `evictChatMemory(id)`.

  Same workload and seed as the Spring AI runs (identical questions and arrival times), and the same model, KV
  budget, GPU and settings (lifecycle on, 2 GiB host budget).

| backend | app code (`Lc4jBench.model`) | lifecycle |
|---|---|---|
| `jvmos` | `new JvmosLc4jChatModel(...)` | `store = model.store(window)` (1 line) |
| `ollama` | `OllamaStreamingChatModel.builder()...` | – |
| `vllm` | `OpenAiStreamingChatModel.builder()...` | – |

## Results (TTFT = first streamed chunk seen by the app, ms, p50 / p95)

| sessions/s | jvmos (in-process) | Ollama | vLLM | failed sessions (jvmos / Ollama / vLLM) |
|---|---|---|---|---|
| 1 | **26 / 41** | 88 / 177 | 48 / 73 | 0 / 0 / 0 |
| 2 | **29 / 47** | 127 / 583 | 54 / 81 | 0 / 0 / 0 |
| 4 | **46 / 122** | 12 637 / 35 083 | 67 / 186 | 0 / 0 / 0 |
| 8 | **171 / 11 733** | 58 237 / 113 375 | 2 452 / 16 382 | 0 / **253** / 1 |

| sessions/s | TPOT p50 ms (jvmos / Ollama / vLLM) | tokens/s (jvmos / Ollama / vLLM) |
|---|---|---|
| 1 | 11.8 / 28.2 / 11.6 | 144 / 134 / 155 |
| 2 | 13.1 / 35.4 / 12.3 | 321 / 294 / 335 |
| 4 | 18.1 / 30.9 / 14.3 | 724 / 470 / 740 |
| 8 | 47.3 / 30.4 / 65.2 | 1 285 / 421 / 1 148 |

jvmos at every rate:
- 0 rewinds;
- every conversation ended by the app (109 / 213 / 462 / 945), 0 misses;
- JVM peak RSS 5.0–6.5 GiB;
- GPU device peak 8.2–8.3 GiB, of which the desktop uses 2.7.

Same engine through the two frameworks (TTFT p50 / p95 ms):

| sessions/s | Spring AI (V7d) | LangChain4j |
|---|---|---|
| 1 | 26 / 42 | 26 / 41 |
| 2 | 30 / 62 | 29 / 47 |
| 4 | 41 / 107 | 46 / 122 |
| 8 | 158 / 10 030 | 171 / 11 733 |

## Findings
1. **The runtime is framework-neutral.** One core serves both frameworks with ~60-line adapters. Within one run of
   noise, the results through LangChain4j are those through Spring AI: same TTFT, 0 failures, bounded memory, 0
   rewinds.
2. **The same ranking holds.**
   - Better than Ollama at every load. At 8 sessions/s: 0 vs 253 failed sessions, 3× the throughput.
   - Better than vLLM up to 4 sessions/s (TTFT p50 −30–45 %).
   - At 8 sessions/s, jvmos p50 171 ms vs 2 452 ms for vLLM through LangChain4j. **This is not a vLLM result:**
     the same server gave 134 ms through Spring AI's OpenAI client (V7c). The vLLM row at 8 sessions/s measures
     LangChain4j's HTTP client path: client-side TPOT 65 vs 27 ms, and one `header parser received no bytes`
     error. Not diagnosed further. An in-process backend has no such layer.
3. **LangChain4j hides conversation end the same way, with one more trap.**
   - `@MemoryId` reaches the chat memory, not the model. `ChatRequestOptions` carries only an invocation id.
   - `ChatMemoryAccess.evictChatMemory(id)` only drops the cached memory object. It does not delete the stored
     messages, so a store decorator never sees it: 0 conversations ended in the first smoke test.
   - The app has to `clear()` the memory, which is what a "delete conversation" feature does anyway.
   - Upstream fix, the same shape as for Spring AI: pass the memory id (and an end event) to the model in
     `ChatRequest`.

## Limits
- One run per cell, one GPU, one model, one system prompt.
- Ollama and vLLM run with the V7b and V7c settings.
- The vLLM degradation at 8 sessions/s through LangChain4j's HTTP client was not investigated (client timeouts,
  connection pool, HTTP version).

## V7f update (see `../results/v7f/README.md`)
- **Tools.** `Lc4jToolsDemo`: an AI service with two `@Tool` methods on jvmos. 24/24 status answers correct, 12/12
  refunds executed with the right arguments, 0 failures, 0 rewinds.
- **The vLLM slowdown at 8 sessions/s is LangChain4j's JDK HTTP client executor** (the limit above).
  - TTFT p50 2 055 / 735 ms with the default client vs 155 ms with
    `JdkHttpClient.builder().httpClientBuilder(HttpClient.newBuilder().executor(Executors.newVirtualThreadPerTaskExecutor()))`;
    Spring AI's client: 178 ms.
  - The slow reader also slows the server: vLLM's own queue time is +0.9–1.9 s, as requests hold their KV longer.
  - Lc4jBench option `http=default|vt|bp|vtbp`.
