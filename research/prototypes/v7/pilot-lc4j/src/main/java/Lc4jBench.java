import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.ollama.OllamaStreamingChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.memory.ChatMemoryAccess;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import dev.langchain4j.store.memory.chat.InMemoryChatMemoryStore;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * LangChain4j pilot: the same support-chat application as the Spring AI pilot (PilotBench), written the LangChain4j
 * way: an AI service interface with @MemoryId, a system message provider, a message-window chat memory per id,
 * TokenStream streaming; at the end of a session the conversation is cleared (deleted from the store) and evicted. Same open-loop workload (same seed => same
 * questions and arrival times as the Spring AI runs). The only backend-specific code is {@link #model}.
 *
 *   java -cp classes;deps Lc4jBench engine=jvmos|ollama|vllm rate=4 duration=120 lifecycle=1 hostbudget=2048 out=...
 */
public class Lc4jBench {
    static final Map<String, String> A = new HashMap<>();
    static String s(String k, String d) { return A.getOrDefault(k, d); }
    static int i(String k, int d) { return Integer.parseInt(s(k, "" + d)); }
    static double d(String k, double d) { return Double.parseDouble(s(k, "" + d)); }

    static final String SYSTEM = Workload.systemPrompt().replace("<|im_start|>system\n", "").replace("<|im_end|>\n", "");

    record Turn(String user, double thinkSec) {}
    record Script(int id, double arrivalSec, List<Turn> turns) {}

    /** identical to PilotBench.workload (same seed => same schedule) */
    static List<Script> workload(long seed, double rate, double duration, int maxTurns) {
        Random r = new Random(seed);
        List<Script> out = new ArrayList<>();
        double t = 0; int id = 0;
        while (true) {
            t += -Math.log(1 - r.nextDouble()) / rate;
            if (t >= duration) break;
            int nt = 1 + r.nextInt(maxTurns);
            List<Turn> ts = new ArrayList<>();
            for (int k = 0; k < nt; k++) {
                StringBuilder b = new StringBuilder("Customer ").append(id).append(", question ").append(k + 1).append(':');
                int words = 20 + r.nextInt(41);
                for (int w = 0; w < words; w++) b.append(' ').append(Workload.WORDS[r.nextInt(Workload.WORDS.length)]);
                ts.add(new Turn(b.append('?').toString(), 1 + r.nextDouble() * 2));
            }
            out.add(new Script(id++, t, ts));
        }
        return out;
    }

    // ---------------------------------------------------------------- the only backend-specific code
    static StreamingChatModel model(String engine) {
        int max = i("maxtokens", 128);
        return switch (engine) {
            case "jvmos" -> new JvmosLc4jChatModel(Path.of(s("lib", ".")), Path.of(s("model", "")), i("ngl", 99), SYSTEM,
                    i("slots", 16), i("slotctx", 1536), i("threads", 8), max, i("idle", 300), i("hostbudget", 0));
            case "ollama" -> OllamaStreamingChatModel.builder().baseUrl(s("url", "http://127.0.0.1:11500")).modelName(s("name", "v7-qwen7b-chat"))
                    .temperature(0.0).topK(1).numPredict(max).numCtx(i("numctx", 1536)).timeout(Duration.ofSeconds(600)).build();
            case "vllm" -> {
                var mb = OpenAiStreamingChatModel.builder().baseUrl(s("url", "http://127.0.0.1:8000/v1")).apiKey("none").modelName(s("name", "qwen"))
                        .temperature(0.0).maxTokens(max).timeout(Duration.ofSeconds(600));
                // C1 diagnosis: http=default | vt (JDK HttpClient on virtual threads) | bp (streaming backpressure) | vtbp
                String http = s("http", "default");
                if (!http.equals("default")) {
                    var jb = java.net.http.HttpClient.newBuilder().version(java.net.http.HttpClient.Version.HTTP_1_1);
                    if (http.startsWith("vt")) jb.executor(Executors.newVirtualThreadPerTaskExecutor());
                    mb.httpClientBuilder(dev.langchain4j.http.client.jdk.JdkHttpClient.builder().httpClientBuilder(jb)
                            .streamingBackpressure(http.endsWith("bp")).readTimeout(Duration.ofSeconds(600)).connectTimeout(Duration.ofSeconds(30)));
                }
                yield mb.build();
            }
            default -> throw new IllegalArgumentException(engine);
        };
    }
    // ----------------------------------------------------------------

    /** the application's AI service */
    interface Support extends ChatMemoryAccess {
        TokenStream chat(@MemoryId String conversation, @UserMessage String question);
    }

    public static void main(String[] args) throws Exception {
        for (String a : args) { int e = a.indexOf('='); A.put(a.substring(0, e), a.substring(e + 1)); }
        String engine = s("engine", "jvmos");
        long smiBase = V8Bench.smiUsed();
        Thread.ofPlatform().daemon().start(() -> { while (true) { V8Bench.smiMax = Math.max(V8Bench.smiMax, V8Bench.smiUsed()); try { Thread.sleep(500); } catch (InterruptedException x) { return; } } });
        long tLoad = System.nanoTime();
        StreamingChatModel model = model(engine);

        // ---- the application ----
        ChatMemoryStore window = new InMemoryChatMemoryStore();
        ChatMemoryStore store = i("lifecycle", 0) == 1 && model instanceof JvmosLc4jChatModel j ? j.store(window) : window;   // conversation end reaches the runtime
        Support support = AiServices.builder(Support.class).streamingChatModel(model)
                .systemMessageProvider(id -> SYSTEM)
                .chatMemoryProvider(id -> MessageWindowChatMemory.builder().id(id).maxMessages(20).chatMemoryStore(store).build())
                .build();
        // ---- end of the application ----

        long timeoutMs = i("timeout", 120) * 1000L;
        String warm = turn(support, "warmup", "hi", timeoutMs, null);
        support.getChatMemory("warmup").clear(); support.evictChatMemory("warmup");
        double loadS = (System.nanoTime() - tLoad) / 1e9;
        System.out.printf("lc4j engine=%s ready in %.1f s, warm-up reply: %s%n", engine, loadS, warm.replace('\n', ' '));

        List<Script> w = workload(i("seed", 1), d("rate", 1), d("duration", 120), i("turns", 3));
        ConcurrentLinkedQueue<double[]> rec = new ConcurrentLinkedQueue<>();  // sid, turn, ttft_ms, e2e_ms, chunks
        AtomicInteger failed = new AtomicInteger(), errors = new AtomicInteger();
        ConcurrentLinkedQueue<String> sample = new ConcurrentLinkedQueue<>();
        long start = System.nanoTime();
        List<Thread> clients = new ArrayList<>();
        for (Script sc : w) clients.add(Thread.ofVirtual().start(() -> {
            String cid = "c" + sc.id();
            try {
                V7Bench.sleepUntil(start, sc.arrivalSec());
                for (int k = 0; k < sc.turns().size(); k++) {
                    Turn t = sc.turns().get(k);
                    long t0 = System.nanoTime();
                    long[] m = new long[2];               // first chunk time, chunks
                    String reply = turn(support, cid, t.user(), timeoutMs, m);
                    long end = System.nanoTime();
                    if (m[0] == 0) m[0] = end;
                    rec.add(new double[]{sc.id(), k, (m[0] - t0) / 1e6, (end - t0) / 1e6, m[1]});
                    if (sc.id() < 2) sample.add(cid + "/" + (k + 1) + ": " + reply.replace('\n', ' '));
                    if (k + 1 < sc.turns().size()) Thread.sleep((long) (t.thinkSec() * 1000));
                }
            } catch (Exception e) {
                failed.incrementAndGet();
                if (errors.incrementAndGet() <= 5) System.err.println("session " + cid + ": " + e);
            } finally { support.getChatMemory(cid).clear(); support.evictChatMemory(cid); }   // end the conversation: clear deletes it from the store, evict drops the cached memory
        }));
        for (Thread t : clients) t.join();
        double wall = (System.nanoTime() - start) / 1e9;

        List<double[]> r = new ArrayList<>(rec);
        double[] ttft = r.stream().mapToDouble(x -> x[2]).sorted().toArray();
        double[] ttft1 = r.stream().filter(x -> x[1] == 0).mapToDouble(x -> x[2]).sorted().toArray();
        double[] ttftN = r.stream().filter(x -> x[1] > 0).mapToDouble(x -> x[2]).sorted().toArray();
        double[] tpot = r.stream().filter(x -> x[4] > 1).mapToDouble(x -> (x[3] - x[2]) / (x[4] - 1)).sorted().toArray();
        double chunks = r.stream().mapToDouble(x -> x[4]).sum();
        int turnsPlanned = w.stream().mapToInt(x -> x.turns().size()).sum();
        String extra = model instanceof JvmosLc4jChatModel j ? " " + j.stats() : "";
        String line = String.format(Locale.ROOT, "engine=%s rate=%s sessions=%d failed_sessions=%d turns=%d/%d wall_s=%.1f chunks_per_s=%.1f chunks_per_turn=%.1f "
                        + "ttft_ms_p50=%.0f p95=%.0f p99=%.0f ttft_first_turn_p50=%.0f p95=%.0f ttft_later_turns_p50=%.0f p95=%.0f tpot_ms_p50=%.1f p95=%.1f "
                        + "ready_s=%.1f gpu_device_peak_mib=%d gpu_device_abs_peak_mib=%d jvm_rss_peak_mib=%d%s",
                engine, s("rate", "1"), w.size(), failed.get(), r.size(), turnsPlanned, wall, chunks / wall, chunks / Math.max(1, r.size()),
                V7Bench.pct(ttft, 50), V7Bench.pct(ttft, 95), V7Bench.pct(ttft, 99), V7Bench.pct(ttft1, 50), V7Bench.pct(ttft1, 95),
                V7Bench.pct(ttftN, 50), V7Bench.pct(ttftN, 95), V7Bench.pct(tpot, 50), V7Bench.pct(tpot, 95),
                loadS, smiBase >= 0 ? V8Bench.smiMax - smiBase : -1, V8Bench.smiMax, V8Bench.peakRssMib(), extra);
        System.out.println("RESULT " + line);
        String out = s("out", "");
        if (!out.isEmpty()) {
            Path p = Path.of(out + ".txt");
            if (p.getParent() != null) Files.createDirectories(p.getParent());
            Files.writeString(p, "RESULT " + line + "\n" + String.join("\n", sample) + "\n");
        }
        if (model instanceof AutoCloseable c) c.close();
        System.exit(0);
    }

    /** one streamed turn; m (optional) receives first-chunk time and chunk count */
    static String turn(Support s, String cid, String q, long timeoutMs, long[] m) throws Exception {
        CompletableFuture<String> f = new CompletableFuture<>();
        StringBuilder b = new StringBuilder();
        s.chat(cid, q)
                .onPartialResponse(x -> { if (!x.isEmpty()) { if (m != null) { if (m[0] == 0) m[0] = System.nanoTime(); m[1]++; } b.append(x); } })
                .onCompleteResponse(x -> f.complete(b.toString()))
                .onError(f::completeExceptionally)
                .start();
        return f.get(timeoutMs, TimeUnit.MILLISECONDS);
    }
}
