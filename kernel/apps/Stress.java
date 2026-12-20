import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.zip.CRC32;

/** SMP stress for jkern: parallel compute, GC churn, locks, file I/O through LKL, thread and
 *  mapping churn (mmap/munmap/mprotect -> TLB shootdown), timers, wait/notify. Prints PASS/FAIL. */
public class Stress {
    static final int T = Math.max(4, Runtime.getRuntime().availableProcessors() * 2);
    static int failures;
    static void check(boolean ok, String what) { if (!ok) { failures++; System.out.println("FAIL: " + what); } }
    static long ms(long t0) { return (System.nanoTime() - t0) / 1_000_000; }

    public static void main(String[] a) throws Exception {
        System.out.println("cpus=" + Runtime.getRuntime().availableProcessors() + " threads=" + T);
        int rounds = a.length > 0 ? Integer.parseInt(a[0]) : 1;
        for (int r = 0; r < rounds; r++) {
            long t0 = System.nanoTime();
            compute(); long c = ms(t0); t0 = System.nanoTime();
            gcChurn(); long g = ms(t0); t0 = System.nanoTime();
            locks(); long l = ms(t0); t0 = System.nanoTime();
            files(); long f = ms(t0); t0 = System.nanoTime();
            mappings(); long m = ms(t0); t0 = System.nanoTime();
            threadChurn(); long th = ms(t0); t0 = System.nanoTime();
            pingPong(); long p = ms(t0); t0 = System.nanoTime();
            timers(); long ti = ms(t0);
            System.out.println("round " + r + ": compute " + c + " gc " + g + " locks " + l + " files " + f
                + " maps " + m + " threads " + th + " pingpong " + p + " timers " + ti + " ms");
        }
        System.out.println(failures == 0 ? "PASS" : "FAILED " + failures);
        System.exit(failures == 0 ? 0 : 1);
    }

    static void par(int n, Runnable... none) {}
    static void run(int n, java.util.function.IntConsumer body) throws Exception {
        Thread[] ts = new Thread[n];
        Throwable[] err = new Throwable[1];
        for (int i = 0; i < n; i++) { final int id = i; ts[i] = new Thread(() -> { try { body.accept(id); } catch (Throwable e) { err[0] = e; } }); ts[i].start(); }
        for (Thread t : ts) t.join();
        if (err[0] != null) { err[0].printStackTrace(); failures++; }
    }

    static void compute() throws Exception {
        long[] res = new long[T];
        run(T, id -> { long s = 0; for (int i = 0; i < 20_000_000; i++) s += (i ^ id) % 13; res[id] = s; });
        long ref = 0; for (int i = 0; i < 20_000_000; i++) ref += (i ^ 0) % 13;
        check(res[0] == ref, "compute result");
    }

    static void gcChurn() throws Exception {
        ConcurrentHashMap<Integer, byte[]> keep = new ConcurrentHashMap<>();
        run(T, id -> {
            Random rnd = new Random(id);
            for (int i = 0; i < 40_000; i++) {
                byte[] b = new byte[64 + rnd.nextInt(2048)];
                b[0] = (byte) i;
                if (i % 16 == 0) keep.put(id * 1_000_000 + (i % 512), b);
            }
        });
        check(keep.size() > 0, "gc churn kept");
        System.gc();
    }

    static void locks() throws Exception {
        final long[] counter = {0};
        AtomicLong atomic = new AtomicLong();
        Object mon = new Object();
        run(T, id -> { for (int i = 0; i < 200_000; i++) { synchronized (mon) { counter[0]++; } atomic.incrementAndGet(); } });
        check(counter[0] == T * 200_000L, "synchronized counter " + counter[0]);
        check(atomic.get() == T * 200_000L, "atomic counter");
    }

    static void files() throws Exception {
        Path dir = Path.of("/tmp/stress"); Files.createDirectories(dir);
        long[] crcs = new long[T];
        run(T, id -> {
            try {
                Path p = dir.resolve("f" + id);
                byte[] data = new byte[1 << 20]; new Random(id).nextBytes(data);
                CRC32 c = new CRC32(); c.update(data);
                for (int k = 0; k < 4; k++) { Files.write(p, data); byte[] back = Files.readAllBytes(p); CRC32 c2 = new CRC32(); c2.update(back); check(c2.getValue() == c.getValue(), "file crc " + id); }
                crcs[id] = c.getValue();
                Files.delete(p);
            } catch (Exception e) { throw new RuntimeException(e); }
        });
    }

    static void mappings() throws Exception {
        // direct buffers are mmap'ed/munmap'ed by the JVM allocator; every free is a TLB shootdown
        run(T, id -> {
            for (int i = 0; i < 300; i++) {
                ByteBuffer b = ByteBuffer.allocateDirect(256 * 1024 + (i % 7) * 4096);
                for (int o = 0; o < b.capacity(); o += 4096) b.put(o, (byte) (o ^ id));
                for (int o = 0; o < b.capacity(); o += 4096) if (b.get(o) != (byte) (o ^ id)) { failures++; System.out.println("FAIL: direct buffer content"); return; }
                b = null;
                if (i % 50 == 0) System.gc();
            }
        });
    }

    static void threadChurn() throws Exception {
        AtomicInteger done = new AtomicInteger();
        run(T, id -> {
            for (int i = 0; i < 60; i++) {
                Thread t = new Thread(done::incrementAndGet);
                t.start();
                try { t.join(); } catch (InterruptedException e) {}
            }
        });
        check(done.get() == T * 60, "thread churn " + done.get());
    }

    static void pingPong() throws Exception {
        SynchronousQueue<Integer> q1 = new SynchronousQueue<>(), q2 = new SynchronousQueue<>();
        Thread peer = new Thread(() -> { try { for (int i = 0; i < 20_000; i++) q2.put(q1.take() + 1); } catch (InterruptedException e) {} });
        peer.start();
        int v = 0;
        for (int i = 0; i < 20_000; i++) { q1.put(v); v = q2.take(); }
        peer.join();
        check(v == 20_000, "ping-pong " + v);
    }

    static void timers() throws Exception {
        ScheduledExecutorService ses = Executors.newScheduledThreadPool(4);
        AtomicInteger n = new AtomicInteger();
        CountDownLatch l = new CountDownLatch(200);
        long t0 = System.nanoTime();
        for (int i = 0; i < 200; i++) ses.schedule(() -> { n.incrementAndGet(); l.countDown(); }, 1 + i % 20, TimeUnit.MILLISECONDS);
        check(l.await(5, TimeUnit.SECONDS), "timers fired " + n.get());
        ses.shutdown();
        check(ms(t0) >= 19, "timers not early");
    }
}
