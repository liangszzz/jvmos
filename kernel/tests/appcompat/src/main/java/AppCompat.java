import java.io.*;
import java.lang.management.ManagementFactory;
import java.net.*;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.Charset;
import java.nio.file.*;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.sql.DriverManager;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;
import javax.net.ssl.*;

/**
 * One check per thing that popular Java libraries need from the platform. Run on an ordinary Linux it must pass completely
 * (the baseline); what fails on jvmos is a gap. {@code -Donly=substring} runs a subset.
 */
public class AppCompat {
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
            result.get(60, TimeUnit.SECONDS);
            System.out.printf("  ok   %s (%d ms)%n", name, (System.nanoTime() - t0) / 1_000_000);
        } catch (Exception e) {
            failures++;
            Throwable t = e.getCause() == null ? e : e.getCause();
            var sb = new StringBuilder(t.toString());
            while (t.getCause() != null && t.getCause() != t) sb.append(" <- ").append(t = t.getCause());
            StackTraceElement[] st = t.getStackTrace();
            for (int i = 0; i < Math.min(5, st.length); i++) sb.append(" @ ").append(st[i]);
            System.out.println("  FAIL " + name + ": " + sb);
        }
    }

    static void expect(Object got, Object want) { if (!Objects.equals(got, want)) throw new AssertionError("got " + got + ", want " + want); }
    static void require(boolean b, String what) { if (!b) throw new AssertionError(what); }

    @jakarta.persistence.Entity(name = "Item")
    public static class Item {
        @jakarta.persistence.Id @jakarta.persistence.GeneratedValue public Long id;
        public String name;
    }

    static final class Ev { long v; }
    record Person(String name, int age) { }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("app");
        check("selector: does not sleep while a key it has already selected is still ready", () -> {
            try (var sel = java.nio.channels.Selector.open(); var server = java.nio.channels.ServerSocketChannel.open()) {
                server.bind(new InetSocketAddress("127.0.0.1", 0));
                server.configureBlocking(false);
                server.register(sel, java.nio.channels.SelectionKey.OP_ACCEPT);
                try (var client = java.nio.channels.SocketChannel.open(server.getLocalAddress())) {
                    client.write(ByteBuffer.wrap(new byte[10]));
                    Thread.sleep(300); // the data is there before the connection is accepted
                    require(sel.select(2000) == 1, "no accept");
                    sel.selectedKeys().clear();
                    try (var peer = server.accept()) {
                        peer.configureBlocking(false);
                        var key = peer.register(sel, java.nio.channels.SelectionKey.OP_READ);
                        sel.selectNow();
                        require(sel.selectedKeys().contains(key), "data waiting at registration is not seen");
                        long t = System.nanoTime();
                        sel.select(3000); // the key stays selected: still readable, so this returns at once (JDK's HttpServer does this)
                        long ms = (System.nanoTime() - t) / 1_000_000;
                        require(ms < 1000, "select slept " + ms + " ms with a readable channel");
                    }
                }
            }
        });
        check("files: directories, rename, append, truncate, random access, fsync, delete", () -> {
            Path d = Files.createDirectories(dir.resolve("a/b/c"));
            Path f = d.resolve("x.txt");
            Files.writeString(f, "hello");
            Files.writeString(f, " world", StandardOpenOption.APPEND);
            expect(Files.readString(f), "hello world");
            Path g = Files.move(f, d.resolve("y.txt"), StandardCopyOption.ATOMIC_MOVE);
            try (var r = new RandomAccessFile(g.toFile(), "rw")) {
                r.setLength(5);
                r.seek(100);
                r.write('!');
                r.getFD().sync();
                expect(r.length(), 101L);
            }
            try (var s = Files.walk(dir)) { expect(s.count() >= 5, true); }
            require(Files.getLastModifiedTime(g).toMillis() > 1_600_000_000_000L, "mtime");
            Files.delete(g);
        });
        check("write a file in the working directory", () -> {
            Path f = Path.of("appcompat-cwd.log");
            Files.writeString(f, "x");
            Files.delete(f);
        });
        check("user.home and java.io.tmpdir are writable", () -> {
            for (String p : new String[] { "user.home", "java.io.tmpdir" }) {
                Path f = Path.of(System.getProperty(p), "appcompat.probe");
                Files.writeString(f, "x");
                Files.delete(f);
            }
        });
        check("file locks (FileChannel.tryLock)", () -> {
            try (var c = FileChannel.open(dir.resolve("lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE); var l = c.tryLock()) {
                require(l != null && l.isValid(), "no lock");
            }
        });
        check("memory-mapped file, read-write", () -> {
            Path f = dir.resolve("map");
            try (var c = FileChannel.open(f, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                MappedByteBuffer m = c.map(FileChannel.MapMode.READ_WRITE, 0, 1 << 20);
                m.putInt(12345, 42);
                m.force();
                var b = ByteBuffer.allocate(4);
                c.read(b, 12345);
                expect(b.getInt(0), 42);
                c.write(ByteBuffer.wrap(new byte[] { 0, 0, 0, 7 }), 500_000);
                expect(m.getInt(500_000), 7);
            }
        });
        check("directory watching (WatchService)", () -> {
            Path d = Files.createDirectory(dir.resolve("watch"));
            try (var w = FileSystems.getDefault().newWatchService()) {
                d.register(w, StandardWatchEventKinds.ENTRY_CREATE);
                Files.writeString(d.resolve("new"), "x");
                var k = w.poll(15, TimeUnit.SECONDS);
                require(k != null && !k.pollEvents().isEmpty(), "no event");
            }
        });
        check("TLS: HTTPS server and client", () -> {
            var ks = KeyStore.getInstance("PKCS12");
            try (var in = AppCompat.class.getResourceAsStream("/test.p12")) { ks.load(in, "secret".toCharArray()); }
            var km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            km.init(ks, "secret".toCharArray());
            var tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tm.init(ks);
            var ctx = SSLContext.getInstance("TLS");
            ctx.init(km.getKeyManagers(), tm.getTrustManagers(), null);
            var s = com.sun.net.httpserver.HttpsServer.create(new InetSocketAddress(8443), 0);
            s.setHttpsConfigurator(new com.sun.net.httpserver.HttpsConfigurator(ctx));
            s.createContext("/", x -> { x.sendResponseHeaders(200, 2); x.getResponseBody().write("ok".getBytes()); x.close(); });
            s.start();
            var client = HttpClient.newBuilder().sslContext(ctx).build();
            var res = client.send(HttpRequest.newBuilder(URI.create("https://localhost:8443/")).build(), HttpResponse.BodyHandlers.ofString());
            expect(res.body(), "ok");
            var c = (HttpsURLConnection) URI.create("https://localhost:8443/").toURL().openConnection();
            c.setSSLSocketFactory(ctx.getSocketFactory());
            expect(new String(c.getInputStream().readAllBytes()), "ok");
            s.stop(0);
            require(SSLContext.getDefault().getSocketFactory() != null, "default context");
            var def = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            def.init((KeyStore) null);
            require(((X509TrustManager) def.getTrustManagers()[0]).getAcceptedIssuers().length > 50, "no system certificates");
        });
        check("randomness", () -> {
            SecureRandom.getInstanceStrong().nextBytes(new byte[64]);
            new SecureRandom().nextBytes(new byte[64]);
            UUID.randomUUID();
        });
        check("time zones, locales, charsets (GBK)", () -> {
            expect(ZonedDateTime.now(ZoneId.of("Asia/Shanghai")).getOffset().getTotalSeconds(), 8 * 3600);
            expect(new String("中文".getBytes(Charset.forName("GBK")), "GBK"), "中文");
            expect(Charset.defaultCharset().name(), "UTF-8");
            require(String.format(Locale.GERMANY, "%.1f", 1.5).equals("1,5"), "locale");
        });
        check("own host name resolves", () -> {
            require(InetAddress.getLocalHost().getHostName().length() > 0, "no host name");
            expect(InetAddress.getByName("localhost").isLoopbackAddress(), true);
        });
        check("management beans: memory, threads, CPU time, disk space", () -> {
            var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
            require(os.getTotalMemorySize() > 100 << 20, "total memory " + os.getTotalMemorySize());
            require(os.getFreeMemorySize() > 0, "free memory");
            require(os.getProcessCpuTime() > 0, "process cpu time " + os.getProcessCpuTime());
            os.getCpuLoad();
            os.getProcessCpuLoad();
            os.getSystemLoadAverage();
            require(ManagementFactory.getThreadMXBean().getThreadCpuTime(Thread.currentThread().threadId()) > 0, "thread cpu time");
            require(ManagementFactory.getRuntimeMXBean().getPid() > 0, "pid");
            require(dir.toFile().getTotalSpace() > 0 && dir.toFile().getUsableSpace() > 0, "disk space");
            ManagementFactory.getPlatformMBeanServer().queryNames(null, null);
            if (os instanceof com.sun.management.UnixOperatingSystemMXBean u) require(u.getOpenFileDescriptorCount() > 0, "open fds " + u.getOpenFileDescriptorCount());
        });
        check("/proc files that monitoring libraries read", () -> {
            for (String p : new String[] { "/proc/meminfo", "/proc/cpuinfo", "/proc/self/status", "/proc/loadavg", "/proc/stat", "/proc/uptime" })
                require(!Files.readString(Path.of(p)).isEmpty(), p);
        });
        check("running a subprocess fails cleanly or works", () -> {
            try { new ProcessBuilder("uname", "-a").start().waitFor(); } catch (IOException ok) { }
        });
        check("10000 virtual threads and timers", () -> {
            try (var ex = Executors.newVirtualThreadPerTaskExecutor()) {
                var l = new ArrayList<Future<?>>();
                for (int i = 0; i < 10000; i++) l.add(ex.submit(() -> { Thread.sleep(20); return null; }));
                for (var f : l) f.get();
            }
            var s = Executors.newSingleThreadScheduledExecutor();
            long t0 = System.nanoTime();
            s.schedule(() -> { }, 100, TimeUnit.MILLISECONDS).get();
            require((System.nanoTime() - t0) / 1_000_000 >= 100, "early timer");
            s.shutdown();
        });
        check("zip and gzip", () -> {
            var out = new ByteArrayOutputStream();
            try (var z = new GZIPOutputStream(out)) { z.write("abc".repeat(1000).getBytes()); }
            expect(new GZIPInputStream(new ByteArrayInputStream(out.toByteArray())).readAllBytes().length, 3000);
            try (var fs = FileSystems.newFileSystem(dir.resolve("t.zip"), Map.of("create", "true"))) { Files.writeString(fs.getPath("/in"), "z"); }
        });
        check("java.util.logging to a file", () -> {
            var h = new java.util.logging.FileHandler(dir.resolve("jul.log").toString());
            var log = java.util.logging.Logger.getLogger("probe");
            log.addHandler(h);
            log.info("line");
            h.close();
            require(Files.size(dir.resolve("jul.log")) > 0, "empty");
        });
        check("Logback rolling file appender", () -> {
            var ctx = (ch.qos.logback.classic.LoggerContext) org.slf4j.LoggerFactory.getILoggerFactory();
            var enc = new ch.qos.logback.classic.encoder.PatternLayoutEncoder();
            enc.setContext(ctx); enc.setPattern("%msg%n"); enc.start();
            var app = new ch.qos.logback.core.rolling.RollingFileAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
            app.setContext(ctx); app.setEncoder(enc); app.setFile(dir.resolve("app.log").toString());
            var roll = new ch.qos.logback.core.rolling.FixedWindowRollingPolicy();
            roll.setContext(ctx); roll.setParent(app); roll.setFileNamePattern(dir.resolve("app.%i.log.gz").toString()); roll.setMaxIndex(2); roll.start();
            var trig = new ch.qos.logback.core.rolling.SizeBasedTriggeringPolicy<ch.qos.logback.classic.spi.ILoggingEvent>();
            trig.setContext(ctx); trig.setMaxFileSize(ch.qos.logback.core.util.FileSize.valueOf("10KB")); trig.setCheckIncrement(ch.qos.logback.core.util.Duration.buildByMilliseconds(0)); trig.start();
            app.setRollingPolicy(roll); app.setTriggeringPolicy(trig); app.start();
            var log = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("roll");
            log.setAdditive(false); log.addAppender(app);
            for (int i = 0; i < 3000; i++) log.info("a line of log output number {}", i);
            app.stop();
            Thread.sleep(500);
            require(Files.exists(dir.resolve("app.1.log.gz")), "not rolled");
        });
        check("H2 database in a file", () -> {
            try (var c = DriverManager.getConnection("jdbc:h2:file:" + dir.resolve("h2db")); var st = c.createStatement()) {
                st.execute("create table t(v int)");
                st.execute("insert into t values (1),(2)");
                var r = st.executeQuery("select sum(v) from t"); r.next(); expect(r.getInt(1), 3);
            }
        });
        check("SQLite (a JNI library unpacked at run time)", () -> {
            try (var c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("sqlite.db")); var st = c.createStatement()) {
                st.execute("create table t(v int)");
                st.execute("insert into t values (1),(2)");
                var r = st.executeQuery("select sum(v) from t"); r.next(); expect(r.getInt(1), 3);
            }
        });
        check("Hibernate ORM (runtime bytecode generation)", () -> {
            var cfg = new org.hibernate.cfg.Configuration().addAnnotatedClass(Item.class)
                    .setProperty("jakarta.persistence.jdbc.url", "jdbc:h2:mem:orm;DB_CLOSE_DELAY=-1").setProperty("jakarta.persistence.jdbc.user", "sa")
                    .setProperty("hibernate.hbm2ddl.auto", "create-drop");
            try (var sf = cfg.buildSessionFactory()) {
                sf.inTransaction(s -> { var it = new Item(); it.name = "one"; s.persist(it); });
                expect(sf.fromSession(s -> s.createSelectionQuery("from Item", Item.class).getSingleResult().name), "one");
            }
        });
        check("Lucene index with memory-mapped segments", () -> {
            try (var d = new org.apache.lucene.store.MMapDirectory(dir.resolve("lucene"))) {
                try (var w = new org.apache.lucene.index.IndexWriter(d, new org.apache.lucene.index.IndexWriterConfig())) {
                    for (int i = 0; i < 5000; i++) {
                        var doc = new org.apache.lucene.document.Document();
                        doc.add(new org.apache.lucene.document.StringField("id", "doc" + i, org.apache.lucene.document.Field.Store.YES));
                        w.addDocument(doc);
                    }
                }
                try (var r = org.apache.lucene.index.DirectoryReader.open(d)) {
                    var s = new org.apache.lucene.search.IndexSearcher(r);
                    expect(s.count(new org.apache.lucene.search.TermQuery(new org.apache.lucene.index.Term("id", "doc4999"))), 1);
                }
            }
        });
        check("Caffeine cache", () -> {
            var c = com.github.benmanes.caffeine.cache.Caffeine.newBuilder().maximumSize(100).<Integer, Integer>build();
            for (int i = 0; i < 1000; i++) c.put(i, i);
            c.cleanUp();
            require(c.estimatedSize() <= 100, "size");
        });
        check("LMAX Disruptor", () -> {
            var d = new com.lmax.disruptor.dsl.Disruptor<>(Ev::new, 1024, Thread.ofPlatform().daemon().factory());
            var seen = new CountDownLatch(100);
            d.handleEventsWith((e, seq, end) -> seen.countDown());
            d.start();
            for (int i = 0; i < 100; i++) d.getRingBuffer().publishEvent((e, seq) -> e.v = seq);
            require(seen.await(10, TimeUnit.SECONDS), "not consumed");
            d.shutdown();
        });
        check("Gson and Guava", () -> {
            expect(new com.google.gson.Gson().fromJson("{\"name\":\"a\",\"age\":3}", Person.class), new Person("a", 3));
            expect(com.google.common.hash.Hashing.sha256().hashString("x", java.nio.charset.StandardCharsets.UTF_8).toString().length(), 64);
        });

        System.out.println("FAILURES: " + failures);
        System.exit(failures == 0 ? 0 : 1);
    }
}
