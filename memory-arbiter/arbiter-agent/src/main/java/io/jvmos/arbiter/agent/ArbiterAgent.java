package io.arbiter.arbiter.agent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * arbiter guest agent: a host -> JVM control channel, independent of the application.
 * Loaded with -javaagent:/app/arbiter-agent.jar, listens on TCP 9100 (forwarded by the host).
 *
 * Protocol (one line per request, one line per reply):
 *   STAT     -> heap_used_mib=.. heap_committed_mib=.. live_after_gc_mib=.. inflight=.. idle_ms=..
 *               (inflight/idle_ms come from ArbiterHints: is the application doing work right now?)
 *   DCMD op [args..] -> any jcmd diagnostic command via the DiagnosticCommand MBean, multi-line
 *               reply, e.g. "DCMD vmNativeMemory summary scale=KB" (= jcmd VM.native_memory summary)
 *   RECLAIM  -> collect now and hand free heap back to the OS. G1: the cycle shrinks the heap per
 *               Min/MaxHeapFreeRatio. ZGC (V20b): a cycle alone hands back nothing, because ZGC lets the heap
 *               grow to SoftMaxHeapSize before it collects and uncommits only pages idle for ZUncommitDelay. So
 *               RECLAIM also lowers SoftMaxHeapSize to the live set + 25 %, waits up to arbiter.zgc.waitMs
 *               (1500) for the uncommit, and from then on raises the soft max again as the live set grows
 *               (never above its configured value).
 *
 * This is the prototype of the design's REGIONS_FREE / RECLAIM_REQUEST messages: the host asks
 * when it wants memory, instead of the JVM collecting on a timer.
 */
public final class ArbiterAgent {
    /** -javaagent:arbiter-agent.jar[=port] */
    public static void premain(String args, Instrumentation inst) {
        start(null, args == null || args.isBlank() ? 9100 : Integer.parseInt(args.trim()));
    }

    private static volatile int started = -1;

    /**
     * Starts the control channel in this JVM (once; later calls return the port already in use). host = null binds
     * every interface: the node agent reaches a pod on its pod IP. Used by -javaagent and by the Spring Boot starter.
     */
    public static synchronized int start(String host, int port) {
        if (started >= 0) return started;
        Thread t = new Thread(() -> serve(host, port), "arbiter-agent");
        t.setDaemon(true);
        t.start();
        return started = port;
    }

    /** the port of the control channel, or -1 if it is not running */
    public static int port() { return started; }

    private static void serve(String host, int port) {
        try (ServerSocket ss = new ServerSocket()) {
            ss.setReuseAddress(true);
            ss.bind(host == null ? new InetSocketAddress(port) : new InetSocketAddress(host, port));
            System.err.println("[arbiter-agent] listening on " + port);
            for (;;) {
                try (Socket s = ss.accept();
                     var in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
                     var out = new PrintWriter(s.getOutputStream(), true, StandardCharsets.US_ASCII)) {
                    String cmd = in.readLine();
                    out.println(handle(cmd == null ? "" : cmd.trim()));
                } catch (Exception e) {
                    System.err.println("[arbiter-agent] " + e);
                }
            }
        } catch (Exception e) {
            System.err.println("[arbiter-agent] stopped: " + e);
        }
    }

    private static MemoryUsage heap() {
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
    }

    /** Heap in use right after the most recent GC of any collector: the last known live set (+ floating garbage). */
    private static long liveAfterLastGc() {
        long bestEnd = -1, live = -1;
        for (var gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            if (!(gc instanceof com.sun.management.GarbageCollectorMXBean g)) continue;
            var info = g.getLastGcInfo();
            if (info == null || info.getEndTime() < bestEnd) continue;
            bestEnd = info.getEndTime();
            live = 0;
            for (var e : info.getMemoryUsageAfterGc().entrySet())
                if (!e.getKey().contains("Metaspace") && !e.getKey().contains("Code") && !e.getKey().contains("Compressed"))
                    live += e.getValue().getUsed();
        }
        return Math.max(live, 0);
    }

    private static String dcmd(String line) {
        String[] parts = line.trim().split("\\s+");
        String[] args = java.util.Arrays.copyOfRange(parts, 1, parts.length);
        try {
            var name = new javax.management.ObjectName("com.sun.management:type=DiagnosticCommand");
            Object r = ManagementFactory.getPlatformMBeanServer().invoke(name, parts[0],
                    new Object[]{args}, new String[]{String[].class.getName()});
            return String.valueOf(r);
        } catch (Exception e) {
            return "error " + e;
        }
    }

    private static String guestMem() {
        var sb = new StringBuilder();
        try {
            for (String l : java.nio.file.Files.readAllLines(java.nio.file.Path.of("/proc/meminfo"))) {
                String k = l.substring(0, l.indexOf(':'));
                if (java.util.Set.of("MemTotal", "MemFree", "Cached", "Buffers", "Shmem", "Slab", "KernelStack",
                        "PageTables", "AnonPages", "Mapped").contains(k))
                    sb.append(k).append("_mib=").append(Long.parseLong(l.replaceAll("\\D", "")) >> 10).append(' ');
            }
            for (String l : java.nio.file.Files.readAllLines(java.nio.file.Path.of("/proc/self/status")))
                if (l.startsWith("VmRSS") || l.startsWith("RssAnon") || l.startsWith("RssFile"))
                    sb.append(l.substring(0, l.indexOf(':'))).append("_mib=").append(Long.parseLong(l.replaceAll("\\D", "")) >> 10).append(' ');
        } catch (Exception e) { sb.append("error=").append(e); }
        return sb.toString().trim();
    }

    // ---- ZGC (V20b) ----
    private static final boolean ZGC = ManagementFactory.getGarbageCollectorMXBeans().stream()
            .anyMatch(b -> b.getName().startsWith("ZGC"));
    private static volatile long zSoftConfigured = -1, zSoft = -1;   // bytes; -1 until the first RECLAIM

    private static com.sun.management.HotSpotDiagnosticMXBean hotspot() {
        return ManagementFactory.getPlatformMXBean(com.sun.management.HotSpotDiagnosticMXBean.class);
    }

    private static long zSoftTarget(long live) {
        return Math.min(zSoftConfigured, Math.max(64L << 20, live + live / 4 + (16L << 20)));
    }

    private static synchronized void setZSoft(long bytes) {
        bytes = Math.min(zSoftConfigured, bytes) & ~((1L << 20) - 1);
        if (bytes == zSoft) return;
        hotspot().setVMOption("SoftMaxHeapSize", Long.toString(bytes));
        zSoft = bytes;
    }

    /** first RECLAIM on ZGC: remember the configured soft max, start the follower that raises it with the live set */
    private static synchronized void zgcInit() {
        if (zSoftConfigured >= 0) return;
        zSoftConfigured = Long.parseLong(hotspot().getVMOption("SoftMaxHeapSize").getValue());
        zSoft = zSoftConfigured;
        Thread t = new Thread(() -> {
            for (;;) {
                try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
                long live = liveAfterLastGc();
                if (zSoft < zSoftConfigured && live + live / 8 > zSoft) setZSoft(zSoftTarget(live));
            }
        }, "arbiter-zgc-soft");
        t.setDaemon(true);
        t.start();
    }

    private static String zgcReclaim() {
        zgcInit();
        MemoryUsage before = heap();
        long p0 = gcMillis(), t0 = System.nanoTime();
        System.gc();                                    // a full ZGC cycle; returns when it is done
        long gcMs = (System.nanoTime() - t0) / 1_000_000, pause = gcMillis() - p0;
        long live = heap().getUsed();
        setZSoft(zSoftTarget(live));
        long wait = Long.getLong("arbiter.zgc.waitMs", 1500), end = System.nanoTime() + wait * 1_000_000;
        while (heap().getCommitted() > zSoft + (32L << 20) && System.nanoTime() < end) {
            try { Thread.sleep(100); } catch (InterruptedException e) { break; }
        }
        MemoryUsage after = heap();
        return "ok gc_ms=" + gcMs + " pause_ms=" + pause
                + " used_mib=" + (before.getUsed() >> 20) + "->" + (after.getUsed() >> 20)
                + " committed_mib=" + (before.getCommitted() >> 20) + "->" + (after.getCommitted() >> 20)
                + " soft_max_mib=" + (zSoft >> 20) + " wait_ms=" + ((System.nanoTime() - t0) / 1_000_000 - gcMs);
    }

    private static long gcMillis() {   // total GC pause time over all collectors (G1: young, old, remark/cleanup)
        long t = 0;
        for (var b : ManagementFactory.getGarbageCollectorMXBeans()) t += Math.max(0, b.getCollectionTime());
        return t;
    }

    private static String handle(String cmd) {
        if (cmd.startsWith("DCMD ")) return dcmd(cmd.substring(5));
        if (cmd.equals("MEM")) return guestMem();          // E12: where does the guest memory go?
        if (cmd.equals("DROPCACHES")) {                    // E12: give the guest page cache back
            try { java.nio.file.Files.writeString(java.nio.file.Path.of("/proc/sys/vm/drop_caches"), "3");
                  return "ok " + guestMem(); }
            catch (Exception e) { return "error " + e; }
        }
        if (cmd.startsWith("MEMBUDGET ")) {   // V11: "MEMBUDGET mib" -> the application's budget hook (heap + elastic off-heap)
            return ArbiterHints.setBudget(Long.parseLong(cmd.substring(10).trim()));
        }
        if (cmd.startsWith("ADMIT ")) {   // E10: "ADMIT n [queue|reject]", n = -1 lifts the limit
            String[] p = cmd.split("\\s+");
            ArbiterHints.setAdmit(Integer.parseInt(p[1]), p.length > 2 && p[2].equals("reject"));
            return "ok " + ArbiterHints.admitStat();
        }
        switch (cmd) {
            case "STAT": {
                MemoryUsage h = heap();
                return "heap_used_mib=" + (h.getUsed() >> 20) + " heap_committed_mib=" + (h.getCommitted() >> 20) + " heap_max_mib=" + (h.getMax() >> 20)
                        + " live_after_gc_mib=" + (liveAfterLastGc() >> 20)
                        + " inflight=" + ArbiterHints.inflight() + " idle_ms=" + ArbiterHints.idleMillis()
                        + " inflight_alloc_mib=" + (ArbiterHints.inflightAllocBytes() >> 20) + " " + ArbiterHints.admitStat()
                        + (ArbiterHints.budgetStat().isEmpty() ? "" : " " + ArbiterHints.budgetStat())
                        + (zSoft >= 0 ? " soft_max_mib=" + (zSoft >> 20) : "");
            }
            case "RECLAIM": {
                if (ZGC) return zgcReclaim();
                // with -XX:+ExplicitGCInvokesConcurrent (E9) System.gc() starts a G1 concurrent cycle and
                // waits for it; G1 resizes the heap at Remark. gc_ms is then wall time, pause_ms the STW part.
                MemoryUsage before = heap();
                long p0 = gcMillis();
                long t0 = System.nanoTime();
                System.gc();
                long ms = (System.nanoTime() - t0) / 1_000_000;
                long pause = gcMillis() - p0;
                MemoryUsage after = heap();
                return "ok gc_ms=" + ms + " pause_ms=" + pause
                        + " used_mib=" + (before.getUsed() >> 20) + "->" + (after.getUsed() >> 20)
                        + " committed_mib=" + (before.getCommitted() >> 20) + "->" + (after.getCommitted() >> 20);
            }
            default:
                return "error unknown command: " + cmd;
        }
    }
}
