import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.Iterator;
import java.util.concurrent.ThreadLocalRandom;

/** An echo server (one selector thread) beside a thread that makes garbage, for gc-test.sh: what do collections do to the
 *  network? -Dgc.live = MiB kept, -Dgc.rate = MiB allocated per second. */
public class GcProbe {
    static volatile Object sink;

    public static void main(String[] args) throws Exception {
        int live = Integer.getInteger("gc.live", 100), rate = Integer.getInteger("gc.rate", 200);
        byte[][] keep = new byte[live * 1024 * 2][]; // 512-byte objects: the work of a collection goes with their number
        for (int i = 0; i < keep.length; i++) keep[i] = new byte[496];
        Thread.ofPlatform().daemon().start(() -> {
            var r = ThreadLocalRandom.current();
            long next = System.nanoTime();
            for (;;) {
                for (int i = 0; i < rate * 2048 / 100; i++) { // one hundredth of a second's worth
                    byte[] b = new byte[496];
                    if ((i & 15) == 0) keep[r.nextInt(keep.length)] = b; else sink = b;
                }
                next += 10_000_000L;
                long wait = next - System.nanoTime();
                if (wait > 0) try { Thread.sleep(wait / 1_000_000L, (int) (wait % 1_000_000L)); } catch (InterruptedException e) { return; }
                else next = System.nanoTime();
            }
        });
        var sel = Selector.open();
        var server = ServerSocketChannel.open();
        server.bind(new InetSocketAddress(8080), 256);
        server.configureBlocking(false);
        server.register(sel, SelectionKey.OP_ACCEPT);
        System.out.println("PROBE ready");
        for (;;) {
            sel.select();
            for (Iterator<SelectionKey> it = sel.selectedKeys().iterator(); it.hasNext(); ) {
                var k = it.next();
                it.remove();
                try {
                    if (k.isValid() && k.isAcceptable()) {
                        SocketChannel c = server.accept();
                        if (c != null) { c.configureBlocking(false); c.register(sel, SelectionKey.OP_READ, ByteBuffer.allocateDirect(65536)); }
                        continue;
                    }
                    var c = (SocketChannel) k.channel();
                    var b = (ByteBuffer) k.attachment();
                    if (k.isValid() && k.isReadable() && c.read(b) < 0) { c.close(); continue; }
                    b.flip();
                    c.write(b);
                    b.compact();
                    k.interestOps(b.position() > 0 ? SelectionKey.OP_WRITE | (b.hasRemaining() ? SelectionKey.OP_READ : 0) : SelectionKey.OP_READ);
                } catch (java.io.IOException | java.nio.channels.CancelledKeyException e) {
                    try { k.channel().close(); } catch (java.io.IOException x) { }
                }
            }
        }
    }
}
