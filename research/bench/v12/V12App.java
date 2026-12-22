import java.lang.management.ManagementFactory;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * V12: V11's AI service (the V7 runtime core, CPU or GPU) with the price of its KV (KVCOST): the agent's STAT also
 * reports kv_cheap_mib (host-tier KV droppable now within the engine's spare capacity), kv_cost_ms_per_mib and
 * engine_util, and host copies can be dropped by expected return time instead of LRU (evict=return).
 * Extra args over V11App: ngl=0|99 (GPU layers), evict=lru|return; V14: ssd=DIR ssdmb=MiB ssddirect=1|0 (SSD tier).
 *
 * Workload: long-lived chat users. Each user arrives once, then asks a question, waits for the streamed answer,
 * thinks 20-90 s, and asks again, up to `turns` turns; then it ends its conversation (the app signals the end) and
 * a new user takes its place. Idle conversations are swapped out to the host tier; a returning user's turn swaps
 * its KV back in, or, if the host copy was dropped to meet the budget, recomputes it from history.
 *
 *   java -javaagent:jvmos-agent.jar=PORT -cp classes:agent.jar V11App lib=.. model=.. users=150 duration=300
 *        threads=6 slots=16 slotctx=2048 membudget=0|MiB hostbudget=MiB out=prefix
 */
public class V12App {
    static final Map<String, String> A = new HashMap<>();
    static String s(String k, String d) { return A.getOrDefault(k, d); }
    static int i(String k, int d) { return Integer.parseInt(s(k, "" + d)); }

    static long rssNow() {
        try {
            for (String l : Files.readAllLines(Path.of("/proc/self/status")))
                if (l.startsWith("VmRSS")) return Long.parseLong(l.replaceAll("\\D", "")) >> 10;
        } catch (Exception e) { }
        return -1;
    }

    public static void main(String[] args) throws Exception {
        for (String a : args) { int e = a.indexOf('='); A.put(a.substring(0, e), a.substring(e + 1)); }
        String system = Workload.systemPrompt().replace("<|im_start|>system\n", "").replace("<|im_end|>\n", "");
        JvmosConversations core = new JvmosConversations(Path.of(s("lib", ".")), Path.of(s("model", "")), i("ngl", 0), system,
                i("slots", 16), i("slotctx", 2048), i("threads", 6), i("maxtokens", 48), i("idle", 900), i("hostbudget", 0));
        core.e.evictByReturn = s("evict", "lru").equals("return");
        if (!s("ssd", "").isEmpty()) {                       // V14: an SSD tier below the host tier
            core.e.ssdDir = Path.of(s("ssd", ""));
            Files.createDirectories(core.e.ssdDir);
            core.e.ssdBudget = (long) i("ssdmb", 8192) << 20;
            core.e.ssdDirect = !s("ssddirect", "1").equals("0");
        }
        var mx = ManagementFactory.getMemoryMXBean();
        AtomicLong budget = new AtomicLong(i("membudget", 0));
        if (budget.get() > 0) core.memBudget(budget.get(), 0);
        // ---- the node agent may change the budget (heap + host tier, MiB) ----
        JvmosHints.registerBudget(mib -> { budget.set(mib); core.memBudget(mib, 0); },
                () -> String.format(Locale.ROOT, "kv_host_mib=%d mem_budget_mib=%d heap_committed_mib=%d kv_recomputed=%d kv_dropped=%d %s",
                        core.e.hostBytes >> 20, budget.get(), mx.getHeapMemoryUsage().getCommitted() >> 20, core.e.recomputed, core.e.hostDropped,
                        core.e.kvCostStat()));

        // warm up (computes the shared prefix)
        core.chat(List.of(new JvmosConversations.Msg("system", system), new JvmosConversations.Msg("user", "hi")), 8, p -> {}).get();
        core.end(List.of(new JvmosConversations.Msg("system", system), new JvmosConversations.Msg("user", "hi")));
        System.out.println("JVMOS_APP_READY");

        int users = i("users", 150), turns = i("turns", 12), dur = i("duration", 300), ramp = i("ramp", 60);
        int thinkMin = i("thinkmin", 20), thinkMax = i("thinkmax", 90);
        String out = s("out", "v12");
        Files.createDirectories(Path.of(out).toAbsolutePath().getParent());
        ConcurrentLinkedQueue<String> rec = new ConcurrentLinkedQueue<>();
        AtomicInteger failed = new AtomicInteger();
        long t0 = System.nanoTime();
        double end = dur;
        // timeline
        StringBuilder tl = new StringBuilder("t_s,kv_host_mib,mem_budget_mib,heap_committed_mib,recomputed,dropped,swap_out,swap_in,resident,rss_mib,kv_cheap_mib,cost_ms_per_mib,engine_util,kv_ssd_mib,ssd_reads,ssd_writes,ssd_evicted,ssd_read_ms_per_mib,rate_ms_per_s_per_mib\n");
        Thread.ofPlatform().daemon().start(() -> {
            while (true) {
                synchronized (tl) {
                    tl.append(String.format(Locale.ROOT, "%.1f,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%.1f,%.2f,%d,%d,%d,%d,%.2f,%.3f%n", (System.nanoTime() - t0) / 1e9, core.e.hostBytes >> 20, budget.get(),
                            mx.getHeapMemoryUsage().getCommitted() >> 20, core.e.recomputed, core.e.hostDropped, core.e.swapOut, core.e.swapIn, core.e.resident.size(), rssNow(),
                            core.e.kvCheapBytes >> 20, core.e.costMsPerMib, core.e.utilPub,
                            core.e.ssdBytes >> 20, core.e.ssdReads, core.e.ssdWrites, core.e.ssdEvicted, core.e.ssdReadMsPerMib, core.e.rateMsPerSPerMib));
                }
                try { Thread.sleep(2000); } catch (InterruptedException x) { return; }
            }
        });
        List<Thread> ts = new ArrayList<>();
        AtomicInteger userIds = new AtomicInteger();
        List<double[]> specs = new ArrayList<>();                    // per slot: arrive s, end s, peak (0 / 1)
        for (int u = 0; u < users; u++) specs.add(new double[]{ramp * (double) u / users, end, 0});
        // V22: periodic peaks. peaks=S:E[,S:E...] adds peakusers users (40) in each window, arriving over its first
        // peakramp s (30). At E they stop thinking, end their conversations (their KV is freed) and leave.
        if (!s("peaks", "").isEmpty()) for (String w : s("peaks", "").split(",")) {
            double ps = Double.parseDouble(w.split(":")[0]), pe = Math.min(end, Double.parseDouble(w.split(":")[1]));
            int pu = i("peakusers", 40), pr = i("peakramp", 30);
            for (int u = 0; u < pu; u++) specs.add(new double[]{ps + pr * (double) u / pu, pe, 1});
        }
        for (double[] sp : specs) {
            double arrive = sp[0], uend = sp[1]; int peak = (int) sp[2];
            ts.add(Thread.ofVirtual().start(() -> {
                Random r = new Random(userIds.get() * 7919L + 1);
                try { Thread.sleep((long) (arrive * 1000)); } catch (InterruptedException x) { return; }
                while ((System.nanoTime() - t0) / 1e9 < uend) {         // one user after another in this slot
                    int uid = userIds.incrementAndGet();
                    r = new Random(uid * 7919L + 1);
                    List<JvmosConversations.Msg> h = new ArrayList<>(List.of(new JvmosConversations.Msg("system", system)));
                    try {
                        for (int k = 0; k < turns && (System.nanoTime() - t0) / 1e9 < uend; k++) {
                            StringBuilder q = new StringBuilder("User ").append(uid).append(", question ").append(k + 1).append(':');
                            if (k == 0 && i("ctxwords", 0) > 0) {   // the first message carries pasted context (a document, a log)
                                q.append(" Here is my context:");
                                for (int w = 0, n = i("ctxwords", 0); w < n; w++) q.append(' ').append(Workload.WORDS[r.nextInt(Workload.WORDS.length)]);
                                q.append(". My question:");
                            }
                            for (int w = 0, n = i("qmin", 30) + r.nextInt(i("qspan", 21)); w < n; w++) q.append(' ').append(Workload.WORDS[r.nextInt(Workload.WORDS.length)]);
                            h.add(new JvmosConversations.Msg("user", q.append('?').toString()));
                            long ts0 = System.nanoTime(); long[] first = {0};
                            String reply = core.chat(h, i("maxtokens", 48), p -> { if (first[0] == 0 && !p.isEmpty()) first[0] = System.nanoTime(); })
                                    .get(300, TimeUnit.SECONDS);
                            long te = System.nanoTime(); if (first[0] == 0) first[0] = te;
                            h.add(new JvmosConversations.Msg("assistant", reply));
                            rec.add(String.format(Locale.ROOT, "%.2f,%d,%d,%.1f,%.1f,%d", (ts0 - t0) / 1e9, uid, k, (first[0] - ts0) / 1e6, (te - ts0) / 1e6, peak));
                            double think = thinkMin + r.nextDouble() * (thinkMax - thinkMin);
                            if (peak == 1) think = Math.min(think, Math.max(0, uend - (System.nanoTime() - t0) / 1e9));
                            Thread.sleep((long) (think * 1000));
                        }
                    } catch (Exception e) { failed.incrementAndGet(); if (failed.get() <= 5) System.err.println("user " + uid + ": " + e); }
                    finally { core.end(h); }
                }
            }));
        }
        for (Thread t : ts) t.join();
        List<double[]> r = rec.stream().map(l -> Arrays.stream(l.split(",")).mapToDouble(Double::parseDouble).toArray()).toList();
        double[] later = r.stream().filter(x -> x[2] > 0).mapToDouble(x -> x[3]).sorted().toArray();
        double[] first = r.stream().filter(x -> x[2] == 0).mapToDouble(x -> x[3]).sorted().toArray();
        String line = String.format(Locale.ROOT, "RESULT v12 users=%d turns=%d failed=%d ttft_first_p50=%.0f p95=%.0f ttft_returning_p50=%.0f p95=%.0f p99=%.0f "
                        + "budget_final=%d rss_peak_mib=%d %s",
                userIds.get(), r.size(), failed.get(), V7Bench.pct(first, 50), V7Bench.pct(first, 95), V7Bench.pct(later, 50), V7Bench.pct(later, 95), V7Bench.pct(later, 99),
                budget.get(), V8Bench.peakRssMib(), core.stats());
        System.out.println(line);
        Files.writeString(Path.of(out + ".turns.csv"), "t_s,user,turn,ttft_ms,e2e_ms,peak\n" + String.join("\n", rec) + "\n");
        synchronized (tl) { Files.writeString(Path.of(out + ".timeline.csv"), tl); }
        core.close();
        System.exit(0);
    }
}
