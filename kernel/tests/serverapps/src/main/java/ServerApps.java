import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.*;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Embedded server software. All must pass on an ordinary Linux; what fails on jvmos is a gap. {@code -Donly=substring}. */
public class ServerApps {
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
            result.get(90, TimeUnit.SECONDS);
            System.out.printf("  ok   %s (%d ms)%n", name, (System.nanoTime() - t0) / 1_000_000);
        } catch (Exception e) {
            failures++;
            Throwable t = e.getCause() == null ? e : e.getCause();
            var sb = new StringBuilder(t.toString());
            while (t.getCause() != null && t.getCause() != t) sb.append(" <- ").append(t = t.getCause());
            StackTraceElement[] st = t.getStackTrace();
            for (int i = 0; i < Math.min(6, st.length); i++) sb.append(" @ ").append(st[i]);
            System.out.println("  FAIL " + name + ": " + sb);
        }
    }

    static void require(boolean b, String what) { if (!b) throw new AssertionError(what); }
    public record Msg(int id, String text) { }

    public static class Job implements org.quartz.Job {
        static final CountDownLatch RAN = new CountDownLatch(3);
        public void execute(org.quartz.JobExecutionContext c) { RAN.countDown(); }
    }

    static final class Bytes implements io.grpc.MethodDescriptor.Marshaller<String> {
        public java.io.InputStream stream(String s) { return new java.io.ByteArrayInputStream(s.getBytes()); }
        public String parse(java.io.InputStream in) {
            try { return new String(in.readAllBytes()); } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("srv");

        check("Jackson records", () -> {
            var m = new com.fasterxml.jackson.databind.ObjectMapper();
            require(m.readValue(m.writeValueAsString(new Msg(1, "a")), Msg.class).equals(new Msg(1, "a")), "round trip");
        });
        check("HSQLDB file database", () -> {
            try (var c = DriverManager.getConnection("jdbc:hsqldb:file:" + dir.resolve("hsql")); var st = c.createStatement()) {
                st.execute("create table t(v int)");
                st.execute("insert into t values (1),(2)");
                var r = st.executeQuery("select sum(v) from t"); r.next(); require(r.getInt(1) == 3, "sum");
                st.execute("shutdown");
            }
        });
        check("RocksDB (large JNI library with C++ runtime)", () -> {
            org.rocksdb.RocksDB.loadLibrary();
            try (var o = new org.rocksdb.Options().setCreateIfMissing(true); var db = org.rocksdb.RocksDB.open(o, dir.resolve("rocks").toString())) {
                for (int i = 0; i < 20000; i++) db.put(("k" + i).getBytes(), ("value " + i).getBytes());
                db.flush(new org.rocksdb.FlushOptions().setWaitForFlush(true));
                require(new String(db.get("k19999".getBytes())).equals("value 19999"), "read back");
            }
        });
        check("Quartz scheduler", () -> {
            var s = org.quartz.impl.StdSchedulerFactory.getDefaultScheduler();
            s.start();
            s.scheduleJob(org.quartz.JobBuilder.newJob(Job.class).build(), org.quartz.TriggerBuilder.newTrigger()
                    .withSchedule(org.quartz.SimpleScheduleBuilder.repeatSecondlyForTotalCount(3, 1)).build());
            require(Job.RAN.await(20, TimeUnit.SECONDS), "job did not run");
            s.shutdown(true);
        });
        check("JFR recording to a file", () -> {
            try (var r = new jdk.jfr.Recording()) {
                r.enable("jdk.CPULoad").withPeriod(Duration.ofMillis(100));
                r.enable("jdk.GarbageCollection");
                r.start();
                System.gc();
                Thread.sleep(300);
                r.stop();
                r.dump(dir.resolve("r.jfr"));
            }
            require(jdk.jfr.consumer.RecordingFile.readAllEvents(dir.resolve("r.jfr")).size() > 0, "no events");
        });
        check("embedded Tomcat", () -> {
            var t = new org.apache.catalina.startup.Tomcat();
            t.setBaseDir(dir.resolve("tomcat").toString());
            t.setPort(8087);
            t.getConnector();
            var ctx = t.addContext("", null);
            org.apache.catalina.startup.Tomcat.addServlet(ctx, "s", new jakarta.servlet.http.HttpServlet() {
                protected void doGet(jakarta.servlet.http.HttpServletRequest q, jakarta.servlet.http.HttpServletResponse r) throws java.io.IOException {
                    r.getWriter().write("ok");
                }
            });
            ctx.addServletMappingDecoded("/", "s");
            t.start();
            var res = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://localhost:8087/")).build(), HttpResponse.BodyHandlers.ofString());
            require(res.body().equals("ok"), res.body());
            t.stop();
        });
        check("gRPC server and client", () -> {
            var method = io.grpc.MethodDescriptor.<String, String>newBuilder().setType(io.grpc.MethodDescriptor.MethodType.UNARY)
                    .setFullMethodName("echo/Say").setRequestMarshaller(new Bytes()).setResponseMarshaller(new Bytes()).build();
            var server = io.grpc.ServerBuilder.forPort(9090).addService(io.grpc.ServerServiceDefinition.builder("echo")
                    .addMethod(method, io.grpc.stub.ServerCalls.asyncUnaryCall((q, o) -> { o.onNext("echo " + q); o.onCompleted(); })).build()).build().start();
            var ch = io.grpc.ManagedChannelBuilder.forAddress("localhost", 9090).usePlaintext().build();
            for (int i = 0; i < 100; i++)
                require(io.grpc.stub.ClientCalls.blockingUnaryCall(ch, method, io.grpc.CallOptions.DEFAULT, "x" + i).equals("echo x" + i), "reply");
            ch.shutdownNow();
            server.shutdownNow();
        });
        check("ZooKeeper server and client", () -> {
            var data = Files.createDirectory(dir.resolve("zk")).toFile();
            var zk = new org.apache.zookeeper.server.ZooKeeperServer(data, data, 2000);
            var f = org.apache.zookeeper.server.ServerCnxnFactory.createFactory(new InetSocketAddress("127.0.0.1", 2181), 16);
            f.startup(zk);
            var up = new CountDownLatch(1);
            var c = new org.apache.zookeeper.ZooKeeper("127.0.0.1:2181", 10000, e -> { if (e.getState() == org.apache.zookeeper.Watcher.Event.KeeperState.SyncConnected) up.countDown(); });
            require(up.await(30, TimeUnit.SECONDS), "not connected");
            c.create("/a", "v".getBytes(), org.apache.zookeeper.ZooDefs.Ids.OPEN_ACL_UNSAFE, org.apache.zookeeper.CreateMode.PERSISTENT);
            require(new String(c.getData("/a", false, null)).equals("v"), "data");
            c.close();
            f.shutdown();
            zk.shutdown();
        });
        check("Kafka broker (KRaft), producer and consumer", () -> {
            var p = new Properties();
            p.putAll(Map.of("process.roles", "broker,controller", "node.id", "1", "controller.quorum.voters", "1@localhost:9093",
                    "listeners", "PLAINTEXT://localhost:9092,CONTROLLER://localhost:9093", "advertised.listeners", "PLAINTEXT://localhost:9092",
                    "controller.listener.names", "CONTROLLER", "listener.security.protocol.map", "CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT",
                    "log.dirs", dir.resolve("kafka").toString(), "offsets.topic.replication.factor", "1", "offsets.topic.num.partitions", "1"));
            p.put("group.initial.rebalance.delay.ms", "0");
            Path conf = dir.resolve("server.properties");
            try (var out = Files.newOutputStream(conf)) { p.store(out, ""); }
            int rc = kafka.tools.StorageTool.execute(new String[] { "format", "-t", org.apache.kafka.common.Uuid.randomUuid().toString(), "-c", conf.toString() }, System.out);
            require(rc == 0, "format " + rc);
            var server = new kafka.server.KafkaRaftServer(new kafka.server.KafkaConfig(p), org.apache.kafka.common.utils.Time.SYSTEM);
            server.startup();
            var cp = new Properties();
            cp.put("bootstrap.servers", "localhost:9092");
            var ser = new org.apache.kafka.common.serialization.StringSerializer();
            try (var producer = new org.apache.kafka.clients.producer.KafkaProducer<>(cp, ser, ser)) {
                for (int i = 0; i < 1000; i++) producer.send(new org.apache.kafka.clients.producer.ProducerRecord<>("t", "k" + i, "v" + i));
                producer.flush();
            }
            cp.put("group.id", "g");
            cp.put("auto.offset.reset", "earliest");
            var de = new org.apache.kafka.common.serialization.StringDeserializer();
            try (var consumer = new org.apache.kafka.clients.consumer.KafkaConsumer<>(cp, de, de)) {
                consumer.subscribe(List.of("t"));
                int got = 0;
                long end = System.nanoTime() + 60_000_000_000L;
                while (got < 1000 && System.nanoTime() < end) got += consumer.poll(Duration.ofMillis(200)).count();
                require(got == 1000, "consumed " + got);
                consumer.commitSync();
            }
            server.shutdown();
        });

        System.out.println("FAILURES: " + failures);
        System.exit(failures == 0 ? 0 : 1);
    }
}
