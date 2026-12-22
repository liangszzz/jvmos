import com.hazelcast.config.Config;
import com.hazelcast.core.Hazelcast;
import org.jgroups.JChannel;
import org.jgroups.ObjectMessage;
import org.jgroups.Receiver;

import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.util.HashSet;
import java.util.Set;

/** Two of these (argument: "a" or "b") on two machines must find each other by multicast. */
public class Cluster {
    static int failures;
    static final String ME = "from-";

    static void check(String name, boolean ok) {
        System.out.println((ok ? "  ok   " : "  FAIL ") + name);
        if (!ok) failures++;
    }
    interface Check { boolean run() throws Exception; }
    static void step(String name, Check c) {
        try { check(name, c.run()); } catch (Throwable t) { check(name + ": " + t, false); t.printStackTrace(System.out); }
    }

    static NetworkInterface eth() throws Exception {
        return NetworkInterface.networkInterfaces().filter(i -> { try { return i.isUp() && !i.isLoopback(); } catch (Exception e) { return false; } }).findFirst().orElseThrow();
    }

    public static void main(String[] args) throws Exception {
        String me = args[0], other = me.equals("a") ? "b" : "a";
        var group = InetAddress.getByName("239.10.20.30");
        step("the interface supports multicast", () -> eth().supportsMulticast());

        step("MulticastSocket: both directions and our own copy", () -> {
            try (var s = new MulticastSocket(4446); var second = new MulticastSocket(4446)) { // a shared port
                s.joinGroup(new InetSocketAddress(group, 0), eth());
                second.joinGroup(new InetSocketAddress(group, 0), eth());
                s.setSoTimeout(500);
                second.setSoTimeout(3000);
                Set<String> got = new HashSet<>();
                byte[] out = (ME + me).getBytes();
                long end = System.nanoTime() + 60_000_000_000L;
                int after = 0;
                while (System.nanoTime() < end && after < 6) { // keep talking a little: the other side may be later
                    s.send(new DatagramPacket(out, out.length, group, 4446));
                    try {
                        for (;;) {
                            var p = new DatagramPacket(new byte[100], 100);
                            s.receive(p);
                            got.add(new String(p.getData(), 0, p.getLength()));
                            if (got.contains(ME + other)) break;
                        }
                    } catch (java.net.SocketTimeoutException e) { }
                    if (got.contains(ME + other)) after++;
                    Thread.sleep(100);
                }
                var p = new DatagramPacket(new byte[100], 100);
                second.receive(p);
                s.leaveGroup(new InetSocketAddress(group, 0), eth());
                return got.contains(ME + other) && got.contains(ME + me);
            }
        });

        step("DatagramChannel.join, loopback off, drop", () -> {
            try (var c = DatagramChannel.open(StandardProtocolFamily.INET)) {
                c.setOption(StandardSocketOptions.SO_REUSEADDR, true);
                c.setOption(StandardSocketOptions.IP_MULTICAST_LOOP, false);
                c.setOption(StandardSocketOptions.IP_MULTICAST_IF, eth());
                c.bind(new InetSocketAddress(4447));
                var key = c.join(group, eth());
                c.configureBlocking(false);
                var to = new InetSocketAddress(group, 4447);
                Set<String> got = new HashSet<>();
                var buf = ByteBuffer.allocate(100);
                long end = System.nanoTime() + 60_000_000_000L;
                int after = 0;
                while (System.nanoTime() < end && after < 20) {
                    c.send(ByteBuffer.wrap((ME + me).getBytes()), to);
                    Thread.sleep(100);
                    buf.clear();
                    while (c.receive(buf) != null) { got.add(new String(buf.array(), 0, buf.position())); buf.clear(); }
                    if (got.contains(ME + other)) after++;
                }
                key.drop();
                return !key.isValid() && got.contains(ME + other) && !got.contains(ME + me);
            }
        });

        // the old-style socket() views of the NIO channels, between the two machines (libraries mix the two APIs)
        step("ServerSocketChannel.socket() and SocketChannel.socket()", () -> {
            var far = new InetSocketAddress(me.equals("a") ? "10.7.0.2" : "10.7.0.1", 4600);
            try (var server = java.nio.channels.ServerSocketChannel.open()) {
                server.socket().bind(new InetSocketAddress(4600));
                server.socket().setSoTimeout(60_000);
                var served = new Thread(() -> {
                    try (var in = server.socket().accept()) { int b = in.getInputStream().read(); in.getOutputStream().write(b + 1); }
                    catch (Exception e) { System.out.println("  serve: " + e); }
                });
                served.start();
                Thread.sleep(3000); // the other side listens by now
                try (var c = java.nio.channels.SocketChannel.open()) {
                    c.socket().connect(far, 30_000);
                    boolean same = c.isConnected() && c.socket().getPort() == 4600 && c.getRemoteAddress().equals(far);
                    c.socket().setSoTimeout(30_000);
                    c.socket().getOutputStream().write(41);
                    int got = c.socket().getInputStream().read();
                    served.join(30_000);
                    return same && got == 42;
                }
            }
        });

        step("JGroups default stack finds the other member", () -> {
            var ch = new JChannel(); // UDP transport, multicast discovery
            var heard = new java.util.concurrent.CountDownLatch(1);
            ch.setReceiver(new Receiver() {
                public void receive(org.jgroups.Message m) { if ((ME + other).equals(m.getObject())) heard.countDown(); }
            });
            ch.connect("jvmos-test");
            long end = System.nanoTime() + 60_000_000_000L;
            while (ch.getView().size() < 2 && System.nanoTime() < end) Thread.sleep(200);
            int size = ch.getView().size();
            boolean ok = false;
            for (int i = 0; i < 50 && !ok; i++) {
                ch.send(new ObjectMessage(null, ME + me));
                ok = heard.await(200, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
            System.out.println("  view " + ch.getView());
            Thread.sleep(3000);
            ch.close();
            return size == 2 && ok;
        });

        step("Hazelcast default discovery forms a cluster of two", () -> {
            var config = new Config();
            config.setClusterName("jvmos-test");
            var hz = Hazelcast.newHazelcastInstance(config);
            long end = System.nanoTime() + 90_000_000_000L;
            while (hz.getCluster().getMembers().size() < 2 && System.nanoTime() < end) Thread.sleep(200);
            int size = hz.getCluster().getMembers().size();
            var map = hz.<String, String>getMap("m");
            map.put(me, ME + me);
            while (!map.containsKey(other) && System.nanoTime() < end) Thread.sleep(200);
            boolean ok = size == 2 && (ME + other).equals(map.get(other));

            Thread.sleep(5000); // the other side reads too
            hz.shutdown();
            return ok;
        });

        System.out.println("FAILURES: " + failures);
        System.exit(0);
    }
}
