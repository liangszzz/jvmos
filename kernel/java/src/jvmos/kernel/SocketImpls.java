package jvmos.kernel;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.util.HashMap;
import java.util.Map;

/**
 * {@code java.net.Socket}, {@code ServerSocket} and {@code DatagramSocket} on the Java network stack. The JDK builds them on
 * its own kernel sockets, not on the {@link java.nio.channels.spi.SelectorProvider}; these implementations, installed through
 * the JDK's socket factories, put them on the channels of {@link NioProvider} instead. JDBC drivers, Redis and mail clients,
 * {@code HttpURLConnection} and the like all come this way, and the same port grants and connection quotas apply to them.
 */
@SuppressWarnings("deprecation") // the socket factories are deprecated, but are the only hook the JDK has
final class SocketImpls {
    static void install(NioProvider p) throws IOException {
        Socket.setSocketImplFactory(() -> new Stream(p));
        ServerSocket.setSocketFactory(() -> new Stream(p));
        DatagramSocket.setDatagramSocketImplFactory(() -> new Datagram(p));
    }

    private static SocketException closed() { return new SocketException("Socket closed"); }

    /** Options that have no effect on this stack are remembered, so that reading them back works. */
    private static Object fixed(Map<Integer, Object> set, int id) {
        Object v = set.get(id);
        if (v != null) return v;
        return switch (id) {
            case SocketOptions.SO_RCVBUF, SocketOptions.SO_SNDBUF -> 65536;
            case SocketOptions.IP_TOS, SocketOptions.SO_TIMEOUT -> 0;
            default -> Boolean.FALSE; // SO_LINGER included: off
        };
    }

    static final class Stream extends SocketImpl {
        private final NioProvider prov;
        private final Map<Integer, Object> options = new HashMap<>();
        private volatile NioProvider.Sock sock;
        private volatile NioProvider.Srv srv;
        private InetAddress bindAddr;
        private volatile int timeout;
        private volatile boolean shut, inputShut;

        Stream(NioProvider p) { prov = p; }

        protected void create(boolean stream) throws IOException { if (!stream) throw new SocketException("not a stream socket"); }

        protected void connect(String host, int port) throws IOException { connect(new InetSocketAddress(InetAddress.getByName(host), port), 0); }
        protected void connect(InetAddress a, int port) throws IOException { connect(new InetSocketAddress(a, port), 0); }
        protected void connect(SocketAddress to, int ms) throws IOException {
            if (shut) throw closed();
            if (!(to instanceof InetSocketAddress ia)) throw new IllegalArgumentException("unsupported address type");
            if (ia.isUnresolved()) throw new UnknownHostException(ia.getHostName());
            var ch = (NioProvider.Sock) prov.openSocketChannel();
            sock = ch;
            try {
                ch.connectTimed(ia, ms);
            } catch (ClosedChannelException e) {
                throw closed();
            } catch (IOException e) {
                ch.close();
                throw e;
            }
            address = ia.getAddress();
            this.port = ia.getPort();
            localport = ch.localPort();
        }

        protected void bind(InetAddress host, int lport) throws IOException {
            bindAddr = host;
            localport = lport;
        }

        protected void listen(int backlog) throws IOException {
            var ch = (NioProvider.Srv) prov.openServerSocketChannel();
            ch.bind(new InetSocketAddress(bindAddr, localport), backlog);
            srv = ch;
            localport = ch.port;
        }

        protected void accept(SocketImpl s) throws IOException {
            var server = srv;
            if (server == null) throw closed();
            Stream t = (Stream) s;
            try {
                t.sock = server.acceptTimed(timeout);
            } catch (ClosedChannelException e) {
                throw closed();
            }
            InetSocketAddress peer = (InetSocketAddress) t.sock.getRemoteAddress();
            t.address = peer.getAddress();
            t.port = peer.getPort();
            t.localport = localport;
        }

        private NioProvider.Sock sock() throws IOException {
            var s = sock;
            if (shut || s == null) throw closed();
            return s;
        }

        protected InputStream getInputStream() throws IOException {
            sock();
            return new InputStream() {
                public int read() throws IOException {
                    byte[] one = new byte[1];
                    return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
                }
                public int read(byte[] b, int off, int len) throws IOException {
                    var s = sock();
                    if (len == 0) return 0;
                    if (inputShut) return -1;
                    try {
                        return s.readTimed(ByteBuffer.wrap(b, off, len), timeout);
                    } catch (ClosedChannelException e) {
                        throw closed();
                    }
                }
                public int available() throws IOException { return inputShut ? 0 : sock().available(); }
                public void close() throws IOException { Stream.this.close(); }
            };
        }

        protected OutputStream getOutputStream() throws IOException {
            sock();
            return new OutputStream() {
                public void write(int b) throws IOException { write(new byte[] { (byte) b }, 0, 1); }
                public void write(byte[] b, int off, int len) throws IOException {
                    var s = sock();
                    ByteBuffer src = ByteBuffer.wrap(b, off, len);
                    try {
                        while (src.hasRemaining()) s.write(src);
                    } catch (ClosedChannelException e) {
                        throw closed();
                    }
                }
                public void close() throws IOException { Stream.this.close(); }
            };
        }

        protected int available() throws IOException { return inputShut ? 0 : sock().available(); }

        protected void close() throws IOException {
            shut = true;
            var s = sock;
            if (s != null) s.close();
            var l = srv;
            if (l != null) l.close();
        }

        protected void shutdownInput() throws IOException { inputShut = true; var s = sock; if (s != null) s.changed(); }
        protected void shutdownOutput() throws IOException { sock().shutdownOutput(); }
        protected boolean supportsUrgentData() { return false; }
        protected void sendUrgentData(int data) throws IOException { throw new SocketException("urgent data is not supported"); }

        public void setOption(int id, Object value) throws SocketException {
            if (shut) throw closed();
            if (id == SocketOptions.SO_TIMEOUT) timeout = (Integer) value;
            synchronized (options) { options.put(id, value); }
        }

        public Object getOption(int id) throws SocketException {
            if (shut) throw closed();
            if (id == SocketOptions.SO_BINDADDR) {
                try {
                    var s = sock;
                    if (s != null && s.getLocalAddress() instanceof InetSocketAddress a) return a.getAddress();
                    return bindAddr != null ? bindAddr : InetAddress.getByAddress(new byte[4]);
                } catch (IOException e) { throw new SocketException(e.getMessage()); }
            }
            synchronized (options) { return fixed(options, id); }
        }
    }

    static final class Datagram extends DatagramSocketImpl {
        private final NioProvider prov;
        private final Map<Integer, Object> options = new HashMap<>();
        private volatile NioProvider.Dgram ch;
        private volatile int timeout, ttl = 64;
        private volatile InetAddress bound;

        Datagram(NioProvider p) { prov = p; }
        /** The {@code socket()} view of a channel. */
        Datagram(NioProvider.Dgram channel) { prov = channel.prov; ch = channel; }

        protected void create() throws SocketException {
            try {
                if (ch == null) ch = (NioProvider.Dgram) prov.openDatagramChannel();
            } catch (SocketException e) {
                throw e;
            } catch (IOException e) {
                throw new SocketException(e.getMessage());
            }
        }

        private NioProvider.Dgram ch() throws SocketException {
            var c = ch;
            if (c == null || !c.isOpen()) throw closed();
            return c;
        }

        protected void bind(int lport, InetAddress laddr) throws SocketException {
            try {
                ch().bind(new InetSocketAddress(laddr, lport));
                bound = laddr;
                localPort = ((InetSocketAddress) ch().getLocalAddress()).getPort();
            } catch (SocketException e) {
                throw e;
            } catch (IOException e) {
                throw new SocketException(e.getMessage());
            }
        }

        protected void connect(InetAddress a, int port) throws SocketException {
            try {
                ch().connect(new InetSocketAddress(a, port));
            } catch (SocketException e) {
                throw e;
            } catch (IOException e) {
                throw new SocketException(e.getMessage());
            }
        }
        protected void disconnect() {
            try { ch().disconnect(); } catch (IOException e) { /* closed: nothing to undo */ }
        }

        protected void send(DatagramPacket p) throws IOException {
            ch().send(ByteBuffer.wrap(p.getData(), p.getOffset(), p.getLength()), p.getSocketAddress());
        }

        private void fill(DatagramPacket p, NioProvider.Dgram.Pkt k) {
            // the packet's buffer length is private to DatagramPacket and setLength() shrinks it: go by the array
            int n = Math.min(k.data().length, p.getData().length - p.getOffset());
            System.arraycopy(k.data(), 0, p.getData(), p.getOffset(), n);
            p.setLength(n);
            p.setSocketAddress(k.from() != null ? k.from() : NioProvider.peer(k.ip(), k.port()));
        }

        protected void receive(DatagramPacket p) throws IOException { fill(p, ch().takeTimed(timeout, false)); }
        protected int peek(InetAddress i) throws IOException { return ch().takeTimed(timeout, true).port(); }
        protected int peekData(DatagramPacket p) throws IOException {
            var k = ch().takeTimed(timeout, true);
            fill(p, k);
            return k.port();
        }

        protected void setTTL(byte t) { setTimeToLive(t & 0xff); }
        protected byte getTTL() { return (byte) ttl; }
        protected void setTimeToLive(int t) { ttl = t; var c = ch; if (c != null) c.multicastOptions(t, c.multicastLoop(), c.multicastInterface()); }
        protected int getTimeToLive() { var c = ch; return c != null ? c.multicastTtl() : ttl; }
        private final Map<InetAddress, java.nio.channels.MembershipKey> member = new HashMap<>();

        protected void join(InetAddress g) throws IOException { member.put(g, ch().join(g, ch().multicastInterface())); }
        protected void leave(InetAddress g) throws IOException {
            var k = member.remove(g);
            if (k == null) throw new SocketException("not a member of " + g);
            k.drop();
        }
        protected void joinGroup(SocketAddress g, NetworkInterface i) throws IOException {
            InetAddress a = ((InetSocketAddress) g).getAddress();
            member.put(a, ch().join(a, i != null ? i : ch().multicastInterface()));
        }
        protected void leaveGroup(SocketAddress g, NetworkInterface i) throws IOException { leave(((InetSocketAddress) g).getAddress()); }

        protected void close() {
            var c = ch;
            try { if (c != null) c.close(); } catch (IOException e) { /* nothing left to do */ }
        }

        public void setOption(int id, Object value) throws SocketException {
            if (id == SocketOptions.SO_TIMEOUT) timeout = (Integer) value;
            var c = ch();
            if (id == SocketOptions.SO_REUSEADDR || id == SocketOptions.SO_REUSEPORT) c.reuse((Boolean) value);
            // the legacy sense of this option is "disabled"
            if (id == SocketOptions.IP_MULTICAST_LOOP) c.multicastOptions(c.multicastTtl(), !(Boolean) value, c.multicastInterface());
            if (id == SocketOptions.IP_MULTICAST_IF2) c.multicastOptions(c.multicastTtl(), c.multicastLoop(), (NetworkInterface) value);
            synchronized (options) { options.put(id, value); }
        }

        public Object getOption(int id) throws SocketException {
            if (id == SocketOptions.SO_BINDADDR) {
                InetAddress at = bound;
                if (at != null && !at.isAnyLocalAddress()) return at;
                try { return InetAddress.getByAddress(new byte[4]); } catch (UnknownHostException e) { throw new SocketException(e.getMessage()); }
            }
            var c = ch();
            if (id == SocketOptions.IP_MULTICAST_LOOP) return !c.multicastLoop();
            if (id == SocketOptions.SO_REUSEADDR) return c.reuse();
            if (id == SocketOptions.IP_MULTICAST_IF2) return c.multicastInterface();
            synchronized (options) { return fixed(options, id); }
        }
    }
}
