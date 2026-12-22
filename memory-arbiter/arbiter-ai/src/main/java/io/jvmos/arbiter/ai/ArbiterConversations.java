package io.arbiter.arbiter.ai;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Framework-neutral core of the Java AI framework adapters (Spring AI: pilot/ArbiterChatModel, LangChain4j:
 * pilot-lc4j/ArbiterLc4jChatModel). The V7 engine in arbiter mode (shared prefix, host tier, GC on KV pressure).
 *
 * Framework model APIs are stateless: every call carries system + history + new message. This class renders ChatML
 * (the model's own template), finds the conversation whose tokens are already in KV and feeds only what is new:
 *   - the system message is a shared prefix: computed once per distinct system prompt, linked by every conversation
 *     that uses it, evicted when none does (V7f; several agents / prompts share one engine);
 *   - tool definitions, tool calls and tool results are rendered as the Qwen2.5 template does; tool calls in the
 *     output (<tool_call>{json}</tool_call>) are returned by {@link #toolCalls(String)};
 *   - a conversation is identified by its system prompt and (up to KEY tokens of) its first user message; the longest common prefix with
 *     what its KV holds is kept, a diverging tail is rewound, the rest is fed;
 *   - idle conversations move to host memory under KV pressure, bounded by hostBudgetMiB (above it the oldest host
 *     copies are dropped and recomputed from the request's history);
 *   - {@link #end(List)} frees a conversation when the application ends it (the adapters call it from the
 *     framework's chat-memory clear/delete); conversations idle for idleSec are closed anyway.
 * Greedy decoding, stops at end-of-generation or maxTokens. The system prompt given at construction is pinned.
 */
public final class ArbiterConversations implements AutoCloseable {
    /** a framework message reduced to role ("system" | "user" | "assistant" | "tool"), text and, for an assistant message, its tool calls */
    public record Msg(String role, String text, List<ToolCall> calls) {
        public Msg(String role, String text) { this(role, text, List.of()); }
    }
    /** a tool call: name and arguments as a JSON object text */
    public record ToolCall(String name, String argsJson) {}
    /** a tool definition: name, description, JSON schema of the parameters */
    public record Tool(String name, String description, String parametersJson) {}

    /** Qwen2.5's default system prompt, which its template inserts when a conversation has none (as vLLM and Ollama do) */
    static final String DEFAULT_SYSTEM = "You are Qwen, created by Alibaba Cloud. You are a helpful assistant.";

    static final int KEY = 24;

    final Llama m; final Engine e; final Thread et; final int maxTokens; final long idleNs; final int imEnd;
    /**
     * index of live conversations. A conversation is found by (system text, first user message), by its first user
     * message alone (the end signal may not see the system message: Spring AI's chat memory does not store it), or by
     * the first reply the runtime generated for it (an advisor such as RAG may rewrite the user message the model saw,
     * while the chat memory keeps the original: the reply is the one part of the history the runtime itself produced).
     */
    final Map<Long, Conv> convs = new HashMap<>(), byUser = new HashMap<>(), byReply = new HashMap<>();
    final Map<Long, Integer> userCount = new HashMap<>();
    final AtomicLong replyHits = new AtomicLong(), endAmbiguous = new AtomicLong(), freedAfterTurn = new AtomicLong();
    final ScheduledExecutorService janitor = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "arbiter-janitor"); t.setDaemon(true); return t; });
    final AtomicLong sid = new AtomicLong(1_000_000);
    final AtomicLong turns = new AtomicLong(), newConvs = new AtomicLong(), reusedTokens = new AtomicLong(), fedTokens = new AtomicLong(),
            rewinds = new AtomicLong(), idleClosed = new AtomicLong(), endedByApp = new AtomicLong(), endMiss = new AtomicLong();

    static final class Conv {
        Engine.Session s; final int plen; final int[] prefix; int[] hist; volatile long lastUse; volatile boolean closed;
        /** V7f: the application rewrites this conversation's history between turns (e.g. RAG augments the user message
         *  the model sees, the chat memory keeps the original): its KV cannot be reused, so it is freed after each turn */
        boolean rewrites;
        final Set<Long> keys = new HashSet<>(), users = new HashSet<>(); long reply;   // guarded by the index lock
        final Semaphore lock = new Semaphore(1);     // one turn at a time; released by the engine thread at turn end
        Conv(Engine.Session s, int[] prefix) { this.s = s; this.plen = prefix.length; this.prefix = prefix; this.hist = prefix; lastUse = System.nanoTime(); }
    }

    public ArbiterConversations(Path lib, Path model, int ngl, String systemPrompt, int slots, int slotCtx, int threads,
                              int maxTokens, int idleSec, long hostBudgetMiB) {
        Llama.load(lib, false);
        m = new Llama(model, ngl);
        int[] prefix = m.tokenize(systemBlock(systemPrompt, List.of()));
        this.maxTokens = maxTokens; this.idleNs = idleSec * 1_000_000_000L;
        imEnd = m.tokenize("<|im_end|>")[0];
        e = new Engine(Engine.Mode.ARBITER, m, prefix, slots, slotCtx, 512, threads, maxTokens, true);
        if (hostBudgetMiB > 0) e.hostBudget = hostBudgetMiB << 20;
        et = new Thread(e); et.setDaemon(true); et.start();
        janitor.scheduleAtFixedRate(this::closeIdle, 5, 5, TimeUnit.SECONDS);
    }

    public int maxTokens() { return maxTokens; }

    /**
     * V7f unified memory budget: the Java heap (committed) and the off-heap KV host tier share one number. The host
     * tier gets what the heap leaves (minus a reserve); when the application's heap grows, the oldest host copies are
     * dropped and those conversations recompute on their next turn. 0 turns it off. Callable at any time (e.g. by a
     * node agent relaying the broker's budget).
     */
    volatile long memBudget, memPeak, heapPeak;
    public void memBudget(long mib, long reserveMib) {
        memBudget = mib << 20;
        if (mib <= 0) { e.hostLimit = null; return; }
        var mx = java.lang.management.ManagementFactory.getMemoryMXBean();
        long reserve = reserveMib << 20;
        e.hostLimit = () -> {
            long heap = mx.getHeapMemoryUsage().getCommitted();
            heapPeak = Math.max(heapPeak, heap);
            memPeak = Math.max(memPeak, heap + e.hostBytes);
            return memBudget - heap - reserve;
        };
    }

    /** V12: drop host copies by expected return time (true) instead of least recently used (false, the default) */
    public void evictByReturn(boolean on) { e.evictByReturn = on; }

    /**
     * V14: host copies the budget no longer holds go to files under dir (a node-local NVMe) instead of being dropped;
     * a returning conversation reads its KV back instead of recomputing it. budgetMib bounds the tier (0 = no bound;
     * over it, the copy expected back last is deleted and recomputes). direct = O_DIRECT, which keeps the files out of
     * the page cache and so out of this process's cgroup: without it the memory the node takes back comes back as
     * page cache (V14: batches 31 -> 13 / 36). Existing kv-*.bin files in dir are deleted.
     */
    public void ssdTier(java.nio.file.Path dir, long budgetMib, boolean direct) throws java.io.IOException {
        java.nio.file.Files.createDirectories(dir);
        try (var old = java.nio.file.Files.newDirectoryStream(dir, "kv-*.bin")) {
            for (var f : old) java.nio.file.Files.deleteIfExists(f);
        }
        e.ssdBudget = budgetMib > 0 ? budgetMib << 20 : Long.MAX_VALUE;
        e.ssdDirect = direct;
        e.ssdDir = dir;                                                  // volatile: publishes the two fields above
    }

    /**
     * V11/V12: the fields a node agent needs to manage this runtime's memory (the agent's STAT): host tier, budget,
     * heap, and the price of the host tier (KVCOST: kv_cheap_mib, kv_cost_ms_per_mib, engine_util).
     */
    public String budgetStat() {
        return String.format(java.util.Locale.ROOT, "kv_host_mib=%d mem_budget_mib=%d heap_committed_mib=%d kv_recomputed=%d kv_dropped=%d %s",
                e.hostBytes >> 20, memBudget >> 20, java.lang.management.ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getCommitted() >> 20,
                e.recomputed, e.hostDropped, e.kvCostStat());
    }

    /** the system block of the Qwen2.5 template, with the tool definitions when there are any */
    static String systemBlock(String system, List<Tool> tools) {
        StringBuilder b = new StringBuilder("<|im_start|>system\n").append(system == null ? DEFAULT_SYSTEM : system);
        if (!tools.isEmpty()) {
            b.append("\n\n# Tools\n\nYou may call one or more functions to assist with the user query.\n\n"
                    + "You are provided with function signatures within <tools></tools> XML tags:\n<tools>");
            for (Tool t : tools)
                b.append("\n{\"type\": \"function\", \"function\": {\"name\": \"").append(t.name()).append("\", \"description\": \"")
                 .append(t.description().replace("\"", "\\\"")).append("\", \"parameters\": ").append(t.parametersJson()).append("}}");
            b.append("\n</tools>\n\nFor each function call, return a json object with function name and arguments within "
                    + "<tool_call></tool_call> XML tags:\n<tool_call>\n{\"name\": <function-name>, \"arguments\": <args-json-object>}\n</tool_call>");
        }
        return b.append("<|im_end|>\n").toString();
    }

    /** Qwen2.5 chat template (ChatML + tools), the same text vLLM and Ollama render from the model's template */
    static String render(List<Msg> msgs, List<Tool> tools) {
        StringBuilder b = new StringBuilder(systemBlock(!msgs.isEmpty() && msgs.get(0).role().equals("system") ? msgs.get(0).text() : null, tools));
        for (int i = 0; i < msgs.size(); i++) {
            Msg x = msgs.get(i);
            switch (x.role()) {
                case "system" -> { if (i > 0) b.append("<|im_start|>system\n").append(x.text()).append("<|im_end|>\n"); }
                case "tool" -> {                                     // consecutive tool results share one user turn
                    if (i == 0 || !msgs.get(i - 1).role().equals("tool")) b.append("<|im_start|>user");
                    b.append("\n<tool_response>\n").append(x.text()).append("\n</tool_response>");
                    if (i + 1 == msgs.size() || !msgs.get(i + 1).role().equals("tool")) b.append("<|im_end|>\n");
                }
                case "assistant" -> {
                    b.append("<|im_start|>assistant");
                    if (x.text() != null && !x.text().isEmpty()) b.append('\n').append(x.text());
                    for (ToolCall c : x.calls())
                        b.append("\n<tool_call>\n{\"name\": \"").append(c.name()).append("\", \"arguments\": ").append(c.argsJson()).append("}\n</tool_call>");
                    b.append("<|im_end|>\n");
                }
                default -> b.append("<|im_start|>").append(x.role()).append('\n').append(x.text()).append("<|im_end|>\n");
            }
        }
        return b.append("<|im_start|>assistant\n").toString();
    }

    static final java.util.regex.Pattern TOOL_CALL = java.util.regex.Pattern.compile(
            "<tool_call>\\s*\\{\\s*\"name\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"arguments\"\\s*:\\s*(\\{.*?\\})\\s*\\}\\s*</tool_call>", java.util.regex.Pattern.DOTALL);
    /** tool calls in a reply (Qwen2.5 / Hermes format), in order */
    public static List<ToolCall> toolCalls(String reply) {
        List<ToolCall> r = new ArrayList<>();
        for (var mt = TOOL_CALL.matcher(reply); mt.find(); ) r.add(new ToolCall(mt.group(1), mt.group(2)));
        return r;
    }
    /** the reply without its tool-call blocks */
    public static String textOf(String reply) { return TOOL_CALL.matcher(reply).replaceAll("").strip(); }

    /**
     * One turn: streams each generated piece to onPiece (engine thread: must not block), completes with the whole
     * reply. Blocks only while another turn of the same conversation is running.
     */
    public CompletableFuture<String> chat(List<Msg> msgs, int max, Consumer<String> onPiece) { return chat(msgs, List.of(), max, onPiece); }

    /** V7f: with tool definitions (rendered into the system block, so they are part of the shared prefix) */
    public CompletableFuture<String> chat(List<Msg> msgs, List<Tool> tools, int max, Consumer<String> onPiece) {
        int[] prefix = m.tokenize(systemBlock(!msgs.isEmpty() && msgs.get(0).role().equals("system") ? msgs.get(0).text() : null, tools));
        int[] toks = m.tokenize(render(msgs, tools));
        for (int i = 0; i < prefix.length; i++)
            if (i >= toks.length || toks[i] != prefix[i])
                return CompletableFuture.failedFuture(new IllegalStateException("system block does not tokenize as a prefix of the prompt"));
        String sys0 = !msgs.isEmpty() && msgs.get(0).role().equals("system") ? msgs.get(0).text() : null;
        long key = key(Objects.hashCode(sys0), toks, prefix.length), ukey = key(0, toks, prefix.length);
        long rkey = 0;
        for (Msg x : msgs) if (x.role().equals("assistant")) { rkey = replyKey(x.text()); break; }
        Conv cv;
        while (true) {
            synchronized (convs) {
                cv = convs.get(key);
                if (cv == null && rkey != 0 && (cv = byReply.get(rkey)) != null) { replyHits.incrementAndGet(); index(cv, key, ukey); }
                if (cv == null) { newConvs.incrementAndGet(); cv = new Conv(e.open((int) sid.incrementAndGet(), prefix), prefix); index(cv, key, ukey); }
            }
            cv.lock.acquireUninterruptibly();
            if (!cv.closed) break;
            cv.lock.release();                                      // closed meanwhile: open a new one
        }
        final Conv c = cv;
        if (c.s == null) { c.s = e.open((int) sid.incrementAndGet(), c.prefix); c.hist = c.prefix; }   // freed after its last turn
        int lcp = 0;
        while (lcp < c.hist.length && lcp < toks.length && c.hist[lcp] == toks[lcp]) lcp++;
        if (lcp == toks.length) lcp--;                              // feed at least one token to get logits
        if (lcp < c.plen) lcp = c.plen;
        int rewind = lcp < c.hist.length ? lcp : -1;
        if (rewind >= 0) rewinds.incrementAndGet();
        if (rewind >= 0 && lcp <= c.plen + 8 && c.hist.length - lcp > 64) c.rewrites = true;   // nothing past the system prefix matched
        int[] feed = Arrays.copyOfRange(toks, lcp, toks.length);
        turns.incrementAndGet(); reusedTokens.addAndGet(lcp - c.plen); fedTokens.addAndGet(feed.length);
        StringBuilder reply = new StringBuilder();
        Engine.Turn t = c.s.submit(feed, max, true, rewind, tok -> { String p = m.piece(tok); reply.append(p); onPiece.accept(p); }, toks);
        CompletableFuture<String> done = new CompletableFuture<>();
        t.done.whenComplete((tt, ex) -> {
            try {
                if (ex != null) { done.completeExceptionally(ex); return; }
                int inKv = tt.st.pos;                                // prompt tokens + the generated tokens that were fed
                int[] h = Arrays.copyOf(toks, inKv);
                System.arraycopy(tt.out, 0, h, toks.length, inKv - toks.length);
                c.hist = h; c.lastUse = System.nanoTime();
                if (c.rewrites && !c.closed) { c.s.close(); c.s = null; c.hist = c.prefix; freedAfterTurn.incrementAndGet(); }
                long rk = replyKey(reply.toString());
                if (rk != 0) synchronized (convs) { if (c.reply == 0 && !c.closed) { c.reply = rk; byReply.put(rk, c); } }
            } finally { c.lock.release(); }
            done.complete(reply.toString());
        });
        return done;
    }

    /**
     * identity of a conversation: its system prompt text and up to KEY tokens of its first user message (stops at that
     * message's end). Tool definitions are not part of it, so that the end signal (which sees only messages) finds it.
     */
    long key(int sysHash, int[] toks, int from) {
        long h = 1125899906842597L * 31 + sysHash;
        for (int i = from; i < Math.min(toks.length, from + KEY); i++) { if (toks[i] == imEnd) break; h = 31 * h + toks[i]; }
        return h;
    }

    /** a reply's identity: its text without tool calls (as the frameworks store it), 0 if empty */
    static long replyKey(String text) {
        String t = text == null ? "" : textOf(text);
        return t.isEmpty() ? 0 : 1469598103934665603L * 31 + t.hashCode() * 1_000_003L + t.length();
    }

    /** caller holds the index lock */
    void index(Conv c, long key, long ukey) {
        if (c.keys.add(key)) convs.put(key, c);
        if (c.users.add(ukey)) { byUser.put(ukey, c); userCount.merge(ukey, 1, Integer::sum); }
    }

    /** caller holds the index lock */
    void unindex(Conv c) {
        for (long k : c.keys) convs.remove(k, c);
        for (long u : c.users) { byUser.remove(u, c); userCount.computeIfPresent(u, (k, n) -> n > 1 ? n - 1 : null); }
        if (c.reply != 0) byReply.remove(c.reply, c);
        c.closed = true;
    }

    /** the application ended this conversation (its chat memory was cleared): free its KV now */
    public void end(List<Msg> history) {
        Msg first = null; long rkey = 0;
        for (Msg x : history) if (x.role().equals("user")) { first = x; break; }
        for (Msg x : history) if (x.role().equals("assistant")) { rkey = replyKey(x.text()); break; }
        if (first == null) return;
        String sys0 = !history.isEmpty() && history.get(0).role().equals("system") ? history.get(0).text() : null;
        int[] u = m.tokenize("<|im_start|>user\n" + first.text() + "<|im_end|>\n");
        Conv c;
        synchronized (convs) {
            c = rkey != 0 ? byReply.get(rkey) : null;
            if (c == null && sys0 != null) c = convs.get(key(Objects.hashCode(sys0), u, 0));
            if (c == null) {                                        // system message not in the history: unique by user message?
                long uk = key(0, u, 0);
                if (userCount.getOrDefault(uk, 0) == 1) c = byUser.get(uk);
                else if (userCount.getOrDefault(uk, 0) > 1) endAmbiguous.incrementAndGet();
            }
            if (c == null) { endMiss.incrementAndGet(); return; }
            unindex(c);
        }
        c.lock.acquireUninterruptibly();                            // let a running turn finish
        try { if (c.s != null) c.s.close(); endedByApp.incrementAndGet(); } finally { c.lock.release(); }
    }

    void closeIdle() {
        long now = System.nanoTime();
        List<Conv> all;
        synchronized (convs) { all = new ArrayList<>(new LinkedHashSet<>(convs.values())); }
        for (Conv c : all)
            if (now - c.lastUse > idleNs && c.lock.tryAcquire()) {
                try {
                    synchronized (convs) { if (c.closed) continue; unindex(c); }
                    if (c.s != null) c.s.close(); idleClosed.incrementAndGet();
                } finally { c.lock.release(); }
            }
    }

    public String stats() {
        return String.format(Locale.ROOT, "turns=%d conversations=%d reused_tokens_per_turn=%.0f fed_tokens_per_turn=%.1f rewinds=%d idle_closed=%d "
                        + "ended_by_app=%d end_miss=%d end_ambiguous=%d found_by_reply=%d freed_after_turn=%d engine_swap_out=%d swap_in=%d host_dropped=%d recomputed=%d host_peak_mib=%d gc_triggered=%d max_resident=%d "
                        + "prefixes=%d prefix_computed=%d prefix_evicted=%d prefix_compute_ms=%.0f mem_budget_mib=%d heap_committed_peak_mib=%d heap_plus_host_peak_mib=%d host_limit_min_mib=%d host_trimmed=%d",
                turns.get(), newConvs.get(), (double) reusedTokens.get() / Math.max(1, turns.get()), (double) fedTokens.get() / Math.max(1, turns.get()),
                rewinds.get(), idleClosed.get(), endedByApp.get(), endMiss.get(), endAmbiguous.get(), replyHits.get(), freedAfterTurn.get(), e.swapOut, e.swapIn, e.hostDropped, e.recomputed, e.maxHostBytes >> 20,
                e.gcTriggered, e.maxResident, e.prefixes.size(), e.prefixComputed, e.prefixEvicted, e.prefixComputeNs / 1e6,
                memBudget >> 20, heapPeak >> 20, memPeak >> 20, e.minHostLimit == Long.MAX_VALUE ? -1 : e.minHostLimit >> 20, e.hostTrimmed);
    }

    @Override public void close() { e.stop = true; janitor.shutdownNow(); }
}
