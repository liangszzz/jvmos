import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.DatagramPacket;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.*;

import java.io.*;
import java.net.*;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.Pipe;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.concurrent.*;

/**
 * Each check starts a server with one library and talks to it over 127.0.0.1. With the argument "serve" the HTTP servers
 * stay up afterwards (ports 8081-8086), so that they can be tested from outside too.
 */
public class NetCompat {
    static int failures;

    interface Check { void run() throws Exception; }

    static void check(String name, Check c) {
        String only = System.getProperty("only");
        if (only != null && !name.contains(only)) return;
        var result = new CompletableFuture<Void>();
        Thread.ofPlatform().daemon().start(() -> {
            try { c.run(); result.complete(null); } catch (Throwable t) { result.completeExceptionally(t); }
        });
        long t0 = System.nanoTime();
        try {
            result.get(30, TimeUnit.SECONDS);
            System.out.printf("  ok   %s (%d ms)%n", name, (System.nanoTime() - t0) / 1_000_000);
        } catch (Exception e) {
            failures++;
            Throwable t = e.getCause() == null ? e : e.getCause();
            var sb = new StringBuilder(t.toString());
            while (t.getCause() != null && t.getCause() != t) sb.append(" <- ").append(t = t.getCause());
            StackTraceElement[] st = t.getStackTrace();
            for (int i = 0; i < Math.min(4, st.length); i++) sb.append(" @ ").append(st[i]);
            System.out.println("  FAIL " + name + ": " + sb);
        }
    }

    static void expect(Object got, Object want) { if (!want.equals(got)) throw new AssertionError("got " + got + ", want " + want); }

    static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();

    static String get(int port) throws Exception {
        var r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/")).timeout(Duration.ofSeconds(10)).build();
        return HTTP.send(r, HttpResponse.BodyHandlers.ofString()).body();
    }

    public static void main(String[] args) throws Exception {
        check("java.net.Socket / ServerSocket, with SO_TIMEOUT", () -> {
            for (int round = 0; round < Integer.getInteger("rounds", 1); round++)
            try (var ss = new ServerSocket(9001)) {
                var server = Thread.ofVirtual().start(() -> {
                    try (var s = ss.accept()) { s.getInputStream().transferTo(s.getOutputStream()); } catch (IOException e) { throw new UncheckedIOException(e); }
                });
                try (var s = new Socket("127.0.0.1", 9001)) {
                    s.setTcpNoDelay(true);
                    byte[] big = new byte[2_000_000];
                    for (int i = 0; i < big.length; i++) big[i] = (byte) (i * 31);
                    var writer = Thread.ofVirtual().start(() -> {
                        try { s.getOutputStream().write(big); s.shutdownOutput(); } catch (IOException e) { throw new UncheckedIOException(e); }
                    });
                    byte[] back = s.getInputStream().readAllBytes();
                    writer.join();
                    if (!java.util.Arrays.equals(big, back)) throw new AssertionError("echo differs: " + back.length + " of " + big.length + " bytes, first difference at " + java.util.Arrays.mismatch(big, back));
                }
                server.join();
                try (var s = new Socket()) {
                    s.connect(new InetSocketAddress("localhost", 9001), 3000);
                    s.setSoTimeout(300);
                    try { s.getInputStream().read(); throw new AssertionError("no timeout"); } catch (SocketTimeoutException ok) { }
                }
                ss.setSoTimeout(200);
                try { ss.accept(); ss.accept(); throw new AssertionError("no accept timeout"); } catch (SocketTimeoutException ok) { }
            }
        });
        check("connection refused is reported", () -> {
            try (var s = new Socket("127.0.0.1", 9999)) { throw new AssertionError("connected"); } catch (ConnectException ok) { }
        });
        check("java.net.DatagramSocket", () -> {
            try (var server = new DatagramSocket(9002); var client = new DatagramSocket()) {
                server.setSoTimeout(5000);
                client.setSoTimeout(5000);
                client.send(new java.net.DatagramPacket("ping".getBytes(), 4, InetAddress.getByName("127.0.0.1"), 9002));
                var p = new java.net.DatagramPacket(new byte[100], 100);
                server.receive(p);
                server.send(new java.net.DatagramPacket(p.getData(), p.getLength(), p.getSocketAddress()));
                var q = new java.net.DatagramPacket(new byte[100], 100);
                client.receive(q);
                expect(new String(q.getData(), 0, q.getLength()), "ping");
                client.setSoTimeout(200);
                try { client.receive(q); throw new AssertionError("no timeout"); } catch (SocketTimeoutException ok) { }
            }
        });
        check("NIO Pipe", () -> {
            Pipe p = Pipe.open();
            p.sink().write(ByteBuffer.wrap("x".getBytes()));
            var b = ByteBuffer.allocate(1);
            p.source().read(b);
            expect(b.get(0), (byte) 'x');
        });
        check("own address and interfaces", () -> {
            InetAddress.getLocalHost();
            var i = NetworkInterface.getNetworkInterfaces();
            if (i != null) while (i.hasMoreElements()) i.nextElement().getHardwareAddress();
        });
        check("JDK HttpServer + HttpURLConnection", () -> {
            var s = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress(8086), 0);
            s.createContext("/", x -> { x.sendResponseHeaders(200, 2); x.getResponseBody().write("ok".getBytes()); x.close(); });
            s.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            s.start();
            var c = (HttpURLConnection) URI.create("http://localhost:8086/").toURL().openConnection();
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            expect(new String(c.getInputStream().readAllBytes()), "ok");
        });
        check("JDK HttpClient", () -> expect(get(8086), "ok"));

        var group = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory());
        check("Netty HTTP server", () -> {
            new ServerBootstrap().group(group).channel(NioServerSocketChannel.class)
                    .childOption(ChannelOption.TCP_NODELAY, true).childOption(ChannelOption.SO_KEEPALIVE, true)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast(new HttpServerCodec(), new HttpObjectAggregator(1 << 20), new SimpleChannelInboundHandler<FullHttpRequest>() {
                                protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest req) {
                                    var res = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.copiedBuffer("ok", StandardCharsets.UTF_8));
                                    res.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 2);
                                    ctx.writeAndFlush(res);
                                }
                            });
                        }
                    }).bind(8081).sync();
            for (int i = 0; i < 20; i++) expect(get(8081), "ok");
        });
        check("Netty client", () -> {
            var got = new CompletableFuture<String>();
            var ch = new Bootstrap().group(group).channel(NioSocketChannel.class).option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 5000)
                    .handler(new ChannelInitializer<SocketChannel>() {
                        protected void initChannel(SocketChannel c) {
                            c.pipeline().addLast(new HttpClientCodec(), new HttpObjectAggregator(1 << 20), new SimpleChannelInboundHandler<FullHttpResponse>() {
                                protected void channelRead0(ChannelHandlerContext ctx, FullHttpResponse r) { got.complete(r.content().toString(StandardCharsets.UTF_8)); }
                            });
                        }
                    }).connect("127.0.0.1", 8081).sync().channel();
            ch.writeAndFlush(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/")).sync();
            expect(got.get(10, TimeUnit.SECONDS), "ok");
            ch.close().sync();
        });
        check("Netty UDP", () -> {
            var got = new CompletableFuture<String>();
            var server = new Bootstrap().group(group).channel(NioDatagramChannel.class).handler(new SimpleChannelInboundHandler<DatagramPacket>() {
                protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket p) { ctx.writeAndFlush(new DatagramPacket(p.content().retain(), p.sender())); }
            }).bind(9003).sync().channel();
            var client = new Bootstrap().group(group).channel(NioDatagramChannel.class).handler(new SimpleChannelInboundHandler<DatagramPacket>() {
                protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket p) { got.complete(p.content().toString(StandardCharsets.UTF_8)); }
            }).bind(0).sync().channel();
            ByteBuf hello = Unpooled.copiedBuffer("udp", StandardCharsets.UTF_8);
            client.writeAndFlush(new DatagramPacket(hello, new InetSocketAddress("127.0.0.1", 9003))).sync();
            expect(got.get(10, TimeUnit.SECONDS), "udp");
            client.close().sync();
            server.close().sync();
        });
        check("Vert.x HTTP server and client", () -> {
            var vertx = io.vertx.core.Vertx.vertx();
            vertx.createHttpServer().requestHandler(r -> r.response().end("ok")).listen(8082).await(10, TimeUnit.SECONDS);
            var client = vertx.createHttpClient();
            var body = client.request(io.vertx.core.http.HttpMethod.GET, 8082, "127.0.0.1", "/")
                    .compose(r -> r.send()).compose(r -> r.body()).await(10, TimeUnit.SECONDS);
            expect(body.toString(), "ok");
        });
        check("Jetty server", () -> {
            var server = new org.eclipse.jetty.server.Server(8083);
            server.setHandler(new org.eclipse.jetty.server.Handler.Abstract() {
                public boolean handle(org.eclipse.jetty.server.Request q, org.eclipse.jetty.server.Response r, org.eclipse.jetty.util.Callback cb) {
                    org.eclipse.jetty.io.Content.Sink.write(r, true, "ok", cb);
                    return true;
                }
            });
            server.start();
            expect(get(8083), "ok");
        });
        check("Undertow server", () -> {
            io.undertow.Undertow.builder().addHttpListener(8084, "0.0.0.0").setIoThreads(2).setWorkerThreads(8)
                    .setHandler(x -> x.getResponseSender().send("ok")).build().start();
            expect(get(8084), "ok");
        });
        check("Reactor Netty (Spring WebFlux's server and client)", () -> {
            reactor.netty.http.server.HttpServer.create().port(8085)
                    .handle((q, r) -> r.sendString(reactor.core.publisher.Mono.just("ok"))).bindNow(Duration.ofSeconds(10));
            var body = reactor.netty.http.client.HttpClient.create().get().uri("http://127.0.0.1:8085/")
                    .responseContent().aggregate().asString().block(Duration.ofSeconds(10));
            expect(body, "ok");
        });
        check("JDBC over TCP (H2 server and driver)", () -> {
            var server = org.h2.tools.Server.createTcpServer("-tcpPort", "9092", "-ifNotExists").start();
            try (var c = DriverManager.getConnection("jdbc:h2:tcp://127.0.0.1:9092/mem:t", "sa", ""); var st = c.createStatement()) {
                st.execute("create table t(id int primary key, v varchar)");
                for (int i = 0; i < 200; i++) st.execute("insert into t values(" + i + ", 'row" + i + "')");
                var rs = st.executeQuery("select count(*), max(v) from t");
                rs.next();
                expect(rs.getInt(1), 200);
            }
            server.stop();
        });

        System.out.println("FAILURES: " + failures);
        if (args.length > 0 && args[0].equals("serve")) {
            System.out.println("serving");
            Thread.sleep(Long.MAX_VALUE);
        }
        System.exit(failures == 0 ? 0 : 1);
    }
}
