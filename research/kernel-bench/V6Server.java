import java.io.*;
import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static java.lang.foreign.ValueLayout.*;

/**
 * V6: the same tiny HTTP/1.1 keep-alive service on two socket backends.
 *   jdk : java.net sockets of the kernel the JVM runs on (host, or the jvmos guest kernel)
 *   lkl : sockets of a Linux kernel linked into this JVM (LKL via FFM), on a host TAP device (form B)
 * GET /item?id=N -> small JSON from an in-memory catalogue. One platform thread per connection.
 *
 *   java V6Server jdk PORT
 *   java --enable-native-access=ALL-UNNAMED V6Server lkl PORT LIBLKL TAP IP/PREFIX
 * Prints "V6_READY <ms since JVM start>" when listening.
 */
public class V6Server {
    interface Conn { int read(byte[] b, int off, int len) throws Exception; void write(byte[] b, int len) throws Exception; void close() throws Exception; }
    interface Listener { Conn accept() throws Exception; }

    static final String[] NAMES = new String[10_000];
    static { for (int i = 0; i < NAMES.length; i++) NAMES[i] = "item-" + i + "-" + Integer.toHexString(i * 2654435761L > 0 ? i * 31 : i); }

    public static void main(String[] a) throws Throwable {
        int port = Integer.parseInt(a[1]);
        if (a[0].equals("lkl-ev")) { Lkl.eventLoops(a[2], a[3], a[4], port); return; }
        Listener l = a[0].equals("lkl") ? Lkl.listen(a[2], a[3], a[4], port) : jdk(port);
        System.out.println("V6_READY " + java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime() + " ms");
        while (true) {
            Conn c = l.accept();
            Thread.ofPlatform().daemon().start(() -> serve(c));
        }
    }

    static Listener jdk(int port) throws IOException {
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(port), 256);
        return () -> {
            Socket s = ss.accept(); s.setTcpNoDelay(true);
            InputStream in = s.getInputStream(); OutputStream out = s.getOutputStream();
            return new Conn() {
                public int read(byte[] b, int off, int len) throws IOException { return in.read(b, off, len); }
                public void write(byte[] b, int len) throws IOException { out.write(b, 0, len); out.flush(); }
                public void close() throws IOException { s.close(); }
            };
        };
    }

    /** Build the response for the request in in[from, end) into out at off; returns its length. */
    static int respond(byte[] in, int from, int end, byte[] out, int off) {
        // "GET /item?id=123 HTTP/1.1"
        int id = 0, p = indexOf(in, from, end, ID);
        if (p >= 0) for (p += 3; p < end && in[p] >= '0' && in[p] <= '9'; p++) id = id * 10 + (in[p] - '0');
        id = Math.floorMod(id, NAMES.length);
        String body = "{\"id\":" + id + ",\"name\":\"" + NAMES[id] + "\",\"price\":" + (id % 997) / 10.0 + "}";
        byte[] bb = body.getBytes(StandardCharsets.US_ASCII);
        byte[] hb = ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + bb.length + "\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(hb, 0, out, off, hb.length);
        System.arraycopy(bb, 0, out, off + hb.length, bb.length);
        return hb.length + bb.length;
    }
    static final byte[] ID = "id=".getBytes();

    static void serve(Conn c) {
        byte[] in = new byte[8192], out = new byte[1024];
        int have = 0;
        try {
            while (true) {
                int end;
                while ((end = headerEnd(in, have)) < 0) {
                    int n = c.read(in, have, in.length - have);
                    if (n <= 0) { if (have > 0 || DEBUG) System.err.println("V6: read returned " + n + " with " + have + " bytes buffered"); c.close(); return; }
                    have += n;
                }
                c.write(out, respond(in, 0, end, out, 0));
                System.arraycopy(in, end, in, 0, have - end);
                have -= end;
            }
        } catch (Exception e) {
            if (DEBUG) { System.err.println("V6: connection error: " + e); e.printStackTrace(); dumpTL(); }
            try { c.close(); } catch (Exception ignored) { }
        }
    }

    static final boolean DEBUG = Boolean.getBoolean("v6.debug");
    static void dumpTL() {
        try {
            Thread t = Thread.currentThread();
            java.lang.reflect.Field f = Thread.class.getDeclaredField("threadLocals"); f.setAccessible(true);
            Object m = f.get(t);
            String info = "null";
            if (m != null) {
                java.lang.reflect.Field tf = m.getClass().getDeclaredField("table"); tf.setAccessible(true);
                Object[] tab = (Object[]) tf.get(m);
                java.lang.reflect.Field sf = m.getClass().getDeclaredField("size"); sf.setAccessible(true);
                info = m.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(m)) + " table=" + (tab == null ? "null" : tab.length) + " size=" + sf.get(m);
            }
            System.err.println("V6: TL thread=" + t + " tid=" + t.threadId() + " threadLocals=" + info);
        } catch (Throwable x) { System.err.println("V6: dumpTL failed " + x); }
    }
    static int headerEnd(byte[] b, int n) { return headerEnd(b, 0, n); }
    static int headerEnd(byte[] b, int from, int n) {
        for (int i = from + 3; i < n; i++) if (b[i] == '\n' && b[i - 1] == '\r' && b[i - 2] == '\n' && b[i - 3] == '\r') return i + 1;
        return -1;
    }

    static int indexOf(byte[] b, int from, int n, byte[] s) {
        outer: for (int i = from; i + s.length <= n; i++) { for (int j = 0; j < s.length; j++) if (b[i + j] != s[j]) continue outer; return i; }
        return -1;
    }

    /** Form B: Linux kernels (LKL) inside this JVM through FFM. Each instance is a separate copy of liblkl.so
     *  (its own kernel, its own TAP and address); several instances = one kernel per core, connections sharded
     *  by the client across their addresses. */
    static final class Lkl {
        static final Linker L = Linker.nativeLinker();
        static final long NR_close = 57, NR_socket = 198, NR_bind = 200, NR_listen = 201, NR_accept = 202,
                NR_sendto = 206, NR_recvfrom = 207, NR_setsockopt = 208;
        final Arena A = Arena.global();
        final SymbolLookup lkl;
        final MethodHandle SYSCALL;

        Lkl(Path lib) {
            lkl = SymbolLookup.libraryLookup(lib, A);
            SYSCALL = fn("lkl_syscall", FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, ADDRESS));
        }

        MethodHandle fn(String n, FunctionDescriptor d, Linker.Option... o) {
            return L.downcallHandle(lkl.find(n).orElseThrow(() -> new IllegalStateException(n)), d, o);
        }

        long sys(MemorySegment p, long nr, long... args) throws Throwable {
            for (int i = 0; i < args.length; i++) p.setAtIndex(JAVA_LONG, i, args[i]);
            return (long) SYSCALL.invokeExact(nr, p);
        }

        static void check(long r, String w) { if (r < 0) throw new IllegalStateException(w + ": " + r); }

        /** lkl PORT LIB TAP[,TAP...] IP/PREFIX[,IP/PREFIX...]: one kernel per TAP, all accepting into one queue */
        static Listener listen(String lib, String taps, String cidrs, int port) throws Throwable {
            String[] t = taps.split(","), c = cidrs.split(",");
            var q = new java.util.concurrent.LinkedBlockingQueue<Conn>();
            for (int i = 0; i < t.length; i++) {
                Lkl k = new Lkl(copyOf(lib, i, t.length));
                Listener l = k.start(t[i], c[i], port);
                Thread.ofPlatform().daemon().name("accept-" + i).start(() -> {
                    try { while (true) q.put(l.accept()); } catch (Exception e) { e.printStackTrace(); }
                });
            }
            return q::take;
        }

        Listener start(String tap, String cidr, int port) throws Throwable {
            boot(tap, cidr);
            MemorySegment p = A.allocate(JAVA_LONG, 6);
            MemorySegment one = A.allocate(JAVA_INT); one.set(JAVA_INT, 0, 1);
            long srv = listenSocket(p, one, port, 0);
            return acceptor(p, one, srv);
        }

        static Path copyOf(String lib, int i, int n) throws IOException {
            if (n == 1) return Path.of(lib);   // a second dlopen of the same file would return the same kernel
            Path copy = Path.of(System.getProperty("java.io.tmpdir"), "liblkl-" + ProcessHandle.current().pid() + "-" + i + ".so");
            java.nio.file.Files.copy(Path.of(lib), copy, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            copy.toFile().deleteOnExit();
            return copy;
        }

        void boot(String tap, String cidr) throws Throwable {
            check((int) fn("lkl_init", FunctionDescriptor.of(JAVA_INT, ADDRESS)).invokeExact(lkl.find("lkl_host_ops").orElseThrow()), "init");
            MemorySegment nd = (MemorySegment) fn("lkl_netdev_tap_create", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT))
                    .invokeExact(A.allocateFrom(tap), 0);
            int netId = (int) fn("lkl_netdev_add", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS)).invokeExact(nd, MemorySegment.NULL);
            check(netId, "netdev_add");
            check((int) fn("lkl_start_kernel", FunctionDescriptor.of(JAVA_INT, ADDRESS), Linker.Option.firstVariadicArg(1))
                    .invokeExact(A.allocateFrom(System.getProperty("lkl.cmdline", "mem=64M loglevel=3"))), "start");
            int ifidx = (int) fn("lkl_netdev_get_ifindex", FunctionDescriptor.of(JAVA_INT, JAVA_INT)).invokeExact(netId);
            check((int) fn("lkl_if_up", FunctionDescriptor.of(JAVA_INT, JAVA_INT)).invokeExact(ifidx), "if_up");
            String[] ip = cidr.split("/");
            int addr = 0;
            for (String o : ip[0].split("\\.")) addr = addr << 8 | Integer.parseInt(o);
            check((int) fn("lkl_if_set_ipv4", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT))
                    .invokeExact(ifidx, Integer.reverseBytes(addr), Integer.parseInt(ip[1])), "set_ipv4");
        }

        long listenSocket(MemorySegment p, MemorySegment one, int port, int flags) throws Throwable {
            long srv = sys(p, NR_socket, 2, 1 | flags, 0); check(srv, "socket");
            sys(p, NR_setsockopt, srv, 1 /* SOL_SOCKET */, 2 /* SO_REUSEADDR */, one.address(), 4);
            MemorySegment sa = A.allocate(16);
            sa.set(JAVA_SHORT, 0, (short) 2);
            sa.set(JAVA_SHORT_UNALIGNED.withOrder(java.nio.ByteOrder.BIG_ENDIAN), 2, (short) port);
            check(sys(p, NR_bind, srv, sa.address(), 16), "bind");
            check(sys(p, NR_listen, srv, 256), "listen");
            return srv;
        }

        Listener acceptor(MemorySegment p, MemorySegment one, long srv) {
            return () -> {
                long fd;
                try { fd = sys(p, NR_accept, srv, 0, 0); } catch (Throwable t) { throw new Exception(t); }
                check(fd, "accept");
                try { sys(p, NR_setsockopt, fd, 6 /* IPPROTO_TCP */, 1 /* TCP_NODELAY */, one.address(), 4); } catch (Throwable t) { throw new Exception(t); }
                return new Conn() {
                    final Arena ar = Arena.ofShared();
                    final MemorySegment args = ar.allocate(JAVA_LONG, 6), buf = ar.allocate(8192);
                    public int read(byte[] b, int off, int len) throws Exception {
                        long n;
                        try { n = sys(args, NR_recvfrom, fd, buf.address(), Math.min(len, 8192), 0, 0, 0); } catch (Throwable t) { throw new Exception(t); }
                        if (n > 0) MemorySegment.copy(buf, JAVA_BYTE, 0, b, off, (int) n);
                        return (int) n;
                    }
                    public void write(byte[] b, int len) throws Exception {
                        MemorySegment.copy(b, 0, buf, JAVA_BYTE, 0, len);
                        int off = 0;
                        while (off < len) {
                            long n;
                            try { n = sys(args, NR_sendto, fd, buf.address() + off, len - off, 0, 0, 0); } catch (Throwable t) { throw new Exception(t); }
                            if (n <= 0) throw new IOException("send " + n);
                            off += (int) n;
                        }
                    }
                    public void close() throws Exception { try { sys(args, NR_close, fd); } catch (Throwable t) { throw new Exception(t); } }
                };
            };
        }

        static final long NR_epoll_create1 = 20, NR_epoll_ctl = 21, NR_epoll_pwait = 22, NR_accept4 = 242;
        static final int EAGAIN = -11, EPOLLIN = 1, SOCK_NONBLOCK = 0x800, MSG_DONTWAIT = 0x40, EV = 12; // packed epoll_event

        /** lkl-ev: one event-loop thread per kernel. epoll_pwait + non-blocking accept4/recv/send all from that
         *  one host thread, so a request never hands the LKL CPU between host threads. */
        static void eventLoops(String lib, String taps, String cidrs, int port) throws Throwable {
            String[] t = taps.split(","), c = cidrs.split(",");
            Thread[] th = new Thread[t.length];
            for (int i = 0; i < t.length; i++) {
                Lkl k = new Lkl(copyOf(lib, i, t.length));
                k.boot(t[i], c[i]);
                th[i] = Thread.ofPlatform().name("lkl-ev-" + i).start(() -> {
                    try { k.loop(port); } catch (Throwable e) { e.printStackTrace(); System.exit(1); }
                });
            }
            System.out.println("V6_READY " + java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime() + " ms");
            for (Thread x : th) x.join();
        }

        void loop(int port) throws Throwable {
            MemorySegment p = A.allocate(JAVA_LONG, 6), one = A.allocate(JAVA_INT);
            one.set(JAVA_INT, 0, 1);
            long srv = listenSocket(p, one, port, SOCK_NONBLOCK);
            long ep = sys(p, NR_epoll_create1, 0); check(ep, "epoll_create1");
            MemorySegment ev = A.allocate(EV * 256), buf = A.allocate(65536), obuf = A.allocate(65536);
            ctl(p, ep, 1 /* ADD */, srv);
            var bufs = new java.util.HashMap<Long, byte[]>();   // per-connection pending input
            var have = new java.util.HashMap<Long, Integer>();
            byte[] in = new byte[65536], out = new byte[65536];
            while (true) {
                long n = sys(p, NR_epoll_pwait, ep, ev.address(), 256, -1, 0, 8);
                if (n == -4) continue;   // EINTR
                check(n, "epoll_pwait");
                for (int e = 0; e < n; e++) {
                    long fd = ev.get(JAVA_LONG_UNALIGNED, (long) e * EV + 4);
                    if (fd == srv) {
                        long cfd;
                        while ((cfd = sys(p, NR_accept4, srv, 0, 0, SOCK_NONBLOCK)) >= 0) {
                            sys(p, NR_setsockopt, cfd, 6, 1, one.address(), 4);
                            ctl(p, ep, 1, cfd);
                            bufs.put(cfd, new byte[8192]); have.put(cfd, 0);
                        }
                        continue;
                    }
                    byte[] b = bufs.get(fd); int h = have.get(fd);
                    boolean closed = false;
                    while (true) {   // drain the socket
                        long r = sys(p, NR_recvfrom, fd, buf.address(), b.length - h, MSG_DONTWAIT, 0, 0);
                        if (r == EAGAIN) break;
                        if (r <= 0) { closed = true; break; }
                        MemorySegment.copy(buf, JAVA_BYTE, 0, b, h, (int) r);
                        h += (int) r;
                        if (h == b.length) break;
                    }
                    int from = 0, olen = 0, end;
                    while ((end = headerEnd(b, from, h)) >= 0) {   // answer every complete request (pipelining)
                        olen += respond(b, from, end, out, olen);
                        from = end;
                        if (olen > out.length - 1024) break;
                    }
                    if (olen > 0) {
                        MemorySegment.copy(out, 0, obuf, JAVA_BYTE, 0, olen);
                        int off = 0;
                        while (off < olen) {   // responses are small; a full send buffer is rare, so just retry
                            long w = sys(p, NR_sendto, fd, obuf.address() + off, olen - off, MSG_DONTWAIT, 0, 0);
                            if (w == EAGAIN) { Thread.onSpinWait(); continue; }
                            if (w <= 0) { closed = true; break; }
                            off += (int) w;
                        }
                    }
                    System.arraycopy(b, from, b, 0, h - from); h -= from;
                    if (closed) { sys(p, NR_close, fd); bufs.remove(fd); have.remove(fd); }
                    else have.put(fd, h);
                }
            }
        }

        MemorySegment ctlEv;
        void ctl(MemorySegment p, long ep, int op, long fd) throws Throwable {
            if (ctlEv == null) ctlEv = A.allocate(EV);
            MemorySegment e = ctlEv;
            e.set(JAVA_INT_UNALIGNED, 0, EPOLLIN);
            e.set(JAVA_LONG_UNALIGNED, 4, fd);
            check(sys(p, NR_epoll_ctl, ep, op, fd, e.address()), "epoll_ctl");
        }
    }
}
