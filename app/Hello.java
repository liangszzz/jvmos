import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Minimal service for the step-1 image: proves the JVM is PID 1's only child and serves HTTP. */
public class Hello {
    static String uptime() {
        try {
            return Files.readString(Path.of("/proc/uptime")).split(" ")[0];
        } catch (IOException e) {
            return "?";
        }
    }

    /** Mark /load and /work as units of work for the jvmos agent (no-op when the agent is absent). */
    static void hint(com.sun.net.httpserver.HttpContext ctx) {
        try {
            ctx.getFilters().add(JvmosHints.httpFilter());
        } catch (NoClassDefFoundError e) {
            // running without -javaagent:/app/jvmos-agent.jar
        }
    }

    static void reply(com.sun.net.httpserver.HttpExchange ex, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(200, b.length);
        try (var os = ex.getResponseBody()) {
            os.write(b);
        }
    }

    public static void main(String[] args) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(8080), 0);
        server.createContext("/", ex -> {
            Runtime rt = Runtime.getRuntime();
            String body = """
                    jvmos hello
                    java      %s
                    vm        %s
                    pid       %d
                    cpus      %d
                    heap max  %d MiB
                    uptime    %s s
                    """.formatted(
                    System.getProperty("java.runtime.version"),
                    System.getProperty("java.vm.name"),
                    ProcessHandle.current().pid(),
                    rt.availableProcessors(),
                    rt.maxMemory() >> 20,
                    uptime());
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (var os = ex.getResponseBody()) {
                os.write(b);
            }
        });
        // /load?mb=N&hold=S : build an N MiB live set, keep it S seconds, then drop it (no System.gc()).
        hint(server.createContext("/load", ex -> {
            int mb = 256, hold = 3;
            String q = ex.getRequestURI().getQuery();
            if (q != null) for (String kv : q.split("&")) {
                String[] p = kv.split("=");
                if (p[0].equals("mb")) mb = Integer.parseInt(p[1]);
                if (p[0].equals("hold")) hold = Integer.parseInt(p[1]);
            }
            var live = new java.util.ArrayList<byte[]>();
            for (int i = 0; i < mb * 4; i++) {
                byte[] b = new byte[256 << 10];   // 256 KiB: stays below G1's humongous threshold
                for (int j = 0; j < b.length; j += 4096) b[j] = 1;   // touch every page
                live.add(b);
            }
            try { Thread.sleep(hold * 1000L); } catch (InterruptedException ignored) { }
            // read the live set after the sleep, so the JIT cannot treat it as dead during the hold
            long chk = 0;
            for (byte[] b : live) chk += b[0];
            live = null;
            reply(ex, "loaded " + mb + " MiB for " + hold + " s chk=" + chk + "\n");
        }));
        // /work?mb=N&secs=S : memory-bound benchmark. Allocate+fill an N MiB long[] (first touch:
        // guest and host page faults), then random read-modify-write for S seconds (TLB/EPT bound).
        hint(server.createContext("/work", ex -> {
            int mb = 300, secs = 5;
            String q = ex.getRequestURI().getQuery();
            if (q != null) for (String kv : q.split("&")) {
                String[] p = kv.split("=");
                if (p[0].equals("mb")) mb = Integer.parseInt(p[1]);
                if (p[0].equals("secs")) secs = Integer.parseInt(p[1]);
            }
            long t0 = System.nanoTime();
            long[] a = new long[mb * (1 << 17)];
            for (int i = 0; i < a.length; i++) a[i] = i;
            long fillMs = (System.nanoTime() - t0) / 1_000_000;
            long x = 88172645463325252L, ops = 0, sum = 0;
            long end = System.nanoTime() + secs * 1_000_000_000L;
            int mask = Integer.highestOneBit(a.length) - 1;
            while (System.nanoTime() < end) {
                for (int k = 0; k < 4096; k++) {
                    x ^= x << 13; x ^= x >>> 7; x ^= x << 17;
                    int i = (int) (x & mask);
                    sum += a[i]; a[i] = sum;
                }
                ops += 4096;
            }
            double mops = ops / (secs * 1e6);
            a = null;
            reply(ex, "fill_ms=%d mops=%.2f chk=%d\n".formatted(fillMs, mops, sum & 1));
        }));
        // /cat?p=/sys/... : read a guest file (debug channel; there is no shell in the VM)
        server.createContext("/cat", ex -> {
            String p = ex.getRequestURI().getQuery().replaceFirst("^p=", "");
            String out;
            try { out = Files.readString(Path.of(p)); } catch (IOException e) { out = "ERR " + e + "\n"; }
            reply(ex, out);
        });
        // /stat : heap numbers as the JVM sees them
        server.createContext("/stat", ex -> {
            var h = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
            long memFree = -1;
            for (String l : Files.readAllLines(Path.of("/proc/meminfo")))
                if (l.startsWith("MemFree:")) memFree = Long.parseLong(l.replaceAll("\\D", "")) >> 10;
            reply(ex, "heap_used_mib=%d heap_committed_mib=%d heap_max_mib=%d guest_memfree_mib=%d gc=%s\n".formatted(
                    h.getUsed() >> 20, h.getCommitted() >> 20, h.getMax() >> 20, memFree,
                    ManagementFactory.getGarbageCollectorMXBeans().get(0).getName()));
        });
        server.createContext("/exit", ex -> {
            ex.sendResponseHeaders(204, -1);
            ex.close();
            System.exit(0);
        });
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        long jvmStartMs = ManagementFactory.getRuntimeMXBean().getUptime();
        System.out.println("JVMOS_APP_READY kernel_uptime=" + uptime() + "s jvm_uptime=" + jvmStartMs + "ms");
    }
}
