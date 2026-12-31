package jvmos.kernel;

import java.util.Objects;
import java.io.OutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.io.IOException;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.channels.spi.AbstractSelectableChannel;
import java.nio.channels.spi.AbstractSelectionKey;
import java.nio.channels.spi.AbstractSelector;
import java.nio.channels.spi.SelectorProvider;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@code java.nio} channels on top of the Java network stack ({@link NetStack}), so that unmodified
 * NIO servers (Tomcat, Netty, Jetty) run on it: {@code -Djava.nio.channels.spi.SelectorProvider=jvmos.kernel.NioProvider}.
 *
 * The stack is single threaded (the packet loop); application threads never touch it. They talk to it
 * through per-connection buffers and a command queue ({@link Kernel#post}):
 * <ul>
 * <li>receive: the loop moves bytes from the connection's receive buffer into a bounded {@code rx} buffer
 *     (128 KiB); what does not fit stays in the stack, so the advertised TCP window shrinks (back-pressure).
 *     A read that frees space asks the loop to pull more and to send a window update.</li>
 * <li>send: a write copies into a bounded {@code out} buffer (256 KiB); the loop moves it into the TCP send
 *     buffer as the windows allow and reports "writable" when the send buffer drains.</li>
 * <li>selectors compute readiness from this state; every state change bumps a version counter and wakes
 *     waiting selects and blocking calls.</li>
 * </ul>
 * Supported: server sockets (blocking and non-blocking accept), stream sockets accepted from them,
 * selectors (OP_ACCEPT/OP_READ/OP_WRITE), outgoing connections, datagram channels (UDP, {@link Dgram}).
 * {@code java.net.Socket}/{@code ServerSocket}/{@code DatagramSocket} sit on these channels through {@link SocketImpls}; pipes
 * are {@link Pipes}. 127.0.0.0/8 and 0.0.0.0 as a destination mean this machine (the stack's loopback).
 * IPv6 peers are handles to the stack ({@link Ipv6}).
 */
public final class NioProvider extends SelectorProvider {
    static final int RX_CAP = 128 * 1024, OUT_CAP = 256 * 1024;

    // ------------------------------------------------------------------ shared wakeup
    private static final Object LOCK = new Object();
    private static long version;

    static long version() { synchronized (LOCK) { return version; } }
    static final class Signal {
        private long n;
        synchronized long version() { return n; }
        synchronized void fire() { n++; notifyAll(); }
        synchronized void await(long seen, long ms) {
            if (n != seen) return;
            try { wait(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }
    static void signal() { synchronized (LOCK) { version++; LOCK.notifyAll(); } }
    /** Wait until the version differs from {@code v} (or the timeout, 0 = forever). */
    static void await(long v, long ms) {
        synchronized (LOCK) {
            if (version != v || Thread.currentThread().isInterrupted()) return;
            try { LOCK.wait(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    static NetStack net() { return Kernel.net; }

    // ---- what the main class (an ordinary application on the class path) may do ----
    // -Djvmos.main.grant=8080,9090  TCP ports it may bind (empty: none; property absent: unrestricted)
    // -Djvmos.main.quota=conns:N    concurrent TCP connections (more are refused with RST)
    static final java.util.Set<Integer> GRANT = parseGrant(System.getProperty("jvmos.main.grant"));
    static final int MAX_CONNS = parseConns(System.getProperty("jvmos.main.quota", ""));
    static final java.util.concurrent.atomic.AtomicInteger LIVE = new java.util.concurrent.atomic.AtomicInteger();
    static volatile long refusedByQuota, deniedBinds, deniedConnects;
    // -Djvmos.main.connect=10.0.2.2:18555,10.0.2.3:*  destinations the main class may connect to (ip:port, port may be *;
    // "*" alone: any; empty: none; property absent: unrestricted)
    static final java.util.Set<String> CONNECT = parseConnect(System.getProperty("jvmos.main.connect"));
    private static java.util.Set<String> parseConnect(String s) {
        if (s == null) return null;
        java.util.Set<String> r = new java.util.HashSet<>();
        for (String p : s.split(",")) if (!p.isBlank()) r.add(p.trim());
        return r;
    }
    static boolean connectAllowed(String ip, int port) {
        return CONNECT == null || CONNECT.contains("*") || CONNECT.contains(ip + ":" + port) || CONNECT.contains(ip + ":*");
    }
    private static java.util.Set<Integer> parseGrant(String s) {
        if (s == null) return null;
        java.util.Set<Integer> r = new java.util.HashSet<>();
        for (String p : s.split(",")) if (!p.isBlank()) r.add(Integer.parseInt(p.trim()));
        return r;
    }
    private static int parseConns(String s) {
        int n = 0;
        for (String kv : s.split(",")) {
            int c = kv.indexOf(':');
            if (c <= 0) continue;
            String k = kv.substring(0, c).trim();
            if (k.equals("conns")) n = Integer.parseInt(kv.substring(c + 1).trim());
            else if (!k.equals("store") && !k.equals("heap") && !k.equals("cpu")) Kernel.log("jvmos.main.quota: '" + k + "' is not enforced for the main class (only conns, store, heap and cpu are)");
        }
        return n;
    }

    // ---- optional event trace (-Djvmos.nio.trace=true): where does a request spend its time?
    static final boolean TRACE = Boolean.getBoolean("jvmos.nio.trace");
    private static final java.util.concurrent.ConcurrentLinkedQueue<String> TR = new java.util.concurrent.ConcurrentLinkedQueue<>();
    static void tr(String ev) { if (TRACE) TR.add(String.format("%d %s %s", System.nanoTime() / 1000, Thread.currentThread().getName(), ev)); }
    static {
        if (TRACE) Thread.ofPlatform().daemon().name("nio-trace").start(() -> {
            for (;;) {
                try { Thread.sleep(3000); } catch (InterruptedException e) { return; }
                int n = 0; String s;
                while ((s = TR.poll()) != null) { if (n++ < 400) Kernel.log("tr " + s); }
            }
        });
    }

    public NioProvider() { }

    public java.nio.channels.DatagramChannel openDatagramChannel() throws IOException { return new Dgram(this); }
    public java.nio.channels.DatagramChannel openDatagramChannel(ProtocolFamily family) throws IOException {
        supported(family);
        return new Dgram(this);
    }
    public ServerSocketChannel openServerSocketChannel(ProtocolFamily family) throws IOException { supported(family); return new Srv(this); }
    public SocketChannel openSocketChannel(ProtocolFamily family) throws IOException { supported(family); return new Sock(this); }
    private static void supported(ProtocolFamily family) {
        if (family != null && family != StandardProtocolFamily.INET && family != StandardProtocolFamily.INET6)
            throw new UnsupportedOperationException("only IPv4 and IPv6");
    }
    public Pipe openPipe() throws IOException { return new Pipes(this); }

    /** The address the stack uses for a destination: this machine's own for loopback and "any". */
    static int stackIp(InetAddress a) {
        byte[] b = a.getAddress();
        if (a.isLoopbackAddress() || a.isAnyLocalAddress()) return Kernel.localIp;
        if (b.length == 4 && ((b[0] & 255) << 24 | (b[1] & 255) << 16 | (b[2] & 255) << 8 | b[3] & 255) == Kernel.shownIp) return Kernel.localIp;
        if (b.length == 16) return Ipv6.mine(b) ? Kernel.localIp : Ipv6.handle(b, false, Kernel.onLoop() ? net() : null); // 0 (table full): no route
        return ((b[0] & 255) << 24) | ((b[1] & 255) << 16) | ((b[2] & 255) << 8) | (b[3] & 255);
    }
    /** The same for something to be sent, on the packet loop: only there can the handle of an IPv6 peer that is gone be used again. */
    static int destination(InetAddress a, int stackIp) { return stackIp == Kernel.localIp || !(a instanceof java.net.Inet6Address) ? stackIp : stackIp(a); }
    /** Is there a next hop to this address? */
    static boolean routable(InetAddress a, int stackIp) {
        if (stackIp == Kernel.localIp) return true;
        return a instanceof java.net.Inet6Address ? Ipv6.routable(a.getAddress()) : net().hasRoute(stackIp);
    }
    /** A peer as the application sees it: a connection from this machine comes from 127.0.0.1. */
    static InetSocketAddress peer(int ip, int port) { return addr(ip == Kernel.localIp ? 0x7f000001 : ip, port); }

    static long deadline(int ms) { return ms > 0 ? System.nanoTime() + ms * 1_000_000L : 0; }
    /** Milliseconds left until {@code deadline} (at least 1); 0 = no deadline; throws when it has passed. */
    static long remaining(long deadline, String what) throws SocketTimeoutException {
        if (deadline == 0) return 0;
        long ns = deadline - System.nanoTime();
        if (ns <= 0) throw new SocketTimeoutException(what + " timed out");
        return Math.max(1, ns / 1_000_000);
    }
    public AbstractSelector openSelector() throws IOException { return new Sel(this); }
    public ServerSocketChannel openServerSocketChannel() throws IOException { return new Srv(this); }
    public SocketChannel openSocketChannel() throws IOException { return new Sock(this); }

    interface Ready { int ready(int ops); }

    /** This machine's end of a connection with {@code peer}. */
    static InetSocketAddress local(int peer, int port) {
        if (!Ipv6.is(peer)) return addr(Kernel.shownIp, port);
        try { return new InetSocketAddress(InetAddress.getByAddress(Ipv6.shown(peer)), port); }
        catch (UnknownHostException e) { throw new IllegalStateException(e); }
    }
    static InetSocketAddress addr(int ip, int port) {
        if (Ipv6.is(ip)) return new InetSocketAddress(Ipv6.inet(ip), port);
        try { return new InetSocketAddress(InetAddress.getByAddress(new byte[] { (byte) (ip >>> 24), (byte) (ip >>> 16), (byte) (ip >>> 8), (byte) ip }), port); }
        catch (UnknownHostException e) { throw new IllegalStateException(e); }
    }

    // ------------------------------------------------------------------ server socket
    static final class Srv extends ServerSocketChannel implements NetStack.Acceptor, Ready {
        final NioProvider prov;
        volatile int port = -1;
        int backlog = 128;
        private final ArrayDeque<Sock> q = new ArrayDeque<>();
        private ServerSocket adapter;
        private volatile boolean loopbackOnly; // bound to 127.x: connections from outside are refused
        private volatile boolean published;    // the container's launcher was told of the port

        Srv(NioProvider p) { super(p); prov = p; }

        public ServerSocketChannel bind(SocketAddress local, int backlog) throws IOException {
            if (!isOpen()) throw new ClosedChannelException();
            if (port >= 0) throw new AlreadyBoundException();
            int p = local == null ? 0 : ((InetSocketAddress) local).getPort();
            if (GRANT != null && !GRANT.contains(p) && Admin.binding != Thread.currentThread()) {
                deniedBinds++;
                Kernel.log("bind denied: port " + p + " is not granted to the application (granted: " + GRANT + ")");
                throw new BindException("Permission denied: port " + p + " is not granted");
            }
            if (p == 0) p = 20000 + (int) (System.nanoTime() % 20000);
            if (net().services.containsKey(p) || net().acceptors.putIfAbsent(p, this) != null) throw new BindException("Address already in use");
            this.backlog = Math.max(backlog > 0 ? backlog : 128, 1024); // like Linux's somaxconn: a burst of connections must not lose SYNs just because Tomcat asked for 100
            port = p;
            loopbackOnly = local instanceof InetSocketAddress ia && ia.getAddress() != null && ia.getAddress().isLoopbackAddress();
            if (!loopbackOnly) { Box.listening(true, "tcp", p); published = Admin.binding != Thread.currentThread(); }
            return this;
        }

        public SocketChannel accept() throws IOException { return accept(0L); }

        /** A blocking accept with a time limit (ServerSocket.setSoTimeout). */
        Sock acceptTimed(int ms) throws IOException { return accept(deadline(ms)); }

        private Sock accept(long until) throws IOException {
            for (;;) {
                if (!isOpen()) throw new ClosedChannelException();
                long v = version();
                Sock s;
                synchronized (q) { s = q.poll(); }
                if (s != null) return s;
                if (!isBlocking()) return null;
                await(v, remaining(until, "Accept"));
                if (Thread.interrupted()) { close(); throw new ClosedByInterruptException(); }
            }
        }

        // NetStack.Acceptor, called on the packet loop
        private boolean quotaHit;
        public boolean admit() {
            quotaHit = (MAX_CONNS > 0 && LIVE.get() >= MAX_CONNS) || Guard.pressure;
            if (quotaHit) { if (Guard.pressure) Guard.shed++; else refusedByQuota++; return false; }
            synchronized (q) { return q.size() < backlog; }
        }
        public boolean resetOnRefuse() { return quotaHit; }
        public NetStack.Listener accepted(NetStack.Conn c) { if (loopbackOnly && c.rip != Kernel.localIp) return null; c.pull = true; LIVE.incrementAndGet(); return new Sock(prov, c, this); }
        void offer(Sock s) { synchronized (q) { q.add(s); } signal(); }

        public int ready(int ops) { synchronized (q) { return (ops & SelectionKey.OP_ACCEPT) != 0 && !q.isEmpty() ? SelectionKey.OP_ACCEPT : 0; } }

        protected void implCloseSelectableChannel() {
            int p = port;
            if (p >= 0) net().acceptors.remove(p, this);
            if (published) Box.listening(false, "tcp", p);
            Sock[] left;
            synchronized (q) { left = q.toArray(new Sock[0]); q.clear(); }
            for (Sock s : left) Kernel.post(() -> net().abort(s.c));
            signal();
        }
        protected void implConfigureBlocking(boolean block) { }

        public SocketAddress getLocalAddress() throws IOException {
            if (!isOpen()) throw new ClosedChannelException();
            return port < 0 ? null : addr(loopbackOnly ? 0x7f000001 : Kernel.shownIp, port);
        }
        public <T> ServerSocketChannel setOption(SocketOption<T> name, T value) { return this; }
        @SuppressWarnings("unchecked")
        public <T> T getOption(SocketOption<T> name) {
            if (name == StandardSocketOptions.SO_RCVBUF) return (T) Integer.valueOf(65536);
            if (name == StandardSocketOptions.SO_REUSEADDR) return (T) Boolean.TRUE;
            return null;
        }
        public Set<SocketOption<?>> supportedOptions() { return Set.of(StandardSocketOptions.SO_RCVBUF, StandardSocketOptions.SO_REUSEADDR); }

        public synchronized ServerSocket socket() {
            if (adapter == null) {
                try {
                    Srv me = this;
                    adapter = new ServerSocket() {
                        private volatile int timeout;
                        public Socket accept() throws IOException {
                            if (me.port < 0) throw new SocketException("Socket is not bound yet");
                            if (!me.isBlocking()) throw new IllegalBlockingModeException();
                            return me.acceptTimed(timeout).socket();
                        }
                        public void bind(SocketAddress a) throws IOException { me.bind(a, 50); }
                        public void bind(SocketAddress a, int b) throws IOException { me.bind(a, b); }
                        public void setReceiveBufferSize(int n) { }
                        public int getReceiveBufferSize() { return 65536; }
                        public void setReuseAddress(boolean b) { }
                        public boolean getReuseAddress() { return true; }
                        public void setSoTimeout(int t) { timeout = t; }
                        public int getSoTimeout() { return timeout; }
                        public int getLocalPort() { return me.port; }
                        public InetAddress getInetAddress() { return me.port < 0 ? null : addr(Kernel.shownIp, me.port).getAddress(); }
                        public SocketAddress getLocalSocketAddress() { return me.port < 0 ? null : addr(Kernel.shownIp, me.port); }
                        public boolean isBound() { return me.port >= 0; }
                        public boolean isClosed() { return !me.isOpen(); }
                        public void close() throws IOException { me.close(); }
                        public ServerSocketChannel getChannel() { return me; }
                        public <T> ServerSocket setOption(SocketOption<T> n, T v) { return this; }
                        public void setPerformancePreferences(int a, int b, int c) { }
                    };
                } catch (IOException e) { throw new IllegalStateException(e); }
            }
            return adapter;
        }
    }

    // ------------------------------------------------------------------ connected stream socket
    static final class Sock extends SocketChannel implements NetStack.Listener, Ready {
        final NioProvider prov; volatile NetStack.Conn c; final Srv srv; // c is set later for outgoing connections
        volatile boolean connected, connecting; volatile InetSocketAddress remote;
        final NetStack.ByteBuf rx = new NetStack.ByteBuf(8192), out = new NetStack.ByteBuf(8192);
        volatile boolean eof, dead, error, closing, finSent, outShut, finPending;
        private final AtomicBoolean pokePending = new AtomicBoolean(), flushPending = new AtomicBoolean();
        private Socket adapter;
        /* Blocking reads, writes and connects wait on the channel they concern, not on the shared condition: with a thread per
           connection a shared one wakes thousands of threads for every segment. Selectors do wait on the shared one. */
        private final Signal sig = new Signal();
        void changed() { sig.fire(); if (isRegistered()) signal(); }

        Sock(NioProvider p, NetStack.Conn c, Srv s) {
            super(p); prov = p; this.c = c; srv = s; connected = true;
            if (Ipv6.is(c.rip)) remote = peer(c.rip, c.rport); // its handle is used again some time after the connection's end
        }
        /** The other end as the application sees it. */
        private InetSocketAddress far(NetStack.Conn t) { return Ipv6.is(t.rip) && remote != null ? remote : peer(t.rip, t.rport); }
        /** An outgoing connection, not yet connected. */
        Sock(NioProvider p) { super(p); prov = p; srv = null; counted.set(false); }

        // ---- packet-loop side (NetStack.Listener)
        public void connected(NetStack.Conn conn) { if (srv != null) srv.offer(this); else { connected = true; changed(); } }
        public void data(NetStack.Conn conn, byte[] d, int n) { }
        public void readable(NetStack.Conn conn) { pull(); }
        public void peerClosed(NetStack.Conn conn) { finPending = true; pull(); }
        private final AtomicBoolean counted = new AtomicBoolean(true);
        private void uncount() { if (counted.getAndSet(false)) LIVE.decrementAndGet(); }
        public void closed(NetStack.Conn conn, boolean err) {
            uncount();
            // the connection is about to be forgotten: take over everything received, also beyond what is normally buffered
            if (!err) synchronized (rx) { if (conn.in.n > 0) { rx.add(conn.in.b, conn.in.head, conn.in.n); conn.in.drop(conn.in.n); } }
            error = err; dead = true; changed();
        }
        public void writable(NetStack.Conn conn) { flushOut(); changed(); }

        private void pull() {
            boolean any = false;
            synchronized (rx) {
                while (c.in.n > 0 && rx.n < RX_CAP) {
                    int k = Math.min(c.in.n, RX_CAP - rx.n);
                    rx.add(c.in.b, c.in.head, k);
                    c.in.drop(k);
                    any = true;
                }
            }
            if (finPending && c.in.n == 0 && !eof) { eof = true; any = true; }
            if (any) { tr("pull"); changed(); }
        }

        void flushOut() {
            if (dead || !connected) return;
            boolean moved = false;
            synchronized (out) {
                while (out.n > 0 && c.snd.n < NetStack.SND_BUF_MAX / 2) {
                    int k = Math.min(out.n, 32768);
                    net().send(c, out.b, out.head, k);
                    out.drop(k);
                    moved = true;
                }
            }
            if ((closing || outShut) && !finSent && out.n == 0) { finSent = true; net().close(c); }
            if (moved) { tr("flushed"); changed(); }
        }

        private void requestPoke() { if (c != null && pokePending.compareAndSet(false, true)) Kernel.post(() -> { pokePending.set(false); net().poke(c); }); }
        private void requestFlush() { if (flushPending.compareAndSet(false, true)) Kernel.post(() -> { flushPending.set(false); flushOut(); }); }

        // ---- application side
        public int read(ByteBuffer dst) throws IOException { return read(dst, 0L); }

        /** A blocking read with a time limit (Socket.setSoTimeout). */
        int readTimed(ByteBuffer dst, int ms) throws IOException { return read(dst, deadline(ms)); }
        int available() { synchronized (rx) { return rx.n; } }
        int localPort() { return c == null ? 0 : c.lport; }

        /** A blocking connect with a time limit. */
        void connectTimed(SocketAddress to, int ms) throws IOException {
            long until = deadline(ms);
            configureBlocking(false);
            if (!connect(to))
                for (;;) {
                    long v = sig.version();
                    if (finishConnect()) break;
                    sig.await(v, remaining(until, "Connect"));
                    if (Thread.interrupted()) { close(); throw new ClosedByInterruptException(); }
                }
            configureBlocking(true);
        }

        private int read(ByteBuffer dst, long until) throws IOException {
            for (;;) {
                if (!isOpen()) throw new ClosedChannelException();
                if (!connected && !dead) throw new NotYetConnectedException();
                long v = sig.version();
                boolean fin = eof || dead, err = error; // sampled before rx: everything delivered before the flag is in rx
                int n;
                synchronized (rx) {
                    n = Math.min(rx.n, dst.remaining());
                    if (n > 0) { dst.put(rx.b, rx.head, n); rx.drop(n); }
                }
                if (n > 0) { tr("read " + n); requestPoke(); return n; }
                if (err) throw new IOException("Connection reset by peer");
                if (fin) return -1;
                if (!dst.hasRemaining() || !isBlocking()) return 0;
                sig.await(v, remaining(until, "Read"));
                if (Thread.interrupted()) { close(); throw new ClosedByInterruptException(); }
            }
        }

        public long read(ByteBuffer[] dsts, int off, int len) throws IOException {
            long total = 0;
            for (int i = off; i < off + len; i++) {
                if (!dsts[i].hasRemaining()) continue;
                int n = read(dsts[i]);
                if (n < 0) return total == 0 ? -1 : total;
                total += n;
                if (dsts[i].hasRemaining()) break;
            }
            return total;
        }

        public int write(ByteBuffer src) throws IOException {
            for (;;) {
                if (!isOpen()) throw new ClosedChannelException();
                if (!connected && !dead) throw new NotYetConnectedException();
                if (error || dead || outShut) throw new IOException("Broken pipe");
                long v = sig.version();
                int n;
                synchronized (out) {
                    n = Math.min(OUT_CAP - out.n, src.remaining());
                    if (n > 0) {
                        if (src.hasArray()) { out.add(src.array(), src.arrayOffset() + src.position(), n); src.position(src.position() + n); }
                        else { byte[] t = new byte[n]; src.get(t); out.add(t, 0, n); }
                    }
                }
                if (n > 0) { tr("write " + n); requestFlush(); return n; }
                if (!src.hasRemaining() || !isBlocking()) return 0;
                sig.await(v, 0);
                if (Thread.interrupted()) { close(); throw new ClosedByInterruptException(); }
            }
        }

        public long write(ByteBuffer[] srcs, int off, int len) throws IOException {
            long total = 0;
            for (int i = off; i < off + len; i++) {
                if (!srcs[i].hasRemaining()) continue;
                int n = write(srcs[i]);
                total += n;
                if (srcs[i].hasRemaining()) break;
            }
            return total;
        }

        public int ready(int ops) {
            int r = 0;
            if ((ops & SelectionKey.OP_CONNECT) != 0 && connecting && (connected || dead || error)) r |= SelectionKey.OP_CONNECT;
            if (!connected && !dead) return r;
            if ((ops & SelectionKey.OP_READ) != 0) { synchronized (rx) { if (rx.n > 0 || eof || dead || error) r |= SelectionKey.OP_READ; } }
            if ((ops & SelectionKey.OP_WRITE) != 0) { synchronized (out) { if (dead || error || out.n < OUT_CAP) r |= SelectionKey.OP_WRITE; } }
            return r;
        }

        protected void implCloseSelectableChannel() {
            closing = true;
            if (!connected && c != null) { Kernel.post(() -> { if (!connected) net().abort(c); }); changed(); return; } // still connecting: give up
            Kernel.post(this::flushOut);
            changed();
        }
        protected void implConfigureBlocking(boolean block) { }

        public SocketChannel shutdownInput() throws IOException { if (!isOpen()) throw new ClosedChannelException(); return this; }
        public SocketChannel shutdownOutput() throws IOException {
            if (!isOpen()) throw new ClosedChannelException();
            outShut = true;
            Kernel.post(this::flushOut);
            return this;
        }
        // established on the wire is not yet connected for the application: that is after finishConnect() (Netty relies on it)
        public boolean isConnected() { return isOpen() && connected && !connecting && !dead; }
        public boolean isConnectionPending() { return connecting; }

        public boolean connect(SocketAddress to) throws IOException {
            if (!isOpen()) throw new ClosedChannelException();
            if (connected) throw new AlreadyConnectedException();
            if (connecting) throw new ConnectionPendingException();
            if (!(to instanceof InetSocketAddress ia)) throw new UnsupportedAddressTypeException();
            if (ia.isUnresolved()) throw new UnresolvedAddressException(); // there is no DNS client
            byte[] a = ia.getAddress().getAddress();
            String ips = ia.getAddress().getHostAddress();
            if (!connectAllowed(ips, ia.getPort())) {
                deniedConnects++;
                Kernel.log("connect denied: " + ips + ":" + ia.getPort() + " is not granted to the application");
                throw new ConnectException("Permission denied: " + ips + ":" + ia.getPort() + " is not granted");
            }
            if (MAX_CONNS > 0 && LIVE.get() >= MAX_CONNS) { refusedByQuota++; throw new ConnectException("Connection quota exceeded"); }
            int port = ia.getPort(), own = stackIp(ia.getAddress());
            // nobody listens on this port in here: it may be another container of the pod
            boolean near = own == Kernel.localIp && !net().acceptors.containsKey(port) && !net().services.containsKey(port), six = a.length == 16 && ia.getAddress().isLoopbackAddress();
            int dst = near && six && Ipv6.neighbours != 0 ? Ipv6.neighbours : near && Box.NEIGHBOURS != 0 ? Box.NEIGHBOURS : own;
            boolean way = dst != own || routable(ia.getAddress(), own);
            remote = ia; connecting = true;
            LIVE.incrementAndGet(); counted.set(true);
            Kernel.post(() -> {
                int target = !way ? 0 : dst != own ? dst : destination(ia.getAddress(), own);
                NetStack.Conn cc = closing || target == 0 ? null : net().connect(target, port, this);
                if (cc == null) { error = true; dead = true; uncount(); changed(); return; } // no route, table full, or closed meanwhile
                cc.pull = true;
                c = cc;
            });
            if (!isBlocking()) return false;
            for (;;) {
                long v = sig.version();
                if (connected || dead) return finishConnect();
                sig.await(v, 0);
                if (Thread.interrupted()) { close(); throw new ClosedByInterruptException(); }
            }
        }

        public boolean finishConnect() throws IOException {
            if (!isOpen()) throw new ClosedChannelException();
            if (connected) { connecting = false; return true; }
            if (!connecting) throw new NoConnectionPendingException();
            for (;;) {
                long v = sig.version();
                if (connected) { connecting = false; return true; }
                if (dead || error) {
                    connecting = false;
                    close();
                    throw new ConnectException(c == null ? "Network is unreachable" : "Connection refused");
                }
                if (!isBlocking()) return false;
                sig.await(v, 0);
                if (Thread.interrupted()) { close(); throw new ClosedByInterruptException(); }
            }
        }
        public SocketChannel bind(SocketAddress local) throws IOException { throw new AlreadyBoundException(); }
        public SocketAddress getRemoteAddress() throws IOException { if (!isOpen()) throw new ClosedChannelException(); return remote != null ? remote : c == null ? null : peer(c.rip, c.rport); }
        public SocketAddress getLocalAddress() throws IOException { if (!isOpen()) throw new ClosedChannelException(); return c == null ? null : local(c.rip, c.lport); }
        public <T> SocketChannel setOption(SocketOption<T> name, T value) { return this; }
        @SuppressWarnings("unchecked")
        public <T> T getOption(SocketOption<T> name) {
            if (name == StandardSocketOptions.TCP_NODELAY || name == StandardSocketOptions.SO_KEEPALIVE) return (T) Boolean.FALSE;
            if (name == StandardSocketOptions.SO_RCVBUF || name == StandardSocketOptions.SO_SNDBUF) return (T) Integer.valueOf(65536);
            return null;
        }
        public Set<SocketOption<?>> supportedOptions() {
            return Set.of(StandardSocketOptions.TCP_NODELAY, StandardSocketOptions.SO_KEEPALIVE, StandardSocketOptions.SO_RCVBUF, StandardSocketOptions.SO_SNDBUF);
        }

        public synchronized Socket socket() {
            if (adapter == null) {
                try {
                    Sock me = this;
                    adapter = new Socket() {
                        private volatile int timeout;
                        public void connect(SocketAddress to) throws IOException { connect(to, 0); }
                        public void connect(SocketAddress to, int ms) throws IOException {
                            if (ms < 0) throw new IllegalArgumentException("timeout: " + ms);
                            if (!me.isBlocking()) throw new IllegalBlockingModeException();
                            me.connectTimed(to, ms);
                        }
                        private void usable() throws SocketException {
                            if (!me.isOpen()) throw new SocketException("Socket is closed");
                            if (!me.isConnected()) throw new SocketException("Socket is not connected");
                        }
                        public InputStream getInputStream() throws IOException {
                            usable();
                            return new InputStream() {
                                public int read() throws IOException {
                                    byte[] one = new byte[1];
                                    return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
                                }
                                public int read(byte[] b, int off, int len) throws IOException {
                                    Objects.checkFromIndexSize(off, len, b.length);
                                    if (!me.isBlocking()) throw new IllegalBlockingModeException();
                                    return len == 0 ? 0 : me.readTimed(ByteBuffer.wrap(b, off, len), timeout);
                                }
                                public int available() { return me.available(); }
                                public void close() throws IOException { me.close(); }
                            };
                        }
                        public OutputStream getOutputStream() throws IOException {
                            usable();
                            return new OutputStream() {
                                public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }
                                public void write(byte[] b, int off, int len) throws IOException {
                                    Objects.checkFromIndexSize(off, len, b.length);
                                    if (!me.isBlocking()) throw new IllegalBlockingModeException();
                                    for (var buf = ByteBuffer.wrap(b, off, len); buf.hasRemaining(); ) me.write(buf);
                                }
                                public void close() throws IOException { me.close(); }
                            };
                        }
                        public void setTcpNoDelay(boolean b) { }
                        public boolean getTcpNoDelay() { return false; }
                        public void setKeepAlive(boolean b) { }
                        public boolean getKeepAlive() { return false; }
                        public void setSoLinger(boolean on, int l) { }
                        public int getSoLinger() { return -1; }
                        public void setReuseAddress(boolean b) { }
                        public boolean getReuseAddress() { return false; }
                        public void setReceiveBufferSize(int n) { }
                        public int getReceiveBufferSize() { return 65536; }
                        public void setSendBufferSize(int n) { }
                        public int getSendBufferSize() { return 65536; }
                        public void setSoTimeout(int t) { timeout = t; }
                        public int getSoTimeout() { return timeout; }
                        public void setOOBInline(boolean b) { }
                        public boolean getOOBInline() { return false; }
                        public void setTrafficClass(int t) { }
                        public int getTrafficClass() { return 0; }
                        public InetAddress getInetAddress() { var t = me.c; return t != null ? me.far(t).getAddress() : me.remote == null ? null : ((InetSocketAddress) me.remote).getAddress(); }
                        public InetAddress getLocalAddress() { var t = me.c; return (t == null ? addr(0, 0) : local(t.rip, 0)).getAddress(); }
                        public int getPort() { var t = me.c; return t != null ? t.rport : me.remote == null ? 0 : ((InetSocketAddress) me.remote).getPort(); }
                        public int getLocalPort() { var t = me.c; return t == null ? -1 : t.lport; }
                        public SocketAddress getRemoteSocketAddress() { var t = me.c; return t == null ? me.remote : me.far(t); }
                        public SocketAddress getLocalSocketAddress() { var t = me.c; return t == null ? null : local(t.rip, t.lport); }
                        public boolean isConnected() { return me.isConnected(); }
                        public boolean isBound() { return true; }
                        public boolean isClosed() { return !me.isOpen(); }
                        public boolean isInputShutdown() { return false; }
                        public boolean isOutputShutdown() { return me.outShut; }
                        public void close() throws IOException { me.close(); }
                        public void shutdownInput() { }
                        public void shutdownOutput() throws IOException { me.shutdownOutput(); }
                        public SocketChannel getChannel() { return me; }
                        public <T> Socket setOption(SocketOption<T> n, T v) { return this; }
                    };
                } catch (Exception e) { throw new IllegalStateException(e); }
            }
            return adapter;
        }
    }


    // ------------------------------------------------------------------ datagram channel (UDP)
    static final int DG_QUEUE_BYTES = 128 * 1024, DG_QUEUE_MAX = 512, DG_INFLIGHT_MAX = 256;
    // -Djvmos.main.udp=N  UDP channels the main class may have open at once (default 64)
    static final int MAX_UDP = Integer.getInteger("jvmos.main.udp", 64);
    static final java.util.concurrent.atomic.AtomicInteger UDP_LIVE = new java.util.concurrent.atomic.AtomicInteger();
    static volatile long udpDroppedFull;

    /** Run {@code f} on the packet loop and wait for its result (an application thread must not touch the stack). */
    static <T> T onLoop(java.util.function.Supplier<T> f) throws IOException {
        Object[] box = new Object[2];
        Kernel.post(() -> {
            try { box[0] = f.get(); } catch (Throwable t) { box[1] = t; }
            synchronized (box) { box[1] = box[1] == null ? Boolean.TRUE : box[1]; box.notifyAll(); }
        });
        synchronized (box) {
            while (box[1] == null) {
                try { box.wait(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new ClosedByInterruptException(); }
            }
        }
        if (box[1] instanceof Throwable t) throw new IOException(t);
        @SuppressWarnings("unchecked") T r = (T) box[0];
        return r;
    }

    static final class Dgram extends java.nio.channels.DatagramChannel implements NetStack.Datagrams, Ready {
        /** {@code from}: the sender if it has an IPv6 address, whose handle may stand for another one by the time this is read. */
        record Pkt(int ip, int port, byte[] data, InetSocketAddress from) { }
        final NioProvider prov;
        private final ArrayDeque<Pkt> q = new ArrayDeque<>();
        private int qBytes;
        private volatile int lport; // 0: not bound
        private volatile boolean published; // the container's launcher was told of the port
        private volatile InetSocketAddress remote; // set when connected
        // multicast
        private final Set<Integer> joined = ConcurrentHashMap.newKeySet();
        private final List<Membership> memberships = new ArrayList<>();
        private volatile boolean reuse, mloop = true;
        private volatile int mttl = 1;
        private volatile NetworkInterface mif;

        public boolean member(int group) { return joined.contains(group); }

        private final class Membership extends MembershipKey {
            final InetAddress group; final NetworkInterface nif; volatile boolean valid = true;
            Membership(InetAddress g, NetworkInterface i) { group = g; nif = i; }
            public boolean isValid() { return valid && Dgram.this.isOpen(); }
            public void drop() {
                synchronized (memberships) {
                    if (!valid) return;
                    valid = false;
                    memberships.remove(this);
                    int g = stackIp(group);
                    if (joined.remove(g)) Kernel.post(() -> net().leaveGroup(g));
                }
            }
            public MembershipKey block(InetAddress source) { throw new UnsupportedOperationException("source filtering"); }
            public MembershipKey unblock(InetAddress source) { throw new UnsupportedOperationException("source filtering"); }
            public java.nio.channels.MulticastChannel channel() { return Dgram.this; }
            public InetAddress group() { return group; }
            public NetworkInterface networkInterface() { return nif; }
            public InetAddress sourceAddress() { return null; }
        }

        void reuse(boolean on) { reuse = on; }
        boolean reuse() { return reuse; }
        void multicastOptions(int ttl, boolean loop, NetworkInterface i) { mttl = ttl; mloop = loop; mif = i; }
        int multicastTtl() { return mttl; }
        boolean multicastLoop() { return mloop; }
        NetworkInterface multicastInterface() { return mif; }

        public MembershipKey join(InetAddress group, NetworkInterface interf) throws IOException {
            if (!isOpen()) throw new ClosedChannelException();
            if (group.getAddress().length != 4 || !group.isMulticastAddress()) throw new IllegalArgumentException("not an IPv4 multicast group: " + group);
            synchronized (memberships) {
                for (Membership m : memberships) if (m.group.equals(group)) return m;
                if (memberships.size() >= 64) throw new SocketException("too many multicast groups");
                ensureBound();
                int g = stackIp(group);
                joined.add(g);
                onLoop(() -> { net().joinGroup(g); return 0; });
                Membership m = new Membership(group, interf);
                memberships.add(m);
                return m;
            }
        }
        public MembershipKey join(InetAddress group, NetworkInterface interf, InetAddress source) { throw new UnsupportedOperationException("source filtering"); }

        private final java.util.concurrent.atomic.AtomicInteger inflight = new java.util.concurrent.atomic.AtomicInteger();

        Dgram(NioProvider p) throws IOException {
            super(p); prov = p;
            if (UDP_LIVE.incrementAndGet() > MAX_UDP) { UDP_LIVE.decrementAndGet(); throw new SocketException("Too many UDP channels (quota " + MAX_UDP + ")"); }
        }

        // ---- packet-loop side
        private volatile boolean loopbackOnly;
        private java.net.DatagramSocket adapter;
        public void datagram(int srcIp, int srcPort, byte[] d, int off, int len) {
            if (loopbackOnly && srcIp != Kernel.localIp) return;
            InetSocketAddress rm = remote;
            if (rm != null && (ipOf(rm) != srcIp || rm.getPort() != srcPort)) return; // connected: only the peer
            synchronized (q) {
                if (q.size() >= DG_QUEUE_MAX || qBytes + len > DG_QUEUE_BYTES) { udpDroppedFull++; return; }
                q.add(new Pkt(srcIp, srcPort, java.util.Arrays.copyOfRange(d, off, off + len), Ipv6.is(srcIp) ? peer(srcIp, srcPort) : null));
                qBytes += len;
            }
            signal();
        }

        static int ipOf(InetSocketAddress a) { return stackIp(a.getAddress()); }

        private static InetSocketAddress checkAddr(SocketAddress to) {
            if (!(to instanceof InetSocketAddress ia)) throw new UnsupportedAddressTypeException();
            if (ia.isUnresolved()) throw new UnresolvedAddressException();
            return ia;
        }

        private void allowed(InetSocketAddress ia) throws IOException {
            String ips = ia.getAddress().getHostAddress();
            if (!connectAllowed(ips, ia.getPort())) {
                deniedConnects++;
                Kernel.log("udp denied: " + ips + ":" + ia.getPort() + " is not granted to the application");
                throw new SocketException("Permission denied: " + ips + ":" + ia.getPort() + " is not granted");
            }
        }

        private synchronized void ensureBound() throws IOException {
            if (lport == 0) bind(null);
        }

        // ---- application side
        public synchronized java.nio.channels.DatagramChannel bind(SocketAddress local) throws IOException {
            if (!isOpen()) throw new ClosedChannelException();
            if (lport != 0) throw new AlreadyBoundException();
            int want = 0;
            if (local != null) {
                if (!(local instanceof InetSocketAddress ia)) throw new UnsupportedAddressTypeException();
                want = ia.getPort();
                loopbackOnly = ia.getAddress() != null && ia.getAddress().isLoopbackAddress();
            }
            if (want != 0 && GRANT != null && !GRANT.contains(want)) {
                deniedBinds++;
                Kernel.log("bind denied: udp port " + want + " is not granted to the application (granted: " + GRANT + ")");
                throw new BindException("Permission denied: port " + want + " is not granted");
            }
            final int w = want;
            boolean share = reuse && w != 0;
            int got = onLoop(() -> net().udpBind(w, this, share));
            if (got < 0) throw new BindException(w == 0 ? "No free UDP port" : "Address already in use");
            lport = got;
            if (w != 0 && !loopbackOnly) { published = true; Box.listening(true, "udp", w); }
            return this;
        }

        /** Take the next datagram; null if none and the channel is non-blocking. */
        private Pkt take() throws IOException { return take(0L, false); }

        /** For DatagramSocket: wait at most {@code ms} (0: forever), optionally leaving the datagram queued. */
        Pkt takeTimed(int ms, boolean peek) throws IOException { return take(deadline(ms), peek); }

        private Pkt take(long until, boolean peek) throws IOException {
            ensureBound();
            for (;;) {
                if (!isOpen()) throw new ClosedChannelException();
                long v = version();
                Pkt p;
                synchronized (q) { p = peek ? q.peek() : q.poll(); if (p != null && !peek) qBytes -= p.data.length; }
                if (p != null) return p;
                if (!isBlocking()) return null;
                await(v, remaining(until, "Receive"));
                if (Thread.interrupted()) { close(); throw new ClosedByInterruptException(); }
            }
        }

        public SocketAddress receive(ByteBuffer dst) throws IOException {
            Pkt p = take();
            if (p == null) return null;
            dst.put(p.data, 0, Math.min(dst.remaining(), p.data.length)); // the rest of a datagram that does not fit is discarded
            return p.from != null ? p.from : peer(p.ip, p.port);
        }

        public int send(ByteBuffer src, SocketAddress to) throws IOException {
            if (!isOpen()) throw new ClosedChannelException();
            InetSocketAddress ia = checkAddr(to);
            if (remote != null && !remote.equals(ia)) throw new AlreadyConnectedException();
            return sendTo(src, ia);
        }

        private int sendTo(ByteBuffer src, InetSocketAddress ia) throws IOException {
            allowed(ia);
            ensureBound();
            int dst = ipOf(ia), port = ia.getPort(), n = src.remaining();
            if (n > (Ipv6.is(dst) ? Ipv6.MAX_UDP_PAYLOAD : NetStack.MAX_UDP_PAYLOAD)) throw new SocketException("Message too long");
            if (!routable(ia.getAddress(), dst)) throw new SocketException("Network is unreachable");
            if (inflight.get() >= DG_INFLIGHT_MAX) return n; // like a full NIC queue: the datagram is lost
            byte[] d = new byte[n];
            src.get(d);
            inflight.incrementAndGet();
            int lp = lport, ttl = mttl;
            boolean loop = mloop;
            Kernel.post(() -> {
                inflight.decrementAndGet();
                // also when the channel is closed by now: send() has accepted the datagram, and the port is given back after this
                if (NetStack.multicast(dst)) net().udpMulticast(lp, dst, port, d, ttl, loop);
                else { int target = destination(ia.getAddress(), dst); if (target != 0) net().udpSend(lp, target, port, d, 0, d.length); }
            });
            return n;
        }

        public int read(ByteBuffer dst) throws IOException {
            if (remote == null) throw new NotYetConnectedException();
            Pkt p = take();
            if (p == null) return 0;
            int n = Math.min(dst.remaining(), p.data.length);
            dst.put(p.data, 0, n);
            return n;
        }
        public long read(ByteBuffer[] dsts, int off, int len) throws IOException {
            long total = 0;
            for (int i = off; i < off + len && total == 0; i++) total += read(dsts[i]);
            return total;
        }
        public int write(ByteBuffer src) throws IOException {
            if (!isOpen()) throw new ClosedChannelException();
            InetSocketAddress rm = remote;
            if (rm == null) throw new NotYetConnectedException();
            return sendTo(src, rm);
        }
        public long write(ByteBuffer[] srcs, int off, int len) throws IOException {
            long total = 0;
            for (int i = off; i < off + len; i++) total += write(srcs[i]);
            return total;
        }

        public java.nio.channels.DatagramChannel connect(SocketAddress to) throws IOException {
            if (!isOpen()) throw new ClosedChannelException();
            InetSocketAddress ia = checkAddr(to);
            if (remote != null) throw new AlreadyConnectedException();
            allowed(ia);
            ensureBound();
            remote = ia;
            synchronized (q) { q.removeIf(p -> p.ip != ipOf(ia) || p.port != ia.getPort()); qBytes = q.stream().mapToInt(p -> p.data.length).sum(); }
            return this;
        }
        public java.nio.channels.DatagramChannel disconnect() throws IOException { if (!isOpen()) throw new ClosedChannelException(); remote = null; return this; }
        public boolean isConnected() { return remote != null; }
        public SocketAddress getRemoteAddress() throws IOException { if (!isOpen()) throw new ClosedChannelException(); return remote; }
        public SocketAddress getLocalAddress() throws IOException { if (!isOpen()) throw new ClosedChannelException(); return lport == 0 ? null : addr(Kernel.shownIp, lport); }

        public int ready(int ops) {
            int r = 0;
            if ((ops & SelectionKey.OP_READ) != 0) { synchronized (q) { if (!q.isEmpty()) r |= SelectionKey.OP_READ; } }
            if ((ops & SelectionKey.OP_WRITE) != 0) r |= SelectionKey.OP_WRITE;
            return r;
        }

        protected void implCloseSelectableChannel() {
            int lp = lport;
            lport = 0;
            if (published) Box.listening(false, "udp", lp);
            UDP_LIVE.decrementAndGet();
            synchronized (memberships) {
                for (Membership m : memberships) m.valid = false;
                memberships.clear();
            }
            Kernel.post(() -> {
                for (int g : joined) net().leaveGroup(g);
                joined.clear();
                if (lp != 0) net().udpUnbind(lp, this);
            });
            signal();
        }
        protected void implConfigureBlocking(boolean block) { }

        public synchronized java.net.DatagramSocket socket() {
            if (adapter == null) {
                Dgram me = this;
                adapter = new java.net.DatagramSocket(new SocketImpls.Datagram(this)) {
                    // the channel is bound, connected and closed behind this view's back
                    @Override public boolean isBound() { return me.lport != 0; }
                    @Override public boolean isConnected() { return me.remote != null; }
                    @Override public boolean isClosed() { return !me.isOpen(); }
                    @Override public SocketAddress getLocalSocketAddress() { return me.lport == 0 ? null : addr(Kernel.shownIp, me.lport); }
                    @Override public int getLocalPort() { return me.lport; }
                    @Override public SocketAddress getRemoteSocketAddress() { return me.remote; }
                    @Override public java.nio.channels.DatagramChannel getChannel() { return me; }
                };
            }
            return adapter;
        }
        public <T> java.nio.channels.DatagramChannel setOption(SocketOption<T> name, T value) throws IOException {
            if (!isOpen()) throw new ClosedChannelException();
            if (name == StandardSocketOptions.SO_REUSEADDR || name == StandardSocketOptions.SO_REUSEPORT) reuse = (Boolean) value;
            else if (name == StandardSocketOptions.IP_MULTICAST_TTL) mttl = (Integer) value;
            else if (name == StandardSocketOptions.IP_MULTICAST_LOOP) mloop = (Boolean) value;
            else if (name == StandardSocketOptions.IP_MULTICAST_IF) mif = (NetworkInterface) value;
            return this;
        }
        @SuppressWarnings("unchecked")
        public <T> T getOption(SocketOption<T> name) throws IOException {
            if (name == StandardSocketOptions.SO_RCVBUF) return (T) Integer.valueOf(DG_QUEUE_BYTES);
            if (name == StandardSocketOptions.SO_SNDBUF) return (T) Integer.valueOf(65536);
            if (name == StandardSocketOptions.SO_REUSEADDR) return (T) Boolean.valueOf(reuse);
            if (name == StandardSocketOptions.SO_BROADCAST) return (T) Boolean.FALSE;
            if (name == StandardSocketOptions.IP_MULTICAST_TTL) return (T) Integer.valueOf(mttl);
            if (name == StandardSocketOptions.IP_MULTICAST_LOOP) return (T) Boolean.valueOf(mloop);
            if (name == StandardSocketOptions.IP_MULTICAST_IF) return (T) mif;
            return null;
        }
        public Set<SocketOption<?>> supportedOptions() {
            return Set.of(StandardSocketOptions.SO_RCVBUF, StandardSocketOptions.SO_SNDBUF, StandardSocketOptions.SO_REUSEADDR, StandardSocketOptions.SO_BROADCAST,
                    StandardSocketOptions.IP_MULTICAST_TTL, StandardSocketOptions.IP_MULTICAST_LOOP, StandardSocketOptions.IP_MULTICAST_IF);
        }
    }

    // ------------------------------------------------------------------ selector
    static final class Key extends AbstractSelectionKey {
        final Sel sel; final SelectableChannel ch; volatile int interest; volatile int ready;
        Key(Sel s, SelectableChannel c, int ops, Object att) { sel = s; ch = c; interest = ops; attach(att); }
        public SelectableChannel channel() { return ch; }
        public Selector selector() { return sel; }
        public int interestOps() { if (!isValid()) throw new CancelledKeyException(); return interest; }
        public SelectionKey interestOps(int ops) {
            if (!isValid()) throw new CancelledKeyException();
            if ((ops & ~ch.validOps()) != 0) throw new IllegalArgumentException();
            interest = ops;
            signal(); // a select that is waiting re-evaluates
            return this;
        }
        public int readyOps() { if (!isValid()) throw new CancelledKeyException(); return ready; }
    }

    static final class Sel extends AbstractSelector {
        private final Set<SelectionKey> keys = ConcurrentHashMap.newKeySet();
        private final Set<SelectionKey> selected = new HashSet<>();
        private volatile boolean woken;
        private boolean anyReady; // the last scan() found a ready channel, newly or not

        Sel(SelectorProvider p) { super(p); }

        public Set<SelectionKey> keys() { if (!isOpen()) throw new ClosedSelectorException(); return Collections.unmodifiableSet(keys); }
        public Set<SelectionKey> selectedKeys() { if (!isOpen()) throw new ClosedSelectorException(); return selected; }

        protected SelectionKey register(AbstractSelectableChannel ch, int ops, Object att) {
            if (!(ch instanceof Ready)) throw new IllegalSelectorException();
            Key k = new Key(this, ch, ops, att);
            keys.add(k);
            signal();
            return k;
        }

        public int selectNow() throws IOException { woken = false; return doSelect(-1); }
        public int select(long timeout) throws IOException { if (timeout < 0) throw new IllegalArgumentException(); return doSelect(timeout); }
        public int select() throws IOException { return doSelect(0); }
        public Selector wakeup() { woken = true; signal(); return this; }

        private void flushCancelled() {
            Set<SelectionKey> cancelled = cancelledKeys();
            synchronized (cancelled) {
                for (SelectionKey k : cancelled) { keys.remove(k); selected.remove(k); deregister((AbstractSelectionKey) k); }
                cancelled.clear();
            }
        }

        private int scan() {
            int n = 0;
            anyReady = false;
            for (SelectionKey sk : keys) {
                Key k = (Key) sk;
                if (!k.isValid()) continue;
                int r = ((Ready) k.ch).ready(k.interest);
                if (r == 0) continue;
                anyReady = true;
                if (selected.contains(k)) { int old = k.ready; if ((old | r) != old) { k.ready = old | r; n++; } }
                else { k.ready = r; selected.add(k); n++; }
            }
            return n;
        }

        /** timeout: -1 = do not wait, 0 = wait forever, >0 = milliseconds. */
        private int doSelect(long timeout) throws IOException {
            if (!isOpen()) throw new ClosedSelectorException();
            long deadline = timeout > 0 ? System.nanoTime() + timeout * 1_000_000L : 0;
            for (;;) {
                long v = version();
                flushCancelled();
                int n = scan();
                // like epoll (level-triggered): a channel that is ready ends the wait, also if its key was selected before and the
                // count is therefore 0
                if (n > 0 || anyReady || timeout < 0) { if (n > 0) tr("select " + n); return n; }
                if (woken) { woken = false; return 0; }
                if (Thread.currentThread().isInterrupted()) return 0;
                long wait = 0;
                if (timeout > 0) {
                    long rem = deadline - System.nanoTime();
                    if (rem <= 0) return 0;
                    wait = Math.max(1, rem / 1_000_000L);
                }
                await(v, wait);
                if (!isOpen()) throw new ClosedSelectorException();
            }
        }

        protected void implCloseSelector() throws IOException {
            wakeup();
            for (SelectionKey k : new HashSet<>(keys)) k.cancel();
            flushCancelled();
        }
    }
}
