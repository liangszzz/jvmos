package jvmos.kernel;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Keeps the wall clock right with SNTP (RFC 4330). Servers: {@code -Djvmos.ntp=ip[:port],...}, else what DHCP offers.
 * The clock is stepped (not slewed): at start, then every ten minutes if it is off by more than 100 ms.
 * System.nanoTime() does not move.
 */
final class Sntp {
    private static final long EPOCH = 2_208_988_800L; // 1900 to 1970 in seconds
    record Server(int ip, int port) { }
    static volatile long lastOffsetMs, lastSync; // for the admin interface

    static List<Server> servers(List<Integer> fromDhcp) {
        List<Server> s = new ArrayList<>();
        for (String x : System.getProperty("jvmos.ntp", "").split(",")) {
            x = x.trim();
            if (x.isEmpty()) continue;
            int c = x.indexOf(':');
            try { s.add(new Server(NetStack.parseIp(c < 0 ? x : x.substring(0, c)), c < 0 ? 123 : Integer.parseInt(x.substring(c + 1)))); }
            catch (RuntimeException e) { Kernel.log("jvmos.ntp: bad server '" + x + "'"); }
        }
        if (s.isEmpty()) for (int ip : fromDhcp) s.add(new Server(ip, 123));
        return s;
    }

    /** Must be called after the packet loop has started. Returns after the first attempt. */
    static void start(NetStack net, List<Server> servers) {
        if (servers.isEmpty()) return;
        var first = new java.util.concurrent.CountDownLatch(1);
        Thread.ofPlatform().daemon().name("jvmos-ntp").start(() -> {
            boolean synced = false;
            for (;;) {
                for (Server s : servers) {
                    Long off = query(net, s);
                    if (off == null) continue;
                    if (!synced || Math.abs(off) > 100_000_000L) {
                        Sys.adjustClock(off);
                        Kernel.log("ntp: clock stepped by " + off / 1_000_000 + " ms (" + Dhcp.text(s.ip) + "), now " + Instant.now());
                    }
                    lastOffsetMs = off / 1_000_000;
                    lastSync = System.currentTimeMillis();
                    synced = true;
                    break;
                }
                first.countDown();
                try { Thread.sleep(synced ? 600_000 : 30_000); } catch (InterruptedException e) { return; }
            }
        });
        try { if (!first.await(3, TimeUnit.SECONDS)) Kernel.log("ntp: no answer yet, starting anyway"); } catch (InterruptedException e) { }
    }

    /** The server's time minus ours in ns, or null. */
    private static Long query(NetStack net, Server s) {
        var reply = new LinkedBlockingQueue<long[]>();
        long cookie = ThreadLocalRandom.current().nextLong();
        int[] port = { 0 };
        long[] t1 = { 0 };
        Kernel.post(() -> {
            port[0] = net.udpBind(0, (src, sport, d, off, len) -> {
                long t4 = now();
                if (src != s.ip || sport != s.port || len < 48 || (d[off] & 7) != 4 || d[off + 1] == 0 || i64(d, off + 24) != cookie) return;
                reply.add(new long[] { time(d, off + 32), time(d, off + 40), t4 });
            });
            byte[] m = new byte[48];
            m[0] = 0x23; // version 4, client
            for (int i = 0; i < 8; i++) m[40 + i] = (byte) (cookie >>> (56 - 8 * i));
            t1[0] = now();
            net.udpSend(port[0], s.ip, s.port, m, 0, m.length);
        });
        try {
            long[] r = reply.poll(2, TimeUnit.SECONDS);
            return r == null ? null : ((r[0] - t1[0]) + (r[1] - r[2])) / 2;
        } catch (InterruptedException e) {
            return null;
        } finally {
            Kernel.post(() -> net.udpUnbind(port[0]));
        }
    }

    private static long now() { Instant i = Instant.now(); return i.getEpochSecond() * 1_000_000_000L + i.getNano(); }
    private static long i64(byte[] b, int o) { long v = 0; for (int i = 0; i < 8; i++) v = v << 8 | (b[o + i] & 255); return v; }
    private static long time(byte[] b, int o) {
        long v = i64(b, o), sec = v >>> 32, frac = v & 0xffffffffL;
        if (sec < EPOCH) sec += 1L << 32; // after 2036
        return (sec - EPOCH) * 1_000_000_000L + ((frac * 1_000_000_000L) >>> 32);
    }
}
