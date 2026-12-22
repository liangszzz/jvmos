import com.sun.net.httpserver.HttpServer;

import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * V13: the database behind the services' caches, outside the node's memory slice. A fixed pool of workers; each
 * lookup costs CPU + a fixed wait (disk / network), so its throughput is bounded and misses queue when they surge.
 * GET /get?id=N returns the product's bytes (deterministic per id, 2-10 KiB). Logs requests per second.
 * Usage: V13Db port=19400 threads=4 ms=5 cpu_us=300 log=FILE
 */
public class V13Db {
    static int arg(String[] a, String k, int d) {
        for (String s : a) if (s.startsWith(k + "=")) return Integer.parseInt(s.substring(k.length() + 1));
        return d;
    }
    static String sarg(String[] a, String k, String d) {
        for (String s : a) if (s.startsWith(k + "=")) return s.substring(k.length() + 1);
        return d;
    }

    /** the product record as stored: same bytes for the same id (the services warm their caches with it too) */
    public static byte[] product(long id) {
        long h = id * 0x9E3779B97F4A7C15L;
        int size = 2048 + (int) ((h >>> 40) % 8192);
        byte[] b = new byte[size];
        for (int i = 0; i < size; i += 64) b[i] = (byte) (h >>> (i & 56));
        return b;
    }

    public static void main(String[] a) throws Exception {
        int port = arg(a, "port", 19400), threads = arg(a, "threads", 4), ms = arg(a, "ms", 5), cpuUs = arg(a, "cpu_us", 300);
        var count = new LongAdder();
        var queued = new AtomicInteger();
        var srv = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 512);
        var workers = Executors.newFixedThreadPool(threads);
        srv.createContext("/get", ex -> {
            queued.incrementAndGet();
            try {
                long id = Long.parseLong(ex.getRequestURI().getQuery().substring(3));
                byte[] body = workers.submit(() -> {
                    long end = System.nanoTime() + cpuUs * 1000L;
                    long x = id;
                    while (System.nanoTime() < end) x = x * 31 + 7;          // CPU part of the lookup
                    Thread.sleep(ms + (x == 42 ? 1 : 0));                    // wait part (disk / network)
                    return product(id);
                }).get();
                count.increment();
                ex.sendResponseHeaders(200, body.length);
                try (var o = ex.getResponseBody()) { o.write(body); }
            } catch (Exception e) {
                ex.sendResponseHeaders(500, -1);
            } finally {
                queued.decrementAndGet();
                ex.close();
            }
        });
        srv.createContext("/", ex -> { ex.sendResponseHeaders(200, -1); ex.close(); });
        srv.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        srv.start();
        var out = new PrintWriter(Files.newBufferedWriter(Path.of(sarg(a, "log", "db.csv"))), true);
        out.println("t_s,requests_per_s,in_system");
        System.out.println("V13DB_READY port=" + port);
        long t0 = System.nanoTime(), last = 0;
        while (true) {
            Thread.sleep(1000);
            long c = count.sum();
            out.printf("%.1f,%d,%d%n", (System.nanoTime() - t0) / 1e9, c - last, queued.get());
            last = c;
        }
    }
}
