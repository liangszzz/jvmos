package jvmos.sb;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.management.ManagementFactory;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * E8 service: the heap shape of a typical REST service.
 *  - long-lived: an in-memory catalogue cache (~80 MiB live, built at start-up)
 *  - /api/items   : light JSON reads (a few KiB of garbage per request)
 *  - /api/report  : heavier requests (builds `kb` KiB of short-lived objects, returns a summary)
 *  - /api/batch   : a batch job holding `mb` MiB live for `secs` s (import / export / recompute)
 * Every request is a unit of work for the jvmos agent (JvmosHints, looked up reflectively: no-op without agent).
 */
@SpringBootApplication
@RestController
public class SbApp {
    private static final Logger log = LoggerFactory.getLogger(SbApp.class);

    record Item(long id, String name, String category, double price, List<String> tags) { }

    private final List<Item> catalogue = new ArrayList<>();

    public static void main(String[] args) {
        SpringApplication.run(SbApp.class, args);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void ready() {
        var r = new Random(42);
        String[] cats = {"books", "music", "tools", "garden", "toys", "food", "sports", "office"};
        for (int i = 0; i < 300_000; i++) {
            catalogue.add(new Item(i, "item-" + i + "-" + Long.toHexString(r.nextLong()), cats[i % cats.length],
                    r.nextInt(100_000) / 100.0, List.of("t" + r.nextInt(50), "t" + r.nextInt(50), "t" + r.nextInt(50))));
        }
        System.gc();
        var h = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        System.out.println("JVMOS_APP_READY items=" + catalogue.size() + " heap_used_mib=" + (h.getUsed() >> 20)
                + " jvm_uptime=" + ManagementFactory.getRuntimeMXBean().getUptime() + "ms");
    }

    @GetMapping("/")
    public String root() {
        return "ok\n";
    }

    @GetMapping("/api/items")
    public List<Item> items(@RequestParam(defaultValue = "50") int n) {
        var rnd = ThreadLocalRandom.current();
        var out = new ArrayList<Item>(n);
        for (int i = 0; i < n; i++) out.add(catalogue.get(rnd.nextInt(catalogue.size())));
        return out;
    }

    @GetMapping("/api/report")
    public Map<String, Object> report(@RequestParam(defaultValue = "2048") int kb) {
        // group a random sample by category through temporary maps/strings: ~kb KiB of short-lived objects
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

    @GetMapping("/api/batch")
    public String batch(@RequestParam(defaultValue = "300") int mb, @RequestParam(defaultValue = "4") int secs)
            throws InterruptedException {
        if (!HintFilter.admitHeavy((long) mb << 20))                 // E10: the host may hold back heavy work under pressure
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "not admitted");
        try {
            return runBatch(mb, secs);
        } finally {
            HintFilter.exitHeavy();
        }
    }

    private String runBatch(int mb, int secs) throws InterruptedException {
        // e.g. an import/recompute job: mb MiB of records, built over the first half of secs, held to the end
        var rows = new ArrayList<long[]>();
        long end = System.nanoTime() + secs * 1_000_000_000L;
        int chunks = mb * 8;                          // 128 KiB chunks, below G1's humongous threshold
        long pauseMs = secs * 1000L / 2 / Math.max(1, chunks / 64);
        for (int i = 0; i < chunks; i++) {
            long[] c = new long[16 * 1024];
            for (int j = 0; j < c.length; j += 512) c[j] = i;   // touch every page
            rows.add(c);
            if (i % 64 == 63) Thread.sleep(pauseMs);
        }
        long rest = (end - System.nanoTime()) / 1_000_000;
        if (rest > 0) Thread.sleep(rest);
        long chk = 0;
        for (long[] c : rows) chk += c[0];
        return "batch mb=" + mb + " chk=" + chk + "\n";
    }

    @GetMapping("/api/exit")
    public void exit() {
        new Thread(() -> { try { Thread.sleep(100); } catch (InterruptedException ignored) { } System.exit(0); }).start();
    }

    /** Marks every request as in-flight work for the jvmos agent. */
    @Component
    static class HintFilter extends OncePerRequestFilter {
        private static final MethodHandle ENTER, EXIT, ADMIT, EXIT_HEAVY;
        static {
            MethodHandle en = null, ex = null, ad = null, eh = null;
            try {
                Class<?> c = Class.forName("JvmosHints", true, ClassLoader.getSystemClassLoader());
                var l = MethodHandles.publicLookup();
                en = l.findStatic(c, "enter", MethodType.methodType(void.class));
                ex = l.findStatic(c, "exit", MethodType.methodType(void.class));
                ad = l.findStatic(c, "admitHeavy", MethodType.methodType(boolean.class, long.class));
                eh = l.findStatic(c, "exitHeavy", MethodType.methodType(void.class));
                log.info("jvmos hints enabled");
            } catch (ReflectiveOperationException | LinkageError e) {
                log.info("jvmos hints not available: " + e);
            }
            ENTER = en; EXIT = ex; ADMIT = ad; EXIT_HEAVY = eh;
        }

        static boolean admitHeavy(long needBytes) throws InterruptedException {
            if (ADMIT == null) return true;
            try { return (boolean) ADMIT.invokeExact(needBytes); }
            catch (InterruptedException e) { throw e; }
            catch (Throwable t) { throw new IllegalStateException(t); }
        }

        static void exitHeavy() {
            if (EXIT_HEAVY == null) return;
            try { EXIT_HEAVY.invokeExact(); } catch (Throwable t) { throw new IllegalStateException(t); }
        }

        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                throws ServletException, IOException {
            if (ENTER == null) { chain.doFilter(req, res); return; }
            try { ENTER.invokeExact(); } catch (Throwable t) { throw new IllegalStateException(t); }
            try {
                chain.doFilter(req, res);
            } finally {
                try { EXIT.invokeExact(); } catch (Throwable t) { throw new IllegalStateException(t); }
            }
        }
    }
}
