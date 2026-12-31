package jvmos.kernel;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * IPv6 beside the IPv4 stack. Inside the machine a peer's IPv6 address is a 32-bit handle from 240.0.0.0/4 (a range that is
 * never on the wire), so connections, ports and queues are the same for both protocols; only the frames differ, and they are
 * translated here: {@link #input} rewrites a received IPv6 TCP or UDP frame into the internal IPv4 form, {@link #output} does
 * the reverse. Also here: neighbour discovery (RFC 4861; what it learns goes into the stack's ARP cache under the handle),
 * ICMPv6 echo, the link-local address, and a global address set by hand ({@code jvmos.ip6=addr[/prefix]}, {@code jvmos.gw6}) or
 * taken from a router advertisement (RFC 4862); reports of the groups neighbour discovery needs, for switches that listen to
 * them (RFC 2710); "packet too big" (RFC 8201), which makes the segments of its connection smaller.
 *
 * <p>In a container: {@code jvmos.ip6.shown}: the address others reach this machine at, if it is not the one on the wire;
 * {@code jvmos.neighbours6}: as {@link Box#NEIGHBOURS}, for ::1.
 *
 * <p>Not implemented: extension headers and fragments (dropped), IPv6 multicast for applications, privacy addresses.
 */
final class Ipv6 {
    static final int MSS = NetStack.MTU - 60, MAX_UDP_PAYLOAD = NetStack.MTU - 48;
    private static final int MAX_HANDLES = 4096;

    // ---------------------------------------------------------------- handles
    private static final byte[][] TABLE = new byte[MAX_HANDLES][];
    private static final boolean[] PINNED = new boolean[MAX_HANDLES]; // asked for by the application or configured: never reused
    private static final Map<ByteBuffer, Integer> INDEX = new HashMap<>();
    private static int next;

    static boolean is(int a) { return (a >>> 28) == 0xf && a != -1; }

    /** The handle of an address; 0 if the table is full. {@code pin}: it stays for good. */
    static synchronized int handle(byte[] addr, boolean pin, NetStack busy) {
        Integer h = INDEX.get(ByteBuffer.wrap(addr));
        int i;
        if (h != null) i = h & 0xfffffff;
        else {
            i = -1;
            for (int n = 0; n < MAX_HANDLES && i < 0; n++, next = (next + 1) % MAX_HANDLES)
                if (TABLE[next] == null || !PINNED[next] && busy != null && !busy.inUse(0xf0000000 | next)) i = next;
            if (i < 0) return 0;
            if (TABLE[i] != null) { INDEX.remove(ByteBuffer.wrap(TABLE[i])); if (busy != null) busy.forget(0xf0000000 | i); }
            TABLE[i] = addr.clone();
            INDEX.put(ByteBuffer.wrap(TABLE[i]), 0xf0000000 | i);
        }
        if (pin) PINNED[i] = true;
        return 0xf0000000 | i;
    }

    static synchronized byte[] address(int h) { return TABLE[h & 0xfffffff]; }

    static InetAddress inet(int h) {
        try { return InetAddress.getByAddress(address(h)); } catch (UnknownHostException e) { throw new IllegalStateException(e); }
    }

    // ---------------------------------------------------------------- this machine
    static volatile boolean enabled;
    private static byte[] local, global; // our addresses (global: null until configured)
    private static byte[] shown;         // what the application is told instead of global, or null
    private static int prefix = 64;      // of the global address: who shares it is on this link
    private static int router;           // handle of the default router, 0: none
    private static boolean fixed;        // address and router were set by hand: advertisements change nothing
    static int neighbours;               // handle, 0: none
    private static final byte[] ALL_NODES = { -1, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1 };
    private static final byte[] ALL_ROUTERS = { -1, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2 };

    static boolean hasGlobal() { return global != null; }

    static boolean own(byte[] a) { return enabled && (java.util.Arrays.equals(a, local) || java.util.Arrays.equals(a, global)); }

    /** Is this an address of this machine, on the wire or as the application knows it? */
    static boolean mine(byte[] a) { return own(a) || enabled && java.util.Arrays.equals(a, shown); }

    /** Our address as seen by the peer with handle {@code peer}. */
    static byte[] source(int peer) { return global == null || linkLocal(address(peer)) ? local : global; }
    /** ... and as the application is told. */
    static byte[] shown(int peer) { byte[] a = source(peer); return a == global && shown != null ? shown : a; }
    /** The handle under which the application is told this machine's address, 0 if there is no global one. */
    static int shownHandle() { return global == null ? 0 : handle(shown != null ? shown : global, true, null); }

    private static boolean linkLocal(byte[] a) { return a[0] == (byte) 0xfe && (a[1] & 0xc0) == 0x80; }

    private static byte[] withInterfaceId(byte[] prefix, byte[] mac) { // modified EUI-64
        byte[] a = java.util.Arrays.copyOf(prefix, 16);
        a[8] = (byte) (mac[0] ^ 2); a[9] = mac[1]; a[10] = mac[2]; a[11] = -1; a[12] = -2; a[13] = mac[3]; a[14] = mac[4]; a[15] = mac[5];
        return a;
    }

    private final NetStack net;
    private Ipv6(NetStack net) { this.net = net; }

    static Ipv6 start(NetStack net) {
        if ("off".equals(System.getProperty("jvmos.ip6"))) return null;
        Ipv6 v = new Ipv6(net);
        byte[] ll = new byte[16];
        ll[0] = (byte) 0xfe; ll[1] = (byte) 0x80;
        local = withInterfaceId(ll, net.mac);
        String conf = System.getProperty("jvmos.ip6", "auto");
        try {
            if (!conf.equals("auto")) {
                int slash = conf.indexOf('/');
                if (slash >= 0) prefix = Math.max(0, Math.min(128, Integer.parseInt(conf.substring(slash + 1))));
                global = literal(slash < 0 ? conf : conf.substring(0, slash));
                String gw = System.getProperty("jvmos.gw6");
                if (gw != null) { router = handle(literal(gw), true, null); fixed = true; }
                String as = System.getProperty("jvmos.ip6.shown"), near = System.getProperty("jvmos.neighbours6");
                if (as != null) shown = literal(as);
                if (near != null) neighbours = handle(literal(near), true, null);
            }
        } catch (UnknownHostException | RuntimeException e) {
            Kernel.log("jvmos.ip6: " + e);
        }
        enabled = true;
        return v;
    }

    static byte[] literal(String s) throws UnknownHostException {
        byte[] a = InetAddress.getByName(s).getAddress(); // a literal: nothing is looked up
        if (a.length != 16) throw new UnknownHostException(s + " is not an IPv6 address");
        return a;
    }

    /** Ask for a router advertisement (when the global address is not set by hand). */
    void solicitRouter() {
        reportGroups();
        if (global != null) return;
        byte[] m = new byte[16];
        m[0] = (byte) 133;
        m[8] = 1; m[9] = 1; System.arraycopy(net.mac, 0, m, 10, 6); // source link-layer address
        sendIcmp(m, local, ALL_ROUTERS, multicastMac(ALL_ROUTERS), 255);
    }

    String describe() {
        try {
            return "ipv6 " + InetAddress.getByAddress(local).getHostAddress()
                    + (global == null ? "" : " " + InetAddress.getByAddress(global).getHostAddress())
                    + (router == 0 ? "" : " router " + inet(router).getHostAddress());
        } catch (UnknownHostException e) { throw new IllegalStateException(e); }
    }

    int nextHop(int dst) {
        byte[] a = address(dst);
        return onLink(a) ? dst : router;
    }
    private static boolean onLink(byte[] a) {
        if (linkLocal(a)) return true;
        if (global == null) return false;
        int whole = prefix >> 3, rest = prefix & 7;
        return java.util.Arrays.equals(a, 0, whole, global, 0, whole) && (rest == 0 || ((a[whole] ^ global[whole]) & 0xff) >> (8 - rest) == 0);
    }
    /** Is there a way to this address? */
    static boolean routable(byte[] a) { return enabled && (mine(a) || onLink(a) || router != 0); }

    // ---------------------------------------------------------------- neighbour discovery
    private static byte[] multicastMac(byte[] group) { return new byte[] { 0x33, 0x33, group[12], group[13], group[14], group[15] }; }

    private static byte[] solicitedNode(byte[] a) { return new byte[] { -1, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, -1, a[13], a[14], a[15] }; }

    /** Ask who has the address behind a handle. */
    void solicit(int target) {
        byte[] a = address(target), to = solicitedNode(a), m = new byte[32];
        m[0] = (byte) 135;
        System.arraycopy(a, 0, m, 8, 16);
        m[24] = 1; m[25] = 1; System.arraycopy(net.mac, 0, m, 26, 6);
        sendIcmp(m, source(target), to, multicastMac(to), 255);
    }

    /** Tell switches which groups this machine listens to (MLDv1 reports): one that keeps count would not pass on solicitations. */
    private void reportGroups() {
        report(solicitedNode(local));
        if (global != null) report(solicitedNode(global));
    }
    private void report(byte[] group) {
        byte[] f = frame(multicastMac(group), local, group, 0, 32, 1);
        f[54] = 58; f[56] = 5; f[57] = 2; f[60] = 1; // hop-by-hop: router alert, padding
        f[62] = (byte) 131;
        System.arraycopy(group, 0, f, 70, 16);
        NetStack.p16(f, 64, NetStack.checksum(f, 62, 24, pseudo(local, group, 24, 58)));
        net.sendRaw(f);
    }

    private static int sum(byte[] a, int off, int len) {
        int s = 0;
        for (int i = off; i < off + len; i += 2) s += ((a[i] & 0xff) << 8) | (a[i + 1] & 0xff);
        return s;
    }
    /** The pseudo-header's share of a checksum. */
    private static long pseudo(byte[] src, byte[] dst, int len, int proto) { return (long) sum(src, 0, 16) + sum(dst, 0, 16) + len + proto; }

    /** The IPv4 form's share, between the handle and this machine. */
    private long pseudo4(int h, int len, int proto) { return (long) (h >>> 16) + (h & 0xffff) + (net.ip >>> 16) + (net.ip & 0xffff) + len + proto; }
    /** A checksum that was made with one pseudo-header, for another: what was wrong stays wrong, and the data is not read. */
    private static int moved(int ck, long from, long to) {
        long s = ck + from + 0xffffL * 64 - to; // both are far below 64 * 0xffff
        while (s >> 16 != 0) s = (s & 0xffff) + (s >> 16);
        return (int) s;
    }

    private byte[] frame(byte[] dstMac, byte[] src, byte[] dst, int proto, int plen, int hops) {
        byte[] f = new byte[54 + plen];
        System.arraycopy(dstMac, 0, f, 0, 6); System.arraycopy(net.mac, 0, f, 6, 6);
        NetStack.p16(f, 12, 0x86dd);
        f[14] = 0x60; NetStack.p16(f, 18, plen); f[20] = (byte) proto; f[21] = (byte) hops;
        System.arraycopy(src, 0, f, 22, 16); System.arraycopy(dst, 0, f, 38, 16);
        return f;
    }

    private void sendIcmp(byte[] m, byte[] src, byte[] dst, byte[] dstMac, int hops) {
        byte[] f = frame(dstMac, src, dst, 58, m.length, hops);
        System.arraycopy(m, 0, f, 54, m.length);
        NetStack.p16(f, 56, 0);
        NetStack.p16(f, 56, NetStack.checksum(f, 54, m.length, pseudo(src, dst, m.length, 58)));
        net.sendRaw(f);
    }

    // ---------------------------------------------------------------- input
    /**
     * A received IPv6 frame. Neighbour discovery and echo are answered here; TCP and UDP are rewritten in place into an IPv4
     * frame from the sender's handle, and its new length returned. 0: nothing more to do.
     */
    int input(byte[] f, int len) {
        if (len < 54 || (f[14] & 0xf0) != 0x60) return 0;
        int plen = NetStack.u16(f, 18), proto = f[20] & 0xff, hops = f[21] & 0xff;
        if (54 + plen > len) return 0;
        byte[] src = java.util.Arrays.copyOfRange(f, 22, 38), dst = java.util.Arrays.copyOfRange(f, 38, 54);
        if (proto == 0) { query(f, plen, src, dst, hops); return 0; }
        boolean unicast = own(dst);
        if (!unicast && !(proto == 58 && (java.util.Arrays.equals(dst, ALL_NODES)
                || java.util.Arrays.equals(dst, solicitedNode(local)) || global != null && java.util.Arrays.equals(dst, solicitedNode(global))))) return 0;
        if (src[0] == (byte) 0xff) return 0;
        if (proto == 58) {
            if (plen >= 8 && NetStack.checksum(f, 54, plen, pseudo(src, dst, plen, 58)) == 0) icmp(f, plen, src, dst, hops);
            else net.badChecksum++;
            return 0;
        }
        if (!unicast || proto != 6 && proto != 17 || plen < (proto == 6 ? 20 : 8)) return 0;
        long pseudo = pseudo(src, dst, plen, proto);
        if (proto == 17 && f[60] == 0 && f[61] == 0) { net.badChecksum++; return 0; } // not optional here
        int h = handle(src, false, net);
        if (h == 0) { net.dropped++; return 0; }
        if (nextHop(h) == h && !net.knows(h, f, 6)) {
            if (NetStack.checksum(f, 54, plen, pseudo) != 0) { net.badChecksum++; return 0; }
            net.learn(h, f, 6);
        }
        System.arraycopy(f, 54, f, 34, plen);
        NetStack.p16(f, 12, 0x0800);
        int tot = 20 + plen;
        f[14] = 0x45; f[15] = 0; NetStack.p16(f, 16, tot); NetStack.p16(f, 18, 0); NetStack.p16(f, 20, 0x4000);
        f[22] = (byte) hops; f[23] = (byte) proto; NetStack.p16(f, 24, 0);
        NetStack.p32(f, 26, h); NetStack.p32(f, 30, net.ip);
        NetStack.p16(f, 24, NetStack.checksum(f, 14, 20, 0));
        int at = 34 + (proto == 6 ? 16 : 6), ck = moved(NetStack.u16(f, at), pseudo, pseudo4(h, plen, proto)); // the stack verifies it
        NetStack.p16(f, at, ck == 0 ? 0xffff : ck);
        return 14 + tot;
    }

    /** A router asks who listens to what (MLD): the only message with an extension header that is read. */
    private void query(byte[] f, int plen, byte[] src, byte[] dst, int hops) {
        if (plen < 32 || f[54] != 58 || f[55] != 0 || f[62] != (byte) 130 || hops != 1 || !linkLocal(src)) return;
        if (NetStack.checksum(f, 62, plen - 8, pseudo(src, dst, plen - 8, 58)) == 0) reportGroups();
    }

    private void icmp(byte[] f, int plen, byte[] src, byte[] dst, int hops) {
        int type = f[54] & 0xff;
        boolean unspecified = java.util.Arrays.equals(src, new byte[16]);
        if (type == 128) { // echo request
            if (unspecified) return;
            byte[] m = java.util.Arrays.copyOfRange(f, 54, 54 + plen);
            m[0] = (byte) 129;
            byte[] mac = java.util.Arrays.copyOfRange(f, 6, 12);
            sendIcmp(m, own(dst) ? dst : local, src, mac, 64);
            net.icmpEchos++;
            return;
        }
        if (type == 2 && plen >= 8 + 40 + 20 && (f[62] & 0xf0) == 0x60 && f[68] == 6 && own(java.util.Arrays.copyOfRange(f, 70, 86))) { // too big: a TCP segment of ours
            int h = handle(java.util.Arrays.copyOfRange(f, 86, 102), false, net);
            if (h != 0) net.tooBig(h, NetStack.u16(f, 104), NetStack.u16(f, 102), NetStack.i32(f, 106), Math.max(1280, NetStack.i32(f, 58)) - 60);
            return;
        }
        if (hops != 255) return; // neighbour discovery only from this link
        if (type == 135 && plen >= 24) { // neighbour solicitation
            byte[] target = java.util.Arrays.copyOfRange(f, 62, 78);
            if (!own(target)) return;
            byte[] m = new byte[32];
            m[0] = (byte) 136;
            m[4] = unspecified ? (byte) 0x20 : 0x60; // solicited, override
            System.arraycopy(target, 0, m, 8, 16);
            m[24] = 2; m[25] = 1; System.arraycopy(net.mac, 0, m, 26, 6);
            if (unspecified) { sendIcmp(m, target, ALL_NODES, multicastMac(ALL_NODES), 255); return; }
            byte[] mac = java.util.Arrays.copyOfRange(f, 6, 12);
            int h = handle(src, false, net);
            if (h != 0) net.learn(h, mac, 0);
            sendIcmp(m, target, src, mac, 255);
        } else if (type == 136 && plen >= 24) { // neighbour advertisement
            int h = handle(java.util.Arrays.copyOfRange(f, 62, 78), false, net);
            if (h != 0) net.learn(h, f, 6);
        } else if (type == 134 && plen >= 16 && linkLocal(src) && !fixed) { // router advertisement
            int lifetime = NetStack.u16(f, 60);
            boolean changed = false;
            for (int o = 54 + 16; o + 8 <= 54 + plen; ) {
                int l = (f[o + 1] & 0xff) * 8;
                if (l == 0 || o + l > 54 + plen) break;
                // prefix information: a /64 that addresses may be made from
                if (f[o] == 3 && l == 32 && f[o + 2] == 64 && (f[o + 3] & 0x40) != 0 && global == null && !linkLocal(java.util.Arrays.copyOfRange(f, o + 16, o + 32))) {
                    global = withInterfaceId(java.util.Arrays.copyOfRange(f, o + 16, o + 32), net.mac);
                    report(solicitedNode(global));
                    changed = true;
                }
                o += l;
            }
            if (lifetime > 0 && router == 0) {
                router = handle(src, true, net);
                changed = true;
            }
            if (router != 0 && src != null) net.learn(handle(src, true, net), f, 6);
            if (changed) Kernel.log(describe());
        }
    }

    // ---------------------------------------------------------------- output
    private final byte[] out = new byte[2048];

    /** An internal IPv4-form TCP or UDP frame to a handle becomes an IPv6 frame in {@link #sent()}; its length, 0 if there is nothing to send. */
    int output(byte[] f, int len) {
        int proto = f[23] & 0xff, plen = NetStack.u16(f, 16) - 20, peer = NetStack.i32(f, 30);
        if (proto != 6 && proto != 17 || 34 + plen > len || 54 + plen > out.length) return 0;
        byte[] src = source(peer), dst = address(peer);
        System.arraycopy(f, 0, out, 0, 12);
        NetStack.p16(out, 12, 0x86dd);
        out[14] = 0x60; out[15] = 0; out[16] = 0; out[17] = 0; NetStack.p16(out, 18, plen); out[20] = (byte) proto; out[21] = f[22];
        System.arraycopy(src, 0, out, 22, 16); System.arraycopy(dst, 0, out, 38, 16);
        System.arraycopy(f, 34, out, 54, plen);
        int at = 54 + (proto == 6 ? 16 : 6), ck = moved(NetStack.u16(out, at), pseudo4(peer, plen, proto), pseudo(src, dst, plen, proto));
        NetStack.p16(out, at, proto == 17 && ck == 0 ? 0xffff : ck);
        return 54 + plen;
    }
    byte[] sent() { return out; }
}
