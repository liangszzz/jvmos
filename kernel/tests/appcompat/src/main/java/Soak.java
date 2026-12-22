import java.lang.management.ManagementFactory;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.Pipe;
import java.nio.file.*;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Keeps doing everything that creates and destroys something in the platform, to find leaks and crashes. Argument: minutes.
 * Free memory is printed after a GC every 30 s; after the warm-up it has to stay level.
 */
public class Soak {
    static final AtomicLong CONNS = new AtomicLong(), FILES = new AtomicLong(), OTHER = new AtomicLong();
    static volatile Throwable failed;
    static volatile boolean stop;

    interface Step { void run(int i) throws Exception; }
    static Thread loop(String name, Step s) {
        return Thread.ofPlatform().daemon().name(name).start(() -> {
            try {
                for (int i = 0; !stop; i++) s.run(i);
            } catch (Throwable t) {
                failed = t;
                System.out.println("  FAIL " + name + ": " + t);
                t.printStackTrace(System.out);
            }
        });
    }

    public static void main(String[] args) throws Exception {
        int minutes = Integer.parseInt(args[0]);
        var ss = new ServerSocket(9100);
        Thread.ofVirtual().start(() -> {
            try {
                for (;;) {
                    var s = ss.accept();
                    Thread.ofVirtual().start(() -> { try (s) { s.getInputStream().transferTo(s.getOutputStream()); } catch (Exception e) { failed = e; } });
                }
            } catch (Exception e) { if (!stop) failed = e; }
        });
        byte[] data = new byte[700_000];
        new Random(1).nextBytes(data);
        Path d = Files.createDirectories(Path.of("/data/soak"));

        loop("tcp", i -> { // a new connection each time, small and large
            int n = i % 20 == 0 ? data.length : 1 + i % 3000;
            try (var s = new Socket("127.0.0.1", 9100)) {
                s.setSoTimeout(20_000);
                var w = Thread.ofVirtual().start(() -> { try { s.getOutputStream().write(data, 0, n); s.shutdownOutput(); } catch (Exception e) { failed = e; } });
                byte[] back = s.getInputStream().readAllBytes();
                w.join();
                if (!Arrays.equals(back, 0, back.length, data, 0, n)) throw new AssertionError("echo " + back.length + " of " + n);
            }
            CONNS.incrementAndGet();
            Thread.sleep(3);
        });
        loop("udp", i -> {
            try (var a = new DatagramSocket(); var b = new DatagramSocket()) {
                b.setSoTimeout(5000);
                a.send(new DatagramPacket(data, 1000, new InetSocketAddress("127.0.0.1", b.getLocalPort())));
                b.receive(new DatagramPacket(new byte[2000], 2000));
            }
            Thread.sleep(5);
        });
        loop("files", i -> {
            Path f = d.resolve("f" + i % 7), g = d.resolve("g" + i % 5);
            Files.write(f, Arrays.copyOf(data, 100 + i % 50_000));
            try (var c = FileChannel.open(f, StandardOpenOption.WRITE)) { c.force(false); }
            Files.move(f, g, StandardCopyOption.REPLACE_EXISTING);
            if (i % 3 == 0) Files.delete(g);
            FILES.incrementAndGet();
            Thread.sleep(5);
        });
        loop("mmap", i -> {
            Path f = d.resolve("map" + i % 3);
            try (var c = FileChannel.open(f, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                var m = c.map(FileChannel.MapMode.READ_WRITE, 0, 1 << 20);
                for (int k = 0; k < 16; k++) m.putInt((i * 4096 + k * 65536) % ((1 << 20) - 4), i);
                if (i % 10 == 0) c.truncate(1000);
            }
            if (i % 4 == 0) Files.delete(f);
            if (i % 50 == 0) System.gc(); // unmaps
            Thread.sleep(10);
        });
        loop("misc", i -> { // watch service, pipe, /proc, a platform thread, a subprocess that cannot start
            Path w = Files.createTempDirectory("w");
            try (var ws = FileSystems.getDefault().newWatchService()) {
                w.register(ws, StandardWatchEventKinds.ENTRY_CREATE);
                Files.writeString(w.resolve("x"), "x");
                if (ws.poll(10, java.util.concurrent.TimeUnit.SECONDS) == null) throw new AssertionError("no watch event");
            }
            Files.delete(w.resolve("x"));
            Files.delete(w);
            var p = Pipe.open();
            p.sink().write(ByteBuffer.wrap(data, 0, 100));
            p.source().read(ByteBuffer.allocate(100));
            p.sink().close(); p.source().close();
            Files.readString(Path.of("/proc/meminfo"));
            Files.readString(Path.of("/proc/self/status"));
            var t = new Thread(() -> { });
            t.start(); t.join();
            try { new ProcessBuilder("true").start(); } catch (java.io.IOException expected) { }
            OTHER.incrementAndGet();
            Thread.sleep(20);
        });

        var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        long end = System.nanoTime() + minutes * 60_000_000_000L;
        long baseline = 0, last = 0;
        for (int tick = 1; System.nanoTime() < end && failed == null; tick++) {
            Thread.sleep(30_000);
            System.gc();
            Thread.sleep(500);
            last = os.getFreeMemorySize() >> 20;
            if (tick == 4) baseline = last; // two minutes of warm-up: code cache, pools, heap sizing
            long rss = Files.readAllLines(Path.of("/proc/self/status")).stream().filter(l -> l.startsWith("VmRSS")).mapToLong(l -> Long.parseLong(l.replaceAll("\\D", "")) >> 10).sum();
            System.out.println("SOAK " + tick / 2.0 + " min: free " + last + " MiB (JVM resident " + rss + ", everything else " + ((os.getTotalMemorySize() >> 20) - last - rss) + "), " + CONNS.get() + " connections, " + FILES.get() + " files, " + OTHER.get() + " rounds of the rest");
        }
        stop = true;
        System.out.println((failed == null ? "  ok   " : "  FAIL ") + "no errors");
        System.out.println((baseline - last < 80 ? "  ok   " : "  FAIL ") + "free memory level after warm-up: " + baseline + " -> " + last + " MiB");
        System.out.println("FAILURES: " + ((failed == null ? 0 : 1) + (baseline - last < 80 ? 0 : 1)));
    }
}
