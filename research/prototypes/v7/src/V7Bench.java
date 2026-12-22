import java.lang.foreign.MemorySegment;
import java.lang.management.*;
import java.lang.ref.Reference;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import static java.lang.foreign.ValueLayout.JAVA_FLOAT;

/**
 * V7: LLM inference with the KV cache managed by the runtime (L1-L3) vs the standard Java-binding design.
 *
 *   java --enable-native-access=ALL-UNNAMED -cp classes V7Bench test=load|capacity|l2 key=value...
 *
 * keys: lib (dir with llama + v7shim libs), model (gguf), ngl (GPU layers, 0 = CPU), mode (static|unified|shared|jvmos),
 *       slots, slotctx (0 = workload worst case), threads, batch, rate (sessions/s), duration (s), turns, genmin, maxnew,
 *       thinkmin, thinkmax, abandon, seed, out (result prefix), flash (0/1)
 */
public class V7Bench {
    static java.util.function.Consumer<Engine> onEngine = e -> {};   // V8 attaches its coworker here
    static Map<String, String> A = new HashMap<>();
    static String s(String k, String d) { return A.getOrDefault(k, d); }
    static int i(String k, int d) { return Integer.parseInt(s(k, "" + d)); }
    static double d(String k, double d) { return Double.parseDouble(s(k, "" + d)); }

    public static void main(String[] args) throws Exception {
        for (String a : args) { int e = a.indexOf('='); A.put(a.substring(0, e), a.substring(e + 1)); }
        Llama.load(Path.of(s("lib", ".")), false);
        Llama m = new Llama(Path.of(s("model", "")), i("ngl", 0));
        String test = s("test", "load");
        Workload w = new Workload(m, i("seed", 1), d("rate", 1), d("duration", 60), i("turns", 3), i("genmin", 16),
                i("maxnew", 128), d("thinkmin", 1), d("thinkmax", 3), d("abandon", 0.25));
        int slotCtx = i("slotctx", 0);
        if (slotCtx == 0) slotCtx = (w.worstCaseTokens() + 255) / 256 * 256;
        Engine.Mode mode = Engine.Mode.valueOf(s("mode", "static").toUpperCase());
        System.out.printf("V7 test=%s mode=%s ngl=%d model=%s (%d MiB) kv_bytes/token=%d slots=%d slot_ctx=%d cap_cells=%d kv_alloc=%d MiB%n",
                test, mode, i("ngl", 0), Path.of(s("model", "")).getFileName(), m.modelBytes() >> 20, m.kvBytesPerToken(),
                i("slots", 8), slotCtx, i("slots", 8) * slotCtx, ((long) i("slots", 8) * slotCtx * m.kvBytesPerToken()) >> 20);
        System.out.println("workload: " + w.describe());
        switch (test) {
            case "load" -> load(m, w, mode, slotCtx);
            case "capacity" -> capacity(m, w, mode, slotCtx);
            case "l2" -> l2(m);
            case "swapcheck" -> swapcheck(m, w, slotCtx);
            default -> throw new IllegalArgumentException(test);
        }
        System.exit(0);
    }

    static Engine engine(Llama m, Workload w, Engine.Mode mode, int slotCtx) {
        return new Engine(mode, m, w.system, i("slots", 8), slotCtx, i("batch", 512), i("threads", 8), w.maxNew, i("flash", 1) != 0);
    }

    // ------------------------------------------------------------------ load
    static void load(Llama m, Workload w, Engine.Mode mode, int slotCtx) throws Exception {
        Engine e = engine(m, w, mode, slotCtx);
        onEngine.accept(e);
        Thread et = new Thread(e); et.setDaemon(true); et.start();
        ConcurrentLinkedQueue<long[]> rec = new ConcurrentLinkedQueue<>();
        java.util.concurrent.atomic.AtomicInteger failed = new java.util.concurrent.atomic.AtomicInteger();
        long timeoutMs = i("timeout", 60) * 1000L;   // sid, turn, submit, admit, first, end, prompt, gen, restarts
        long gc0 = gcCount(), gct0 = gcTime();
        long start = System.nanoTime();
        List<Thread> clients = new ArrayList<>();
        for (Workload.SessionScript ss : w.sessions) {
            clients.add(Thread.ofVirtual().start(() -> {
                try {
                    sleepUntil(start, ss.arrivalSec());
                    Engine.Session sess = e.open(ss.id());
                    for (int k = 0; k < ss.turns().size(); k++) {
                        Workload.TurnScript ts = ss.turns().get(k);
                        Engine.Turn t = sess.chat(ts.user(), ts.gen(), timeoutMs);
                        if (t == null) { failed.incrementAndGet(); sess.close(); return; }   // client gives up
                        rec.add(new long[]{ss.id(), k, t.tSubmit - start, t.tAdmit - start, t.tFirst - start, t.tEnd - start, t.prompt().length, t.gen, t.restarts});
                        if (k + 1 < ss.turns().size()) Thread.sleep((long) (ts.thinkSec() * 1000));
                    }
                    if (!ss.abandon()) sess.close();      // abandoned: the reference just goes away
                } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            }));
        }
        for (Thread t : clients) t.join();
        double wall = (System.nanoTime() - start) / 1e9;
        Thread.sleep(300);                                  // let the engine drain closes and take a sample
        e.stop = true; et.join(5000);
        // what is still held: sessions nobody closed, whose objects the GC has not found yet
        long leakSessions = e.resident.size() + e.swappedSet.size(), leakCells = 0;
        for (Engine.SeqState s : e.resident) if (!e.collected.contains(s)) leakCells += s.own;
        leakSessions -= e.collected.size();
        long gcRun = gcCount() - gc0, gcMs = gcTime() - gct0;
        // after the run: does anything free the abandoned KV without help? (idle 3 s, count what the Cleaner would release)
        Thread.sleep(3000);
        long leakAfterIdle = e.resident.size() + e.swappedSet.size() - e.collected.size();
        report(m, w, e, rec, wall, leakSessions, leakCells, leakAfterIdle, gcRun, gcMs, failed.get());
    }

    static void report(Llama m, Workload w, Engine e, Collection<long[]> rec, double wall, long leakSessions, long leakCells,
                       long leakAfterIdle, long gcRun, long gcMs, int failed) throws Exception {
        List<long[]> r = new ArrayList<>(rec);
        double[] ttft = r.stream().mapToDouble(x -> (x[4] - x[2]) / 1e6).sorted().toArray();
        double[] ttft1 = r.stream().filter(x -> x[1] == 0).mapToDouble(x -> (x[4] - x[2]) / 1e6).sorted().toArray();
        double[] ttftN = r.stream().filter(x -> x[1] > 0).mapToDouble(x -> (x[4] - x[2]) / 1e6).sorted().toArray();
        double[] queue = r.stream().mapToDouble(x -> (x[3] - x[2]) / 1e6).sorted().toArray();
        double[] tpot = r.stream().filter(x -> x[7] > 1).mapToDouble(x -> (x[5] - x[4]) / 1e6 / (x[7] - 1)).sorted().toArray();
        long gen = r.stream().mapToLong(x -> x[7]).sum(), prompt = r.stream().mapToLong(x -> x[6]).sum();
        long kvB = m.kvBytesPerToken();
        String mean = String.format("%.1f", e.nSamples == 0 ? 0 : (double) e.sumUsed / e.nSamples * 100 / e.cap);
        String line = String.format(Locale.ROOT,
                "mode=%s turns=%d failed_sessions=%d wall_s=%.1f gen_tok_s=%.1f prefill_tokens=%d ttft_ms_p50=%.0f p95=%.0f p99=%.0f "
                        + "ttft_first_turn_p50=%.0f p95=%.0f ttft_later_turns_p50=%.0f p95=%.0f queue_ms_p50=%.0f p95=%.0f tpot_ms_p50=%.1f p95=%.1f "
                        + "kv_alloc_mib=%d kv_used_mean_pct=%s kv_used_max_pct=%.1f max_resident_sessions=%d mean_resident=%.1f "
                        + "gc_triggered=%d swap_out=%d swap_in=%d swap_mib=%d preempt=%d restore_fail=%d freed_by_close=%d freed_by_gc=%d "
                        + "jvm_gcs=%d jvm_gc_ms=%d held_at_end_sessions=%d held_at_end_mib=%d held_after_3s_idle=%d sample_ns_per_tok=%d",
                e.mode, r.size(), failed, wall, gen / wall, prompt, pct(ttft, 50), pct(ttft, 95), pct(ttft, 99), pct(ttft1, 50), pct(ttft1, 95),
                pct(ttftN, 50), pct(ttftN, 95), pct(queue, 50), pct(queue, 95), pct(tpot, 50), pct(tpot, 95),
                (e.cap * kvB) >> 20, mean, e.maxUsed * 100.0 / e.cap, e.maxResident, e.nSamples == 0 ? 0 : (double) e.sumResident / e.nSamples,
                e.gcTriggered, e.swapOut, e.swapIn, e.swapBytes >> 20, e.preempt, e.restoreFail, e.freedByClose, e.freedByGc,
                gcRun, gcMs, leakSessions, (leakCells * kvB) >> 20, leakAfterIdle, gen == 0 ? 0 : e.sampleNs / gen);
        System.out.println("RESULT " + line);
        String out = s("out", "");
        if (!out.isEmpty()) {
            Files.createDirectories(Path.of(out).toAbsolutePath().getParent());
            Files.writeString(Path.of(out + ".txt"), "workload: " + w.describe() + "\nRESULT " + line + "\n");
            Files.writeString(Path.of(out + "-timeline.csv"), e.timeline);
            StringBuilder b = new StringBuilder("sid,turn,submit_ms,admit_ms,first_ms,end_ms,prompt_tokens,gen,restarts\n");
            for (long[] x : r) b.append(String.format("%d,%d,%.1f,%.1f,%.1f,%.1f,%d,%d,%d%n", x[0], x[1], x[2] / 1e6, x[3] / 1e6, x[4] / 1e6, x[5] / 1e6, x[6], x[7], x[8]));
            Files.writeString(Path.of(out + "-turns.csv"), b);
        }
    }

    // ------------------------------------------------------------------ capacity
    /** Open sessions one after another (one turn each, then idle and kept open) until the next one cannot start. */
    static void capacity(Llama m, Workload w, Engine.Mode mode, int slotCtx) throws Exception {
        Engine e = engine(m, w, mode, slotCtx);
        Thread et = new Thread(e); et.setDaemon(true); et.start();
        List<Engine.Session> open = new ArrayList<>();
        List<Double> ttft = new ArrayList<>();
        int limit = i("maxsessions", 1000), n = 0;
        double blockedAt = -1;
        for (Workload.SessionScript ss : w.sessions) {
            if (n >= limit) break;
            Engine.Session s = e.open(ss.id());
            Workload.TurnScript ts = ss.turns().get(0);
            CompletableFuture<Engine.Turn> f = CompletableFuture.supplyAsync(() -> s.chat(ts.user(), ts.gen()), Executors.newVirtualThreadPerTaskExecutor());
            try {
                Engine.Turn t = f.get(i("blockms", 5000), TimeUnit.MILLISECONDS);
                ttft.add((t.tFirst - t.tSubmit) / 1e6);
                open.add(s); n++;
            } catch (TimeoutException te) { blockedAt = n; break; }
        }
        Thread.sleep(200);
        // one more turn on the oldest session: with the host tier it has to come back from host memory
        double back = -1;
        if (!open.isEmpty() && blockedAt < 0) {
            Workload.TurnScript ts = w.sessions.get(0).turns().get(Math.min(1, w.sessions.get(0).turns().size() - 1));
            Engine.Turn t = open.get(0).chat(ts.user(), ts.gen());
            back = (t.tFirst - t.tSubmit) / 1e6;
        }
        double[] tt = ttft.stream().mapToDouble(x -> x).sorted().toArray();
        String line = String.format(Locale.ROOT, "mode=%s sessions_open=%d blocked=%s resident=%d swapped=%d kv_used_cells=%d cap_cells=%d "
                        + "kv_alloc_mib=%d host_tier_mib=%d ttft_ms_p50=%.0f p95=%.0f oldest_session_next_turn_ttft_ms=%.0f swap_out=%d gc_triggered=%d",
                mode, n, blockedAt >= 0 ? "yes" : "no(limit)", e.resident.size(), e.swappedSet.size(), e.usedCells(), e.cap,
                (e.cap * m.kvBytesPerToken()) >> 20, e.swapBytes >> 20, pct(tt, 50), pct(tt, 95), back, e.swapOut, e.gcTriggered);
        System.out.println("RESULT " + line);
        String out = s("out", "");
        if (!out.isEmpty()) Files.writeString(Path.of(out + ".txt"), "workload: " + w.describe() + "\nRESULT " + line + "\n");
        e.stop = true;
        Reference.reachabilityFence(open);
    }

    // ------------------------------------------------------------------ swap correctness
    /** jvmos: a session swapped to host memory (own tokens only) and re-linked to the shared prefix must generate
     *  exactly the tokens it generates without the swap, and the same as with no prefix sharing at all. */
    static void swapcheck(Llama m, Workload w, int slotCtx) throws Exception {
        int ok = 0, okSwap = 0, okPrefix = 0, n = Math.min(i("checks", 5), w.sessions.size());
        for (int k = 0; k < n; k++) {
            Workload.SessionScript ss = w.sessions.get(k);
            Workload.TurnScript a = ss.turns().get(0), b = new Workload.TurnScript(ss.turns().get(0).user(), 48, 0);
            int[][] res = new int[3][];
            Engine.Mode[] modes = {Engine.Mode.UNIFIED, Engine.Mode.JVMOS, Engine.Mode.JVMOS};
            for (int v = 0; v < 3; v++) {
                Engine e = engine(m, w, modes[v], slotCtx);
                Thread et = new Thread(e); et.setDaemon(true); et.start();
                Engine.Session s = e.open(ss.id());
                s.chat(a.user(), a.gen());
                if (v == 2) { e.forceSwap = s.st; while (e.forceSwap != null) Thread.sleep(1); if (e.swapOut != 1) throw new IllegalStateException("no swap"); }
                res[v] = s.chat(b.user(), b.gen()).out;
                if (v == 2 && e.swapIn != 1) throw new IllegalStateException("no swap-in");
                e.stop = true; et.join(); e.c.close();
            }
            boolean same = Arrays.equals(res[0], res[1]) && Arrays.equals(res[1], res[2]);
            if (same) ok++;
            if (Arrays.equals(res[1], res[2])) okSwap++;
            if (Arrays.equals(res[0], res[1])) okPrefix++;
            else System.out.println("MISMATCH session " + ss.id() + " unified " + Arrays.toString(res[0]) + " shared " + Arrays.toString(res[1]) + " swapped " + Arrays.toString(res[2]));
        }
        System.out.printf("RESULT swapcheck identical=%d/%d swap_exact=%d/%d prefix_shared_vs_recomputed=%d/%d (turn-2 tokens: unified vs shared-prefix vs swapped+re-linked)%n",
                ok, n, okSwap, n, okPrefix, n);
    }

    // ------------------------------------------------------------------ L2
    /**
     * L2 in the part a binding controls: reading logits. 'copy' = what a binding that returns float[] does
     * (a new heap array per token), 'view' = MemorySegment over the native buffer. Batch of B sessions, S steps.
     */
    static void l2(Llama m) throws Exception {
        int B = i("sessions", 16), S = i("steps", 256);
        try (Llama.Ctx c = m.new Ctx(B * (S + 64), 512, 512, B, i("threads", 8), true, i("flash", 1) != 0)) {
            for (String variant : new String[]{"view", "copy", "view", "copy"}) {
                for (int sq = 0; sq < B; sq++) c.seqRm(sq);
                int[] tok = new int[B]; int[] idx = new int[B];
                c.clearBatch();
                for (int sq = 0; sq < B; sq++) for (int p = 0; p < 32; p++) idx[sq] = c.add(sq, 100 + sq + p, p, p == 31);
                Engine.check(c.decode());
                long gc0 = gcCount(), gct0 = gcTime();
                com.sun.management.ThreadMXBean tb = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
                long alloc0 = tb.getCurrentThreadAllocatedBytes();
                long readNs = 0, t0 = System.nanoTime();
                for (int st = 0; st < S; st++) {
                    c.sync();
                    long a = System.nanoTime();
                    for (int sq = 0; sq < B; sq++) {
                        MemorySegment l = c.logits(idx[sq]);
                        if (variant.equals("view")) tok[sq] = Engine.argmax(l, m.nVocab);
                        else { float[] arr = l.toArray(JAVA_FLOAT); tok[sq] = argmax(arr); }
                    }
                    readNs += System.nanoTime() - a;
                    c.clearBatch();
                    for (int sq = 0; sq < B; sq++) idx[sq] = c.add(sq, tok[sq], 32 + st, true);
                    Engine.check(c.decode());
                }
                double wall = (System.nanoTime() - t0) / 1e9;
                System.out.printf(Locale.ROOT, "RESULT l2 variant=%s sessions=%d steps=%d tok_s=%.1f logits_read_us_per_tok=%.1f heap_alloc_mib=%d jvm_gcs=%d jvm_gc_ms=%d share_of_step_pct=%.1f%n",
                        variant, B, S, B * S / wall, readNs / 1e3 / (B * S), (tb.getCurrentThreadAllocatedBytes() - alloc0) >> 20,
                        gcCount() - gc0, gcTime() - gct0, readNs / 1e9 / wall * 100);
            }
        }
    }

    static int argmax(float[] a) { int b = 0; for (int i = 1; i < a.length; i++) if (a[i] > a[b]) b = i; return b; }

    // ------------------------------------------------------------------ util
    static double pct(double[] a, double p) { return a.length == 0 ? Double.NaN : a[Math.min(a.length - 1, (int) Math.ceil(p / 100 * a.length) - 1 < 0 ? 0 : (int) Math.ceil(p / 100 * a.length) - 1)]; }
    static void sleepUntil(long start, double sec) throws InterruptedException {
        long ms = (long) (sec * 1000) - (System.nanoTime() - start) / 1_000_000;
        if (ms > 0) Thread.sleep(ms);
    }
    static long gcCount() { long n = 0; for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) n += Math.max(0, b.getCollectionCount()); return n; }
    static long gcTime() { long n = 0; for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) n += Math.max(0, b.getCollectionTime()); return n; }
}
