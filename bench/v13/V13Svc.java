import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.PrintWriter;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;

/**
 * V13 service: the E8 service (light reads, reports, batch jobs; every request is in-flight work for the agent)
 * plus a product cache in front of a database (V13Db). The cache is the service's largest live object.
 *  - /api/product?id=N : Caffeine cache, DB on a miss
 *  - /api/items, /api/report, /api/batch : as E8 (batch is heavy work, admitted by the node agent)
 * Cache modes:
 *   fixed   : bounded at cachemb, not known to the agent (today's configuration)
 *   soft    : bounded at cachemb with soft values (the JDK's "let the GC decide")
 *   elastic : bounded at cachemb, registered as elastic memory (JvmosHints.Elastic): the node can move the bound
 * The cache starts warm: the hottest products (ranks of the load generator's Zipf order) up to warmmb.
 * Usage: V13Svc port=18101 db=19400 cache=fixed|soft|elastic cachemb=400 warmmb=400 mincachemb=16 delta=0.05
 *        keys=200000 out=PREFIX
 */
public class V13Svc {
    record Item(long id, String name, String category, double price, List<String> tags) { }
    record Product(long id, byte[] data) { }

    static final Map<String, String> A = new HashMap<>();
    static String s(String k, String d) { return A.getOrDefault(k, d); }
    static int i(String k, int d) { return Integer.parseInt(A.getOrDefault(k, "" + d)); }

    static final List<Item> catalogue = new ArrayList<>();
    static JvmosCache<Long, Product> cache;          // fixed, elastic
    static Cache<Long, Product> soft;                // soft
    static HttpClient http;
    static int dbPort;

    public static void main(String[] args) throws Exception {
        for (String a : args) { int e = a.indexOf('='); A.put(a.substring(0, e), a.substring(e + 1)); }
        int port = i("port", 18101); dbPort = i("db", 19400);
        String mode = s("cache", "fixed");
        long cacheBytes = (long) i("cachemb", 400) << 20;
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5))
                .executor(Executors.newVirtualThreadPerTaskExecutor()).build();

        var r = new Random(42);
        String[] cats = {"books", "music", "tools", "garden", "toys", "food", "sports", "office"};
        for (int k = 0; k < 300_000; k++)
            catalogue.add(new Item(k, "item-" + k + "-" + Long.toHexString(r.nextLong()), cats[k % cats.length],
                    r.nextInt(100_000) / 100.0, List.of("t" + r.nextInt(50), "t" + r.nextInt(50), "t" + r.nextInt(50))));

        if (mode.equals("soft")) {
            soft = Caffeine.newBuilder().maximumWeight(cacheBytes).weigher((Long k, Product p) -> weight(p))
                    .softValues().build();
        } else {
            cache = new JvmosCache<>("cache", cacheBytes, (long) i("mincachemb", 16) << 20,
                    Double.parseDouble(s("delta", "0.05")), V13Svc::weight);
            if (mode.equals("elastic")) JvmosHints.registerElastic(cache);
        }
        // warm start: the hottest products (load generator: id = rank * 7919 mod keys), from the same bytes as the DB
        int keys = i("keys", 200_000);
        long warm = (long) i("warmmb", 400) << 20, filled = 0;
        long ranks = 0;
        for (; ranks < keys && filled < warm; ranks++) filled += weight(new Product(0, V13Db.product(ranks * 7919 % keys)));
        for (long rank = ranks - 1; rank >= 0; rank--) {          // coldest first: the hottest end up most recent
            long id = rank * 7919 % keys;
            var p = new Product(id, V13Db.product(id));
            if (soft != null) soft.put(id, p); else cache.put(id, p);
        }

        var srv = HttpServer.create(new InetSocketAddress(port), 256);
        var hint = JvmosHints.httpFilter();
        srv.createContext("/api/items", ex -> reply(ex, items(q(ex, "n", 50)))).getFilters().add(hint);
        srv.createContext("/api/report", ex -> reply(ex, report(q(ex, "kb", 2048)))).getFilters().add(hint);
        srv.createContext("/api/product", ex -> reply(ex, product(q(ex, "id", 0)))).getFilters().add(hint);
        srv.createContext("/api/batch", ex -> {
            int mb = q(ex, "mb", 300), secs = q(ex, "secs", 4);
            try {
                if (!JvmosHints.admitHeavy((long) mb << 20)) { ex.sendResponseHeaders(503, -1); ex.close(); return; }
                try { reply(ex, runBatch(mb, secs)); } finally { JvmosHints.exitHeavy(); }
            } catch (InterruptedException e) { ex.sendResponseHeaders(500, -1); ex.close(); }
        }).getFilters().add(hint);
        srv.setExecutor(Executors.newFixedThreadPool(64));
        srv.start();
        System.gc();
        System.out.println("JVMOS_APP_READY port=" + port + " cache=" + mode + " warm_mib=" + (filled >> 20)
                + " heap_used_mib=" + (ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed() >> 20));

        // timeline: the cache's size, bound, hit ratio and price every 2 s
        var out = new PrintWriter(Files.newBufferedWriter(Path.of(s("out", "v13svc") + ".cache.csv")), true);
        out.println("t_s,cache_mib,limit_mib,hit_ratio,miss_per_s,load_ms,cheap_mib,cost_ms_per_mib,hr_est_at_size,heap_used_mib,heap_committed_mib");
        long t0 = System.nanoTime();
        while (true) {
            Thread.sleep(2000);
            var h = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
            if (cache != null) {
                out.printf(Locale.ROOT, "%.1f,%d,%d,%.3f,%.1f,%.2f,%d,%.3f,%.3f,%d,%d%n", (System.nanoTime() - t0) / 1e9,
                        cache.bytes() >> 20, cache.limitBytes() >> 20, cache.hitRatioNow(), cache.missPerS(), cache.loadMs(),
                        cache.cheapBytes() >> 20, cache.costMsPerMib(), cache.hrAt(cache.bytes()), h.getUsed() >> 20, h.getCommitted() >> 20);
            } else {
                long b = soft.policy().eviction().orElseThrow().weightedSize().orElse(0);
                out.printf(Locale.ROOT, "%.1f,%d,%d,%.3f,%.1f,%.2f,0,0,0,%d,%d%n", (System.nanoTime() - t0) / 1e9,
                        b >> 20, cacheBytes >> 20, SOFT_HR(), 0.0, 0.0, h.getUsed() >> 20, h.getCommitted() >> 20);
            }
        }
    }

    // soft mode: hit ratio over the last interval from plain counters
    static final java.util.concurrent.atomic.LongAdder SREQ = new java.util.concurrent.atomic.LongAdder(), SMISS = new java.util.concurrent.atomic.LongAdder();
    static long sreq0, smiss0;
    static double SOFT_HR() {
        long r = SREQ.sum(), m = SMISS.sum();
        double hr = r > sreq0 ? 1 - (double) (m - smiss0) / (r - sreq0) : 0;
        sreq0 = r; smiss0 = m;
        return hr;
    }

    static int weight(Product p) { return p.data().length + 96; }

    static int q(HttpExchange ex, String k, int d) {
        String qs = ex.getRequestURI().getRawQuery();
        if (qs != null) for (String p : qs.split("&")) if (p.startsWith(k + "=")) return Integer.parseInt(p.substring(k.length() + 1));
        return d;
    }

    static void reply(HttpExchange ex, String body) throws java.io.IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(200, b.length);
        try (var o = ex.getResponseBody()) { o.write(b); }
    }

    static Product load(long id) {
        try {
            var resp = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + dbPort + "/get?id=" + id))
                    .timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() != 200) throw new IllegalStateException("db " + resp.statusCode());
            return new Product(id, resp.body());
        } catch (java.io.IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    static String product(long id) {
        Product p;
        if (soft != null) {
            SREQ.increment();
            p = soft.get(id, k -> { SMISS.increment(); return load(k); });
        } else {
            p = cache.get(id, (Function<Long, Product>) V13Svc::load);
        }
        long sum = 0;
        for (int k = 0; k < p.data().length; k += 256) sum += p.data()[k];
        return "{\"id\":" + id + ",\"bytes\":" + p.data().length + ",\"sum\":" + sum + "}";
    }

    static String items(int n) {
        var rnd = ThreadLocalRandom.current();
        var sb = new StringBuilder("[");
        for (int k = 0; k < n; k++) {
            Item it = catalogue.get(rnd.nextInt(catalogue.size()));
            sb.append(k == 0 ? "" : ",").append("{\"id\":").append(it.id()).append(",\"name\":\"").append(it.name())
              .append("\",\"category\":\"").append(it.category()).append("\",\"price\":").append(it.price()).append('}');
        }
        return sb.append(']').toString();
    }

    static String report(int kb) {
        var rnd = ThreadLocalRandom.current();
        var groups = new HashMap<String, List<String>>();
        long bytes = 0;
        while (bytes < kb * 1024L) {
            Item it = catalogue.get(rnd.nextInt(catalogue.size()));
            String line = it.id() + ";" + it.name() + ";" + it.price() + ";" + String.join(",", it.tags());
            groups.computeIfAbsent(it.category(), k -> new ArrayList<>()).add(line);
            bytes += 48 + 2L * line.length() + 16;
        }
        var summary = new TreeMap<String, Integer>();
        groups.forEach((k, v) -> summary.put(k, v.size()));
        return "{\"bytes\":" + bytes + ",\"groups\":" + summary.size() + "}";
    }

    static String runBatch(int mb, int secs) throws InterruptedException {
        var rows = new ArrayList<long[]>();
        long end = System.nanoTime() + secs * 1_000_000_000L;
        int chunks = mb * 8;
        long pauseMs = secs * 1000L / 2 / Math.max(1, chunks / 64);
        for (int k = 0; k < chunks; k++) {
            long[] c = new long[16 * 1024];
            for (int j = 0; j < c.length; j += 512) c[j] = k;
            rows.add(c);
            if (k % 64 == 63) Thread.sleep(pauseMs);
        }
        long rest = (end - System.nanoTime()) / 1_000_000;
        if (rest > 0) Thread.sleep(rest);
        long chk = 0;
        for (long[] c : rows) chk += c[0];
        return "batch mb=" + mb + " chk=" + chk + "\n";
    }
}
