package jvmos.kernel;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolverProvider;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Name resolution for {@code java.net.InetAddress} on jvmos: a DNS client over the Java UDP stack
 * ({@link NetStack#udpSend}), installed as the JDK's {@link InetAddressResolverProvider} so that
 * {@code InetAddress.getByName}, {@code HttpClient}, JDBC drivers ... resolve names without glibc or a kernel resolver.
 *
 * <ul>
 * <li>{@code -Djvmos.dns=10.0.2.3,10.0.2.2:5353,fd00::a,[fd00::b]:5353}: the servers, tried in order; absent: the JDK's built-in resolver
 *     is used for everything (it cannot reach the network on jvmos, so only /etc/hosts-style names work).</li>
 * <li>{@code -Djvmos.main.dns=off}: the application may not resolve names (UnknownHostException); {@code connect=} and
 *     {@code grant=} policies still apply to the addresses it gets.</li>
 * <li>A records, and AAAA records where the machine has a global IPv6 address; only those where it has no IPv4; CNAME chains are followed inside one answer; answers are cached for their TTL (5 s to 5 min),
 *     NXDOMAIN for 5 s; each server gets two tries (1 s, then 2 s); the transaction id and the source port are random and the
 *     reply must come from the server's address and port and repeat the question.</li>
 * <li>Names without a dot ("localhost", the host name) go to the built-in resolver, so existing behaviour does not change.</li>
 * <li>{@code -Djvmos.dns.search=}, {@code -Djvmos.dns.ndots=}, {@code -Djvmos.hosts=}: search domains and a hosts file ({@link Box});
 *     in a container names without a dot are asked for too.</li>
 * <li>Not supported: reverse lookups (InetAddress.getHostName() returns the address), TCP fallback for truncated answers.</li>
 * </ul>
 */
public final class DnsProvider extends InetAddressResolverProvider {
    static final long NEG_TTL_MS = 5_000, MIN_TTL_MS = 5_000, MAX_TTL_MS = 300_000;
    static final int CACHE_MAX = 512;
    static volatile long queries, cacheHits, failures;

    record Server(int ip, int port) { }
    record Entry(List<byte[]> addrs, long expires, String error) { }

    private static final ConcurrentHashMap<String, Entry> CACHE = new ConcurrentHashMap<>();
    private static volatile List<Server> servers;

    static List<Server> servers() {
        List<Server> s = servers;
        if (s == null) {
            s = new ArrayList<>();
            String p = System.getProperty("jvmos.dns", "");
            for (String x : p.split(",")) {
                x = x.trim();
                if (x.isEmpty()) continue;
                boolean six = x.indexOf(':') != x.lastIndexOf(':');
                int c = !six ? x.indexOf(':') : x.startsWith("[") ? x.indexOf("]:") + 1 : 0, port = c > 0 ? c : x.length();
                try {
                    String a = x.substring(0, port).replaceAll("[\\[\\]]", "");
                    s.add(new Server(six ? Ipv6.handle(Ipv6.literal(a), true, null) : NetStack.parseIp(a), c > 0 ? Integer.parseInt(x.substring(c + 1)) : 53));
                } catch (IOException | RuntimeException e) { Kernel.log("jvmos.dns: bad server '" + x + "'"); }
            }
            servers = s;
        }
        return s;
    }

    @Override public String name() { return "jvmos DNS client"; }

    @Override public InetAddressResolver get(Configuration configuration) {
        InetAddressResolver builtin = configuration.builtinResolver();
        return new InetAddressResolver() {
            public Stream<InetAddress> lookupByName(String host, LookupPolicy policy) throws UnknownHostException {
                List<byte[]> known = Box.hosts(host);
                if (known != null) { var r = pick(known, policy); if (!r.isEmpty()) return result(host, new Entry(r, 0, null)); }
                if (host.indexOf('.') < 0 && !Box.ON || host.equalsIgnoreCase("localhost") || servers().isEmpty()) return builtin.lookupByName(host, policy);
                if ((policy.characteristics() & LookupPolicy.IPV4) == 0 && !Ipv6.hasGlobal()) throw new UnknownHostException(host + ": no IPv6 on this network");
                if ("off".equals(System.getProperty("jvmos.main.dns"))) throw new UnknownHostException(host + ": name resolution is not granted to the application");
                Entry e = null, refused = null;
                for (String key : Box.candidates(host.toLowerCase(java.util.Locale.ROOT))) { // the name itself, unless there are search domains
                    e = lookup(key, host);
                    if (e.error == null) break;
                    if (e.expires != 0) continue;
                    if (!e.error.startsWith("server failure")) break; // nobody answers: the next name would wait as long
                    refused = e; // a server that cannot answer for this name (a search domain of the node, say) may know the next, as glibc has it
                }
                if (e.error != null && refused != null) e = refused;
                if (e.error == null) {
                    var r = pick(e.addrs, policy);
                    if (r.isEmpty()) throw new UnknownHostException(host + ": no address of the kind asked for");
                    e = new Entry(r, e.expires, null);
                }
                return result(host, e);
            }
            public String lookupByAddress(byte[] addr) throws UnknownHostException { throw new UnknownHostException("reverse lookups are not supported"); }
        };
    }

    /** The addresses an application asks for, in the order it wants (java.net.preferIPv6Addresses): IPv4 first unless told otherwise. */
    private static List<byte[]> pick(List<byte[]> all, InetAddressResolver.LookupPolicy policy) {
        int want = policy.characteristics();
        // "IPv4 only" is also what a JDK says that found no IPv6 in the platform layer; the stack has it all the same
        boolean four = (want & InetAddressResolver.LookupPolicy.IPV4) != 0, six = !four || !Boolean.getBoolean("java.net.preferIPv4Stack");
        List<byte[]> r = new ArrayList<>(), rest = new ArrayList<>();
        int first = (want & InetAddressResolver.LookupPolicy.IPV6_FIRST) != 0 ? 16 : 4;
        for (byte[] a : all) if (a.length == 4 ? four : six) (a.length == first ? r : rest).add(a);
        r.addAll(rest);
        return r;
    }

    private static Entry lookup(String key, String host) throws UnknownHostException {
        long now = System.nanoTime() / 1_000_000L;
        Entry e = CACHE.get(key);
        if (e != null && e.expires > now) { cacheHits++; return e; }
        e = resolve(key, host);
        if (CACHE.size() >= CACHE_MAX) CACHE.clear();
        CACHE.put(key, e);
        return e;
    }

    private static Stream<InetAddress> result(String host, Entry e) throws UnknownHostException {
        if (e.error != null) throw new UnknownHostException(host + ": " + e.error);
        List<InetAddress> r = new ArrayList<>();
        for (byte[] a : e.addrs) r.add(InetAddress.getByAddress(host, a));
        return r.stream();
    }

    // ------------------------------------------------------------------ the query
    private static final class Q implements NetStack.Datagrams {
        final LinkedBlockingQueue<byte[]> in = new LinkedBlockingQueue<>(8);
        volatile int srvIp, srvPort;
        public void datagram(int srcIp, int srcPort, byte[] d, int off, int len) {
            if (srcIp == srvIp && srcPort == srvPort) in.offer(java.util.Arrays.copyOfRange(d, off, off + len));
        }
    }

    /** The A records, and with a global IPv6 address the AAAA records after them. */
    static Entry resolve(String key, String host) throws UnknownHostException {
        if (Ipv6.hasGlobal() && !Kernel.net.v4) return resolve(key, host, 28);
        Entry four = resolve(key, host, 1);
        if (!Ipv6.hasGlobal() || Boolean.getBoolean("java.net.preferIPv4Stack") || four.expires == 0
                || "Name or service not known".equals(four.error)) return four;
        Entry six = resolve(key, host, 28);
        if (six.addrs.isEmpty()) return four;
        if (four.addrs.isEmpty()) return six;
        List<byte[]> all = new ArrayList<>(four.addrs);
        all.addAll(six.addrs);
        return new Entry(all, Math.min(four.expires, six.expires), null);
    }

    private static Entry resolve(String key, String host, int type) throws UnknownHostException {
        byte[] qname = encodeName(key);
        if (qname == null) throw new UnknownHostException(host + ": not a valid host name");
        if (Kernel.net == null) throw new UnknownHostException(host + ": the network is not up");
        queries++;
        Q q = new Q();
        int port;
        try { port = NioProvider.onLoop(() -> Kernel.net.udpBind(0, q)); } catch (IOException e) { throw new UnknownHostException(host + ": " + e.getMessage()); }
        if (port < 0) throw new UnknownHostException(host + ": no free UDP port");
        try {
            String lastError = "no DNS server answered";
            for (Server s : servers()) {
                q.srvIp = s.ip; q.srvPort = s.port;
                for (int attempt = 0; attempt < (type == 1 || !Kernel.net.v4 ? 2 : 1); attempt++) {
                    int id = ThreadLocalRandom.current().nextInt(0x10000);
                    byte[] pkt = query(id, qname, type);
                    q.in.clear();
                    final int fp = port;
                    Kernel.post(() -> Kernel.net.udpSend(fp, s.ip, s.port, pkt, 0, pkt.length));
                    long deadline = System.nanoTime() + (attempt == 0 ? 1000L : 2000L) * 1_000_000L;
                    for (;;) {
                        long rem = deadline - System.nanoTime();
                        if (rem <= 0) break;
                        byte[] r;
                        try { r = q.in.poll(rem, TimeUnit.NANOSECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new UnknownHostException(host + ": interrupted"); }
                        if (r == null) break;
                        Entry e = parse(r, id, qname, key);
                        if (e != null && e.error != null && e.error.equals("no address")) e = new Entry(e.addrs, e.expires, type == 28 ? "no IPv6 address" : "no IPv4 address");
                        if (e == null) continue; // not our answer (wrong id or question): keep waiting
                        if (e.error != null && e.error.startsWith("server failure")) { lastError = e.error; deadline = 0; break; } // next server
                        if (e.error != null || !e.addrs.isEmpty()) return e;
                        lastError = type == 1 ? "no IPv4 address" : "no IPv6 address";
                        return new Entry(List.of(), System.nanoTime() / 1_000_000L + NEG_TTL_MS, lastError);
                    }
                }
            }
            failures++;
            // not cached: a dead server should not make a name unresolvable for longer than the attempt itself
            return new Entry(List.of(), 0, lastError);
        } finally {
            Kernel.post(() -> Kernel.net.udpUnbind(port));
        }
    }

    static byte[] encodeName(String name) {
        String ascii;
        try { ascii = java.net.IDN.toASCII(name); } catch (IllegalArgumentException e) { return null; }
        if (ascii.isEmpty() || ascii.length() > 253) return null;
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        for (String label : ascii.split("\\.", -1)) {
            byte[] b = label.getBytes(StandardCharsets.US_ASCII);
            if (b.length == 0 || b.length > 63) return null;
            o.write(b.length); o.write(b, 0, b.length);
        }
        o.write(0);
        return o.toByteArray();
    }

    static byte[] query(int id, byte[] qname, int type) {
        byte[] p = new byte[12 + qname.length + 4];
        NetStack.p16(p, 0, id); NetStack.p16(p, 2, 0x0100); NetStack.p16(p, 4, 1);
        System.arraycopy(qname, 0, p, 12, qname.length);
        NetStack.p16(p, 12 + qname.length, type); NetStack.p16(p, 14 + qname.length, 1); // IN
        return p;
    }

    /** Parse a reply: null if it is not the answer to this query; otherwise addresses or an error. */
    static Entry parse(byte[] r, int id, byte[] qname, String key) {
        try {
            if (r.length < 12 || NetStack.u16(r, 0) != id) return null;
            int flags = NetStack.u16(r, 2), qd = NetStack.u16(r, 4), an = NetStack.u16(r, 6);
            if ((flags & 0x8000) == 0 || qd != 1) return null;
            int pos = 12;
            int qEnd = nameEnd(r, pos);
            if (!sameName(r, pos, qname)) return null; // the question must be the one we asked
            pos = qEnd + 4;
            long now = System.nanoTime() / 1_000_000L;
            int rcode = flags & 15;
            if (rcode == 3) return new Entry(List.of(), now + NEG_TTL_MS, "Name or service not known");
            if (rcode != 0) return new Entry(List.of(), 0, "server failure (rcode " + rcode + ")");
            Set<String> names = new HashSet<>(); names.add(key);
            List<int[]> recs = new ArrayList<>(); // type, rdata offset, rdlen, ttl, owner offset
            for (int i = 0; i < an; i++) {
                int owner = pos;
                pos = nameEnd(r, pos);
                int type = NetStack.u16(r, pos), cls = NetStack.u16(r, pos + 2);
                long ttl = ((long) NetStack.i32(r, pos + 4)) & 0xffffffffL;
                int rdlen = NetStack.u16(r, pos + 8), rd = pos + 10;
                if (rd + rdlen > r.length) return null;
                if (cls == 1) recs.add(new int[] { type, rd, rdlen, (int) Math.min(ttl, Integer.MAX_VALUE), owner });
                pos = rd + rdlen;
            }
            for (int round = 0; round < 8; round++) { // CNAME chain, whatever the order of the records
                boolean grew = false;
                for (int[] c : recs) if (c[0] == 5 && names.contains(readName(r, c[4])) && names.add(readName(r, c[1]))) grew = true;
                if (!grew) break;
            }
            List<byte[]> addrs = new ArrayList<>();
            long ttl = MAX_TTL_MS / 1000;
            for (int[] c : recs) {
                if ((c[0] == 1 && c[2] == 4 || c[0] == 28 && c[2] == 16) && names.contains(readName(r, c[4]))) {
                    byte[] a = java.util.Arrays.copyOfRange(r, c[1], c[1] + c[2]);
                    if (a.length == 4 ? a[0] == 0 || (a[0] & 0xf0) == 0xe0 : a[0] == (byte) 0xff) continue; // 0.x.x.x and multicast are not usable answers
                    addrs.add(a); ttl = Math.min(ttl, c[3]);
                }
            }
            long ms = Math.max(MIN_TTL_MS, Math.min(MAX_TTL_MS, ttl * 1000));
            if (addrs.isEmpty()) return new Entry(List.of(), now + NEG_TTL_MS, (flags & 0x0200) != 0 ? "answer truncated (no TCP fallback)" : "no address");
            return new Entry(addrs, now + ms, null);
        } catch (RuntimeException e) { // malformed: not an answer
            return null;
        }
    }

    /** Offset just after the (possibly compressed) name starting at {@code p}. */
    static int nameEnd(byte[] r, int p) {
        for (int guard = 0; guard < 128; guard++) {
            int l = r[p] & 0xff;
            if (l == 0) return p + 1;
            if ((l & 0xc0) == 0xc0) return p + 2;
            p += 1 + l;
        }
        throw new IllegalStateException("bad name");
    }

    static String readName(byte[] r, int p) {
        StringBuilder sb = new StringBuilder();
        for (int hops = 0, guard = 0; guard < 256; guard++) {
            int l = r[p] & 0xff;
            if (l == 0) break;
            if ((l & 0xc0) == 0xc0) { if (++hops > 16) throw new IllegalStateException("loop"); p = ((l & 0x3f) << 8) | (r[p + 1] & 0xff); continue; }
            if (sb.length() > 0) sb.append('.');
            sb.append(new String(r, p + 1, l, StandardCharsets.US_ASCII));
            p += 1 + l;
        }
        return sb.toString().toLowerCase(java.util.Locale.ROOT);
    }

    static boolean sameName(byte[] r, int p, byte[] qname) {
        // the question name in a reply is not compressed in practice; compare decoded names to be safe
        String a = readName(r, p), b = readName(qname, 0);
        return a.equals(b);
    }
}
