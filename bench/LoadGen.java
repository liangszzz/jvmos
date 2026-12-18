import java.io.PrintWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/**
 * E8 open-loop traffic generator (run as `java bench/LoadGen.java ...`).
 * The whole schedule is generated up front from a seed, so every policy sees exactly the same traffic;
 * requests are sent at their scheduled time whatever the latency of earlier ones (no coordinated omission).
 *
 * Per VM i (phase-shifted by i/N of the period):
 *   items  : rate = ITEMS_RPS * (1 + 0.6 sin(2πt/PERIOD + φ))      light JSON reads
 *   report : rate = REPORT_RPS * (1 + 0.6 sin(...)), kb=2048        ~2 MiB short-lived garbage each
 *   batch  : Poisson, mean gap BATCH_GAP s, mb ∈ [150,350], secs ∈ [4,8] (live while running), may overlap traffic
 *
 * Usage: LoadGen.java OUT_PREFIX DURATION_S PORT1 [PORT2 ...]
 *   product: V13, rate = PRODUCT_RPS (same sinusoid), id from a Zipf(ZIPF) over KEYS ranks, id = rank * 7919 mod KEYS
 *            (drawn from a separate random stream: the other schedules are the same with or without it)
 * Env: SEED (1), ITEMS_RPS (40), REPORT_RPS (5), BATCH_GAP (30), PERIOD (60), PRODUCT_RPS (0), KEYS (200000), ZIPF (0.9)
 * V18 phase shift: within [B_START, B_END) s the batch gap is BATCH_GAP_B and the product rate PRODUCT_RPS_B
 *   (unset: no phase B, the schedule is the same as before); V19: batch sizes in phase B from [BATCH_MB_MIN_B, BATCH_MB_MAX_B]
 * Output: OUT_PREFIX.req.csv (t_s,vm,kind,latency_ms,status) and a summary on stdout.
 */
public class LoadGen {
    record Req(double t, int vm, String kind, String path) { }

    static double env(String k, double d) {
        String v = System.getenv(k);
        return v == null ? d : Double.parseDouble(v);
    }

    public static void main(String[] a) throws Exception {
        String out = a[0];
        double dur = Double.parseDouble(a[1]);
        // each target: a port on 127.0.0.1, or host:port (K1: pod IPs)
        String[] ports = Arrays.stream(a, 2, a.length).map(s -> s.contains(":") ? s : "127.0.0.1:" + s).toArray(String[]::new);
        int n = ports.length;
        var rnd = new Random((long) env("SEED", 1));
        double itemsRps = env("ITEMS_RPS", 40), reportRps = env("REPORT_RPS", 5);
        double batchGap = env("BATCH_GAP", 30), period = env("PERIOD", 60);
        double bStart = env("B_START", -1), bEnd = env("B_END", -1);
        double batchGapB = env("BATCH_GAP_B", batchGap);
        int mbMinB = (int) env("BATCH_MB_MIN_B", 150), mbMaxB = (int) env("BATCH_MB_MAX_B", 350);

        // ---- schedule (thinning of a Poisson process for the sinusoidal rates) ----
        var sched = new ArrayList<Req>();
        for (int vm = 0; vm < n; vm++) {
            double phase = 2 * Math.PI * vm / n;
            for (String kind : List.of("items", "report")) {
                double base = kind.equals("items") ? itemsRps : reportRps, max = base * 1.6, t = 0;
                while (true) {
                    t += -Math.log(1 - rnd.nextDouble()) / max;
                    if (t >= dur) break;
                    double rate = base * (1 + 0.6 * Math.sin(2 * Math.PI * t / period + phase));
                    if (rnd.nextDouble() * max <= rate)
                        sched.add(new Req(t, vm, kind, kind.equals("items") ? "/api/items?n=50" : "/api/report?kb=2048"));
                }
            }
            double t = 3 + rnd.nextDouble() * batchGap;      // first batch somewhere in the first gap
            while (t < dur - 10) {
                boolean inB = t >= bStart && t < bEnd;
                int mb = inB ? mbMinB + rnd.nextInt(mbMaxB - mbMinB + 1) : 150 + rnd.nextInt(201), secs = 4 + rnd.nextInt(5);
                sched.add(new Req(t, vm, "batch", "/api/batch?mb=" + mb + "&secs=" + secs));
                t += -Math.log(1 - rnd.nextDouble()) * (t >= bStart && t < bEnd ? batchGapB : batchGap);
            }
        }
        double productRps = env("PRODUCT_RPS", 0), productRpsB = env("PRODUCT_RPS_B", productRps);
        if (productRps > 0) {                                  // V13: cache-backed reads, Zipf popularity
            int keys = (int) env("KEYS", 200_000);
            double zs = env("ZIPF", 0.9);
            double[] cdf = new double[keys];
            double acc = 0;
            for (int k = 0; k < keys; k++) { acc += Math.pow(k + 1, -zs); cdf[k] = acc; }
            var pr = new Random((long) env("SEED", 1) + 7);
            for (int vm = 0; vm < n; vm++) {
                double phase = 2 * Math.PI * vm / n, max = Math.max(productRps, productRpsB) * 1.6, t = 0;
                while (true) {
                    t += -Math.log(1 - pr.nextDouble()) / max;
                    if (t >= dur) break;
                    double rate = (t >= bStart && t < bEnd ? productRpsB : productRps) * (1 + 0.6 * Math.sin(2 * Math.PI * t / period + phase));
                    if (pr.nextDouble() * max > rate) continue;
                    int rank = Arrays.binarySearch(cdf, pr.nextDouble() * acc);
                    if (rank < 0) rank = -rank - 1;
                    sched.add(new Req(t, vm, "product", "/api/product?id=" + ((long) rank * 7919 % keys)));
                }
            }
        }
        sched.sort(Comparator.comparingDouble(Req::t));

        // ---- run ----
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .executor(Executors.newVirtualThreadPerTaskExecutor()).build();
        var results = new ConcurrentLinkedQueue<String>();
        var lat = new ConcurrentHashMap<String, List<Double>>();
        var errors = new ConcurrentHashMap<String, Integer>();
        var pending = new ArrayList<CompletableFuture<?>>();
        long t0 = System.nanoTime();
        for (Req r : sched) {
            long wait = (long) (r.t() * 1e9) - (System.nanoTime() - t0);
            if (wait > 0) Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
            long sent = System.nanoTime();
            var req = HttpRequest.newBuilder(URI.create("http://" + ports[r.vm()] + r.path()))
                    .timeout(Duration.ofSeconds(60)).build();
            pending.add(http.sendAsync(req, HttpResponse.BodyHandlers.discarding()).handle((resp, err) -> {
                // latency from the *scheduled* time: includes any delay in sending
                double ms = (System.nanoTime() - t0) / 1e6 - r.t() * 1000;
                int status = err != null ? -1 : resp.statusCode();
                String key = "vm" + (r.vm() + 1) + "," + r.kind();
                results.add("%.3f,vm%d,%s,%.1f,%d".formatted(r.t(), r.vm() + 1, r.kind(), ms, status));
                if (status == 200) lat.computeIfAbsent(r.kind(), k -> Collections.synchronizedList(new ArrayList<>())).add(ms);
                else errors.merge(r.kind(), 1, Integer::sum);
                return null;
            }));
        }
        try {
            CompletableFuture.allOf(pending.toArray(CompletableFuture[]::new)).get(70, TimeUnit.SECONDS);
        } catch (TimeoutException e) {   // requests still open after their own 60 s timeout: count as errors
            long open = pending.stream().filter(f -> !f.isDone()).count();
            errors.merge("unfinished", (int) open, Integer::sum);
            System.out.println("unfinished: " + open);
        }

        try (var w = new PrintWriter(Files.newBufferedWriter(Path.of(out + ".req.csv")))) {
            w.println("t_s,vm,kind,latency_ms,status");
            results.forEach(w::println);
        }
        for (String kind : List.of("items", "report", "batch", "product")) {
            if (kind.equals("product") && !lat.containsKey(kind) && !errors.containsKey(kind)) continue;
            var l = new ArrayList<>(lat.getOrDefault(kind, List.of()));
            Collections.sort(l);
            if (l.isEmpty()) { System.out.println(kind + ": no successful requests, errors=" + errors.getOrDefault(kind, 0)); continue; }
            System.out.printf("%s: n=%d err=%d p50=%.0f p95=%.0f p99=%.0f max=%.0f ms%n", kind, l.size(),
                    errors.getOrDefault(kind, 0), pct(l, 50), pct(l, 95), pct(l, 99), l.get(l.size() - 1));
        }
    }

    static double pct(List<Double> l, double p) {
        return l.get(Math.min(l.size() - 1, (int) Math.ceil(p / 100 * l.size()) - 1));
    }
}
