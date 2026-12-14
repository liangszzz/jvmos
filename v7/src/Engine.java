import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.ref.Cleaner;
import java.util.*;
import java.util.concurrent.*;

import static java.lang.foreign.ValueLayout.JAVA_FLOAT;

/**
 * V7 inference engine on one llama.cpp context, continuous batching, four KV-cache policies:
 *
 *  static  : the standard Java-binding / llama-server design. n_seq_max slots, each a fixed KV stream of
 *            n_ctx/slots cells, reserved for a session's whole life (it must cover the worst-case length).
 *            Every session prefills the full system prompt.
 *  unified : one pool of cells (same total), allocated per token; a session holds only the tokens it has.
 *            Admission reserves prompt + max_new for running turns only.
 *  shared  : unified + the system prompt is computed once (seq 0) and shared by reference (seq_cp): L1 prefix sharing.
 *  jvmos   : shared + L3 (memory pressure triggers a GC so unreachable sessions release their KV) + host tier
 *            (idle sessions are copied out to host memory and restored on their next turn).
 *
 * The KV of a session is owned by a Java object (Session); when it becomes unreachable a Cleaner returns its
 * cells (all modes; that is what a careful binding does too). The difference is who triggers the GC.
 */
final class Engine implements Runnable {
    enum Mode { STATIC, UNIFIED, SHARED, JVMOS }

    static final Cleaner CLEANER = Cleaner.create();

    // ---- session state (no reference back to Session, so the Cleaner can run) ----
    static final class SeqState {
        final int sid;
        int seq = -1;           // llama seq id while resident
        int pos;                // next position (= tokens in this sequence incl. prefix)
        int own;                // cells owned exclusively (pos minus shared prefix)
        Turn running;
        long lastUse;
        MemorySegment swapped;  // host-tier copy while swapped out
        Arena swapArena;
        int swappedPos;
        volatile boolean explicitClose;
        boolean released;
        boolean dropped;        // host copy evicted (host budget): the next turn recomputes from the client's history
        Prefix pre;             // V7f: the shared prefix this session links (null in static / unified mode)
        long lastEnd, swappedAt; // V12: end of the last turn (return gaps), time the host copy was made
        long queuedAt;          // V12: its next turn is waiting for admission (the user is back): it returns now
        int dropTokens;         // V12: tokens to recompute since its host copy was dropped
        java.nio.file.Path ssdFile; long ssdLen;   // V14: the host copy moved to the SSD tier (file, bytes of KV state)
        boolean ssdWriting;     // V14: being written to the SSD tier (its host copy stays until the write is done)
        SeqState(int sid) { this.sid = sid; }
    }

    static final class Turn {
        final SeqState st; final int[] prompt; final int gen, maxNew;
        final long tSubmit; long tAdmit, tFirst, tEnd;
        int startPos, prefilled, generated, nextTok, outIdx = -1, feeding;
        int restarts;
        // pilot (Spring AI): stop at end-of-generation, stream tokens, rewind the session to rewindTo before feeding
        boolean stopAtEos; java.util.function.IntConsumer onToken; int rewindTo = -1;
        int[] history;          // whole conversation as the client sees it (incl. system prefix): lets the engine recompute a dropped session
        final int[] out;        // generated tokens
        int[] full;             // tokens actually fed this turn (prompt, or system + prompt without sharing)
        int[] prompt() { return full != null ? full : prompt; }
        final CompletableFuture<Turn> done = new CompletableFuture<>();
        Turn(SeqState st, int[] prompt, int gen, int maxNew) { this.st = st; this.prompt = prompt; this.gen = gen; this.maxNew = maxNew; out = new int[gen]; tSubmit = System.nanoTime(); }
        int remainingReserve() { return (prompt().length - prefilled) + (maxNew - generated); }
    }

    /**
     * V7f: a shared prefix (a system prompt) computed once into its own llama sequence; sessions link it by reference
     * (seq_cp). Prefixes are created on first use, counted by the sessions that link them, and evicted under KV
     * pressure once no session links them (the default prefix of the constructor is pinned).
     */
    static final class Prefix {
        final int[] toks; final boolean pinned; int seq = -1; long lastUse;
        final java.util.concurrent.atomic.AtomicInteger refs = new java.util.concurrent.atomic.AtomicInteger();
        Prefix(int[] toks, boolean pinned) { this.toks = toks; this.pinned = pinned; }
        int len() { return toks.length; }
    }
    final ConcurrentHashMap<String, Prefix> prefixes = new ConcurrentHashMap<>();
    Prefix defaultPrefix;
    long prefixComputed, prefixEvicted, prefixComputeNs;
    static int plen(SeqState s) { return s.pre == null ? 0 : s.pre.len(); }
    /** the prefix for these tokens, shared with every session that uses the same tokens */
    Prefix prefixFor(int[] toks) { return prefixes.computeIfAbsent(Arrays.toString(toks), k -> new Prefix(toks.clone(), false)); }

    /** What application code holds. Dropping it without close() leaves its KV to the GC. */
    final class Session implements AutoCloseable {
        final SeqState st; final Cleaner.Cleanable cl;
        Session(int sid, Prefix pre) {
            st = new SeqState(sid);
            st.pre = pre;
            if (pre != null) pre.refs.incrementAndGet();
            SeqState s = st; ConcurrentLinkedQueue<SeqState> q = Engine.this.collected;   // the action must not capture this Session
            cl = CLEANER.register(this, () -> q.add(s));
        }
        Turn chat(int[] userTokens, int gen) { return chat(userTokens, gen, Long.MAX_VALUE); }
        /** returns null if the turn did not finish within timeoutMs (the client gives up) */
        Turn chat(int[] userTokens, int gen, long timeoutMs) {
            Turn t = new Turn(st, userTokens, gen, maxNew);
            submitted.add(t);
            try { return t.done.get(timeoutMs, TimeUnit.MILLISECONDS); }
            catch (TimeoutException e) { return null; }
            catch (Exception e) { throw new RuntimeException(e); }
        }
        /** non-blocking turn: stop at EOS if asked, stream each token to onToken (engine thread), rewind to rewindTo first */
        Turn submit(int[] tokens, int maxTokens, boolean stopAtEos, int rewindTo, java.util.function.IntConsumer onToken) {
            return submit(tokens, maxTokens, stopAtEos, rewindTo, onToken, null);
        }
        Turn submit(int[] tokens, int maxTokens, boolean stopAtEos, int rewindTo, java.util.function.IntConsumer onToken, int[] history) {
            Turn t = new Turn(st, tokens, maxTokens, Math.max(maxTokens, maxNew));
            t.stopAtEos = stopAtEos; t.rewindTo = rewindTo; t.onToken = onToken; t.history = history;
            submitted.add(t);
            return t;
        }
        @Override public void close() { st.explicitClose = true; cl.clean(); }
    }

    final Mode mode; final Llama m; final Llama.Ctx c;
    final int cap, slots, slotCtx, nBatch, maxNew, margin;
    final int[] system; final int prefixLen;
    final boolean gpu;
    final ConcurrentLinkedQueue<Turn> submitted = new ConcurrentLinkedQueue<>();
    final ConcurrentLinkedQueue<SeqState> collected = new ConcurrentLinkedQueue<>();
    final ArrayList<Turn> waiting = new ArrayList<>(), running = new ArrayList<>();
    final ArrayDeque<Integer> freeSeq = new ArrayDeque<>();
    final LinkedHashSet<SeqState> resident = new LinkedHashSet<>(), swappedSet = new LinkedHashSet<>();
    volatile boolean stop;
    volatile SeqState forceSwap;
    /** V8: work that shares this engine's model and thread (training, probes); called once per engine loop */
    interface Coworker { void tick(Engine e); }
    volatile Coworker coworker;
    boolean prefillPending() { for (Turn t : running) if (t.prefilled < t.prompt().length) return true; return false; }
    boolean idle() { return running.isEmpty() && waiting.isEmpty() && submitted.isEmpty(); }   // test hook: swap this session out (engine thread does it)
    final StringBuilder timeline = new StringBuilder("t_s,resident_sessions,swapped_sessions,running,waiting,used_cells,alloc_cells,reserved_cells,gpu_used_mib\n");
    final long t0 = System.nanoTime();
    long lastSample, lastGc = -1, gcAt = -1;
    // counters
    /** host tier budget (bytes); above it the oldest host copies are dropped and recomputed on return (needs Turn.history) */
    long hostBudget = Long.MAX_VALUE, hostBytes, maxHostBytes, hostDropped, recomputed;
    /**
     * V7f unified budget: an extra, moving host-tier limit (bytes) computed by the owner, e.g. "process budget minus the
     * Java heap now committed": the off-heap KV gives way when the application's heap grows. Re-read every ~100 ms.
     */
    volatile java.util.function.LongSupplier hostLimit;
    long minHostLimit = Long.MAX_VALUE, hostTrimmed, lastTrim;
    long hostLimitNow() {
        java.util.function.LongSupplier f = hostLimit;
        long l = f == null ? hostBudget : Math.min(hostBudget, Math.max(0, f.getAsLong()));
        if (f != null) minHostLimit = Math.min(minHostLimit, l);
        return l;
    }
    /** drops host copies until the host tier fits its limit (they recompute from history on return): the oldest first
     *  (LRU), or with evictByReturn (V12) the one expected to come back last */
    void trimHost(SeqState keep, long limit) {
        drainSsd();
        if (hostBytes - ssdWritingBytes <= limit) return;
        ArrayList<SeqState> order = new ArrayList<>(swappedSet);              // insertion order = oldest first
        if (evictByReturn) {
            long now = System.nanoTime();
            order.sort(Comparator.comparingDouble((SeqState s) -> -returnS(s, now)));
        }
        for (SeqState o : order) {
            if (hostBytes - ssdWritingBytes <= limit) break;
            if (o == keep || o.swapped == null || o.ssdWriting) continue;
            if (ssdDir != null && demote(o)) continue;                       // V14: to the SSD tier instead of dropping
            hostBytes -= o.swapped.byteSize();
            o.swapArena.close(); o.swapArena = null; o.swapped = null;
            o.dropTokens = o.swappedPos - plen(o); droppedPending.add(o);
            o.dropped = true; o.pos = plen(o); swappedSet.remove(o); hostDropped++;
        }
    }

    // ---- V14: an SSD tier below the host tier ----
    /**
     * Host copies the host budget no longer holds are written to files under ssdDir (O_DIRECT: through no page cache,
     * so the memory really leaves the cgroup) instead of being dropped; a returning conversation reads its KV back
     * instead of recomputing it. Writes run on their own thread; the host copy is released when its write is done.
     * Over ssdBudget, the file expected to be needed last is deleted (that conversation recomputes).
     */
    volatile java.nio.file.Path ssdDir;
    long ssdBudget = Long.MAX_VALUE, ssdBytes, maxSsdBytes, ssdWritingBytes, ssdWrites, ssdReads, ssdEvicted, ssdFailed;
    boolean ssdDirect = true;
    volatile double ssdReadMsPerMib = 1, ssdWriteMsPerMib = 1;
    static final int SSD_BLOCK = 4096;
    final LinkedHashSet<SeqState> ssdSet = new LinkedHashSet<>();
    final ConcurrentLinkedQueue<SeqState> ssdDone = new ConcurrentLinkedQueue<>();
    final ExecutorService ssdWriter = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "v14-ssd-writer"); t.setDaemon(true); return t; });
    static long roundBlock(long n) { return (n + SSD_BLOCK - 1) / SSD_BLOCK * SSD_BLOCK; }

    /** start writing o's host copy to the SSD tier; false when the tier has no room even after evicting */
    boolean demote(SeqState o) {
        long size = roundBlock(o.swapped.byteSize());
        while (ssdBytes + ssdWritingBytes + size > ssdBudget) if (!evictSsd()) return false;
        o.ssdWriting = true; ssdWritingBytes += size;
        java.nio.file.Path f = ssdDir.resolve("kv-" + o.sid + ".bin");
        MemorySegment full = MemorySegment.ofAddress(o.swapped.address()).reinterpret(size);   // saveSeq allocates whole blocks
        long len = o.swapped.byteSize();
        ssdWriter.execute(() -> {
            long t0 = System.nanoTime();
            try {
                writeFile(f, full);
                o.ssdFile = f; o.ssdLen = len;
                double ms = (System.nanoTime() - t0) / 1e6 / (size / 1048576.0);
                ssdWriteMsPerMib = 0.9 * ssdWriteMsPerMib + 0.1 * ms;
            } catch (Exception e) {
                o.ssdFile = null; ssdFailed++;
                System.err.println("ssd write failed: " + e);
            }
            ssdDone.add(o);
        });
        return true;
    }

    void writeFile(java.nio.file.Path f, MemorySegment seg) throws java.io.IOException {
        var opts = new java.util.HashSet<java.nio.file.OpenOption>(List.of(java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING));
        if (ssdDirect) opts.add(com.sun.nio.file.ExtendedOpenOption.DIRECT);
        try (var ch = java.nio.channels.FileChannel.open(f, opts)) {
            var bb = seg.asByteBuffer();
            while (bb.hasRemaining()) ch.write(bb);
        }
    }

    /** engine thread: finish the writes that are done (release their host copies) */
    void drainSsd() {
        for (SeqState o; (o = ssdDone.poll()) != null; ) {
            long size = roundBlock(o.swapped.byteSize());
            ssdWritingBytes -= size; o.ssdWriting = false;
            if (o.ssdFile == null) continue;                       // failed: the host copy stays (trimmed later)
            hostBytes -= o.swapped.byteSize();
            o.swapArena.close(); o.swapArena = null; o.swapped = null;
            swappedSet.remove(o);
            if (o.released) { deleteSsd(o); continue; }
            ssdSet.add(o); ssdBytes += size; ssdWrites++;
            maxSsdBytes = Math.max(maxSsdBytes, ssdBytes);
        }
    }

    void deleteSsd(SeqState o) {
        if (o.ssdFile == null) return;
        try { java.nio.file.Files.deleteIfExists(o.ssdFile); } catch (java.io.IOException ignored) { }
        if (ssdSet.remove(o)) ssdBytes -= roundBlock(o.ssdLen);
        o.ssdFile = null;
    }

    /** the SSD tier is full: delete the file expected to be needed last; that conversation recomputes on return */
    boolean evictSsd() {
        if (ssdSet.isEmpty()) return false;
        SeqState v = ssdSet.iterator().next();
        if (evictByReturn) {
            long now = System.nanoTime(); double best = -1;
            for (SeqState s : ssdSet) { double r = returnS(s, now); if (r > best) { best = r; v = s; } }
        }
        deleteSsd(v);
        v.dropTokens = v.swappedPos - plen(v); droppedPending.add(v);
        v.dropped = true; v.pos = plen(v); hostDropped++; ssdEvicted++;
        return true;
    }

    /** engine thread: read a conversation's KV back from the SSD tier into a host copy; false on error (recompute) */
    boolean promote(SeqState s) {
        long size = roundBlock(s.ssdLen);
        Arena a = Arena.ofShared();
        long t0 = System.nanoTime();
        try {
            var opts = new java.util.HashSet<java.nio.file.OpenOption>(List.of(java.nio.file.StandardOpenOption.READ));
            if (ssdDirect) opts.add(com.sun.nio.file.ExtendedOpenOption.DIRECT);
            MemorySegment buf = a.allocate(size, SSD_BLOCK);
            try (var ch = java.nio.channels.FileChannel.open(s.ssdFile, opts)) {
                var bb = buf.asByteBuffer();
                while (bb.hasRemaining()) if (ch.read(bb) < 0) break;
            }
            double ms = (System.nanoTime() - t0) / 1e6 / (size / 1048576.0);
            ssdReadMsPerMib = 0.9 * ssdReadMsPerMib + 0.1 * ms;
            s.swapped = buf.asSlice(0, s.ssdLen); s.swapArena = a;
            hostBytes += s.swapped.byteSize(); swappedSet.add(s); ssdReads++;
            deleteSsd(s);
            return true;
        } catch (Exception e) {
            a.close(); ssdFailed++;
            System.err.println("ssd read failed: " + e);
            deleteSsd(s);
            s.dropped = true; s.pos = plen(s); hostDropped++;
            return false;
        }
    }

    public String ssdStat() {
        if (ssdDir == null) return "";
        return String.format(Locale.ROOT, " kv_ssd_mib=%d ssd_writes=%d ssd_reads=%d ssd_evicted=%d ssd_failed=%d ssd_read_ms_per_mib=%.2f ssd_write_ms_per_mib=%.2f",
                ssdBytes >> 20, ssdWrites, ssdReads, ssdEvicted, ssdFailed, ssdReadMsPerMib, ssdWriteMsPerMib);
    }

    // ---- V12: return-gap statistics, engine load, and the price of dropping KV (KVCOST) ----
    /** drop the host copy expected to be needed last (Belady with an estimated future), not the oldest */
    volatile boolean evictByReturn;
    final long[] gaps = new long[2048]; int nGaps; double[] gapSorted = new double[0]; long gapSortedAt;
    void addGap(long ns) { gaps[nGaps++ % gaps.length] = ns; }
    final ArrayList<SeqState> droppedPending = new ArrayList<>();
    /** seconds until this session is expected back: 0 if its next turn is already queued */
    double returnS(SeqState s, long now) { return s.queuedAt > 0 ? 0 : expectedReturnS(now - s.lastEnd); }
    /** E[G - a | G > a] in seconds from the observed return gaps G (a = idle so far); +inf if no user ever stayed away
     *  this long (likely gone); with fewer than 32 gaps observed it falls back to LRU (the idle time itself). */
    double expectedReturnS(long idleNs) {
        double a = idleNs / 1e9;
        long now = System.nanoTime();
        if (now - gapSortedAt > 1_000_000_000L) {
            int n = Math.min(nGaps, gaps.length);
            gapSorted = new double[n];
            for (int i = 0; i < n; i++) gapSorted[i] = gaps[i] / 1e9;
            Arrays.sort(gapSorted); gapSortedAt = now;
        }
        double[] g = gapSorted;
        if (g.length < 32) return a;
        int i = Arrays.binarySearch(g, a); if (i < 0) i = -i - 1;
        if (i >= g.length) return Double.POSITIVE_INFINITY;
        double s = 0; for (int k = i; k < g.length; k++) s += g[k];
        return s / (g.length - i) - a;
    }
    long busyNs, busyAt, lastBusy, lastUtilAt;
    double util, prefillMsPerTok = -1, bytesPerTok = -1;
    /** published by the engine thread for the agent's STAT (V12 KVCOST) */
    volatile long kvCheapBytes; volatile double costMsPerMib, rateMsPerSPerMib, utilPub;
    /**
     * KVCOST: how much of the host tier can be dropped now without making anyone wait. Candidates in drop order; a
     * dropped conversation costs its own tokens of prefill when its user returns, expected after expectedReturnS. That
     * recompute is spread over the time until then: the sum of tokens / seconds-to-return must stay within the engine's
     * spare prefill rate, (1 - util) x measured prefill tokens/s x 0.7. Conversations past every observed gap are free.
     */
    void kvCost() {
        long now = System.nanoTime();
        // V14: in ms of engine time per s (recompute: prefill ms/token; SSD read-back: read ms/MiB, on the engine thread)
        double spareMs = prefillMsPerTok > 0 ? (1 - util) * 1000 * 0.7 : 0, load = 0;
        // work already committed: dropped conversations (recompute) and SSD copies (read back) not yet returned
        droppedPending.removeIf(s -> !s.dropped || s.released);
        for (SeqState s : droppedPending) { double r = returnS(s, now); if (!Double.isInfinite(r)) load += s.dropTokens * prefillMsPerTok / Math.max(1.0, r); }
        for (SeqState s : ssdSet) { double r = returnS(s, now); if (!Double.isInfinite(r)) load += s.ssdLen / 1048576.0 * ssdReadMsPerMib / Math.max(1.0, r); }
        long ssdRoom = ssdDir == null ? 0 : Math.max(0, ssdBudget == Long.MAX_VALUE ? Long.MAX_VALUE : ssdBudget - ssdBytes - ssdWritingBytes);
        long cheap = 0;
        double rate = 0;
        ArrayList<SeqState> l = new ArrayList<>(swappedSet);
        double[] er = new double[l.size()];
        Integer[] ix = new Integer[l.size()];
        for (int i = 0; i < ix.length; i++) { ix[i] = i; er[i] = returnS(l.get(i), now); }
        Arrays.sort(ix, (x, y) -> Double.compare(er[y], er[x]));
        for (int i : ix) {
            SeqState s = l.get(i);
            if (s.swapped == null || s.ssdWriting) continue;
            long b = s.swapped.byteSize();
            boolean toSsd = ssdRoom >= roundBlock(b);
            double ms = toSsd ? b / 1048576.0 * ssdReadMsPerMib : (s.swappedPos - plen(s)) * prefillMsPerTok;
            double add = Double.isInfinite(er[i]) ? 0 : ms / Math.max(1.0, er[i]);
            if (load + add > spareMs) { rate = b > 0 ? Math.max(0, add) / (b / 1048576.0) : 0; break; }
            load += add; cheap += b;
            if (toSsd && ssdRoom != Long.MAX_VALUE) ssdRoom -= roundBlock(b);
        }
        kvCheapBytes = cheap;
        // V15b: the price as a rate, in the caches' unit (ms per second per MiB given back): the first conversation past
        // the cheap part, its one-off cost (read or recompute) spread over its expected time to return
        // V17: with fewer than 32 returns seen, the time to return is a guess (LRU fallback): the price is unknown (-1)
        rateMsPerSPerMib = Math.min(nGaps, gaps.length) < 32 ? -1 : rate;
        double recomputeMsPerMib = prefillMsPerTok > 0 && bytesPerTok > 0 ? prefillMsPerTok * (1 << 20) / bytesPerTok : -1;
        costMsPerMib = ssdDir != null && ssdRoom > 0 ? Math.min(ssdReadMsPerMib, recomputeMsPerMib < 0 ? Double.MAX_VALUE : recomputeMsPerMib) : recomputeMsPerMib;
        utilPub = util;
    }
    /** "kv_cheap_mib=.. kv_cost_ms_per_mib=.. engine_util=.." for the agent's STAT */
    public String kvCostStat() {
        return String.format(Locale.ROOT, "kv_cheap_mib=%d kv_cost_ms_per_mib=%.1f kv_rate_ms_per_s_per_mib=%.3f engine_util=%.2f",
                kvCheapBytes >> 20, costMsPerMib, rateMsPerSPerMib, utilPub) + ssdStat();
    }
    long gcTriggered, swapOut, swapIn, swapBytes, preempt, freedByGc, freedByClose, restoreFail, steps, tokensFed, sampleNs;
    long gpuBaseUsed;

    Engine(Mode mode, Llama m, int[] system, int slots, int slotCtx, int nBatch, int threads, int maxNew, boolean flash) {
        this.mode = mode; this.m = m; this.system = system; this.slots = slots; this.slotCtx = slotCtx;
        this.nBatch = nBatch; this.maxNew = maxNew; this.margin = 32;
        this.cap = slots * slotCtx;
        long[] g0 = Llama.gpuMemory();
        boolean unified = mode != Mode.STATIC;
        int nSeq = unified ? 256 : slots;
        c = m.new Ctx(cap, nBatch, Math.min(nBatch, 512), nSeq, threads, unified, flash);
        long[] g1 = Llama.gpuMemory();
        gpu = g1 != null && g1[1] > 0;
        gpuBaseUsed = gpu ? g1[1] - g1[0] : 0;
        if (gpu) System.out.printf("gpu: context allocated %d MiB (KV expected %d MiB)%n", (g0[0] - g1[0]) >> 20, ((long) cap * m.kvBytesPerToken()) >> 20);
        if (c.nCtx < cap) throw new IllegalStateException("n_ctx " + c.nCtx + " < " + cap);
        for (int i = (mode == Mode.SHARED || mode == Mode.JVMOS) ? 1 : 0; i < nSeq; i++) freeSeq.add(i);
        if (mode == Mode.SHARED || mode == Mode.JVMOS) {
            prefixLen = system.length;
            long t = System.nanoTime();
            for (int off = 0; off < system.length; off += nBatch) {
                c.clearBatch();
                for (int i = off; i < Math.min(system.length, off + nBatch); i++) c.add(0, system[i], i, false);
                check(c.decode());
            }
            System.out.printf("prefix: %d tokens computed once in %.1f ms (seq 0)%n", system.length, (System.nanoTime() - t) / 1e6);
            defaultPrefix = new Prefix(system, true); defaultPrefix.seq = 0;
            prefixes.put(Arrays.toString(system), defaultPrefix);
        } else prefixLen = 0;
    }

    Session open(int sid) { return new Session(sid, defaultPrefix); }
    /** V7f: a session whose conversation starts with these prefix tokens (shared with other sessions that use them) */
    Session open(int sid, int[] prefix) { return new Session(sid, defaultPrefix == null ? null : prefixFor(prefix)); }

    /** V7f: compute a prefix into a free sequence (engine thread) */
    void computePrefix(Prefix p) {
        long t = System.nanoTime();
        p.seq = freeSeq.poll();
        for (int off = 0; off < p.toks.length; off += nBatch) {
            c.clearBatch();
            for (int i = off; i < Math.min(p.toks.length, off + nBatch); i++) c.add(p.seq, p.toks[i], i, false);
            check(c.decode());
        }
        p.lastUse = System.nanoTime(); prefixComputed++; prefixComputeNs += p.lastUse - t;
    }
    /** V7f: the least recently used resident prefix that no session links, or null */
    Prefix idlePrefix() {
        Prefix best = null;
        for (Prefix p : prefixes.values()) if (!p.pinned && p.seq >= 0 && p.refs.get() == 0 && (best == null || p.lastUse < best.lastUse)) best = p;
        return best;
    }
    void evictPrefix(Prefix p) { c.seqRm(p.seq); freeSeq.add(p.seq); p.seq = -1; prefixEvicted++; }

    /**
     * V8: the weights changed, so the shared prefix KV (seq 0) is stale. Recompute it: new sessions link the fresh copy;
     * sessions that already reference the old cells keep them until they end (the cells are freed with the last user).
     */
    boolean refreshPrefix() {
        if (prefixLen == 0) return false;
        c.seqRm(0);
        for (int off = 0; off < system.length; off += nBatch) {
            c.clearBatch();
            for (int i = off; i < Math.min(system.length, off + nBatch); i++) c.add(0, system[i], i, false);
            if (c.decode() != 0) return false;
        }
        return true;
    }

    static void check(int r) { if (r != 0) throw new IllegalStateException("llama_process returned " + r); }

    // ---- accounting ----
    int usedCells() {
        int u = 0;
        if (mode == Mode.SHARED || mode == Mode.JVMOS) for (Prefix p : prefixes.values()) if (p.seq >= 0) u += p.len();
        for (SeqState s : resident) u += s.own;
        return u;
    }
    int reservedCells() { int r = 0; for (Turn t : running) r += t.remainingReserve(); return r; }

    // ---- engine loop ----
    @Override public void run() {
        Thread.currentThread().setName("v7-engine");
        while (!stop) {
            drainCollected();
            SeqState fs = forceSwap;
            if (fs != null) { if (fs.seq >= 0 && fs.running == null) swapOutSeq(fs); forceSwap = null; }
            for (Turn t; (t = submitted.poll()) != null; ) {
                if (t.st.lastEnd > 0) addGap(System.nanoTime() - t.st.lastEnd);   // V12: a user came back after this long
                t.st.queuedAt = System.nanoTime();
                waiting.add(t);
            }
            drainSsd();
            if (!waiting.isEmpty()) admit();
            if (hostLimit != null && hostBytes > 0 && System.nanoTime() - lastTrim > 100_000_000L) {
                lastTrim = System.nanoTime();
                long before = hostDropped; trimHost(null, hostLimitNow()); hostTrimmed += hostDropped - before;
            }
            sample();
            Coworker cw = coworker;
            if (cw != null) cw.tick(this);
            if (running.isEmpty()) { LockSupport_park(); continue; }
            step();
        }
    }
    static void LockSupport_park() { java.util.concurrent.locks.LockSupport.parkNanos(200_000); }

    final ArrayList<SeqState> deferred = new ArrayList<>();
    void drainCollected() {
        for (SeqState s; (s = collected.poll()) != null; ) {
            if (s.released) continue;
            if (s.running != null || s.ssdWriting) { deferred.add(s); continue; }   // mid-turn (client timed out) or being written (V14)
            s.released = true;
            if (s.pre != null) { s.pre.refs.decrementAndGet(); s.pre.lastUse = System.nanoTime(); }
            if (s.explicitClose) freedByClose++; else freedByGc++;
            if (s.seq >= 0) { c.seqRm(s.seq); freeSeq.add(s.seq); s.seq = -1; }
            resident.remove(s); swappedSet.remove(s);
            if (s.swapArena != null) { hostBytes -= s.swapped.byteSize(); s.swapArena.close(); s.swapArena = null; s.swapped = null; }
            deleteSsd(s);
            s.own = 0;
        }
        if (!deferred.isEmpty()) { collected.addAll(deferred); deferred.clear(); }
    }

    void admit() {
        long now = System.nanoTime();
        for (Iterator<Turn> it = waiting.iterator(); it.hasNext(); ) {
            Turn t = it.next();
            if (t.st.released) { it.remove(); continue; }
            if (tryAdmit(t)) { it.remove(); t.tAdmit = System.nanoTime(); running.add(t); }
            else if (mode == Mode.STATIC) continue;   // others may still fit in their own slot
            else if (relieve(t, now)) { /* pressure handled; retry on next loop */ break; }
            else continue;
        }
    }

    boolean tryAdmit(Turn t) {
        SeqState s = t.st;
        if (mode == Mode.STATIC) {
            if (s.seq < 0) {
                if (freeSeq.isEmpty()) return false;
                s.seq = freeSeq.poll(); s.pos = 0; resident.add(s);
                }
            int[] p = t.full != null ? t.full : s.pos == 0 ? concat(system, t.prompt) : t.prompt;
            if (s.pos + p.length + t.maxNew > slotCtx) throw new IllegalStateException("session exceeds slot: " + (s.pos + p.length + t.maxNew));
            return start(t, p);
        }
        if (s.ssdWriting) return false;                          // V14: its write to the SSD tier finishes first
        if (s.ssdFile != null && s.seq < 0 && s.swapped == null) promote(s);   // V14: SSD tier -> host copy (else recompute)
        if (s.dropped && s.seq < 0) {                            // host copy was dropped: recompute the conversation
            if (t.history == null) throw new IllegalStateException("session dropped from the host tier without a history to recompute");
            t.full = Arrays.copyOfRange(t.history, plen(s), t.history.length);
            t.rewindTo = -1;
        }
        if (s.pre != null && s.pre.seq < 0) {                      // V7f: its prefix is not resident: compute it first
            if (usedCells() + reservedCells() + s.pre.len() + t.prompt().length + t.maxNew > cap - margin || freeSeq.size() < (s.seq < 0 ? 2 : 1)) return false;
            computePrefix(s.pre);
        }
        if (s.pre != null) s.pre.lastUse = System.nanoTime();
        boolean fresh = s.seq < 0 && s.swapped == null;
        int[] p = t.full != null ? t.full : (fresh && mode == Mode.UNIFIED ? concat(system, t.prompt) : t.prompt);
        int need = p.length + t.maxNew + (s.swapped != null ? s.swappedPos - plen(s) : 0);  // restored own tokens
        if (usedCells() + reservedCells() + need > cap - margin) return false;
        if (s.seq < 0 && freeSeq.isEmpty()) return false;
        if (s.seq < 0) s.seq = freeSeq.poll();
        if (s.swapped != null) {                                  // host tier -> KV
            if (!c.restoreSeq(s.seq, s.swapped)) { restoreFail++; freeSeq.add(s.seq); s.seq = -1; return false; }
            swapIn++;
            hostBytes -= s.swapped.byteSize();
            s.pos = s.swappedPos;
            c.seqCp(s.pre.seq, s.seq, 0, s.pre.len());             // re-link the shared prefix (resident while linked)
            s.own = s.pos - s.pre.len();
            s.swapArena.close(); s.swapArena = null; s.swapped = null;
            swappedSet.remove(s); resident.add(s);
            return start(t, p);
        }
        if (fresh) {
            if (s.dropped) { s.dropped = false; recomputed++; }
            resident.add(s); s.own = 0;
            if (mode == Mode.UNIFIED) s.pos = 0;
            else { c.seqCp(s.pre.seq, s.seq, -1, -1); s.pos = s.pre.len(); }   // L1: share the prefix by reference
        }
        return start(t, p);
    }

    boolean start(Turn t, int[] p) {
        SeqState s = t.st;
        if (t.rewindTo >= 0 && t.rewindTo < s.pos) {           // drop the tail the client's history no longer has
            c.seqRm(s.seq, t.rewindTo, -1); s.own -= s.pos - t.rewindTo; s.pos = t.rewindTo;
        }
        t.rewindTo = -1;
        t.full = p; t.startPos = t.st.pos; t.st.running = t; t.st.lastUse = System.nanoTime(); t.st.queuedAt = 0;
        return true;
    }

    /** jvmos only: under pressure, first let the GC find unreachable sessions, then move idle ones to host memory. */
    boolean relieve(Turn t, long now) {
        if (mode != Mode.JVMOS) return false;
        if (gcAt < 0 && (lastGc < 0 || now - lastGc > 1_000_000_000L)) {
            System.gc(); gcTriggered++; lastGc = gcAt = now;
            return true;                                   // Cleaner runs asynchronously; retry next loop
        }
        if (gcAt >= 0 && now - gcAt < 20_000_000L) return true;   // give the Cleaner 20 ms
        gcAt = -1;
        int need = t.prompt().length + t.maxNew + (t.st.swapped != null ? t.st.swappedPos - plen(t.st) : 0)
                + (t.st.pre != null && t.st.pre.seq < 0 ? t.st.pre.len() : 0);
        boolean any = false;
        int seqs = (t.st.seq < 0 ? 1 : 0) + (t.st.pre != null && t.st.pre.seq < 0 ? 1 : 0);
        while (usedCells() + reservedCells() + need > cap - margin || freeSeq.size() < Math.max(1, seqs)) {
            Prefix ip = idlePrefix();                          // V7f: an unlinked prefix goes before any session
            if (ip != null) { evictPrefix(ip); any = true; continue; }
            SeqState v = victim(t.st);
            if (v == null) break;
            swapOutSeq(v); any = true;
        }
        return any;
    }

    SeqState victim(SeqState exclude) {
        SeqState best = null;
        for (SeqState s : resident) if (s.running == null && s != exclude && (best == null || s.lastUse < best.lastUse)) best = s;
        return best;
    }

    /** host tier: only the session's own tokens are copied; the shared prefix stays in KV (seq 0) */
    void swapOutSeq(SeqState v) {
        c.seqRm(v.seq, 0, plen(v));
        v.swapArena = Arena.ofShared();
        v.swapped = c.saveSeq(v.seq, v.swapArena);
        v.swappedPos = v.pos;
        v.swappedAt = System.nanoTime();
        if (v.pos > plen(v)) {                          // V12: host bytes per token, for the cost per MiB
            double b = (double) v.swapped.byteSize() / (v.pos - plen(v));
            bytesPerTok = bytesPerTok < 0 ? b : 0.95 * bytesPerTok + 0.05 * b;
        }
        swapBytes += v.swapped.byteSize();
        c.seqRm(v.seq); freeSeq.add(v.seq); v.seq = -1; v.own = 0;
        resident.remove(v); swappedSet.add(v);
        swapOut++;
        hostBytes += v.swapped.byteSize();
        trimHost(v, hostLimitNow());
        maxHostBytes = Math.max(maxHostBytes, hostBytes);
    }

    void step() {
        c.clearBatch();
        int n = 0;
        for (Turn t : running) {                      // decode phase: one token each
            t.feeding = 0; t.outIdx = -1;
            if (t.prefilled == t.prompt().length && t.generated > 0) {
                t.outIdx = c.add(t.st.seq, t.nextTok, t.st.pos, true); t.feeding = 1; n++;
            }
        }
        for (Turn t : running) {                      // prefill phase: chunks up to n_batch
            int[] p = t.prompt();
            if (t.prefilled == p.length || n >= nBatch) continue;
            int k = Math.min(p.length - t.prefilled, nBatch - n);
            for (int i = 0; i < k; i++) {
                boolean last = t.prefilled + i == p.length - 1;
                int idx = c.add(t.st.seq, p[t.prefilled + i], t.st.pos + i, last);
                if (last) t.outIdx = idx;
            }
            t.feeding = k; n += k;
        }
        long tStep = System.nanoTime();
        int r = c.decode();
        if (r == 1) { onNoSlot(); return; }
        check(r);
        steps++; tokensFed += n;
        c.sync();                                     // GPU: wait for the step here, so sampling time is only sampling
        long now = System.nanoTime();
        busyNs += now - tStep;
        if (n >= 64) {                                // V12: prefill cost per token, from steps that are mostly prefill
            double ms = (now - tStep) / 1e6 / n;
            prefillMsPerTok = prefillMsPerTok < 0 ? ms : 0.9 * prefillMsPerTok + 0.1 * ms;
        }
        for (Iterator<Turn> it = running.iterator(); it.hasNext(); ) {
            Turn t = it.next();
            if (t.feeding == 0) continue;
            SeqState s = t.st;
            s.pos += t.feeding; s.own += t.feeding;
            if (t.generated == 0) t.prefilled += t.feeding;
            if (t.outIdx < 0) continue;
            long a = System.nanoTime();
            t.nextTok = argmax(c.logits(t.outIdx), m.nVocab);    // L2: read logits in place, no heap copy
            sampleNs += System.nanoTime() - a;
            if (t.stopAtEos && m.isEog(t.nextTok)) {          // end of the answer: the EOS token is not fed
                if (t.tFirst == 0) t.tFirst = now;
                t.tEnd = now; s.running = null; s.lastUse = now; s.lastEnd = now; it.remove(); t.done.complete(t);
                continue;
            }
            t.out[t.generated] = t.nextTok;
            if (t.onToken != null) t.onToken.accept(t.nextTok);
            if (t.generated++ == 0) { if (t.tFirst == 0) t.tFirst = now; }
            if (t.generated == t.gen) {
                t.tEnd = now; s.running = null; s.lastUse = now; s.lastEnd = now; it.remove(); t.done.complete(t);
            }
        }
    }

    /** llama.cpp found no free cells (fragmentation or accounting slack): swap (jvmos) or recompute the newest turn. */
    void onNoSlot() {
        if (mode == Mode.JVMOS) { SeqState v = victim(null); if (v != null) { swapOutSeq(v); return; } }
        if (running.size() <= 1) throw new IllegalStateException("no KV slot for a single turn");
        Turn t = running.remove(running.size() - 1);
        SeqState s = t.st;
        c.seqRm(s.seq, t.startPos, -1);
        s.own -= s.pos - t.startPos; s.pos = t.startPos;
        t.prefilled = 0; t.generated = 0; t.restarts++; s.running = null;
        waiting.add(0, t); preempt++;
    }

    static int argmax(MemorySegment l, int n) {
        int b = 0; float bv = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < n; i++) { float v = l.getAtIndex(JAVA_FLOAT, i); if (v > bv) { bv = v; b = i; } }
        return b;
    }

    static int[] concat(int[] a, int[] b) { int[] r = Arrays.copyOf(a, a.length + b.length); System.arraycopy(b, 0, r, a.length, b.length); return r; }

    void sample() {
        long now = System.nanoTime();
        if (now - lastSample < 100_000_000L) return;
        if (lastUtilAt > 0) {                           // V12: share of wall time spent in decode steps, EWMA ~5 s
            double u = Math.min(1, (double) (busyNs - lastBusy) / (now - lastUtilAt));
            util = 0.98 * util + 0.02 * u;
        }
        lastBusy = busyNs; lastUtilAt = now;
        if (now - busyAt > 500_000_000L) { busyAt = now; kvCost(); }
        lastSample = now;
        long gpuUsed = 0;
        if (gpu) { long[] g = Llama.gpuMemory(); gpuUsed = (g[1] - g[0]) >> 20; maxGpuUsed = Math.max(maxGpuUsed, gpuUsed); }
        int used = usedCells();
        maxResident = Math.max(maxResident, resident.size());
        maxUsed = Math.max(maxUsed, used);
        sumUsed += used; nSamples++;
        sumResident += resident.size();
        timeline.append(String.format("%.1f,%d,%d,%d,%d,%d,%d,%d,%d%n", (now - t0) / 1e9, resident.size(), swappedSet.size(),
                running.size(), waiting.size(), used, cap, reservedCells(), gpuUsed));
    }
    long maxGpuUsed;
    long maxResident, maxUsed, sumUsed, nSamples, sumResident;
}
