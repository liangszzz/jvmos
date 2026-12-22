package io.arbiter.arbiter.examples.sbapp;

import io.arbiter.arbiter.spring.boot.HeavyWork;
import io.arbiter.arbiter.spring.boot.ArbiterGate;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.lang.management.ManagementFactory;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The E8 service of the experiments (a REST service with a cache, light reads, reports and batch jobs), using the
 * arbiter starter. Compared to the experiment version: no -javaagent, no reflection; requests are marked as in-flight
 * work by the starter, and heavy work is declared with {@link HeavyWork} (fixed need) or {@link ArbiterGate} (need
 * known per request). 0.2: product reads go through a arbiter elastic cache ({@link ProductStore}).
 */
@SpringBootApplication
@EnableCaching
@RestController
public class SbApp {
    record Item(long id, String name, String category, double price, List<String> tags) { }

    private final List<Item> catalogue = new ArrayList<>();
    private final ArbiterGate gate;
    private final ProductStore products;

    public SbApp(ArbiterGate gate, ProductStore products) { this.gate = gate; this.products = products; }

    public static void main(String[] args) { SpringApplication.run(SbApp.class, args); }

    @EventListener(ApplicationReadyEvent.class)
    public void ready() {
        var r = new Random(42);
        String[] cats = {"books", "music", "tools", "garden", "toys", "food", "sports", "office"};
        for (int i = 0; i < 300_000; i++)
            catalogue.add(new Item(i, "item-" + i + "-" + Long.toHexString(r.nextLong()), cats[i % cats.length],
                    r.nextInt(100_000) / 100.0, List.of("t" + r.nextInt(50), "t" + r.nextInt(50), "t" + r.nextInt(50))));
        System.gc();
        System.out.println("ARBITER_APP_READY items=" + catalogue.size() + " heap_used_mib="
                + (ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed() >> 20));
    }

    @GetMapping("/api/items")
    public List<Item> items(@RequestParam(defaultValue = "50") int n) {
        var rnd = ThreadLocalRandom.current();
        var out = new ArrayList<Item>(n);
        for (int i = 0; i < n; i++) out.add(catalogue.get(rnd.nextInt(catalogue.size())));
        return out;
    }

    /** a product read through the elastic cache (0.2) */
    @GetMapping("/api/product")
    public String product(@RequestParam long id) throws InterruptedException { return products.product(id); }

    /** a heavier request: about kb KiB of short-lived objects (light work: never gated) */
    @GetMapping("/api/report")
    public Map<String, Object> report(@RequestParam(defaultValue = "2048") int kb) {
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
        return Map.of("bytes", bytes, "groups", summary);
    }

    /** a batch job whose memory need depends on the request: programmatic admission */
    @GetMapping("/api/batch")
    public String batch(@RequestParam(defaultValue = "300") int mb, @RequestParam(defaultValue = "4") int secs) throws Exception {
        return gate.call(mb, () -> runBatch(mb, secs));
    }

    /** a fixed-size nightly export: declarative admission */
    @HeavyWork(needMib = 200)
    @GetMapping("/api/export")
    public String export() throws InterruptedException { return runBatch(200, 4); }

    @ExceptionHandler(ArbiterGate.Rejected.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public String rejected(ArbiterGate.Rejected e) { return e.getMessage() + "\n"; }

    private String runBatch(int mb, int secs) throws InterruptedException {
        var rows = new ArrayList<long[]>();
        long end = System.nanoTime() + secs * 1_000_000_000L;
        int chunks = mb * 8;                          // 128 KiB chunks, below G1's humongous threshold
        long pauseMs = secs * 1000L / 2 / Math.max(1, chunks / 64);
        for (int i = 0; i < chunks; i++) {
            long[] c = new long[16 * 1024];
            for (int j = 0; j < c.length; j += 512) c[j] = i;
            rows.add(c);
            if (i % 64 == 63) Thread.sleep(pauseMs);
        }
        long rest = (end - System.nanoTime()) / 1_000_000;
        if (rest > 0) Thread.sleep(rest);
        long chk = 0;
        for (long[] c : rows) chk += c[0];
        return "batch mb=" + mb + " chk=" + chk + "\n";
    }
}
