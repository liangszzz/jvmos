package jkern.kernel;

import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

/**
 * Minimal Ethernet / ARP / IPv4 / TCP (server side) with HTTP/1.1 keep-alive dispatch, run to
 * completion on the kernel's packet loop. Enough for request/response services on a virtual link:
 * passive open, in-order receive (out-of-order data is dropped and re-ACKed), retransmission of
 * unacknowledged data after RTO, FIN in both directions, RST for unknown connections.
 */
final class NetStack {
    static final int MSS = 1460, WINDOW = 65535;
    static final long RTO_NS = 200_000_000L;
    final VirtioNet nic;
    final int ip; // host order
    final byte[] mac;
    final Map<Integer, Kernel.Service> services = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Long, Conn> conns = new HashMap<>();
    private final byte[] rxf = new byte[2048], txf = new byte[2048];
    long segsIn, segsOut, retransmits, resets, requests;

    NetStack(VirtioNet nic, int ip) { this.nic = nic; this.ip = ip; this.mac = nic.mac; }

    static final class Conn {
        final int rip, rport, lport; final byte[] rmac = new byte[6];
        final Kernel.Service svc;
        int state; // 1 SYN_RCVD, 2 ESTABLISHED, 3 LAST_ACK
        int rcvNxt, sndNxt, sndUna;
        final ByteBuf in = new ByteBuf(256);
        final ByteBuf unacked = new ByteBuf(256); // bytes [sndUna, sndNxt) (data only)
        long lastSend;
        boolean finSent;
        Conn(int rip, int rport, int lport, Kernel.Service svc) { this.rip = rip; this.rport = rport; this.lport = lport; this.svc = svc; }
    }

    static final class ByteBuf {
        byte[] b; int n;
        ByteBuf(int cap) { b = new byte[cap]; }
        void add(byte[] src, int off, int len) { ensure(n + len); System.arraycopy(src, off, b, n, len); n += len; }
        void ensure(int cap) { if (cap > b.length) b = java.util.Arrays.copyOf(b, Math.max(cap, b.length * 2)); }
        void drop(int k) { System.arraycopy(b, k, b, 0, n - k); n -= k; }
    }

    // ---------------------------------------------------------------- input
    void input(MemorySegment buf, int off, int len) {
        if (len > rxf.length) return;
        MemorySegment.copy(buf, JAVA_BYTE, off, rxf, 0, len);
        int type = u16(rxf, 12);
        if (type == 0x0806) arp(len);
        else if (type == 0x0800) ipv4(len);
    }

    private void arp(int len) {
        if (len < 42 || u16(rxf, 20) != 1 || i32(rxf, 38) != ip) return; // request for us
        byte[] f = txf;
        System.arraycopy(rxf, 22, f, 0, 6); // dst = sender mac
        System.arraycopy(mac, 0, f, 6, 6);
        p16(f, 12, 0x0806); p16(f, 14, 1); p16(f, 16, 0x0800); f[18] = 6; f[19] = 4; p16(f, 20, 2);
        System.arraycopy(mac, 0, f, 22, 6); p32(f, 28, ip);
        System.arraycopy(rxf, 22, f, 32, 10); // target = sender mac + ip
        nic.send(f, 42);
    }

    private void ipv4(int len) {
        int ihl = (rxf[14] & 15) * 4;
        if (rxf[23] != 6 || i32(rxf, 30) != ip) return; // TCP to us only
        int tot = u16(rxf, 16);
        int t = 14 + ihl;
        int src = i32(rxf, 26);
        int sport = u16(rxf, t), dport = u16(rxf, t + 2);
        int seq = i32(rxf, t + 4), ack = i32(rxf, t + 8);
        int doff = ((rxf[t + 12] >> 4) & 15) * 4, flags = rxf[t + 13] & 0x3f;
        int dlen = 14 + tot - t - doff;
        if (dlen < 0 || 14 + tot > len) return;
        segsIn++;
        long key = ((long) src << 32) | ((long) sport << 16) | dport;
        Conn c = conns.get(key);
        boolean syn = (flags & 2) != 0, ackf = (flags & 16) != 0, fin = (flags & 1) != 0, rst = (flags & 4) != 0;
        if (rst) { if (c != null) conns.remove(key); return; }
        if (c == null) {
            Kernel.Service svc = services.get(dport);
            if (syn && !ackf && svc != null) {
                c = new Conn(src, sport, dport, svc);
                System.arraycopy(rxf, 6, c.rmac, 0, 6);
                c.rcvNxt = seq + 1;
                c.sndUna = c.sndNxt = (int) System.nanoTime() * 7919;
                c.state = 1;
                conns.put(key, c);
                tcpSend(c, 0x12, c.sndNxt, null, 0, 0, true); // SYN|ACK with MSS
                c.sndNxt++;
            } else if (!rst) {
                resets++;
                byte[] mac6 = java.util.Arrays.copyOfRange(rxf, 6, 12);
                rawRst(src, mac6, dport, sport, ackf ? ack : 0, ackf ? 0 : seq + dlen + (syn ? 1 : 0) + (fin ? 1 : 0), !ackf);
            }
            return;
        }
        if (ackf && seqGt(ack, c.sndUna) && !seqGt(ack, c.sndNxt)) {
            int acked = ack - c.sndUna;
            if (c.state == 1) { c.state = 2; acked--; }
            int data = Math.min(acked, c.unacked.n);
            if (data > 0) c.unacked.drop(data);
            c.sndUna = ack;
            if (c.state == 3 && c.sndUna == c.sndNxt) { conns.remove(key); return; }
        }
        if (syn) { tcpSend(c, 0x10, c.sndNxt, null, 0, 0, false); return; } // duplicate SYN
        if (dlen > 0) {
            if (seq != c.rcvNxt) { tcpSend(c, 0x10, c.sndNxt, null, 0, 0, false); return; }
            c.in.add(rxf, t + doff, dlen);
            c.rcvNxt += dlen;
            if (!http(c)) tcpSend(c, 0x10, c.sndNxt, null, 0, 0, false);
        }
        if (fin && seq + dlen == c.rcvNxt && c.state == 2) {
            c.rcvNxt++;
            c.state = 3; c.finSent = true;
            tcpSend(c, 0x11, c.sndNxt, null, 0, 0, false); // FIN|ACK
            c.sndNxt++;
        }
    }

    /** Parse complete requests and answer them; returns true if anything was sent. */
    private boolean http(Conn c) {
        boolean sent = false;
        for (;;) {
            int end = find(c.in.b, c.in.n);
            if (end < 0) break;
            int sp1 = indexOf(c.in.b, 0, end, (byte) ' ');
            int sp2 = sp1 < 0 ? -1 : indexOf(c.in.b, sp1 + 1, end, (byte) ' ');
            String path = sp2 < 0 ? "/" : new String(c.in.b, sp1 + 1, sp2 - sp1 - 1, StandardCharsets.US_ASCII);
            c.in.drop(end + 4);
            requests++;
            byte[] body = c.svc.handle(path);
            byte[] resp = body == null
                    ? "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII)
                    : concat(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + body.length + "\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII), body);
            sendData(c, resp);
            sent = true;
        }
        return sent;
    }

    private void sendData(Conn c, byte[] data) {
        int off = 0;
        while (off < data.length) {
            int n = Math.min(MSS, data.length - off);
            c.unacked.add(data, off, n);
            tcpSend(c, 0x18, c.sndNxt, data, off, n, false); // PSH|ACK
            c.sndNxt += n;
            off += n;
        }
        c.lastSend = System.nanoTime();
    }

    /** Retransmit the oldest unacknowledged data of connections idle for RTO. */
    void timers(long now) {
        for (Conn c : conns.values()) {
            if (c.unacked.n > 0 && now - c.lastSend > RTO_NS) {
                int n = Math.min(MSS, c.unacked.n);
                tcpSend(c, 0x18, c.sndUna, c.unacked.b, 0, n, false);
                c.lastSend = now;
                retransmits++;
            } else if (c.state == 3 && c.unacked.n == 0 && now - c.lastSend > RTO_NS) {
                tcpSend(c, 0x11, c.sndNxt - 1, null, 0, 0, false);
                c.lastSend = now;
            }
        }
    }

    int connections() { return conns.size(); }

    // ---------------------------------------------------------------- output
    private void tcpSend(Conn c, int flags, int seq, byte[] data, int off, int len, boolean mssOpt) {
        int opt = mssOpt ? 4 : 0;
        byte[] f = txf;
        System.arraycopy(c.rmac, 0, f, 0, 6);
        System.arraycopy(mac, 0, f, 6, 6);
        p16(f, 12, 0x0800);
        int tcpLen = 20 + opt + len;
        ipHeader(f, 20 + tcpLen, c.rip);
        int t = 34;
        p16(f, t, c.lport); p16(f, t + 2, c.rport); p32(f, t + 4, seq); p32(f, t + 8, c.rcvNxt);
        f[t + 12] = (byte) (((20 + opt) / 4) << 4); f[t + 13] = (byte) flags;
        p16(f, t + 14, WINDOW); p16(f, t + 16, 0); p16(f, t + 18, 0);
        if (mssOpt) { f[t + 20] = 2; f[t + 21] = 4; p16(f, t + 22, MSS); }
        if (len > 0) System.arraycopy(data, off, f, t + 20 + opt, len);
        p16(f, t + 16, tcpChecksum(f, t, tcpLen, ip, c.rip));
        nic.send(f, 14 + 20 + tcpLen);
        segsOut++;
    }

    private void rawRst(int dst, byte[] dmac, int sport, int dport, int seq, int ackNo, boolean withAck) {
        byte[] f = txf;
        System.arraycopy(dmac, 0, f, 0, 6); System.arraycopy(mac, 0, f, 6, 6); p16(f, 12, 0x0800);
        ipHeader(f, 40, dst);
        int t = 34;
        p16(f, t, sport); p16(f, t + 2, dport); p32(f, t + 4, seq); p32(f, t + 8, ackNo);
        f[t + 12] = 0x50; f[t + 13] = (byte) (withAck ? 0x14 : 0x04);
        p16(f, t + 14, 0); p16(f, t + 16, 0); p16(f, t + 18, 0);
        p16(f, t + 16, tcpChecksum(f, t, 20, ip, dst));
        nic.send(f, 54);
    }

    private int ipId;
    private void ipHeader(byte[] f, int totLen, int dst) {
        f[14] = 0x45; f[15] = 0; p16(f, 16, totLen); p16(f, 18, ipId++); p16(f, 20, 0x4000);
        f[22] = 64; f[23] = 6; p16(f, 24, 0); p32(f, 26, ip); p32(f, 30, dst);
        p16(f, 24, checksum(f, 14, 20, 0));
    }

    static int tcpChecksum(byte[] f, int off, int len, int src, int dst) {
        long sum = (src >>> 16) + (src & 0xffff) + (dst >>> 16) + (dst & 0xffff) + 6 + len;
        return checksum(f, off, len, sum);
    }

    static int checksum(byte[] b, int off, int len, long sum) {
        int i = off, end = off + len;
        for (; i + 1 < end; i += 2) sum += ((b[i] & 0xff) << 8) | (b[i + 1] & 0xff);
        if (i < end) sum += (b[i] & 0xff) << 8;
        while ((sum >> 16) != 0) sum = (sum & 0xffff) + (sum >> 16);
        return (int) (~sum & 0xffff);
    }

    // ---------------------------------------------------------------- helpers
    static boolean seqGt(int a, int b) { return a - b > 0; }
    static int u16(byte[] b, int o) { return ((b[o] & 0xff) << 8) | (b[o + 1] & 0xff); }
    static int i32(byte[] b, int o) { return ((b[o] & 0xff) << 24) | ((b[o + 1] & 0xff) << 16) | ((b[o + 2] & 0xff) << 8) | (b[o + 3] & 0xff); }
    static void p16(byte[] b, int o, int v) { b[o] = (byte) (v >> 8); b[o + 1] = (byte) v; }
    static void p32(byte[] b, int o, int v) { b[o] = (byte) (v >> 24); b[o + 1] = (byte) (v >> 16); b[o + 2] = (byte) (v >> 8); b[o + 3] = (byte) v; }
    static int find(byte[] b, int n) {
        for (int i = 0; i + 3 < n; i++) if (b[i] == '\r' && b[i + 1] == '\n' && b[i + 2] == '\r' && b[i + 3] == '\n') return i;
        return -1;
    }
    static int indexOf(byte[] b, int from, int to, byte v) { for (int i = from; i < to; i++) if (b[i] == v) return i; return -1; }
    static byte[] concat(byte[] a, byte[] b) { byte[] r = java.util.Arrays.copyOf(a, a.length + b.length); System.arraycopy(b, 0, r, a.length, b.length); return r; }
    static int parseIp(String s) { String[] p = s.split("\\."); int v = 0; for (String x : p) v = (v << 8) | Integer.parseInt(x); return v; }
}
