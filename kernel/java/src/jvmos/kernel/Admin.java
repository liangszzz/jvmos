package jvmos.kernel;

import com.sun.management.HotSpotDiagnosticMXBean;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import javax.management.ObjectName;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;

/**
 * The only way to look into a running machine: there is no shell. Off unless both are set:
 * <pre>
 *   -Djvmos.admin.port=9900
 *   -Djvmos.admin.token.sha256=&lt;hex SHA-256 of the token&gt;      (the application can read this; it cannot derive the token)
 *   -Djvmos.admin.heapdump=true                                  optional: a heap dump holds everything in memory
 * </pre>
 * Every request needs "Authorization: Bearer &lt;token&gt;" except GET /health. GET /info, /metrics (Prometheus), /threads, /histogram, /log, /heapdump;
 * POST /gc, /shutdown (shutdown hooks run). HTTP without TLS: use it on a private network only, with a long random token.
 */
final class Admin {
    /** The thread that is binding the admin port: it is not the application, its grants do not apply. */
    static volatile Thread binding;

    private static final byte[] LOG = new byte[64 * 1024];
    private static long logged;

    private static synchronized void keep(byte[] b, int off, int len) {
        for (int i = 0; i < len; i++) LOG[(int) (logged++ % LOG.length)] = b[off + i];
    }
    private static synchronized byte[] recent() {
        int n = (int) Math.min(logged, LOG.length);
        byte[] r = new byte[n];
        for (int i = 0; i < n; i++) r[i] = LOG[(int) ((logged - n + i) % LOG.length)];
        return r;
    }
    private static PrintStream tee(PrintStream to) {
        return new PrintStream(new OutputStream() {
            public void write(int b) { to.write(b); keep(new byte[] { (byte) b }, 0, 1); }
            public void write(byte[] b, int off, int len) { to.write(b, off, len); keep(b, off, len); }
            public void flush() { to.flush(); }
        }, true);
    }

    static void start() {
        int port = Integer.getInteger("jvmos.admin.port", 0);
        if (port <= 0) return;
        String hex = System.getProperty("jvmos.admin.token.sha256", "");
        byte[] want;
        try { want = HexFormat.of().parseHex(hex); } catch (IllegalArgumentException e) { want = new byte[0]; }
        if (want.length != 32) { Kernel.log("admin: not started, jvmos.admin.token.sha256 must be the 64 hex digits of the token's SHA-256"); return; }
        boolean heapdump = Boolean.getBoolean("jvmos.admin.heapdump");
        if (!Box.ON) { // a container's output is kept by whoever runs the container
            System.setOut(tee(System.out));
            System.setErr(tee(System.err));
        }
        try {
            binding = Thread.currentThread();
            HttpServer s;
            try { s = HttpServer.create(new InetSocketAddress(port), 16); } finally { binding = null; }
            byte[] token = want;
            s.createContext("/", x -> {
                try (x) { handle(x, token, heapdump); }
                catch (Throwable t) {
                    Kernel.log("admin: " + t);
                    try { reply(x, 500, t + "\n"); } catch (IOException e) { }
                }
            });
            // a platform thread of its own: it answers when the application has used up its quota or all virtual-thread carriers
            s.setExecutor(java.util.concurrent.Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("jvmos-admin").factory()));
            s.start();
            Kernel.log("admin: listening on port " + port + (heapdump ? " (heap dumps allowed)" : ""));
        } catch (IOException e) {
            Kernel.log("admin: not started: " + e);
        }
    }

    private static void handle(HttpExchange x, byte[] want, boolean heapdump) throws Exception {
        String path = x.getRequestURI().getPath(), method = x.getRequestMethod();
        if (path.equals("/health") && method.equals("GET")) { reply(x, 200, "ok\n"); return; }
        String auth = x.getRequestHeaders().getFirst("Authorization");
        if (auth == null || !auth.startsWith("Bearer ")
                || !MessageDigest.isEqual(want, MessageDigest.getInstance("SHA-256").digest(auth.substring(7).getBytes(StandardCharsets.UTF_8)))) {
            reply(x, 401, "unauthorized\n");
            return;
        }
        switch (method + " " + path) {
            case "GET /info" -> reply(x, 200, info());
            case "GET /metrics" -> reply(x, 200, metrics());
            case "GET /log" -> reply(x, 200, recent());
            case "GET /threads" -> {
                Path f = Path.of("/tmp/jv-threads-" + System.nanoTime());
                ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class).dumpThreads(f.toString(), HotSpotDiagnosticMXBean.ThreadDumpFormat.TEXT_PLAIN);
                try { reply(x, 200, Files.readAllBytes(f)); } finally { Files.delete(f); }
            }
            case "GET /histogram" -> reply(x, 200, (String) ManagementFactory.getPlatformMBeanServer().invoke(
                    new ObjectName("com.sun.management:type=DiagnosticCommand"), "gcClassHistogram",
                    new Object[] { new String[0] }, new String[] { String[].class.getName() }));
            case "GET /heapdump" -> {
                if (!heapdump) { reply(x, 403, "heap dumps need -Djvmos.admin.heapdump=true\n"); return; }
                var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
                long used = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
                if (os.getFreeMemorySize() < used + used / 4 + (64L << 20)) { reply(x, 507, "not enough free memory for a dump of " + (used >> 20) + " MiB\n"); return; }
                Path f = Path.of("/tmp/jv-heap-" + System.nanoTime() + ".hprof");
                ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class).dumpHeap(f.toString(), true);
                try {
                    x.sendResponseHeaders(200, Files.size(f));
                    Files.copy(f, x.getResponseBody());
                } finally { Files.delete(f); }
            }
            case "POST /gc" -> { System.gc(); reply(x, 200, info()); }
            case "POST /shutdown" -> {
                reply(x, 200, "stopping\n");
                Kernel.log("admin: shutdown requested by " + x.getRemoteAddress().getAddress().getHostAddress());
                Thread.ofPlatform().start(() -> System.exit(0));
            }
            default -> reply(x, 404, "GET /health /info /metrics /threads /histogram /log /heapdump, POST /gc /shutdown\n");
        }
    }

    /** The machine's figures in the text format of Prometheus. */
    private static String metrics() {
        var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        var mem = ManagementFactory.getMemoryMXBean();
        StringBuilder b = new StringBuilder();
        metric(b, "jvmos_cpus", "gauge", os.getAvailableProcessors());
        metric(b, "jvmos_cpu_seconds_total", "counter", os.getProcessCpuTime() / 1e9);
        metric(b, "jvmos_memory_total_bytes", "gauge", os.getTotalMemorySize());
        metric(b, "jvmos_memory_free_bytes", "gauge", os.getFreeMemorySize());
        metric(b, "jvmos_heap_used_bytes", "gauge", mem.getHeapMemoryUsage().getUsed());
        metric(b, "jvmos_heap_max_bytes", "gauge", mem.getHeapMemoryUsage().getMax());
        metric(b, "jvmos_nonheap_used_bytes", "gauge", mem.getNonHeapMemoryUsage().getUsed());
        metric(b, "jvmos_platform_threads", "gauge", ManagementFactory.getThreadMXBean().getThreadCount());
        metric(b, "jvmos_tcp_connections", "gauge", Kernel.net.connections());
        metric(b, "jvmos_tcp_retransmits_total", "counter", Kernel.net.retransmits);
        long n = 0, ms = 0;
        for (var g : ManagementFactory.getGarbageCollectorMXBeans()) { n += Math.max(0, g.getCollectionCount()); ms += Math.max(0, g.getCollectionTime()); }
        metric(b, "jvmos_gc_collections_total", "counter", n);
        metric(b, "jvmos_gc_seconds_total", "counter", ms / 1e3);
        return b.toString();
    }
    private static void metric(StringBuilder b, String name, String type, double v) {
        b.append("# TYPE ").append(name).append(' ').append(type).append('\n').append(name).append(' ')
                .append(v == Math.rint(v) && Math.abs(v) < 1e15 ? Long.toString((long) v) : Double.toString(v)).append('\n');
    }

    private static String info() {
        var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        StringBuilder gc = new StringBuilder();
        for (var g : ManagementFactory.getGarbageCollectorMXBeans()) gc.append("gc ").append(g.getName()).append(": ").append(g.getCollectionCount()).append(" collections, ").append(g.getCollectionTime()).append(" ms\n");
        return "time: " + Instant.now() + "\n"
                + "uptime_ms: " + ManagementFactory.getRuntimeMXBean().getUptime() + "\n"
                + "java: " + Runtime.version() + "\n"
                + "cpus: " + os.getAvailableProcessors() + "\n"
                + "process_cpu_ms: " + os.getProcessCpuTime() / 1_000_000 + "\n"
                + "memory_total_mib: " + (os.getTotalMemorySize() >> 20) + "\n"
                + "memory_free_mib: " + (os.getFreeMemorySize() >> 20) + "\n"
                + "heap_used_mib: " + (heap.getUsed() >> 20) + "\n"
                + "heap_max_mib: " + (heap.getMax() >> 20) + "\n"
                + "platform_threads: " + ManagementFactory.getThreadMXBean().getThreadCount() + "\n"
                + "tcp_connections: " + Kernel.net.connections() + "\n"
                + "ntp_offset_ms: " + (Sntp.lastSync == 0 ? "not synced" : Sntp.lastOffsetMs) + "\n"
                + gc;
    }

    private static void reply(HttpExchange x, int code, String s) throws IOException { reply(x, code, s.getBytes(StandardCharsets.UTF_8)); }
    private static void reply(HttpExchange x, int code, byte[] b) throws IOException {
        x.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        x.sendResponseHeaders(code, b.length);
        x.getResponseBody().write(b);
    }
}
