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
 * jvmos guest agent: a host -> JVM control channel, independent of the application.
 * Loaded with -javaagent:/app/jvmos-agent.jar, listens on TCP 9100 (forwarded by the host).
 *
 * Protocol (one line per request, one line per reply):
 *   STAT     -> heap_used_mib=.. heap_committed_mib=.. live_after_gc_mib=.. inflight=.. idle_ms=..
 *               (inflight/idle_ms come from JvmosHints: is the application doing work right now?)
 *   DCMD op [args..] -> any jcmd diagnostic command via the DiagnosticCommand MBean, multi-line
 *               reply, e.g. "DCMD vmNativeMemory summary scale=KB" (= jcmd VM.native_memory summary)
 *   RECLAIM  -> collect now and hand free heap back to the OS (G1: full GC shrinks the heap per
 *               Min/MaxHeapFreeRatio; ZGC: a cycle, then uncommit after ZUncommitDelay)
 *
 * This is the prototype of the design's REGIONS_FREE / RECLAIM_REQUEST messages: the host asks
 * when it wants memory, instead of the JVM collecting on a timer.
 */
public final class JvmosAgent {
    public static void premain(String args, Instrumentation inst) {
        int port = args == null || args.isBlank() ? 9100 : Integer.parseInt(args.trim());
        Thread t = new Thread(() -> serve(port), "jvmos-agent");
        t.setDaemon(true);
        t.start();
    }

    private static void serve(int port) {
        try (ServerSocket ss = new ServerSocket()) {
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(port));
            System.err.println("[jvmos-agent] listening on " + port);
            for (;;) {
                try (Socket s = ss.accept();
                     var in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
                     var out = new PrintWriter(s.getOutputStream(), true, StandardCharsets.US_ASCII)) {
                    String cmd = in.readLine();
                    out.println(handle(cmd == null ? "" : cmd.trim()));
                } catch (Exception e) {
                    System.err.println("[jvmos-agent] " + e);
                }
            }
        } catch (Exception e) {
            System.err.println("[jvmos-agent] stopped: " + e);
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
            return JvmosHints.setBudget(Long.parseLong(cmd.substring(10).trim()));
        }
        if (cmd.startsWith("ADMIT ")) {   // E10: "ADMIT n [queue|reject]", n = -1 lifts the limit
            String[] p = cmd.split("\\s+");
            JvmosHints.setAdmit(Integer.parseInt(p[1]), p.length > 2 && p[2].equals("reject"));
            return "ok " + JvmosHints.admitStat();
        }
        switch (cmd) {
            case "STAT": {
                MemoryUsage h = heap();
                return "heap_used_mib=" + (h.getUsed() >> 20) + " heap_committed_mib=" + (h.getCommitted() >> 20) + " heap_max_mib=" + (h.getMax() >> 20)
                        + " live_after_gc_mib=" + (liveAfterLastGc() >> 20)
                        + " inflight=" + JvmosHints.inflight() + " idle_ms=" + JvmosHints.idleMillis()
                        + " inflight_alloc_mib=" + (JvmosHints.inflightAllocBytes() >> 20) + " " + JvmosHints.admitStat()
                        + (JvmosHints.budgetStat().isEmpty() ? "" : " " + JvmosHints.budgetStat());
            }
            case "RECLAIM": {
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
