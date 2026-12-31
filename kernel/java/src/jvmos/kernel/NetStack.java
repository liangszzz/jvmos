package jvmos.kernel;

import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

/**
 * Ethernet / ARP / IPv4 / ICMP echo / TCP (server side) with HTTP/1.1 dispatch, run to completion
 * on the kernel's packet loop (single threaded, no locks).
 *
 * TCP: passive open with MSS and window-scale negotiation; the full close state machine
 * (ESTABLISHED, CLOSE_WAIT, LAST_ACK, FIN_WAIT_1/2, CLOSING, TIME_WAIT); receive window with
 * out-of-order reassembly and duplicate ACKs; send side limited by the peer's window and a
 * congestion window (slow start, congestion avoidance, fast retransmit and NewReno fast
 * recovery, initial window 10); RFC 6298 RTT estimation with Karn's rule and exponential
 * backoff; retransmission by go-back-N after a timeout; zero-window probing; checksums verified;
 * bounded connection table (SYN backlog, idle reaping). Not implemented: SACK, timestamps,
 * delayed ACK, IP fragments (dropped). IPv6 frames are translated to and from this form by {@link Ipv6}.
 */
final class NetStack {
    /** Where frames go. Returns false if the link cannot take the frame right now (queue full). */
    interface Link { boolean send(byte[] frame, int len); }

    /** Largest IP packet the network carries (jvmos.mtu): overlay networks have less than 1500. */
    static final int MTU = Math.max(576, Math.min(1500, Integer.getInteger("jvmos.mtu", 1500)));
    static final int MSS = MTU - 40, RCV_BUF = 256 * 1024, RCV_WSCALE = 4, SND_BUF_MAX = 1 << 20, MAX_HEADER = 8192;
    static final int MAX_CONNS = Integer.getInteger("jvmos.tcp.maxConns", 65536), MAX_SYN_RCVD = 256, MAX_OOO_SEGS = 64, INIT_CWND_SEGS = 10;
    static final long MIN_RTO = 200_000_000L, MAX_RTO = 60_000_000_000L, INIT_RTO = 1_000_000_000L;
    /** The first probe of a closed window comes after a retransmission timeout, or sooner where the peer is known not to say that
     *  its window is open again: QEMU's user network. */
    static final long PROBE = Long.getLong("jvmos.tcp.probe.ms", MAX_RTO / 1_000_000) * 1_000_000;
    static final long TIME_WAIT_NS = 2_000_000_000L, IDLE_NS = 120_000_000_000L;
    static final long LONG_IDLE_NS = Long.getLong("jvmos.tcp.idleSec", 3600) * 1_000_000_000L;

    static final int SYN_SENT = 9;
    static final int SYN_RCVD = 1, ESTAB = 2, CLOSE_WAIT = 3, LAST_ACK = 4, FIN_WAIT_1 = 5, FIN_WAIT_2 = 6, CLOSING = 7, TIME_WAIT = 8;
    static final int FIN = 1, SYN = 2, RST = 4, PSH = 8, ACK = 16;

    final Link link;   // emit(): the wire, or back to ourselves
    private final Link wire;
    private final java.util.ArrayDeque<byte[]> looped = new java.util.ArrayDeque<>(); // frames addressed to ourselves
    static final int LOOP_MAX = 4096;
    final int ip; // host order
    final byte[] mac;
    final LongSupplier clock;
    final Map<Integer, Kernel.Service> services = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Long, Conn> conns = new HashMap<>();
    private final Set<Conn> wantOut = new LinkedHashSet<>(); // connections whose output was blocked by a full link
    private final byte[] rxf = new byte[2048], txf = new byte[2048];
    private int synRcvd;
    long segsIn, segsOut, retransmits, fastRetransmits, timeouts, resets, requests, oooSegs, dupSegs,
            badChecksum, dropped, refused, probes, icmpEchos, connsOpened, connsClosed, windowStalls;

    Ipv6 v6; // null: IPv4 only

    private boolean emit(byte[] f, int len) {
        if (len >= 34 && f[12] == 8 && f[13] == 0 && Ipv6.is(i32(f, 30))) {
            int n = v6 == null ? 0 : v6.output(f, len);
            return n == 0 || wire.send(v6.sent(), n);
        }
        if (len >= 34 && f[12] == 8 && f[13] == 0 && i32(f, 30) == ip) { // loopback: queued, handled by the packet loop
            if (looped.size() >= LOOP_MAX) return false;
            looped.add(java.util.Arrays.copyOf(f, len));
            return true;
        }
        return wire.send(f, len);
    }

    boolean sendRaw(byte[] f) { return wire.send(f, f.length); }
    /** A link address learnt from the peer with handle {@code h}; what waits for it goes out. */
    void learn(int h, byte[] f, int off) {
        arpCache.put(h, java.util.Arrays.copyOfRange(f, off, off + 6));
        flushArpWait();
        resolvePending();
    }
    boolean knows(int h, byte[] f, int off) {
        byte[] m = arpCache.get(h);
        return m != null && java.util.Arrays.equals(m, 0, 6, f, off, off + 6);
    }
    /** A router on the way to a peer has no room for our segments: smaller ones from now on, and what is outstanding once more. */
    void tooBig(int rip, int rport, int lport, int seq, int mss) {
        Conn c = conns.get(((long) rip << 32) | ((long) rport << 16) | lport);
        if (c == null || mss >= c.mss || seqGt(c.sndUna, seq) || !seqGt(c.sndNxt, seq)) return; // unknown, known, or not about what is outstanding
        c.mss = mss;
        c.sndNxt = c.sndUna; c.rttTime = 0; c.dupAcks = 0; c.inRecovery = false;
        retransmits++;
        output(c, clock.getAsLong());
    }
    boolean inUse(int h) {
        if (arpWait.containsKey(h)) return true;
        for (Conn c : conns.values()) if (c.rip == h) return true;
        return false;
    }
    void forget(int h) { arpCache.remove(h); }

    boolean loopbackPending() { return !looped.isEmpty(); }

    /** Handle frames we sent to ourselves (packet-loop thread); what they cause is handled too, up to a budget. */
    void loopback() {
        byte[] f;
        for (int i = 0; i < 1024 && (f = looped.poll()) != null; i++) inputFrame(f, f.length);
    }

    NetStack(Link link, byte[] mac, int ip, LongSupplier clock) { this.wire = link; this.link = this::emit; this.mac = mac; this.ip = ip; this.clock = clock; }

    /** Callbacks of an outgoing connection; they run on the packet loop and must not block. */
    interface Listener {
        void connected(Conn c);
        void data(Conn c, byte[] d, int n);
        /** The peer sent FIN: no more data will arrive; call {@link #close} when done sending. */
        void peerClosed(Conn c);
        /** The connection is gone (reset, refused, timed out, or fully closed). */
        void closed(Conn c, boolean error);
        /** Pull mode ({@code Conn.pull}): bytes are waiting in {@code c.in}; take what you can with {@link #take}. */
        default void readable(Conn c) { }
        /** The send buffer has drained below the low-water mark: more data can be queued. */
        default void writable(Conn c) { }
    }

    /** Raw TCP server side: gets every connection to a port (the HTTP {@code services} are the other kind). */
    interface Acceptor {
        boolean admit();
        /** A SYN arrived; return the listener for the new connection (set {@code c.pull} if wanted), or null to refuse. */
        Listener accepted(Conn c);
        /** After admit() said no: answer with RST (a quota) instead of dropping the SYN (a full accept queue). */
        default boolean resetOnRefuse() { return false; }
    }
    final Map<Integer, Acceptor> acceptors = new java.util.concurrent.ConcurrentHashMap<>();
    static final int WRITABLE_LOW = 128 * 1024;

    /** Move up to {@code len} received bytes into {@code dst} (packet-loop thread only). */
    int take(Conn c, byte[] dst, int off, int len) {
        int n = Math.min(len, c.in.n);
        System.arraycopy(c.in.b, c.in.head, dst, off, n);
        c.in.drop(n);
        return n;
    }

    /** The application consumed data or queued data: re-run delivery, open the window, send (packet-loop thread only). */
    void poke(Conn c) {
        if (conns.get(c.key) != c) return;
        long now = clock.getAsLong();
        // the application may still be reading what arrived before both sides closed
        if (c.state == TIME_WAIT && c.listener != null) parseRequests(c);
        if (c.state != SYN_RCVD && c.state != SYN_SENT && c.state != TIME_WAIT) {
            parseRequests(c);
            if (advWnd(c) - c.lastAdv >= Math.min(RCV_BUF / 2, 2 * c.mss)) tx(c, ACK, c.sndNxt, null, 0, 0, 0); // window update
            output(c, now);
        }
    }

    int mask = 0xffffff00, gw; // next hop for off-link destinations
    private final Map<Integer, byte[]> arpCache = new HashMap<>();
    private int nextPort = 49152;

    static final class Ooo { final int seq; final byte[] data; Ooo(int s, byte[] d) { seq = s; data = d; } }

    static final class Conn {
        final int rip, rport, lport; final long key; final byte[] rmac = new byte[6];
        Kernel.Service svc; Listener listener; boolean macKnown = true, error, closedNotified, pull; int lastAdv;
        int state;
        // send side
        int iss, sndUna, sndNxt, sndMax, sndWnd, sndWscale, rcvWscale, mss = 536;
        boolean wsOk;
        final ByteBuf snd = new ByteBuf(1024); // data from sndUna on (acked data is dropped)
        boolean finQueued, finSentOnce;
        int cwnd, ssthresh, dupAcks, recover;
        boolean inRecovery;
        long srtt = -1, rttvar, rto = INIT_RTO, rttTime;
        int rttSeq, rtoCount;
        long rtoDeadline, persistDeadline, probeAfter;
        int owed; // flags of a segment without data (SYN, SYN+ACK, ACK) that found the link full: {@link #pump} sends it
        // receive side
        int irs, rcvNxt;
        final ByteBuf in = new ByteBuf(256);
        final ArrayList<Ooo> ooo = new ArrayList<>();
        int oooBytes;
        boolean pendingFin; int pendingFinSeq;
        boolean ackPending, closeAfterResponse, headerErr;
        long lastActivity, twDeadline;

        Conn(int rip, int rport, int lport, long key) { this.rip = rip; this.rport = rport; this.lport = lport; this.key = key; }
        int memory() { return snd.n + in.n + oooBytes; }
    }

    /** FIFO byte buffer with a moving head (acked data is dropped from the front without copying). */
    static final class ByteBuf {
        byte[] b; int head, n;
        ByteBuf(int cap) { b = new byte[cap]; }
        void add(byte[] src, int off, int len) {
            if (head + n + len > b.length) {
                if (n + len <= b.length && head > 0) { System.arraycopy(b, head, b, 0, n); head = 0; }
                else { byte[] nb = new byte[Math.max(n + len, b.length * 2)]; System.arraycopy(b, head, nb, 0, n); b = nb; head = 0; }
            }
            System.arraycopy(src, off, b, head + n, len);
            n += len;
        }
        void drop(int k) { head += k; n -= k; if (n == 0) head = 0; else if (head > (b.length >> 1) && head > 4096) { System.arraycopy(b, head, b, 0, n); head = 0; } }
    }

    // ---------------------------------------------------------------- input
    void input(MemorySegment buf, int off, int len) {
        if (len > rxf.length) { dropped++; return; }
        MemorySegment.copy(buf, JAVA_BYTE, off, rxf, 0, len);
        inputFrame(rxf, len);
    }

    /** Process one received frame (also the entry point for tests; the array is not retained). */
    void inputFrame(byte[] f, int len) {
        if (f != rxf) { if (len > rxf.length) { dropped++; return; } System.arraycopy(f, 0, rxf, 0, len); }
        if (len < 14) return;
        int type = u16(rxf, 12);
        if (type == 0x0806) arp(len);
        else if (type == 0x0800) { if (len < 34 || !Ipv6.is(i32(rxf, 26))) ipv4(len); } // 240/4 sources are ours to make up
        else if (type == 0x86dd && v6 != null) {
            int n = v6.input(rxf, len);
            if (n > 0) ipv4(n);
        }
    }

    private void arp(int len) {
        if (len < 42 || u16(rxf, 14) != 1 || u16(rxf, 16) != 0x0800) return;
        int op = u16(rxf, 20), sip = i32(rxf, 28), tip = i32(rxf, 38);
        if (Ipv6.is(sip)) return;
        if (op == 2 || (op == 1 && tip == ip)) arpCache.put(sip, java.util.Arrays.copyOfRange(rxf, 22, 28)); // learn
        flushArpWait();
        if (op == 2) { resolvePending(); return; }
        if (op != 1 || tip != ip) return;
        byte[] f = txf;
        System.arraycopy(rxf, 22, f, 0, 6); // dst = sender mac
        System.arraycopy(mac, 0, f, 6, 6);
        p16(f, 12, 0x0806); p16(f, 14, 1); p16(f, 16, 0x0800); f[18] = 6; f[19] = 4; p16(f, 20, 2);
        System.arraycopy(mac, 0, f, 22, 6); p32(f, 28, ip);
        System.arraycopy(rxf, 22, f, 32, 10); // target = sender mac + ip
        link.send(f, 42);
    }

    private void arpRequest(int target) {
        if (Ipv6.is(target)) { if (v6 != null) v6.solicit(target); return; }
        byte[] f = txf;
        java.util.Arrays.fill(f, 0, 6, (byte) 0xff);
        System.arraycopy(mac, 0, f, 6, 6);
        p16(f, 12, 0x0806); p16(f, 14, 1); p16(f, 16, 0x0800); f[18] = 6; f[19] = 4; p16(f, 20, 1);
        System.arraycopy(mac, 0, f, 22, 6); p32(f, 28, ip);
        java.util.Arrays.fill(f, 32, 38, (byte) 0); p32(f, 38, target);
        link.send(f, 42);
    }

    /** False: IPv4 is only between this machine and the container around it ({@code jvmos.ip4=off}); it leads nowhere else. */
    boolean v4 = true;
    /** 198.18.0.0/15: the IPv6 clients of QEMU's user network, as container/backlog.c shows them. */
    private static boolean standIn(int a) { return a >>> 17 == 0xc612 >>> 1; }

    private int nextHop(int dst) { return Ipv6.is(dst) ? v6 == null ? 0 : v6.nextHop(dst) : ((dst ^ ip) & mask) == 0 ? dst : v4 || standIn(dst) ? gw : 0; }

    /** Fill in the peer's MAC from the ARP cache, or ask for it. */
    private boolean resolve(Conn c) {
        if (c.macKnown) return true;
        int hop = nextHop(c.rip);
        if (c.rip == ip) { System.arraycopy(mac, 0, c.rmac, 0, 6); return c.macKnown = true; }
        byte[] m = hop == 0 ? null : arpCache.get(hop);
        if (m == null) { if (hop != 0) arpRequest(hop); return false; }
        System.arraycopy(m, 0, c.rmac, 0, 6);
        c.macKnown = true;
        return true;
    }

    private void resolvePending() {
        long now = clock.getAsLong();
        for (Conn c : new ArrayList<>(conns.values()))
            if (c.state == SYN_SENT && !c.macKnown && resolve(c)) { tx(c, SYN, c.iss, null, 0, 0, 1); c.rttTime = now; }
    }

    // ---------------------------------------------------------------- active open
    /** Open a connection to {@code dst:port}. Returns null if the connection table is full. */
    Conn connect(int dst, int port, Listener l) {
        if (conns.size() >= MAX_CONNS || nextHop(dst) == 0) return null; // table full, or no route
        long now = clock.getAsLong();
        int lport, tries = 0;
        long key;
        do {
            lport = nextPort++; if (nextPort > 65535) nextPort = 49152;
            key = ((long) dst << 32) | ((long) port << 16) | lport;
        } while (conns.containsKey(key) && ++tries < 20000);
        if (tries >= 20000) return null;
        Conn c = new Conn(dst, port, lport, key);
        c.listener = l; c.macKnown = false;
        c.iss = c.sndUna = (int) (now * 7919 + key); c.sndNxt = c.sndMax = c.iss + 1;
        c.mss = 536; c.cwnd = INIT_CWND_SEGS * c.mss; c.ssthresh = Integer.MAX_VALUE >> 1;
        c.state = SYN_SENT; c.lastActivity = now;
        c.rtoDeadline = now + INIT_RTO;
        conns.put(key, c); connsOpened++;
        if (resolve(c)) { tx(c, SYN, c.iss, null, 0, 0, 1); c.rttTime = now; }
        return c;
    }

    /** Queue data on an outgoing (or any) connection and send what the windows allow. */
    void send(Conn c, byte[] d, int off, int len) {
        if (c.finQueued || conns.get(c.key) != c) return;
        c.snd.add(d, off, len);
        output(c, clock.getAsLong());
    }

    /** Send FIN after the queued data. */
    void close(Conn c) {
        if (conns.get(c.key) != c) return;
        c.finQueued = true;
        output(c, clock.getAsLong());
    }

    void abort(Conn c) {
        if (conns.get(c.key) != c) return;
        c.error = true;
        rawRstConn(c);
        remove(c);
    }

    private void ipv4(int len) {
        if (len < 34 || (rxf[14] >> 4) != 4) return;
        int ihl = (rxf[14] & 15) * 4;
        int tot = u16(rxf, 16);
        if (ihl < 20 || 14 + tot > len || tot < ihl) return;
        // not for us, except a DHCP server that answers a renewal by broadcast and the multicast groups we are in
        if (multicast(i32(rxf, 30))) {
            if (checksum(rxf, 14, ihl, 0) != 0 || (u16(rxf, 20) & 0x3fff) != 0) return;
            if (rxf[23] == 2) igmp(ihl, tot);
            else if (rxf[23] == 17 && groups.containsKey(i32(rxf, 30))) udp(ihl, tot);
            return;
        }
        if (i32(rxf, 30) != ip && !(i32(rxf, 30) == -1 && rxf[23] == 17 && tot >= ihl + 8 && u16(rxf, 14 + ihl + 2) == 68 && udpPorts.containsKey(68))) return;
        if (checksum(rxf, 14, ihl, 0) != 0) { badChecksum++; return; }
        if ((u16(rxf, 20) & 0x3fff) != 0) { dropped++; return; } // fragment: not reassembled
        int proto = rxf[23] & 0xff;
        if (proto == 1) icmp(ihl, tot);
        else if (proto == 6) tcp(ihl, tot);
        else if (proto == 17) udp(ihl, tot);
    }

    private void icmp(int ihl, int tot) {
        int t = 14 + ihl, n = tot - ihl;
        if (n < 8 || rxf[t] != 8) return; // echo request only
        if (checksum(rxf, t, n, 0) != 0) { badChecksum++; return; }
        byte[] f = txf;
        System.arraycopy(rxf, 0, f, 0, 14 + tot);
        System.arraycopy(rxf, 6, f, 0, 6); System.arraycopy(mac, 0, f, 6, 6);
        int dst = i32(rxf, 26);
        f[14] = 0x45; f[15] = 0; p16(f, 16, 20 + n); p16(f, 18, ipId++); p16(f, 20, 0x4000); f[22] = 64; f[23] = 1;
        p32(f, 26, ip); p32(f, 30, dst); p16(f, 24, 0); p16(f, 24, checksum(f, 14, 20, 0));
        f[34] = 0; p16(f, 36, 0); p16(f, 36, checksum(f, 34, n, 0));
        icmpEchos++;
        link.send(f, 14 + 20 + n);
    }

    private void tcp(int ihl, int tot) {
        int t = 14 + ihl, seglen = tot - ihl;
        if (seglen < 20) return;
        int src = i32(rxf, 26);
        if (tcpChecksum(rxf, t, seglen, src, ip) != 0) { badChecksum++; return; }
        int sport = u16(rxf, t), dport = u16(rxf, t + 2);
        int seq = i32(rxf, t + 4), ack = i32(rxf, t + 8);
        int doff = ((rxf[t + 12] >> 4) & 15) * 4, flags = rxf[t + 13] & 0x3f;
        int win = u16(rxf, t + 14);
        int dlen = seglen - doff;
        if (doff < 20 || dlen < 0) return;
        segsIn++;
        long now = clock.getAsLong();
        long key = ((long) src << 32) | ((long) sport << 16) | dport;
        Conn c = conns.get(key);
        boolean syn = (flags & SYN) != 0, ackf = (flags & ACK) != 0, fin = (flags & FIN) != 0, rst = (flags & RST) != 0;

        if (c != null && c.state == TIME_WAIT && syn && !ackf && !rst && seqGt(seq, c.rcvNxt - 1)) { remove(c); c = null; } // reuse
        if (c == null) {
            if (rst) return;
            Kernel.Service svc = services.get(dport);
            Acceptor acc = svc == null ? acceptors.get(dport) : null;
            if (syn && !ackf && !fin && (svc != null || acc != null)) {
                if (conns.size() >= MAX_CONNS || synRcvd >= MAX_SYN_RCVD) { refused++; rawRst(src, rxf, dport, sport, 0, seq + 1, true); return; }
                if (svc != null ? !svc.admit() : !acc.admit()) {
                    refused++;
                    if (svc != null || acc.resetOnRefuse()) rawRst(src, rxf, dport, sport, 0, seq + 1, true); // a quota says no: tell the client
                    return; // a full accept queue: drop the SYN like Linux does; the client retransmits it and the queue may have room by then
                }
                c = new Conn(src, sport, dport, key);
                c.svc = svc;
                if (acc != null && (c.listener = acc.accepted(c)) == null) { refused++; rawRst(src, rxf, dport, sport, 0, seq + 1, true); return; }
                System.arraycopy(rxf, 6, c.rmac, 0, 6);
                parseSynOptions(c, t + 20, doff - 20);
                c.irs = seq; c.rcvNxt = seq + 1;
                c.iss = c.sndUna = (int) (now * 7919 + key); c.sndNxt = c.sndMax = c.iss + 1;
                c.sndWnd = win; // window in a SYN is never scaled
                c.cwnd = INIT_CWND_SEGS * c.mss; c.ssthresh = Integer.MAX_VALUE >> 1;
                c.state = SYN_RCVD; c.lastActivity = now;
                conns.put(key, c); synRcvd++; connsOpened++;
                sendSynAck(c, now);
                return;
            }
            resets++;
            if (ackf) rawRst(src, rxf, dport, sport, ack, 0, false);
            else rawRst(src, rxf, dport, sport, 0, seq + dlen + (syn ? 1 : 0) + (fin ? 1 : 0), true);
            return;
        }
        c.lastActivity = now;

        if (c.state == SYN_SENT) {
            if (ackf && ack != c.iss + 1) { if (!rst) rawRst(src, rxf, dport, sport, ack, 0, false); return; }
            if (rst) { if (ackf) { c.error = true; remove(c); } return; }
            if (!syn || !ackf) return;
            c.irs = seq; c.rcvNxt = seq + 1; c.wsOk = false;
            parseSynOptions(c, t + 20, doff - 20);
            c.sndUna = ack; c.sndWnd = win;
            c.cwnd = INIT_CWND_SEGS * c.mss;
            if (c.rttTime != 0) rttSample(c, now - c.rttTime);
            c.rttTime = 0; c.rtoCount = 0; c.rtoDeadline = 0; c.rto = Math.max(MIN_RTO, c.rto);
            c.state = ESTAB;
            tx(c, ACK, c.sndNxt, null, 0, 0, 0);
            c.listener.connected(c);
            output(c, now);
            return;
        }

        if (rst) {
            int wnd = advWnd(c);
            if (c.state == SYN_RCVD ? (ackf && ack == c.sndNxt) : (!seqGt(c.rcvNxt, seq) && seqGt(c.rcvNxt + Math.max(wnd, 1), seq))) remove(c);
            return;
        }
        if (syn) { // retransmitted SYN, or a stray one on a synchronized connection: re-send our state
            if (c.state == SYN_RCVD && seq == c.irs) sendSynAck(c, now);
            else tx(c, ACK, c.sndNxt, null, 0, 0, 0);
            return;
        }
        if (!ackf) return;

        if (c.state == SYN_RCVD) {
            if (ack != c.iss + 1) { rawRst(src, rxf, dport, sport, ack, 0, false); return; }
            c.state = ESTAB; synRcvd--; c.sndUna = ack; c.sndWnd = win << c.sndWscale;
            if (c.listener != null) c.listener.connected(c);
            if (c.srtt < 0 && c.rttTime != 0) rttSample(c, now - c.rttTime);
            c.rttTime = 0; c.rtoCount = 0; c.rtoDeadline = 0;
        } else if (!seqGt(c.sndUna, ack)) {
            processAck(c, seq, ack, win, dlen, fin, now);
            if (conns.get(key) != c) return; // removed (LAST_ACK acked)
        } else {
            // ack below sndUna: old duplicate, ignore
        }

        if (c.state == SYN_RCVD) return;
        if (dlen > 0 || fin) receive(c, seq, t + doff, dlen, fin, now);
        if (c.state != TIME_WAIT && conns.get(key) == c) output(c, now); // data carries the ACK
        if (c.ackPending && conns.get(key) == c) tx(c, ACK, c.sndNxt, null, 0, 0, 0);
    }

    private void processAck(Conn c, int seq, int ack, int win, int dlen, boolean fin, long now) {
        if (seqGt(ack, c.sndMax)) { tx(c, ACK, c.sndNxt, null, 0, 0, 0); return; } // acks something we never sent
        int oldWnd = c.sndWnd;
        c.sndWnd = win << c.sndWscale;
        if (c.sndWnd > 0) c.persistDeadline = 0;
        if (seqGt(ack, c.sndUna)) {
            int acked = ack - c.sndUna;
            boolean finAcked = c.finSentOnce && acked > c.snd.n; // the FIN occupies the sequence number after the data
            int dataAcked = Math.min(acked, c.snd.n);
            c.snd.drop(dataAcked);
            c.sndUna = ack;
            if (seqGt(c.sndUna, c.sndNxt)) c.sndNxt = c.sndUna; // an old transmission was acked after a go-back
            if (c.rttTime != 0 && seqGt(ack, c.rttSeq)) { rttSample(c, now - c.rttTime); c.rttTime = 0; }
            c.dupAcks = 0; c.rtoCount = 0;
            if (c.inRecovery) {
                if (!seqGt(c.recover, ack)) { c.inRecovery = false; c.cwnd = Math.max(c.ssthresh, c.mss); } // full ACK
                else { // partial ACK: the next hole is lost too
                    retransmitFirst(c, now);
                    c.cwnd = Math.max(c.cwnd - dataAcked + c.mss, c.mss);
                }
            } else if (c.cwnd < c.ssthresh) c.cwnd += Math.min(acked, c.mss);
            else c.cwnd += Math.max(1, (int) ((long) c.mss * c.mss / c.cwnd));
            if (c.cwnd > (64 << 20)) c.cwnd = 64 << 20;
            c.rtoDeadline = c.sndUna == c.sndNxt ? 0 : now + c.rto;
            if (finAcked) {
                if (c.state == FIN_WAIT_1) c.state = FIN_WAIT_2;
                else if (c.state == CLOSING) enterTimeWait(c, now);
                else if (c.state == LAST_ACK) { remove(c); return; }
            }
            parseRequests(c); // send buffer drained: a paused pipeline can go on
            if (c.listener != null && c.snd.n < WRITABLE_LOW) c.listener.writable(c);
        } else if (ack == c.sndUna && dlen == 0 && !fin && c.sndNxt != c.sndUna && c.sndWnd == oldWnd) {
            c.dupAcks++;
            if (c.dupAcks == 3 && !c.inRecovery) {
                int flight = c.sndNxt - c.sndUna;
                c.ssthresh = Math.max(flight / 2, 2 * c.mss);
                retransmitFirst(c, now);
                fastRetransmits++;
                c.cwnd = c.ssthresh + 3 * c.mss;
                c.inRecovery = true; c.recover = c.sndNxt;
                c.rttTime = 0;
            } else if (c.inRecovery) c.cwnd += c.mss;
        }
    }

    private void rttSample(Conn c, long r) {
        if (r < 0) return;
        if (c.srtt < 0) { c.srtt = r; c.rttvar = r / 2; }
        else { c.rttvar = (3 * c.rttvar + Math.abs(c.srtt - r)) / 4; c.srtt = (7 * c.srtt + r) / 8; }
        c.rto = Math.min(MAX_RTO, Math.max(MIN_RTO, c.srtt + Math.max(1_000_000L, 4 * c.rttvar)));
    }

    // ---------------------------------------------------------------- receive
    private int advWnd(Conn c) { return Math.max(0, RCV_BUF - c.in.n - c.oooBytes); }

    private void receive(Conn c, int seq, int off, int len, boolean fin, long now) {
        if (c.state == CLOSE_WAIT || c.state == LAST_ACK || c.state == CLOSING || c.state == TIME_WAIT) { // peer already closed: only re-ack
            c.ackPending = true; return;
        }
        int d = c.rcvNxt - seq;
        if (d > 0) { // starts before what we have: trim the duplicate prefix
            if (d > len || (d == len && !fin)) { dupSegs++; c.ackPending = true; return; }
            if (d >= len) { off += len; len = 0; seq += d; /* FIN only */ }
            else { seq += d; off += d; len -= d; }
        }
        int wnd = advWnd(c);
        if (seqGt(seq + len, c.rcvNxt + wnd)) { // beyond the window: trim the tail
            int keep = c.rcvNxt + wnd - seq;
            if (keep < 0) keep = 0;
            len = Math.min(len, keep); fin = false;
            if (len == 0) { c.ackPending = true; return; }
        }
        if (seq == c.rcvNxt) {
            if (len > 0) { c.in.add(rxf, off, len); c.rcvNxt += len; }
            if (fin) { c.pendingFin = true; c.pendingFinSeq = seq + len; }
            drainOoo(c);
            if (c.pendingFin && c.pendingFinSeq == c.rcvNxt) peerFin(c, now);
            c.ackPending = true;
            parseRequests(c);
        } else { // a hole before this segment: keep it, send a duplicate ACK
            oooSegs++;
            c.ackPending = true;
            if (len > 0 && c.ooo.size() < MAX_OOO_SEGS) {
                int i = 0;
                while (i < c.ooo.size() && seqGt(seq, c.ooo.get(i).seq)) i++;
                if (i < c.ooo.size() && c.ooo.get(i).seq == seq && c.ooo.get(i).data.length >= len) return;
                byte[] data = new byte[len];
                System.arraycopy(rxf, off, data, 0, len);
                c.ooo.add(i, new Ooo(seq, data));
                c.oooBytes += len;
            }
            if (fin) { c.pendingFin = true; c.pendingFinSeq = seq + len; }
        }
    }

    private void drainOoo(Conn c) {
        while (!c.ooo.isEmpty()) {
            Ooo o = c.ooo.get(0);
            if (seqGt(o.seq, c.rcvNxt)) break;
            c.ooo.remove(0);
            c.oooBytes -= o.data.length;
            int skip = c.rcvNxt - o.seq;
            if (skip < o.data.length) { c.in.add(o.data, skip, o.data.length - skip); c.rcvNxt += o.data.length - skip; }
        }
    }

    private void peerFin(Conn c, long now) {
        c.rcvNxt++; c.pendingFin = false;
        switch (c.state) {
            case ESTAB -> c.state = CLOSE_WAIT;
            case FIN_WAIT_1 -> c.state = CLOSING;
            case FIN_WAIT_2 -> enterTimeWait(c, now);
            default -> { }
        }
        c.closeAfterResponse = true; // nothing more will arrive: answer what is buffered, then close
        if (c.listener != null) c.listener.peerClosed(c);
    }

    private void enterTimeWait(Conn c, long now) { c.state = TIME_WAIT; c.twDeadline = now + TIME_WAIT_NS; c.rtoDeadline = 0; c.snd.drop(c.snd.n); }

    // ---------------------------------------------------------------- HTTP
    /** Parse and answer complete requests, as long as the send buffer has room. */
    private void parseRequests(Conn c) {
        if (c.listener != null) { // raw connection: hand the bytes to the application
            if (c.pull) { c.listener.readable(c); return; }
            if (c.in.n > 0) { byte[] d = java.util.Arrays.copyOfRange(c.in.b, c.in.head, c.in.head + c.in.n); int n = d.length; c.in.drop(n); c.listener.data(c, d, n); }
            return;
        }
        while (!c.closeAfterResponse || c.in.n > 0) {
            if (c.finQueued || c.snd.n > SND_BUF_MAX) break;
            int end = find(c.in.b, c.in.head, c.in.n);
            if (end < 0) {
                if (c.closeAfterResponse) c.in.drop(c.in.n); // peer closed in the middle of a request
                if (c.in.n > MAX_HEADER) { // no request line + headers in 8 KiB
                    byte[] r = "HTTP/1.1 431 Request Header Fields Too Large\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
                    c.in.drop(c.in.n); queue(c, r); closeAfter(c);
                }
                break;
            }
            int hlen = end - c.in.head;
            boolean close = containsIgnoreCase(c.in.b, c.in.head, hlen, "connection: close");
            int sp1 = indexOf(c.in.b, c.in.head, end, (byte) ' ');
            int sp2 = sp1 < 0 ? -1 : indexOf(c.in.b, sp1 + 1, end, (byte) ' ');
            String path = sp2 < 0 ? "/" : new String(c.in.b, sp1 + 1, sp2 - sp1 - 1, StandardCharsets.US_ASCII);
            c.in.drop(hlen + 4);
            requests++;
            byte[] body = c.svc.handle(path);
            if (body == Quotas.BUSY) { // quota or quarantine: tell the client to back off
                queue(c, ("HTTP/1.1 503 Service Unavailable\r\nRetry-After: 1\r\nContent-Length: 0\r\n" + (close ? "Connection: close\r\n" : "") + "\r\n").getBytes(StandardCharsets.US_ASCII));
                if (close) { closeAfter(c); break; }
                continue;
            }
            byte[] head = (body == null ? "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n" + (close ? "Connection: close\r\n" : "") + "\r\n"
                    : "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + body.length + "\r\n" + (close ? "Connection: close\r\n" : "") + "\r\n")
                    .getBytes(StandardCharsets.US_ASCII);
            queue(c, head);
            if (body != null) queue(c, body);
            if (close) { closeAfter(c); break; }
        }
        if (c.closeAfterResponse && c.in.n == 0 && !c.finQueued && c.state != SYN_RCVD) closeAfter(c);
    }

    private void queue(Conn c, byte[] data) { c.snd.add(data, 0, data.length); }
    private void closeAfter(Conn c) { c.closeAfterResponse = true; c.finQueued = true; }

    // ---------------------------------------------------------------- output
    /** Send what the windows allow; a full link stops it and the connection is retried by {@link #pump}. */
    private void output(Conn c, long now) {
        if (c.state != ESTAB && c.state != CLOSE_WAIT && c.state != FIN_WAIT_1 && c.state != LAST_ACK && c.state != CLOSING) return;
        for (;;) {
            int off = c.sndNxt - c.sndUna;
            int avail = c.snd.n - off;
            if (avail > 0) {
                int wnd = Math.min(c.cwnd, c.sndWnd);
                int room = wnd - off;
                if (room <= 0) { if (c.sndWnd == 0) windowStalls++; break; }
                int n = Math.min(Math.min(avail, c.mss), room);
                // no Nagle: a small segment goes out at once (servers set TCP_NODELAY; Nagle against a delayed ACK stalls a response by tens of ms)
                if (!tx(c, ACK | PSH, c.sndNxt, c.snd.b, c.snd.head + off, n, 0)) { wantOut.add(c); return; }
                if (c.rttTime == 0) { c.rttTime = now; c.rttSeq = c.sndNxt; }
                c.sndNxt += n;
                if (seqGt(c.sndNxt, c.sndMax)) c.sndMax = c.sndNxt;
                if (c.rtoDeadline == 0) c.rtoDeadline = now + c.rto;
            } else if (c.finQueued && off == c.snd.n) {
                if (!tx(c, ACK | FIN, c.sndNxt, null, 0, 0, 0)) { wantOut.add(c); return; }
                c.sndNxt++;
                if (seqGt(c.sndNxt, c.sndMax)) c.sndMax = c.sndNxt;
                if (!c.finSentOnce) {
                    c.finSentOnce = true;
                    c.state = c.state == CLOSE_WAIT ? LAST_ACK : FIN_WAIT_1;
                }
                if (c.rtoDeadline == 0) c.rtoDeadline = now + c.rto;
                break;
            } else break;
        }
        if (c.sndWnd == 0 && c.snd.n > c.sndNxt - c.sndUna && c.rtoDeadline == 0 && c.persistDeadline == 0) { c.probeAfter = Math.min(PROBE, c.rto); c.persistDeadline = now + c.probeAfter; }
        if (c.owed == 0) wantOut.remove(c);
    }

    /** Retry connections whose output was blocked by a full link (call after the link has drained). */
    void pump() {
        if (wantOut.isEmpty()) return;
        long now = clock.getAsLong();
        for (Conn c : new ArrayList<>(wantOut)) {
            wantOut.remove(c);
            if (conns.get(c.key) != c) continue;
            boolean syn = (c.owed & SYN) != 0;
            if (c.owed != 0 && !tx(c, c.owed, syn ? c.iss : c.sndNxt, null, 0, 0, syn ? 1 : 0)) return; // still full, for the others too
            output(c, now);
        }
    }

    private void retransmitFirst(Conn c, long now) {
        retransmits++;
        if (c.snd.n > 0) tx(c, ACK | PSH, c.sndUna, c.snd.b, c.snd.head, Math.min(c.mss, c.snd.n), 0);
        else if (c.finSentOnce) tx(c, ACK | FIN, c.sndUna, null, 0, 0, 0);
        if (c.rtoDeadline == 0) c.rtoDeadline = now + c.rto;
    }

    private void sendSynAck(Conn c, long now) {
        tx(c, SYN | ACK, c.iss, null, 0, 0, 1);
        c.rttTime = now; c.rttSeq = c.iss; c.rtoDeadline = now + c.rto;
    }

    /** Retransmission, persist, TIME_WAIT and idle timers. Call every few milliseconds. */
    void timers(long now) {
        for (Iterator<Conn> it = new ArrayList<>(conns.values()).iterator(); it.hasNext();) {
            Conn c = it.next();
            if (c.state == TIME_WAIT) { if (now >= c.twDeadline) remove(c); continue; }
            // half-open connections and the built-in HTTP services are reaped quickly; a channel's connection belongs to its
            // application (connection pools keep them idle for long), so only an abandoned one goes, much later
            if (now - c.lastActivity > (c.listener != null && c.state == ESTAB ? LONG_IDLE_NS : IDLE_NS)) {
                c.error = true; rawRstConn(c); remove(c); continue;
            }
            if (c.rtoDeadline != 0 && now >= c.rtoDeadline) {
                if (++c.rtoCount > (c.state == SYN_RCVD || c.state == SYN_SENT ? 5 : 12)) { c.error = true; if (c.state != SYN_SENT) rawRstConn(c); remove(c); continue; }
                timeouts++;
                c.rto = Math.min(MAX_RTO, c.rto * 2);
                c.rttTime = 0; // Karn: no sample from retransmitted data
                if (c.state == SYN_RCVD) { tx(c, SYN | ACK, c.iss, null, 0, 0, 1); retransmits++; c.rtoDeadline = now + c.rto; continue; }
                if (c.state == SYN_SENT) { // the SYN (or the ARP request before it) was lost
                    retransmits++; c.rtoDeadline = now + c.rto; c.rttTime = 0;
                    if (resolve(c)) tx(c, SYN, c.iss, null, 0, 0, 1);
                    continue;
                }
                int flight = c.sndNxt - c.sndUna;
                c.ssthresh = Math.max(flight / 2, 2 * c.mss);
                c.cwnd = c.mss; c.dupAcks = 0; c.inRecovery = false;
                c.sndNxt = c.sndUna; // go back N: everything outstanding is sent again, in slow start
                retransmits++;
                c.rtoDeadline = now + c.rto;
                output(c, now);
            } else if (c.persistDeadline != 0 && now >= c.persistDeadline) {
                if (c.sndWnd == 0) { tx(c, ACK, c.sndNxt - 1, null, 0, 0, 0); probes++; } // elicits an ACK with the current window
                c.probeAfter = PROBE == MAX_RTO ? c.rto : Math.min(c.probeAfter + PROBE, c.rto); // later each time, but never later than a retransmission
                c.persistDeadline = c.sndWnd == 0 ? now + Math.min(MAX_RTO, c.probeAfter) : 0;
                if (c.sndWnd != 0) output(c, now);
            }
        }
        pump();
    }

    private void remove(Conn c) {
        if (conns.remove(c.key) != null) {
            if (c.state == SYN_RCVD) synRcvd--;
            connsClosed++;
            wantOut.remove(c);
            if (c.svc != null) c.svc.release();
            if (c.listener != null && !c.closedNotified) { c.closedNotified = true; c.listener.closed(c, c.error); }
        }
    }

    int connections() { return conns.size(); }
    int memory() { int m = 0; for (Conn c : conns.values()) m += c.memory(); return m; }

    // ---------------------------------------------------------------- output frames
    private boolean tx(Conn c, int flags, int seq, byte[] data, int off, int len, int synOpts) {
        int opt = synOpts != 0 ? 8 : 0; // MSS (4) + NOP, window scale (4)
        byte[] f = txf;
        System.arraycopy(c.rmac, 0, f, 0, 6);
        System.arraycopy(mac, 0, f, 6, 6);
        p16(f, 12, 0x0800);
        int tcpLen = 20 + opt + len;
        ipHeader(f, 20 + tcpLen, c.rip);
        int t = 34;
        int wnd = advWnd(c);
        c.lastAdv = wnd;
        int w16 = c.wsOk || (flags & SYN) != 0 ? Math.min(0xffff, wnd >> RCV_WSCALE) : Math.min(0xffff, wnd);
        if ((flags & SYN) != 0) w16 = Math.min(0xffff, wnd); // never scaled in a SYN
        p16(f, t, c.lport); p16(f, t + 2, c.rport); p32(f, t + 4, seq); p32(f, t + 8, c.rcvNxt);
        f[t + 12] = (byte) (((20 + opt) / 4) << 4); f[t + 13] = (byte) flags;
        p16(f, t + 14, w16); p16(f, t + 16, 0); p16(f, t + 18, 0);
        if (synOpts != 0) {
            f[t + 20] = 2; f[t + 21] = 4; p16(f, t + 22, mss(c.rip));
            if (c.wsOk || c.state == SYN_SENT) { f[t + 24] = 1; f[t + 25] = 3; f[t + 26] = 3; f[t + 27] = (byte) RCV_WSCALE; }
            else { f[t + 24] = 1; f[t + 25] = 1; f[t + 26] = 1; f[t + 27] = 0; }
        }
        if (len > 0) System.arraycopy(data, off, f, t + 20 + opt, len);
        p16(f, t + 16, tcpChecksum(f, t, tcpLen, ip, c.rip));
        boolean ok = link.send(f, 14 + 20 + tcpLen);
        if (ok) { segsOut++; c.ackPending = false; c.owed = 0; }
        else if (len == 0 && (flags & (RST | FIN)) == 0) { c.owed = flags; wantOut.add(c); }
        return ok;
    }

    private static int mss(int peer) { return Ipv6.is(peer) ? Ipv6.MSS : MSS; }

    private void parseSynOptions(Conn c, int o, int n) {
        int peerMss = 536;
        for (int i = 0; i < n;) {
            int kind = rxf[o + i] & 0xff;
            if (kind == 0) break;
            if (kind == 1) { i++; continue; }
            if (i + 1 >= n) break;
            int l = rxf[o + i + 1] & 0xff;
            if (l < 2 || i + l > n) break;
            if (kind == 2 && l == 4) peerMss = u16(rxf, o + i + 2);
            if (kind == 3 && l == 3) { c.wsOk = true; c.sndWscale = Math.min(14, rxf[o + i + 2] & 0xff); }
            i += l;
        }
        c.mss = Math.max(88, Math.min(mss(c.rip), peerMss));
        if (!c.wsOk) c.sndWscale = 0;
        c.rcvWscale = c.wsOk ? RCV_WSCALE : 0;
    }

    private void rawRstConn(Conn c) { tx(c, RST | ACK, c.sndNxt, null, 0, 0, 0); }

    /** RST for a segment that belongs to no connection; {@code req} is the received frame. */
    private void rawRst(int dst, byte[] req, int sport, int dport, int seq, int ackNo, boolean withAck) {
        byte[] f = txf;
        byte[] dmac = java.util.Arrays.copyOfRange(req, 6, 12);
        System.arraycopy(dmac, 0, f, 0, 6); System.arraycopy(mac, 0, f, 6, 6); p16(f, 12, 0x0800);
        ipHeader(f, 40, dst);
        int t = 34;
        p16(f, t, sport); p16(f, t + 2, dport); p32(f, t + 4, seq); p32(f, t + 8, ackNo);
        f[t + 12] = 0x50; f[t + 13] = (byte) (withAck ? 0x14 : 0x04);
        p16(f, t + 14, 0); p16(f, t + 16, 0); p16(f, t + 18, 0);
        p16(f, t + 16, tcpChecksum(f, t, 20, ip, dst));
        link.send(f, 54);
    }


    // ---------------------------------------------------------------- UDP
    /** A bound UDP port. {@link #datagram} runs on the packet loop and must copy what it keeps. */
    interface Datagrams {
        void datagram(int srcIp, int srcPort, byte[] d, int off, int len);
        default boolean member(int group) { return false; }
        /** A datagram to a group; only members take it. */
        default void multicast(int group, int srcIp, int srcPort, byte[] d, int off, int len) { if (member(group)) datagram(srcIp, srcPort, d, off, len); }
    }

    static final int MAX_UDP_PORTS = 512, MAX_UDP_PAYLOAD = MTU - 28, ARP_WAIT_MAX = 8;
    private final Map<Integer, Datagrams> udpPorts = new HashMap<>();
    private final Map<Integer, java.util.ArrayDeque<byte[]>> arpWait = new HashMap<>(); // next hop -> frames waiting for its MAC
    private int udpNext = 49152 + (int) (System.nanoTime() & 0x3fff);
    long udpIn, udpOut, udpNoPort, udpDropped;

    /** Bind {@code port} (0: an ephemeral one) to {@code r}; returns the port, or -1 if it is taken or the table is full. */
    int udpBind(int port, Datagrams r) { return udpBind(port, r, false); }

    /** {@code share}: others that also ask to share may bind the same port (what multicast applications do). */
    int udpBind(int port, Datagrams r, boolean share) {
        if (udpPorts.size() >= MAX_UDP_PORTS) return -1;
        if (port == 0) {
            for (int tries = 0; tries < 20000; tries++) {
                udpNext = udpNext >= 65535 ? 49152 : udpNext + 1;
                if (!udpPorts.containsKey(udpNext)) { port = udpNext; break; }
            }
            if (port == 0) return -1;
        }
        Datagrams have = udpPorts.get(port);
        if (have == null) udpPorts.put(port, share ? new Shared(r) : r);
        else if (share && have instanceof Shared s && s.all.size() < MAX_UDP_PORTS) s.all.add(r);
        else return -1;
        return port;
    }

    void udpUnbind(int port) { udpPorts.remove(port); }
    /** One of those sharing a port leaves. */
    void udpUnbind(int port, Datagrams r) {
        Datagrams have = udpPorts.get(port);
        if (have == r || have instanceof Shared s && s.all.remove(r) && s.all.isEmpty()) udpPorts.remove(port);
    }

    /** Several receivers on one port: a multicast datagram goes to each member of the group, anything else to the first. */
    private static final class Shared implements Datagrams {
        final List<Datagrams> all = new ArrayList<>();
        Shared(Datagrams first) { all.add(first); }
        public void datagram(int src, int sport, byte[] d, int off, int len) { if (!all.isEmpty()) all.get(0).datagram(src, sport, d, off, len); }
        public boolean member(int group) { return all.stream().anyMatch(r -> r.member(group)); }
        public void multicast(int group, int src, int sport, byte[] d, int off, int len) {
            for (Datagrams r : all) r.multicast(group, src, sport, d, off, len);
        }
    }

    // ---- multicast: IGMPv2 (RFC 2236) ----
    private final Map<Integer, Integer> groups = new HashMap<>(); // group -> members in this machine
    static boolean multicast(int a) { return (a >>> 28) == 0xe; }

    void joinGroup(int group) {
        if (groups.merge(group, 1, Integer::sum) == 1) igmpSend(0x16, group, group);
    }
    void leaveGroup(int group) {
        Integer n = groups.get(group);
        if (n == null) return;
        if (n > 1) groups.put(group, n - 1);
        else { groups.remove(group); igmpSend(0x17, 0xe0000002, group); }
    }

    private void igmp(int ihl, int tot) {
        int t = 14 + ihl;
        if (tot - ihl < 8 || rxf[t] != 0x11 || checksum(rxf, t, tot - ihl, 0) != 0) return; // membership query
        int asked = i32(rxf, t + 4);
        for (int g : groups.keySet()) if (asked == 0 || asked == g) igmpSend(0x16, g, g);
    }

    private void igmpSend(int type, int dst, int group) {
        if (group >>> 8 == 0xe00000) return; // 224.0.0.x is never reported
        byte[] f = new byte[60];
        multicastMac(f, dst);
        System.arraycopy(mac, 0, f, 6, 6); p16(f, 12, 0x0800);
        ipHeader(f, 28, dst, 2);
        f[22] = 1; p16(f, 24, 0); p16(f, 24, checksum(f, 14, 20, 0)); // TTL 1
        f[34] = (byte) type; p32(f, 38, group);
        p16(f, 36, checksum(f, 34, 8, 0));
        wire.send(f, 60);
    }

    private static void multicastMac(byte[] f, int group) {
        f[0] = 1; f[1] = 0; f[2] = 0x5e; f[3] = (byte) ((group >>> 16) & 127); f[4] = (byte) (group >>> 8); f[5] = (byte) group;
    }

    /** A datagram to a group: on the wire, and ({@code loop}) to the members in this machine. */
    int udpMulticast(int sport, int group, int dport, byte[] d, int ttl, boolean loop) {
        if (d.length > MAX_UDP_PAYLOAD) return -2;
        int ulen = 8 + d.length, tot = 20 + ulen;
        byte[] f = new byte[14 + tot];
        multicastMac(f, group);
        System.arraycopy(mac, 0, f, 6, 6); p16(f, 12, 0x0800);
        ipHeader(f, tot, group, 17);
        f[22] = (byte) ttl; p16(f, 24, 0); p16(f, 24, checksum(f, 14, 20, 0));
        p16(f, 34, sport); p16(f, 36, dport); p16(f, 38, ulen);
        System.arraycopy(d, 0, f, 42, d.length);
        int ck = checksum(f, 34, ulen, (ip >>> 16) + (ip & 0xffff) + (group >>> 16) + (group & 0xffff) + 17 + ulen);
        p16(f, 40, ck == 0 ? 0xffff : ck);
        udpOut++;
        wire.send(f, f.length);
        Datagrams r = loop && groups.containsKey(group) ? udpPorts.get(dport) : null;
        if (r != null) r.multicast(group, ip, sport, d, 0, d.length);
        return 0;
    }

    /** Can a datagram to {@code dst} be sent at all (is there a next hop)? */
    boolean hasRoute(int dst) { return multicast(dst) || nextHop(dst) != 0; }

    /** Send one datagram. 0: sent or queued for ARP; -1: no route; -2: too big. */
    int udpSend(int sport, int dst, int dport, byte[] d, int off, int len) {
        if (len > (Ipv6.is(dst) ? Ipv6.MAX_UDP_PAYLOAD : MAX_UDP_PAYLOAD)) return -2;
        if (dst == ip && Box.NEIGHBOURS != 0 && !udpPorts.containsKey(dport)) dst = Box.NEIGHBOURS;
        int hop = nextHop(dst);
        if (hop == 0) return -1;
        int ulen = 8 + len, tot = 20 + ulen;
        byte[] f = new byte[14 + tot];
        System.arraycopy(mac, 0, f, 6, 6); p16(f, 12, 0x0800);
        ipHeader(f, tot, dst, 17);
        int t = 34;
        p16(f, t, sport); p16(f, t + 2, dport); p16(f, t + 4, ulen); p16(f, t + 6, 0);
        System.arraycopy(d, off, f, t + 8, len);
        long sum = (ip >>> 16) + (ip & 0xffff) + (dst >>> 16) + (dst & 0xffff) + 17 + ulen;
        int ck = checksum(f, t, ulen, sum);
        p16(f, t + 6, ck == 0 ? 0xffff : ck);
        byte[] m = dst == ip ? mac : arpCache.get(hop);
        udpOut++;
        if (m != null) { System.arraycopy(m, 0, f, 0, 6); link.send(f, f.length); return 0; }
        java.util.ArrayDeque<byte[]> q = arpWait.computeIfAbsent(hop, k -> new java.util.ArrayDeque<>());
        if (q.size() >= ARP_WAIT_MAX) { q.poll(); udpDropped++; }
        q.add(f);
        arpRequest(hop);
        return 0;
    }

    /** An ARP reply arrived: send the datagrams that were waiting for it. */
    private void flushArpWait() {
        if (arpWait.isEmpty()) return;
        for (var it = arpWait.entrySet().iterator(); it.hasNext(); ) {
            var e = it.next();
            byte[] m = arpCache.get(e.getKey());
            if (m == null) continue;
            for (byte[] f : e.getValue()) { System.arraycopy(m, 0, f, 0, 6); link.send(f, f.length); }
            it.remove();
        }
    }

    private void udp(int ihl, int tot) {
        int t = 14 + ihl, n = tot - ihl;
        if (n < 8) return;
        int src = i32(rxf, 26), sport = u16(rxf, t), dport = u16(rxf, t + 2), ulen = u16(rxf, t + 4), ck = u16(rxf, t + 6);
        if (ulen < 8 || ulen > n) return;
        if (ck != 0 && checksum(rxf, t, ulen, (src >>> 16) + (src & 0xffff) + u16(rxf, 30) + u16(rxf, 32) + 17 + ulen) != 0) { badChecksum++; return; }
        Datagrams r = udpPorts.get(dport);
        int dst = i32(rxf, 30);
        if (r == null) { udpNoPort++; if (!multicast(dst)) portUnreachable(ihl); return; }
        udpIn++;
        if (multicast(dst)) r.multicast(dst, src, sport, rxf, t + 8, ulen - 8);
        else r.datagram(src, sport, rxf, t + 8, ulen - 8);
    }

    /** ICMP destination unreachable / port unreachable for the datagram in rxf. */
    private void portUnreachable(int ihl) {
        if (Ipv6.is(i32(rxf, 26))) return;
        int quote = ihl + 8;
        byte[] f = txf;
        System.arraycopy(rxf, 6, f, 0, 6); System.arraycopy(mac, 0, f, 6, 6); p16(f, 12, 0x0800);
        int dst = i32(rxf, 26), tot = 20 + 8 + quote;
        ipHeader(f, tot, dst, 1);
        f[34] = 3; f[35] = 3; p16(f, 36, 0); p32(f, 38, 0);
        System.arraycopy(rxf, 14, f, 42, quote);
        p16(f, 36, checksum(f, 34, 8 + quote, 0));
        link.send(f, 14 + tot);
    }

    private int ipId;
    private void ipHeader(byte[] f, int totLen, int dst) { ipHeader(f, totLen, dst, 6); }
    private void ipHeader(byte[] f, int totLen, int dst, int proto) {
        f[14] = 0x45; f[15] = 0; p16(f, 16, totLen); p16(f, 18, ipId++); p16(f, 20, 0x4000);
        f[22] = 64; f[23] = (byte) proto; p16(f, 24, 0); p32(f, 26, ip); p32(f, 30, dst);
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
    /** Index of the CRLFCRLF ending the header block, or -1. */
    static int find(byte[] b, int from, int n) {
        for (int i = from; i + 3 < from + n; i++) if (b[i] == '\r' && b[i + 1] == '\n' && b[i + 2] == '\r' && b[i + 3] == '\n') return i;
        return -1;
    }
    static int indexOf(byte[] b, int from, int to, byte v) { for (int i = from; i < to; i++) if (b[i] == v) return i; return -1; }
    static boolean containsIgnoreCase(byte[] b, int off, int len, String needle) {
        int m = needle.length();
        outer:
        for (int i = off; i + m <= off + len; i++) {
            for (int j = 0; j < m; j++) if (Character.toLowerCase((char) (b[i + j] & 0xff)) != needle.charAt(j)) continue outer;
            return true;
        }
        return false;
    }
    static int parseIp(String s) { String[] p = s.split("\\."); int v = 0; for (String x : p) v = (v << 8) | Integer.parseInt(x); return v; }
}
