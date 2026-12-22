package jkern.kernel;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

/**
 * DHCP client (RFC 2131), {@code -Djkern.ip=dhcp}. The first lease is taken on the bare NIC before the network stack exists
 * (there is no address to give it yet); renewals go through the stack as unicast UDP.
 * The address cannot change while the machine runs: if the server refuses a renewal or offers another one, that is logged.
 */
final class Dhcp {
    private static final int DISCOVER = 1, OFFER = 2, REQUEST = 3, ACK = 5, NAK = 6;

    record Lease(int ip, int mask, int gw, List<Integer> dns, List<Integer> ntp, int server, long leaseSec, long renewSec) { }

    private record Reply(int type, int yours, int mask, int gw, List<Integer> dns, List<Integer> ntp, int server, long lease, long t1) { }

    static Lease acquire(VirtioNet nic) throws IOException {
        int xid = ThreadLocalRandom.current().nextInt();
        for (int attempt = 0; attempt < 6; attempt++) {
            long wait = Math.min(8000, 1000L << attempt);
            Reply offer = exchange(nic, frame(nic.mac, message(nic.mac, xid, DISCOVER, 0, 0, 0)), xid, OFFER, wait);
            if (offer == null) continue;
            Reply ack = exchange(nic, frame(nic.mac, message(nic.mac, xid, REQUEST, 0, offer.yours, offer.server)), xid, ACK, wait);
            if (ack == null || ack.type == NAK) continue;
            return lease(ack);
        }
        throw new IOException("DHCP: no server answered");
    }

    private static Lease lease(Reply r) {
        long life = r.lease > 0 ? r.lease : 3600;
        long t1 = r.t1 > 0 && r.t1 < life ? r.t1 : life / 2;
        return new Lease(r.yours, r.mask != 0 ? r.mask : 0xffffff00, r.gw, r.dns, r.ntp, r.server, life, t1);
    }

    /** Send and wait for a reply of the given type (or a NAK); null after {@code ms}. */
    private static Reply exchange(VirtioNet nic, byte[] out, int xid, int want, long ms) {
        nic.send(out, out.length);
        nic.flushTx();
        Reply[] got = new Reply[1];
        long end = System.nanoTime() + ms * 1_000_000L;
        while (got[0] == null && System.nanoTime() < end) {
            nic.pollRx((MemorySegment buf, int off, int len) -> {
                if (len < 14 + 20 + 8 + 240) return;
                byte[] f = new byte[len];
                MemorySegment.copy(buf, JAVA_BYTE, off, f, 0, len);
                if (u16(f, 12) != 0x0800 || f[23] != 17) return;
                int udp = 14 + (f[14] & 15) * 4;
                if (udp + 8 + 240 > len || u16(f, udp + 2) != 68) return;
                Reply r = parse(f, udp + 8, Math.min(len - udp - 8, u16(f, udp + 4) - 8), xid, nic.mac);
                if (r != null && (r.type == want || r.type == NAK)) got[0] = r;
            });
            try { Thread.sleep(2); } catch (InterruptedException e) { break; }
        }
        return got[0];
    }

    /** The BOOTP message of length {@code n} at {@code b}, if it is a reply to us. */
    private static Reply parse(byte[] f, int b, int n, int xid, byte[] mac) {
        if (n < 240 || f[b] != 2 || i32(f, b + 4) != xid || i32(f, b + 236) != 0x63825363) return null;
        for (int i = 0; i < 6; i++) if (f[b + 28 + i] != mac[i]) return null;
        int type = 0, mask = 0, gw = 0, server = 0;
        long lease = 0, t1 = 0;
        List<Integer> dns = new ArrayList<>(), ntp = new ArrayList<>();
        for (int p = b + 240, end = b + n; p < end; ) {
            int code = f[p++] & 255;
            if (code == 255) break;
            if (code == 0) continue;
            if (p >= end) break;
            int len = f[p++] & 255;
            if (p + len > end) break;
            if (code == 53 && len >= 1) type = f[p];
            else if (code == 1 && len >= 4) mask = i32(f, p);
            else if (code == 3 && len >= 4) gw = i32(f, p);
            else if (code == 54 && len >= 4) server = i32(f, p);
            else if (code == 51 && len >= 4) lease = i32(f, p) & 0xffffffffL;
            else if (code == 58 && len >= 4) t1 = i32(f, p) & 0xffffffffL;
            else if (code == 6) for (int i = 0; i + 4 <= len; i += 4) dns.add(i32(f, p + i));
            else if (code == 42) for (int i = 0; i + 4 <= len; i += 4) ntp.add(i32(f, p + i));
            p += len;
        }
        return type == 0 ? null : new Reply(type, i32(f, b + 16), mask, gw, dns, ntp, server, lease, t1);
    }

    private static byte[] message(byte[] mac, int xid, int type, int ciaddr, int requested, int server) {
        byte[] m = new byte[300];
        m[0] = 1; m[1] = 1; m[2] = 6;
        p32(m, 4, xid);
        if (ciaddr == 0) m[10] = (byte) 0x80; // we cannot receive unicast yet: answer by broadcast
        p32(m, 12, ciaddr);
        System.arraycopy(mac, 0, m, 28, 6);
        p32(m, 236, 0x63825363);
        int p = 240;
        m[p++] = 53; m[p++] = 1; m[p++] = (byte) type;
        if (requested != 0) { m[p++] = 50; m[p++] = 4; p32(m, p, requested); p += 4; }
        if (server != 0) { m[p++] = 54; m[p++] = 4; p32(m, p, server); p += 4; }
        m[p++] = 55; m[p++] = 6; m[p++] = 1; m[p++] = 3; m[p++] = 6; m[p++] = 42; m[p++] = 51; m[p++] = 58;
        m[p] = (byte) 255;
        return m;
    }

    /** Broadcast Ethernet + IPv4 + UDP around a message, from 0.0.0.0. */
    private static byte[] frame(byte[] mac, byte[] m) {
        byte[] f = new byte[14 + 20 + 8 + m.length];
        for (int i = 0; i < 6; i++) f[i] = (byte) 255;
        System.arraycopy(mac, 0, f, 6, 6);
        p16(f, 12, 0x0800);
        f[14] = 0x45; p16(f, 16, f.length - 14); f[22] = 64; f[23] = 17; p32(f, 30, -1);
        int sum = 0;
        for (int i = 14; i < 34; i += 2) sum += u16(f, i);
        while (sum >>> 16 != 0) sum = (sum & 0xffff) + (sum >>> 16);
        p16(f, 24, ~sum & 0xffff);
        p16(f, 34, 68); p16(f, 36, 67); p16(f, 38, 8 + m.length); // UDP checksum 0: none
        System.arraycopy(m, 0, f, 42, m.length);
        return f;
    }

    /** Keep the lease (a daemon thread; the stack is touched on the packet loop only). */
    static void keep(NetStack net, byte[] mac, Lease first) {
        Thread.ofPlatform().daemon().name("jkern-dhcp").start(() -> {
            Lease l = first;
            long taken = System.nanoTime();
            var replies = new java.util.concurrent.LinkedBlockingQueue<Reply>();
            int[] xid = { 0 };
            Kernel.post(() -> net.udpBind(68, (src, sport, d, off, len) -> {
                Reply r = parse(d, off, len, xid[0], mac);
                if (r != null) replies.add(r);
            }));
            long test = Long.getLong("jkern.dhcp.renewSec", 0); // tests: renew this often whatever the server says
            try {
                for (;;) {
                    Thread.sleep((test > 0 ? test : l.renewSec) * 1000);
                    Reply r = null;
                    while (r == null) {
                        replies.clear();
                        Lease cur = l;
                        Kernel.post(() -> {
                            xid[0] = ThreadLocalRandom.current().nextInt();
                            byte[] m = message(mac, xid[0], REQUEST, cur.ip, 0, 0);
                            net.udpSend(68, cur.server, 67, m, 0, m.length);
                        });
                        r = replies.poll(5, java.util.concurrent.TimeUnit.SECONDS);
                        if (r == null) {
                            boolean expired = System.nanoTime() - taken > l.leaseSec * 1_000_000_000L;
                            Kernel.log("dhcp: no answer to the renewal" + (expired ? "; THE LEASE HAS EXPIRED" : ", trying again in a minute"));
                            Thread.sleep(60_000);
                        }
                    }
                    if (r.type == NAK || r.yours != l.ip) Kernel.log("dhcp: the server no longer grants this address; restart the machine to take another");
                    else {
                        l = lease(r);
                        taken = System.nanoTime();
                        Kernel.log("dhcp: lease renewed for " + l.leaseSec + " s");
                    }
                }
            } catch (InterruptedException e) { }
        });
    }

    static String text(int ip) { return (ip >>> 24) + "." + ((ip >>> 16) & 255) + "." + ((ip >>> 8) & 255) + "." + (ip & 255); }
    private static int u16(byte[] b, int o) { return ((b[o] & 255) << 8) | (b[o + 1] & 255); }
    private static int i32(byte[] b, int o) { return (u16(b, o) << 16) | u16(b, o + 2); }
    private static void p16(byte[] b, int o, int v) { b[o] = (byte) (v >> 8); b[o + 1] = (byte) v; }
    private static void p32(byte[] b, int o, int v) { p16(b, o, v >>> 16); p16(b, o + 2, v); }
}
