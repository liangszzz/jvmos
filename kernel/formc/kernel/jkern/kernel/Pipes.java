package jkern.kernel;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.channels.spi.SelectorProvider;

/** {@code java.nio.channels.Pipe} in memory, selectable like the socket channels (same readiness signalling). */
final class Pipes extends Pipe {
    private static final int CAP = 64 * 1024;
    private final NetStack.ByteBuf buf = new NetStack.ByteBuf(4096);
    private volatile boolean readClosed, writeClosed;
    private final Source source;
    private final Sink sink;

    Pipes(SelectorProvider p) { source = new Source(p); sink = new Sink(p); }
    public SourceChannel source() { return source; }
    public SinkChannel sink() { return sink; }

    final class Source extends SourceChannel implements NioProvider.Ready {
        Source(SelectorProvider p) { super(p); }
        public int read(ByteBuffer dst) throws IOException {
            for (;;) {
                if (!isOpen()) throw new ClosedChannelException();
                long v = NioProvider.version();
                boolean end = writeClosed;
                int n;
                synchronized (buf) {
                    n = Math.min(buf.n, dst.remaining());
                    if (n > 0) { dst.put(buf.b, buf.head, n); buf.drop(n); }
                }
                if (n > 0) { NioProvider.signal(); return n; }
                if (end) return -1;
                if (!dst.hasRemaining() || !isBlocking()) return 0;
                NioProvider.await(v, 0);
                if (Thread.interrupted()) { close(); throw new ClosedByInterruptException(); }
            }
        }
        public long read(ByteBuffer[] d, int off, int len) throws IOException {
            for (int i = off; i < off + len; i++) if (d[i].hasRemaining()) return read(d[i]);
            return 0;
        }
        public long read(ByteBuffer[] d) throws IOException { return read(d, 0, d.length); }
        public int ready(int ops) { synchronized (buf) { return (ops & SelectionKey.OP_READ) != 0 && (buf.n > 0 || writeClosed) ? SelectionKey.OP_READ : 0; } }
        protected void implCloseSelectableChannel() { readClosed = true; NioProvider.signal(); }
        protected void implConfigureBlocking(boolean block) { }
    }

    final class Sink extends SinkChannel implements NioProvider.Ready {
        Sink(SelectorProvider p) { super(p); }
        public int write(ByteBuffer src) throws IOException {
            for (;;) {
                if (!isOpen()) throw new ClosedChannelException();
                if (readClosed) throw new IOException("Broken pipe");
                long v = NioProvider.version();
                int n;
                synchronized (buf) {
                    n = Math.min(CAP - buf.n, src.remaining());
                    if (n > 0) { byte[] t = new byte[n]; src.get(t); buf.add(t, 0, n); }
                }
                if (n > 0) { NioProvider.signal(); return n; }
                if (!src.hasRemaining() || !isBlocking()) return 0;
                NioProvider.await(v, 0);
                if (Thread.interrupted()) { close(); throw new ClosedByInterruptException(); }
            }
        }
        public long write(ByteBuffer[] s, int off, int len) throws IOException {
            long total = 0;
            for (int i = off; i < off + len; i++) {
                total += write(s[i]);
                if (s[i].hasRemaining()) break;
            }
            return total;
        }
        public long write(ByteBuffer[] s) throws IOException { return write(s, 0, s.length); }
        public int ready(int ops) { synchronized (buf) { return (ops & SelectionKey.OP_WRITE) != 0 && (buf.n < CAP || readClosed) ? SelectionKey.OP_WRITE : 0; } }
        protected void implCloseSelectableChannel() { writeClosed = true; NioProvider.signal(); }
        protected void implConfigureBlocking(boolean block) { }
    }
}
