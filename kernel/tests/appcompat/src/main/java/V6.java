import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.ConnectException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.StandardProtocolFamily;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** IPv6. "a" and "b": two machines talking to each other. "host PORT": one machine and an echo server on the host. */
public class V6 {
    static int failures;
    interface Check { boolean run() throws Exception; }
    static void step(String name, Check c) {
        boolean ok = false;
        try { ok = c.run(); } catch (Throwable t) { System.out.println("  " + t); t.printStackTrace(System.out); }
        System.out.println((ok ? "  ok   " : "  FAIL ") + name);
        if (!ok) failures++;
    }

    static final CountDownLatch bye = new CountDownLatch(1);

    /** Send {@code n} bytes and read them back. */
    static boolean echo(SocketChannel c, int n) throws Exception {
        byte[] out = new byte[n];
        new Random(n).nextBytes(out);
        var w = new Thread(() -> {
            try { for (var b = ByteBuffer.wrap(out); b.hasRemaining(); ) c.write(b); c.shutdownOutput(); }
            catch (IOException e) { System.out.println("  write: " + e); }
        });
        w.start();
        var in = ByteBuffer.allocate(n + 1);
        while (in.hasRemaining() && c.read(in) >= 0) { }
        w.join(60_000);
        return in.position() == n && Arrays.equals(out, Arrays.copyOf(in.array(), n));
    }

    static void serve() throws IOException {
        var server = ServerSocketChannel.open();
        server.bind(new InetSocketAddress(4700));
        Thread.ofPlatform().daemon().start(() -> {
            for (;;) try {
                var c = server.accept();
                Thread.ofPlatform().daemon().start(() -> {
                    var b = ByteBuffer.allocate(65536);
                    try (c) {
                        while (c.read(b) >= 0) { b.flip(); while (b.hasRemaining()) c.write(b); b.clear(); }
                    } catch (IOException e) { System.out.println("  serve: " + e); }
                });
            } catch (IOException e) { return; }
        });
        var udp = new DatagramSocket(4701);
        Thread.ofPlatform().daemon().start(() -> {
            for (;;) try {
                var p = new DatagramPacket(new byte[2000], 2000);
                udp.receive(p);
                if (p.getLength() == 3 && p.getData()[0] == 'b') bye.countDown();
                udp.send(new DatagramPacket(p.getData(), p.getLength(), p.getSocketAddress()));
            } catch (IOException e) { return; }
        });
        var http = HttpServer.create(new InetSocketAddress(4702), 0);
        http.createContext("/", x -> {
            byte[] body = ("hello " + x.getRemoteAddress().getAddress().getHostAddress()).getBytes();
            x.sendResponseHeaders(200, body.length);
            x.getResponseBody().write(body);
            x.close();
        });
        http.start();
    }

    static SocketChannel connect(InetSocketAddress to, int seconds) throws Exception {
        long end = System.nanoTime() + seconds * 1_000_000_000L;
        for (;;) {
            try { return SocketChannel.open(to); }
            catch (IOException e) { if (System.nanoTime() > end) throw e; Thread.sleep(200); }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args[0].equals("host")) {
            int port = Integer.getInteger("v6.port");
            var host = new InetSocketAddress(InetAddress.getByName("fec0::2"), port);
            step("an address from the router advertisement, and 8 MiB to the host and back", () -> {
                try (var c = connect(host, 20)) {
                    var me = ((InetSocketAddress) c.getLocalAddress()).getAddress();
                    System.out.println("  from " + me.getHostAddress() + " to " + c.getRemoteAddress());
                    return me instanceof Inet6Address && !me.isLinkLocalAddress() && echo(c, 8 << 20);
                }
            });
            step("java.net.Socket over IPv6", () -> {
                try (var s = new Socket()) {
                    s.connect(host, 10_000);
                    s.getOutputStream().write("six".getBytes());
                    return s.getInetAddress() instanceof Inet6Address && new String(s.getInputStream().readNBytes(3)).equals("six");
                }
            });
        } else {
            boolean a = args[0].equals("a");
            serve();
            var far6 = InetAddress.getByName(a ? "fd00::2" : "fd00::1");
            var farLl = InetAddress.getByName(a ? "fe80::5054:ff:fe00:702" : "fe80::5054:ff:fe00:701");
            var far4 = InetAddress.getByName(a ? "10.7.0.2" : "10.7.0.1");
            step("20 MiB to the other machine over IPv6 and back", () -> {
                try (var c = connect(new InetSocketAddress(far6, 4700), 30)) {
                    var local = ((InetSocketAddress) c.getLocalAddress()).getAddress();
                    return c.getRemoteAddress().equals(new InetSocketAddress(far6, 4700)) && local.equals(InetAddress.getByName(a ? "fd00::1" : "fd00::2")) && echo(c, 20 << 20);
                }
            });
            step("link-local address", () -> { try (var c = connect(new InetSocketAddress(farLl, 4700), 30)) { return echo(c, 100_000); } });
            step("IPv4 beside it", () -> { try (var c = connect(new InetSocketAddress(far4, 4700), 30)) { return echo(c, 1 << 20); } });
            step("a channel opened as INET6", () -> {
                try (var c = SocketChannel.open(StandardProtocolFamily.INET6)) { c.connect(new InetSocketAddress(far6, 4700)); return echo(c, 1000); }
            });
            step("a closed port refuses", () -> {
                try (var c = SocketChannel.open(new InetSocketAddress(far6, 4799))) { return false; }
                catch (ConnectException e) { return true; }
            });
            step("UDP, largest datagram", () -> {
                try (var s = new DatagramSocket()) {
                    byte[] out = new byte[1452];
                    new Random(3).nextBytes(out);
                    s.setSoTimeout(500);
                    for (int i = 0; i < 40; i++) {
                        s.send(new DatagramPacket(out, out.length, far6, 4701));
                        var p = new DatagramPacket(new byte[2000], 2000);
                        try { s.receive(p); } catch (java.net.SocketTimeoutException e) { continue; }
                        return p.getAddress().equals(far6) && Arrays.equals(out, Arrays.copyOf(p.getData(), p.getLength()));
                    }
                    return false;
                }
            });
            step("HTTP with the JDK's server and client", () -> {
                var req = HttpRequest.newBuilder(URI.create("http://[" + far6.getHostAddress() + "]:4702/")).build();
                var body = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString()).body();
                System.out.println("  " + body);
                return body.equals("hello " + InetAddress.getByName(a ? "fd00::1" : "fd00::2").getHostAddress());
            });
            // stay until the other side has finished too
            try (var s = new DatagramSocket()) {
                for (int i = 0; i < 300 && !bye.await(200, TimeUnit.MILLISECONDS); i++) s.send(new DatagramPacket("bye".getBytes(), 3, far6, 4701));
                for (int i = 0; i < 10; i++) { s.send(new DatagramPacket("bye".getBytes(), 3, far6, 4701)); Thread.sleep(100); }
            }
        }
        System.out.println("FAILURES: " + failures);
        System.exit(0);
    }
}
