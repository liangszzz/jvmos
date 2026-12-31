package jvmos.kernel;

import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.util.Random;

import static java.lang.foreign.ValueLayout.*;

/**
 * Runs NetStack on the host over a Linux tap device so that a real TCP stack (the host's) is the peer.
 * Used inside a throw-away network namespace by test/run-tcp-tests.sh. Not part of the kernel module.
 *   -Dtap=tap0 -Dip=10.77.0.2 -Dloss=0.0 -Dreorder=0.0 -Ddup=0.0 -Dfull=0.0 -Dduration=seconds
 * Service on port 8080: /size/N (N pseudo-random-pattern bytes), /stats (counters), /ok.
 */
public final class TapTest {
    static final Linker L = Linker.nativeLinker();
    static MethodHandle h(String n, FunctionDescriptor d) { return L.downcallHandle(L.defaultLookup().find(n).orElseThrow(), d); }
    static final MethodHandle OPEN = h("open", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT)),
            IOCTL = h("ioctl", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_LONG, ADDRESS)),
            READ = h("read", FunctionDescriptor.of(JAVA_LONG, JAVA_INT, ADDRESS, JAVA_LONG)),
            WRITE = h("write", FunctionDescriptor.of(JAVA_LONG, JAVA_INT, ADDRESS, JAVA_LONG)),
            POLL = h("poll", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, JAVA_INT));

    static int fd;
    static final Random rnd = new Random(42);
    static double loss = Double.parseDouble(System.getProperty("loss", "0")), reorder = Double.parseDouble(System.getProperty("reorder", "0")),
            dup = Double.parseDouble(System.getProperty("dup", "0")), full = Double.parseDouble(System.getProperty("full", "0"));
    static byte[] held; static int heldLen;
    static long dropped, reordered, duplicated;
    static final Arena arena = Arena.global();
    static final MemorySegment wbuf = arena.allocate(4096), rbuf = arena.allocate(4096), pfd = arena.allocate(8);

    static void rawWrite(byte[] f, int len) throws Throwable {
        MemorySegment.copy(f, 0, wbuf, JAVA_BYTE, 0, len);
        long r = (long) WRITE.invokeExact(fd, wbuf, (long) len);
        if (r != len) System.err.println("tap write " + r);
    }

    static boolean send(byte[] f, int len) {
        try {
            if (rnd.nextDouble() < full) return false; // no room in the ring
            if (rnd.nextDouble() < loss) { dropped++; return true; }
            byte[] c = java.util.Arrays.copyOf(f, len);
            if (held != null) { rawWrite(held, heldLen); held = null; }
            if (rnd.nextDouble() < reorder) { held = c; heldLen = len; reordered++; return true; }
            rawWrite(c, len);
            if (rnd.nextDouble() < dup) { rawWrite(c, len); duplicated++; }
            return true;
        } catch (Throwable t) { throw new RuntimeException(t); }
    }

    static byte[] body(int n) { byte[] b = new byte[n]; for (int i = 0; i < n; i++) b[i] = (byte) ((i % 251) * 131 + 7); return b; }

    // ---- outgoing connections, driven over HTTP by the test script: /dial/get/N, /dial/put/N, /dial/ip/PORT, /dial/result/ID
    static final java.util.Map<Integer, String> dialResults = new java.util.concurrent.ConcurrentHashMap<>();
    static int dialId;

    static byte[] dial(NetStack net, String path) {
        String[] p = path.split("/");
        if (p.length >= 4 && p[2].equals("result")) { String r = dialResults.get(Integer.parseInt(p[3])); return (r == null ? "{\"state\":\"running\"}" : r).getBytes(); }
        int id = ++dialId;
        String mode = p[2]; int n = Integer.parseInt(p[3]);
        int dst = NetStack.parseIp(p.length > 4 ? p[4] : "10.77.0.1"), port = p.length > 5 ? Integer.parseInt(p[5]) : 9000;
        final long[] got = { 0 }; final boolean[] bad = { false };
        NetStack.Conn c = net.connect(dst, port, new NetStack.Listener() {
            public void connected(NetStack.Conn c) {
                if (mode.equals("get")) { byte[] q = ("GET " + n + "\n").getBytes(); net.send(c, q, 0, q.length); }
                else if (mode.equals("put")) { byte[] q = ("PUT " + n + "\n").getBytes(); net.send(c, q, 0, q.length); byte[] b = body(n); net.send(c, b, 0, b.length); }
            }
            public void data(NetStack.Conn c, byte[] d, int len) {
                if (mode.equals("get")) { for (int i = 0; i < len; i++) if (d[i] != (byte) ((((got[0] + i) % 251) * 131) + 7)) bad[0] = true; }
                got[0] += len;
            }
            public void peerClosed(NetStack.Conn c) { net.close(c); }
            public void closed(NetStack.Conn c, boolean error) {
                dialResults.put(id, "{\"state\":\"closed\",\"error\":" + error + ",\"got\":" + got[0] + ",\"bad\":" + bad[0] + "}");
            }
        });
        if (c == null) return "{\"error\":\"table full\"}".getBytes();
        return ("{\"id\":" + id + "}").getBytes();
    }

    public static void main(String[] a) throws Throwable {
        String tap = System.getProperty("tap", "tap0");
        long duration = Long.getLong("duration", 60);
        try (Arena ar = Arena.ofConfined()) {
            fd = (int) OPEN.invokeExact(ar.allocateFrom("/dev/net/tun"), 2);
            MemorySegment ifr = ar.allocate(40);
            ifr.setString(0, tap);
            ifr.set(JAVA_SHORT, 16, (short) (0x0002 | 0x1000)); // IFF_TAP | IFF_NO_PI
            int r = (int) IOCTL.invokeExact(fd, 0x400454caL, ifr);
            if (r != 0) throw new IllegalStateException("TUNSETIFF failed " + r);
        }
        byte[] mac = { 0x02, 0, 0, 0, 0x77, 0x02 };
        NetStack net = new NetStack(TapTest::send, mac, NetStack.parseIp(System.getProperty("ip", "10.77.0.2")), System::nanoTime);
        net.services.put(8080, path -> {
            if (path.startsWith("/size/")) return body(Integer.parseInt(path.substring(6)));
            if (path.startsWith("/stats")) {
                return String.format("{\"segsIn\":%d,\"segsOut\":%d,\"retransmits\":%d,\"fast\":%d,\"timeouts\":%d,\"ooo\":%d,\"dup\":%d,\"probes\":%d,\"badcsum\":%d,\"conns\":%d,\"mem\":%d,\"resets\":%d,\"requests\":%d,\"opened\":%d,\"closed\":%d,\"refused\":%d,\"icmp\":%d,\"stalls\":%d,\"dropped\":%d,\"reordered\":%d}",
                        net.segsIn, net.segsOut, net.retransmits, net.fastRetransmits, net.timeouts, net.oooSegs, net.dupSegs, net.probes, net.badChecksum,
                        net.connections(), net.memory(), net.resets, net.requests, net.connsOpened, net.connsClosed, net.refused, net.icmpEchos, net.windowStalls, dropped, reordered).getBytes();
            }
            return "{\"ok\":1}".getBytes();
        });
        net.services.put(8081, path -> dial(net, path));
        System.out.println("TapTest ready on " + tap + " loss=" + loss + " reorder=" + reorder + " dup=" + dup);
        System.out.flush();
        long end = System.nanoTime() + duration * 1_000_000_000L, lastT = 0;
        byte[] f = new byte[4096];
        while (System.nanoTime() < end) {
            pfd.set(JAVA_INT, 0, fd); pfd.set(JAVA_SHORT, 4, (short) 1); pfd.set(JAVA_SHORT, 6, (short) 0);
            int p = (int) POLL.invokeExact(pfd, 1L, 1);
            if (p > 0) {
                for (;;) {
                    long n = (long) READ.invokeExact(fd, rbuf, 4096L);
                    if (n <= 0) break;
                    MemorySegment.copy(rbuf, JAVA_BYTE, 0, f, 0, (int) n);
                    net.inputFrame(f, (int) n);
                    pfd.set(JAVA_SHORT, 6, (short) 0);
                    if ((int) POLL.invokeExact(pfd, 1L, 0) <= 0) break;
                }
            }
            long now = System.nanoTime();
            if (now - lastT > 2_000_000L) { net.timers(now); lastT = now; if (held != null && rnd.nextInt(3) == 0) { rawWrite(held, heldLen); held = null; } }
            net.pump();
        }
        System.out.println("TapTest done");
    }
}
