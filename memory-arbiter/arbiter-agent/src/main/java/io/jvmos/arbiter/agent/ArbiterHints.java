package io.arbiter.arbiter.agent;

import com.sun.net.httpserver.Filter;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Guest-side hint: is the application in the middle of work right now, and how much could that work be holding?
 *
 * Memory held by in-flight work is live; garbage left by finished work is reclaimable. The JVM cannot
 * tell the two apart without a GC, but the application (or its framework) knows when work starts and
 * ends. The agent publishes this in STAT, and the host broker only asks a JVM to reclaim when little is held:
 *  - inflight / idle_ms      : E6 - reclaim only fully idle JVMs (works for bursty, gap-separated work)
 *  - inflight_alloc_mib      : E8 - bytes allocated by the threads of the units of work now in flight, since
 *                              each started: an upper bound of what in-flight work can be holding live. Under
 *                              continuous traffic a JVM is rarely fully idle, but "only light requests in flight"
 *                              (a few MiB) is as good as idle for a GC; a running batch job shows up as hundreds.
 * Allocation is per platform thread (ThreadMXBean); work running on virtual threads is counted as 0.
 *
 * Use: wrap units of work in enter()/exit(), or add httpFilter() to com.sun.net.httpserver contexts
 * (one line per server; a servlet filter / Spring interceptor is the same idea).
 */
public final class ArbiterHints {
    private static final AtomicInteger INFLIGHT = new AtomicInteger();
    private static volatile long idleSinceNanos = System.nanoTime();
    private static final com.sun.management.ThreadMXBean TMX =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    /** thread -> allocated bytes of that thread when its current unit of work started (outermost enter) */
    private static final ConcurrentHashMap<Thread, long[]> STARTS = new ConcurrentHashMap<>();

    private ArbiterHints() { }

    public static void enter() {
        INFLIGHT.incrementAndGet();
        Thread t = Thread.currentThread();
        long[] s = STARTS.get(t);
        if (s == null) STARTS.put(t, new long[]{TMX.getCurrentThreadAllocatedBytes(), 1});
        else s[1]++;                                   // nested enter on the same thread
    }

    public static void exit() {
        Thread t = Thread.currentThread();
        long[] s = STARTS.get(t);
        if (s != null && --s[1] == 0) STARTS.remove(t);
        if (INFLIGHT.decrementAndGet() == 0) idleSinceNanos = System.nanoTime();
    }

    public static int inflight() {
        return INFLIGHT.get();
    }

    /** ms since the last unit of work finished; 0 while work is in flight. */
    public static long idleMillis() {
        return INFLIGHT.get() > 0 ? 0 : (System.nanoTime() - idleSinceNanos) / 1_000_000;
    }

    /** Bytes allocated so far by the units of work now in flight (upper bound of what they hold live). */
    public static long inflightAllocBytes() {
        long sum = 0;
        for (var e : STARTS.entrySet()) {
            Thread t = e.getKey();
            if (t.isVirtual()) continue;
            long now = TMX.getThreadAllocatedBytes(t.threadId());
            if (now > 0) sum += Math.max(0, now - e.getValue()[0]);
        }
        return sum;
    }

    // ---- E10: admission gate for heavy units of work (host -> guest ADMIT) ----
    // The host sets how many heavy units (e.g. batch jobs) may run at once. Light requests never pass the gate.
    // queue mode: a heavy unit over the limit waits (up to queueTimeoutMs); reject mode: it is refused at once.
    private static final Object GATE = new Object();
    private static int admitLimit = -1, heavyRunning, heavyQueued;   // -1 = unlimited
    private static boolean rejectMode;
    private static long queueTimeoutMs = 50_000, admittedTotal, rejectedTotal;

    /** E11: FIFO of the expected sizes of queued heavy units; the head is what the host must make room for. */
    private static final java.util.ArrayDeque<long[]> WAITERS = new java.util.ArrayDeque<>();

    /** Called by the application before a heavy unit of work; false = not admitted (answer 503). */
    public static boolean admitHeavy() throws InterruptedException {
        return admitHeavy(0);
    }

    /** E11: needBytes = what the unit expects to hold live (0 = unknown), reported to the host while queued. */
    public static boolean admitHeavy(long needBytes) throws InterruptedException {
        synchronized (GATE) {
            boolean free = admitLimit < 0 || heavyRunning < admitLimit;
            if (free && WAITERS.isEmpty()) { heavyRunning++; admittedTotal++; return true; }
            if (rejectMode) { rejectedTotal++; return false; }
            long deadline = System.nanoTime() + queueTimeoutMs * 1_000_000;
            long[] me = {needBytes};
            WAITERS.addLast(me);
            heavyQueued++;
            try {
                while (!(WAITERS.peekFirst() == me && (admitLimit < 0 || heavyRunning < admitLimit))) {
                    long left = (deadline - System.nanoTime()) / 1_000_000;
                    if (left <= 0) { rejectedTotal++; return false; }
                    GATE.wait(left);
                }
            } finally {
                heavyQueued--;
                WAITERS.remove(me);
                GATE.notifyAll();
            }
            heavyRunning++; admittedTotal++;
            return true;
        }
    }

    public static void exitHeavy() {
        synchronized (GATE) { heavyRunning--; GATE.notifyAll(); }
    }

    public static void setAdmit(int limit, boolean reject) {
        synchronized (GATE) { admitLimit = limit; rejectMode = reject; GATE.notifyAll(); }
    }

    // ---- V11: off-heap memory the application can give back on request (e.g. a KV host tier) ----
    private static volatile java.util.function.LongConsumer budgetHook;
    private static volatile java.util.function.Supplier<String> budgetStat;

    /** the application registers how to apply a memory budget (MiB, heap + elastic off-heap) and how to report it */
    public static void registerBudget(java.util.function.LongConsumer apply, java.util.function.Supplier<String> stat) {
        budgetHook = apply; budgetStat = stat;
    }
    public static String setBudget(long mib) {
        java.util.function.LongConsumer h = budgetHook;
        if (h == null && !ELASTIC.isEmpty()) h = ArbiterHints::applyElasticBudget;
        if (h == null) return "error no-budget-hook";
        h.accept(mib);
        return "ok " + budgetStat();
    }
    public static String budgetStat() {
        java.util.function.Supplier<String> f = budgetStat;
        if (f == null && !ELASTIC.isEmpty()) return elasticStat();
        return f == null ? "" : f.get();
    }

    // ---- V13: elastic memory in general (application caches, KV tiers): memory the JVM can give back at a price ----

    /**
     * Memory a component can give back, with a price (V13). A cache registers one; the agent then answers
     * MEMBUDGET by splitting the budget across all registered components, cheapest first, and reports the sum.
     */
    public interface Elastic {
        String name();
        /** bytes held now */
        long bytes();
        /** bytes that can be given back now at (almost) no cost: e.g. a cache's cold tail */
        long cheapBytes();
        /** price of giving back more: ms of work per second per MiB (a cache: extra loads) */
        double costMsPerMib();
        /** true when the bytes are on the Java heap (they come back to the OS only after a GC) */
        boolean onHeap();
        /** set the most it may hold */
        void limit(long bytes);
    }

    private static final java.util.List<Elastic> ELASTIC = new java.util.concurrent.CopyOnWriteArrayList<>();
    private static volatile long elasticBudgetMib;

    public static void registerElastic(Elastic e) { ELASTIC.add(e); }

    /** the part of the budget that is not elastic: the heap without its elastic share (+ nothing off-heap here) */
    private static long fixedBytes() {
        long committed = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getCommitted(), onHeap = 0;
        for (Elastic e : ELASTIC) if (e.onHeap()) onHeap += e.bytes();
        return Math.max(0, committed - onHeap);
    }

    /** MEMBUDGET for elastic components: elastic total <= budget - fixed; shrink the cheapest bytes first */
    private static void applyElasticBudget(long mib) {
        elasticBudgetMib = mib;
        long target = Math.max(0, (mib << 20) - fixedBytes()), sum = 0;
        for (Elastic e : ELASTIC) sum += e.bytes();
        var order = new java.util.ArrayList<>(ELASTIC);
        order.sort(java.util.Comparator.comparingDouble(ArbiterHints::knownCost));   // unknown (< 0) last
        long cut = sum - target;
        var lim = new java.util.HashMap<Elastic, Long>();
        for (Elastic e : order) lim.put(e, e.bytes());
        if (cut > 0) {
            for (Elastic e : order) {                               // cheap tails first, cheapest owner first
                long c = Math.min(cut, e.cheapBytes());
                lim.put(e, lim.get(e) - c); cut -= c;
            }
            for (Elastic e : order) {                               // then the rest, cheapest owner first
                long c = Math.min(cut, lim.get(e));
                lim.put(e, lim.get(e) - c); cut -= c;
            }
        } else {                                                    // room to grow: share it evenly
            long each = -cut / ELASTIC.size();
            for (Elastic e : order) lim.put(e, lim.get(e) + each);
        }
        boolean heapShrunk = false;
        for (Elastic e : order) {
            long l = lim.get(e);
            if (e.onHeap() && l < e.bytes() - (8 << 20)) heapShrunk = true;
            e.limit(l);
        }
        if (heapShrunk)                                             // evicted entries reach the OS only after a GC
            Thread.ofPlatform().daemon().name("arbiter-elastic-gc").start(System::gc);
    }

    /** V17: a negative price is unknown; it sorts after every known one */
    private static double knownCost(Elastic e) { double c = e.costMsPerMib(); return c < 0 ? Double.MAX_VALUE : c; }

    private static String elasticStat() {
        long bytes = 0, cheap = 0, onHeap = 0; double cost = -1;          // -1: no component knows its price yet
        for (Elastic e : ELASTIC) {
            bytes += e.bytes(); cheap += e.cheapBytes(); if (e.onHeap()) onHeap += e.bytes();
            cost = Math.max(cost, e.costMsPerMib());
        }
        var sb = new StringBuilder();
        sb.append("elastic_mib=").append(bytes >> 20).append(" elastic_cheap_mib=").append(cheap >> 20)
          .append(" elastic_onheap_mib=").append(onHeap >> 20)
          .append(" elastic_cost_ms_per_mib=").append(String.format(java.util.Locale.ROOT, "%.3f", cost))
          .append(" fixed_mib=").append(fixedBytes() >> 20).append(" mem_budget_mib=").append(elasticBudgetMib);
        for (Elastic e : ELASTIC) sb.append(" ").append(e.name()).append("_mib=").append(e.bytes() >> 20);
        return sb.toString();
    }

    public static String admitStat() {
        synchronized (GATE) {
            return "heavy_running=" + heavyRunning + " heavy_queued=" + heavyQueued + " admit_limit=" + admitLimit
                    + " admitted=" + admittedTotal + " rejected=" + rejectedTotal
                    + " heavy_head_need_mib=" + (WAITERS.isEmpty() ? 0 : WAITERS.peekFirst()[0] >> 20);
        }
    }

    public static Filter httpFilter() {
        return new Filter() {
            @Override
            public void doFilter(HttpExchange ex, Chain chain) throws IOException {
                enter();
                try {
                    chain.doFilter(ex);
                } finally {
                    exit();
                }
            }

            @Override
            public String description() {
                return "arbiter in-flight work hint";
            }
        };
    }
}
