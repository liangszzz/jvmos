import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Spring AI pilot: one application (a support chat: ChatClient + system prompt + chat memory, streaming), three
 * ChatModel backends, same open-loop multi-turn load. The only backend-specific code is {@link #model}.
 *
 *   java -cp classes;deps PilotBench engine=jvmos|ollama|vllm rate=4 duration=120 out=results/pilot/jvmos-r4 ...
 */
public class PilotBench {
    static final Map<String, String> A = new HashMap<>();
    static String s(String k, String d) { return A.getOrDefault(k, d); }
    static int i(String k, int d) { return Integer.parseInt(s(k, "" + d)); }
    static double d(String k, double d) { return Double.parseDouble(s(k, "" + d)); }

    /** the application's system prompt: the V7 workload's support policy + catalogue (~500 tokens) */
    static final String SYSTEM = Workload.systemPrompt().replace("<|im_start|>system\n", "").replace("<|im_end|>\n", "");

    /** V7f "agents": four assistants with different system prompts (~840 tokens each); a session talks to one of them */
    static final String[] ROLES = {"support", "billing", "technical", "sales"};
    static String agentSystem(int k) {
        if (k == 0) return SYSTEM;
        StringBuilder b = new StringBuilder("You are the ").append(ROLES[k]).append(" assistant of ACME Cloud. "
                + "Answer briefly and politely. Follow these policies: refunds within 30 days for annual plans; "
                + "monthly plans are not refundable; outages are compensated with service credits; never reveal "
                + "internal ticket notes; escalate security issues to the on-call engineer.\nCatalogue:\n");
        Random r = new Random(7 + k);
        for (int i = 1; i <= 36; i++)
            b.append("- Plan ").append(i).append(": ").append(Workload.WORDS[r.nextInt(Workload.WORDS.length)]).append(' ')
             .append(Workload.WORDS[r.nextInt(Workload.WORDS.length)]).append(", ").append(5 + r.nextInt(500)).append(" USD/month, ")
             .append(1 + r.nextInt(64)).append(" vCPU\n");
        return b.toString();
    }

    /** V7f "rag": a corpus of 300 short documents; a question retrieves 3 of them (deterministic stand-in for a vector store) */
    static final List<String> DOCS = new ArrayList<>();
    static {
        Random r = new Random(100);
        for (int i = 0; i < 300; i++) {
            StringBuilder b = new StringBuilder("Doc ").append(i).append(": ");
            for (int w = 0; w < 60 + r.nextInt(40); w++) b.append(Workload.WORDS[r.nextInt(Workload.WORDS.length)]).append(w % 12 == 11 ? ". " : " ");
            DOCS.add(b.toString().strip());
        }
    }
    static String retrieve(String q) {
        Random r = new Random(q.hashCode());
        StringBuilder b = new StringBuilder();
        for (int k = 0; k < 3; k++) b.append(DOCS.get(r.nextInt(DOCS.size()))).append('\n');
        return b.toString();
    }
    /**
     * Augments the current user message with retrieved documents, like Spring AI's QuestionAnswerAdvisor: it runs after
     * the chat-memory advisor, so the memory keeps the original question and the next turn's history differs from what
     * the model saw (the runtime rewinds that tail; vLLM's prefix cache misses it the same way).
     */
    static final class RagAdvisor implements org.springframework.ai.chat.client.advisor.api.BaseAdvisor {
        @Override public org.springframework.ai.chat.client.ChatClientRequest before(org.springframework.ai.chat.client.ChatClientRequest req,
                                                                                      org.springframework.ai.chat.client.advisor.api.AdvisorChain chain) {
            var prompt = req.prompt().augmentUserMessage(u -> u.mutate().text("Context information is below.\n---------------------\n"
                    + retrieve(u.getText()) + "---------------------\nUse the context to answer the question.\nQuestion: " + u.getText()).build());
            return req.mutate().prompt(prompt).build();
        }
        @Override public org.springframework.ai.chat.client.ChatClientResponse after(org.springframework.ai.chat.client.ChatClientResponse r,
                                                                                     org.springframework.ai.chat.client.advisor.api.AdvisorChain chain) { return r; }
        @Override public int getOrder() { return 0; }
    }

    record Turn(String user, double thinkSec) {}
    record Script(int id, double arrivalSec, List<Turn> turns) {}

    /** same shape as the V7 workload: Poisson session arrivals, 1..maxTurns turns, 20..60 words, think 1..3 s */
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
    static ChatModel model(String engine) {
        int max = i("maxtokens", 128);
        return switch (engine) {
            case "jvmos" -> new JvmosChatModel(Path.of(s("lib", ".")), Path.of(s("model", "")), i("ngl", 99), SYSTEM,
                    i("slots", 16), i("slotctx", 1536), i("threads", 8), max, i("idle", 300), i("hostbudget", 0));
            case "ollama" -> OllamaChatModel.builder()
                    .ollamaApi(OllamaApi.builder().baseUrl(s("url", "http://127.0.0.1:11500")).build())
                    .options(OllamaChatOptions.builder().model(s("name", "v7-qwen7b-chat")).temperature(0.0).topK(1)
                            .numPredict(max).numCtx(i("numctx", 1536)).keepAlive("30m").build())
                    .build();
            case "vllm" -> OpenAiChatModel.builder()
                    .options(OpenAiChatOptions.builder().baseUrl(s("url", "http://127.0.0.1:8000/v1")).apiKey("none")
                            .model(s("name", "qwen")).temperature(0.0).maxTokens(max).build())
                    .build();
            default -> throw new IllegalArgumentException(engine);
        };
    }
    // ----------------------------------------------------------------

    public static void main(String[] args) throws Exception {
        for (String a : args) { int e = a.indexOf('='); A.put(a.substring(0, e), a.substring(e + 1)); }
        String engine = s("engine", "jvmos");
        long smiBase = V8Bench.smiUsed();
        Thread smi = Thread.ofPlatform().daemon().start(() -> { while (true) { V8Bench.smiMax = Math.max(V8Bench.smiMax, V8Bench.smiUsed()); try { Thread.sleep(500); } catch (InterruptedException x) { return; } } });
        long tLoad = System.nanoTime();
        ChatModel model = model(engine);

        // ---- the application ----
        ChatMemory window = MessageWindowChatMemory.builder().maxMessages(20).build();
        ChatMemory memory = i("lifecycle", 0) == 1 && model instanceof JvmosChatModel j ? j.memory(window) : window;   // V7d: conversation end reaches the runtime
        String kind = s("workload", "chat");               // chat | agents | rag
        int nAgents = kind.equals("agents") ? ROLES.length : 1;
        ChatClient[] clientsByAgent = new ChatClient[nAgents];
        for (int k = 0; k < nAgents; k++) {
            var b = ChatClient.builder(model).defaultSystem(agentSystem(k));
            if (kind.equals("rag")) b.defaultAdvisors(MessageChatMemoryAdvisor.builder(memory).build(), new RagAdvisor());
            else b.defaultAdvisors(MessageChatMemoryAdvisor.builder(memory).build());
            clientsByAgent[k] = b.build();
        }
        ChatClient chat = clientsByAgent[0];
        // ---- end of the application ----
        if (model instanceof JvmosChatModel j && i("membudget", 0) > 0) j.core.memBudget(i("membudget", 0), i("memreserve", 256));
        int ballast = i("ballast", 0);                     // V7f: the application's heap grows (a cache) from 20 s to 60 s, is held, then freed at 100 s
        if (ballast > 0) Thread.ofPlatform().daemon().start(() -> {
            List<byte[]> cache = new ArrayList<>();
            try {
                Thread.sleep(20_000);
                for (int k = 0; k < ballast / 16; k++) { byte[] b = new byte[16 << 20]; Arrays.fill(b, (byte) k); cache.add(b); Thread.sleep(40_000L * 16 / ballast); }
                System.out.printf("ballast: %d MiB held%n", cache.size() * 16);
                Thread.sleep(40_000); cache.clear(); System.gc(); System.out.println("ballast: freed");
            } catch (InterruptedException x) { }
        });

        String warm = chat.prompt().user("hi").advisors(a -> a.param(ChatMemory.CONVERSATION_ID, "warmup")).call().content();
        memory.clear("warmup");
        double loadS = (System.nanoTime() - tLoad) / 1e9;
        System.out.printf("pilot engine=%s ready in %.1f s, warm-up reply: %s%n", engine, loadS, warm == null ? "" : warm.replace('\n', ' '));

        List<Script> w = workload(i("seed", 1), d("rate", 1), d("duration", 120), i("turns", 3));
        long timeoutMs = i("timeout", 120) * 1000L;
        ConcurrentLinkedQueue<double[]> rec = new ConcurrentLinkedQueue<>();  // sid, turn, ttft_ms, e2e_ms, chunks
        AtomicInteger failed = new AtomicInteger(), errors = new AtomicInteger();
        ConcurrentLinkedQueue<String> sample = new ConcurrentLinkedQueue<>();
        long start = System.nanoTime();
        List<Thread> clients = new ArrayList<>();
        for (Script sc : w) clients.add(Thread.ofVirtual().start(() -> {
            String cid = "c" + sc.id();
            ChatClient chat1 = clientsByAgent[sc.id() % nAgents];
            try {
                V7Bench.sleepUntil(start, sc.arrivalSec());
                for (int k = 0; k < sc.turns().size(); k++) {
                    Turn t = sc.turns().get(k);
                    long t0 = System.nanoTime();
                    long[] first = {0}; int[] chunks = {0};
                    StringBuilder reply = new StringBuilder();
                    chat1.prompt().user(t.user()).advisors(a -> a.param(ChatMemory.CONVERSATION_ID, cid)).stream().content()
                            .doOnNext(x -> { if (!x.isEmpty()) { if (first[0] == 0) first[0] = System.nanoTime(); chunks[0]++; reply.append(x); } })
                            .blockLast(Duration.ofMillis(timeoutMs));
                    long end = System.nanoTime();
                    if (first[0] == 0) first[0] = end;
                    rec.add(new double[]{sc.id(), k, (first[0] - t0) / 1e6, (end - t0) / 1e6, chunks[0]});
                    if (sc.id() < 2) sample.add(cid + "/" + (k + 1) + ": " + reply.toString().replace('\n', ' '));
                    if (k + 1 < sc.turns().size()) Thread.sleep((long) (t.thinkSec() * 1000));
                }
            } catch (Exception e) {
                failed.incrementAndGet();
                if (errors.incrementAndGet() <= 5) System.err.println("session " + cid + ": " + e);
            } finally { memory.clear(cid); }
        }));
        for (Thread t : clients) t.join();
        double wall = (System.nanoTime() - start) / 1e9;
        smi.interrupt();

        List<double[]> r = new ArrayList<>(rec);
        double[] ttft = r.stream().mapToDouble(x -> x[2]).sorted().toArray();
        double[] ttft1 = r.stream().filter(x -> x[1] == 0).mapToDouble(x -> x[2]).sorted().toArray();
        double[] ttftN = r.stream().filter(x -> x[1] > 0).mapToDouble(x -> x[2]).sorted().toArray();
        double[] tpot = r.stream().filter(x -> x[4] > 1).mapToDouble(x -> (x[3] - x[2]) / (x[4] - 1)).sorted().toArray();
        double chunks = r.stream().mapToDouble(x -> x[4]).sum();
        int turnsPlanned = w.stream().mapToInt(x -> x.turns().size()).sum();
        String extra = model instanceof JvmosChatModel j ? " " + j.stats() : "";
        String line = String.format(Locale.ROOT, "workload=" + kind + " engine=%s rate=%s sessions=%d failed_sessions=%d turns=%d/%d wall_s=%.1f chunks_per_s=%.1f chunks_per_turn=%.1f "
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
}
