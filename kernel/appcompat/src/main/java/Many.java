import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Many connections held open at once, one virtual thread blocked in read() per end (the way Java 21 servers are written):
 * then traffic on them. Argument: the number of connections.
 */
public class Many {
    static boolean echo(SocketChannel c, ByteBuffer b) throws Exception {
        b.clear();
        while (b.hasRemaining()) if (c.read(b) < 0) return false;
        return true;
    }

    public static void main(String[] args) throws Exception {
        int n = Integer.parseInt(args[0]);
        var ss = ServerSocketChannel.open().bind(new InetSocketAddress(9200), 1024);
        Thread.ofVirtual().start(() -> {
            try {
                for (;;) {
                    var s = ss.accept();
                    Thread.ofVirtual().start(() -> {
                        var b = ByteBuffer.allocate(64);
                        try (s) { while (echo(s, b)) { b.flip(); while (b.hasRemaining()) s.write(b); } } catch (Exception e) { System.out.println("server: " + e); }
                    });
                }
            } catch (Exception e) { }
        });
        long t0 = System.nanoTime();
        var all = new ArrayList<SocketChannel>();
        var addr = new InetSocketAddress("127.0.0.1", 9200);
        for (int i = 0; i < n; i++) all.add(SocketChannel.open(addr));
        System.out.println("MANY " + n + " connections opened in " + (System.nanoTime() - t0) / 1_000_000 + " ms");
        var done = new CountDownLatch(n);
        var go = new CountDownLatch(1);
        for (var c : all)
            Thread.ofVirtual().start(() -> {
                var b = ByteBuffer.allocate(64);
                try {
                    go.await();
                    for (int r = 0; r < 3; r++) {
                        b.clear(); while (b.hasRemaining()) b.put((byte) r); b.flip();
                        while (b.hasRemaining()) c.write(b);
                        if (!echo(c, b)) return;
                    }
                    done.countDown();
                } catch (Exception e) { System.out.println("client: " + e); }
            });
        t0 = System.nanoTime();
        go.countDown();
        boolean ok = done.await(90, TimeUnit.SECONDS);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        System.out.println((ok ? "  ok   " : "  FAIL ") + (3 * (n - done.getCount())) + " of " + 3 * n + " round trips on " + n + " open connections in " + ms + " ms");
        for (var c : all) c.close();
        System.out.println("FAILURES: " + (ok ? 0 : 1));
        System.exit(0);
    }
}
