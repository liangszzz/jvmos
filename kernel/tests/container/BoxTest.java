import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;
import java.util.concurrent.*;

import static java.nio.file.StandardOpenOption.*;

/** The application of tests/container-test.sh and tests/k8s-test.sh: java -cp ... BoxTest MODE [arguments]. */
public class BoxTest {
    static int fails;
    interface Check { Object run() throws Exception; }
    static void is(String what, Object want, Check c) {
        Object got;
        try { got = c.run(); } catch (Throwable e) { got = e.getClass().getSimpleName(); }
        if (String.valueOf(want).equals(String.valueOf(got))) System.out.println("  ok   " + what);
        else { System.out.println("  FAIL " + what + ": " + got + ", wanted " + want); fails++; }
    }

    public static void main(String[] a) throws Exception {
        switch (a[0]) {
            case "files" -> { files(Path.of(a[1])); System.out.println("FILES " + (fails == 0 ? "PASS" : "FAIL")); System.exit(fails == 0 ? 0 : 1); }
            case "exit" -> System.exit(Integer.parseInt(a[1]));
            case "throw" -> throw new IllegalStateException("on purpose");
            case "return" -> System.out.println("main returns");
            case "thread" -> new Thread(() -> { try { Thread.sleep(700); } catch (InterruptedException e) { } System.out.println("the last thread ends"); }).start();
            case "oom" -> { List<byte[]> l = new ArrayList<>(); for (;;) l.add(new byte[1 << 20]); }
            case "echo" -> { System.out.println(String.join("|", Arrays.asList(a).subList(1, a.length))); System.err.println("on standard error"); }
            case "lines" -> { // a[1] lines through System.out, which flushes each
                int n = Integer.parseInt(a[1]);
                long t = System.nanoTime();
                for (int i = 0; i < n; i++) System.out.println("line " + i + " of a log that has lines of about a hundred characters, as the usual ones have them");
                System.err.println("LINES " + n + " in " + (System.nanoTime() - t) / 1_000_000 + " ms");
            }
            case "limits" -> System.out.println("cpus " + Runtime.getRuntime().availableProcessors() + " heap " + (Runtime.getRuntime().maxMemory() >> 20) + " memory "
                    + (((com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean()).getTotalMemorySize() >> 20));
            case "who" -> System.out.println("dir " + System.getProperty("user.dir") + " user " + System.getProperty("user.name") + " host " + InetAddress.getLocalHost().getHostName()
                    + " address " + InetAddress.getLocalHost().getHostAddress() + " interface " + interfaceAddress());
            case "serve" -> serve(a.length > 1 ? Long.parseLong(a[1]) : 0);
            default -> throw new IllegalArgumentException(a[0]);
        }
    }

    static String interfaceAddress() throws SocketException {
        for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces()))
            if (!n.isLoopback()) for (InetAddress x : Collections.list(n.getInetAddresses())) if (x instanceof Inet4Address) return x.getHostAddress();
        return interfaceAddress6();
    }
    static String interfaceAddress6() throws SocketException {
        for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces()))
            if (!n.isLoopback()) for (InetAddress x : Collections.list(n.getInetAddresses())) if (x instanceof Inet6Address) return x.getHostAddress().replaceFirst("%.*", "");
        return "none";
    }

    /** What comes to UDP port 8081 goes back to its sender with the sender's address before it. */
    static void echo() throws IOException {
        var s = new DatagramSocket(8081);
        Thread.ofPlatform().daemon().start(() -> {
            for (;;) try {
                var p = new DatagramPacket(new byte[2000], 2000);
                s.receive(p);
                byte[] b = (p.getAddress().getHostAddress() + " " + new String(p.getData(), 0, p.getLength(), StandardCharsets.ISO_8859_1)).getBytes(StandardCharsets.ISO_8859_1);
                s.send(new DatagramPacket(b, b.length, p.getSocketAddress()));
            } catch (IOException e) { System.out.println("udp: " + e); }
        });
    }
    static long crc(java.io.InputStream in) throws IOException {
        var c = new java.util.zip.CRC32();
        byte[] b = new byte[65536];
        for (int n; (n = in.read(b)) >= 0; ) c.update(b, 0, n);
        return c.getValue();
    }

    /** An HTTP server on port 8080, after waiting for {@code ms}. */
    static void serve(long ms) throws Exception {
        System.out.println("SERVE starting");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("HOOK RAN")));
        Thread.sleep(ms);
        echo();
        HttpServer s = HttpServer.create(new InetSocketAddress(8080), 0);
        s.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        s.createContext("/", x -> {
            String path = x.getRequestURI().getPath(), q = Objects.requireNonNullElse(x.getRequestURI().getQuery(), ""), r;
            int code = 200;
            try {
                r = switch (path) {
                    case "/hello" -> "hello";
                    case "/peer" -> x.getRemoteAddress().getAddress().getHostAddress();
                    case "/env" -> String.valueOf(System.getenv(q));
                    case "/read" -> Files.readString(Path.of(q));
                    case "/write" -> { Files.writeString(Path.of(q), "written in the machine\n", CREATE, APPEND); yield "ok"; }
                    case "/local" -> x.getLocalAddress().getAddress().getHostAddress();
                    case "/interface6" -> interfaceAddress6();
                    case "/zeros" -> "0".repeat(Integer.parseInt(q));
                    case "/crc" -> Long.toHexString(crc(x.getRequestBody()));
                    case "/getcrc" -> { try (var in = URI.create(q).toURL().openStream()) { yield Long.toHexString(crc(in)); } }
                    case "/all" -> { var l = new StringJoiner(" "); for (InetAddress i : InetAddress.getAllByName(q)) l.add(i.getHostAddress()); yield l.toString(); }
                    case "/connect" -> { // host port: how it ends and after how many seconds
                        long t = System.nanoTime(); String how = "connected";
                        try (var c = new Socket()) { c.connect(new InetSocketAddress(q.split(" ")[0], Integer.parseInt(q.split(" ")[1])), 20_000); } catch (IOException e) { how = e.getMessage(); }
                        yield how + " " + (System.nanoTime() - t) / 1_000_000_000L;
                    }
                    case "/resolve" -> InetAddress.getByName(q).getHostAddress();
                    case "/get" -> { try (var in = URI.create(q).toURL().openStream()) { yield new String(in.readAllBytes(), StandardCharsets.UTF_8); } }
                    case "/who" -> InetAddress.getLocalHost() + " " + interfaceAddress();
                    case "/exit" -> { Thread.ofPlatform().start(() -> System.exit(Integer.parseInt(q))); yield "ending"; }
                    default -> { code = 404; yield "?"; }
                };
            } catch (Exception e) { code = 500; r = e.toString(); System.out.println("FAILED " + x.getRequestURI() + " " + r); }
            byte[] b = r.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(code, b.length == 0 ? -1 : b.length);
            try (var o = x.getResponseBody()) { o.write(b); }
        });
        s.start();
        System.out.println("SERVE ready");
    }

    /** The container's file system from inside the machine; {@code d}: a directory to write in. */
    static void files(Path d) throws Exception {
        is("create a directory", true, () -> { Files.createDirectories(d.resolve("a/b")); return Files.isDirectory(d.resolve("a/b")); });
        is("write, append, read", "one two", () -> { Files.writeString(d.resolve("x"), "one"); Files.writeString(d.resolve("x"), " two", APPEND); return Files.readString(d.resolve("x")); });
        is("overwrite with less", "3", () -> { Files.writeString(d.resolve("x"), "3"); return Files.readString(d.resolve("x")); });
        is("move over a file", "3 false", () -> { Files.writeString(d.resolve("y"), "old"); Files.move(d.resolve("x"), d.resolve("y"), StandardCopyOption.ATOMIC_MOVE); return Files.readString(d.resolve("y")) + " " + Files.exists(d.resolve("x")); });
        is("move a directory", "in", () -> { Files.writeString(d.resolve("a/b/f"), "in"); Files.move(d.resolve("a"), d.resolve("c")); return Files.readString(d.resolve("c/b/f")); });
        is("symbolic link", "3", () -> { Files.createSymbolicLink(d.resolve("l"), Path.of("y")); return Files.readString(d.resolve("l")); });
        is("create what exists", "FileAlreadyExistsException", () -> Files.writeString(d.resolve("y"), "", CREATE_NEW));
        is("delete a directory with contents", "DirectoryNotEmptyException", () -> { Files.delete(d.resolve("c")); return ""; });
        is("read what is missing", "NoSuchFileException", () -> Files.readString(d.resolve("none")));
        is("time of change", 1600000000123L, () -> { Files.setLastModifiedTime(d.resolve("y"), FileTime.fromMillis(1600000000123L)); return Files.getLastModifiedTime(d.resolve("y")).toMillis(); });
        is("permissions", "rw-------", () -> { Files.setPosixFilePermissions(d.resolve("y"), PosixFilePermissions.fromString("rw-------")); return PosixFilePermissions.toString(Files.getPosixFilePermissions(d.resolve("y"))); });
        is("free space", true, () -> Files.getFileStore(d).getUsableSpace() > 0);
        is("random reads and writes against a copy in memory", "same", () -> random(d.resolve("big")));
        is("read-only mapping", true, () -> { try (var c = FileChannel.open(d.resolve("big"))) { return c.map(FileChannel.MapMode.READ_ONLY, 0, c.size()).get(4097) == Files.readAllBytes(d.resolve("big"))[4097]; } });
        is("a writable shared mapping is refused, not lost", "IOException", () -> { try (var c = FileChannel.open(d.resolve("big"), READ, WRITE)) { return c.map(FileChannel.MapMode.READ_WRITE, 0, 4096); } });
        is("a deleted file that is open", "abc", () -> { Files.writeString(d.resolve("z"), "abc"); try (var c = FileChannel.open(d.resolve("z"))) { Files.delete(d.resolve("z")); var b = ByteBuffer.allocate(3); c.read(b); return new String(b.array()); } });
        is("500 files", "500 0", () -> {
            Path m = Files.createDirectory(d.resolve("many"));
            for (int i = 0; i < 500; i++) Files.writeString(m.resolve("a-file-with-a-longer-name-" + i), "" + i);
            int n = 0, left;
            try (var s = Files.list(m)) { for (Path p : (Iterable<Path>) s::iterator) { if (p.toString().endsWith("-" + Files.readString(p))) n++; Files.delete(p); } }
            try (var s = Files.list(m)) { left = (int) s.count(); }
            return n + " " + left;
        });
        is("8 threads", true, () -> {
            try (var ex = Executors.newFixedThreadPool(8)) {
                var l = new ArrayList<Future<Boolean>>();
                for (int k = 0; k < 8; k++) {
                    int t = k;
                    l.add(ex.submit(() -> {
                        for (int i = 0; i < 60; i++) {
                            byte[] b = new byte[9000 + 100 * i]; Arrays.fill(b, (byte) (t * 31 + i));
                            Path f = d.resolve("t" + t);
                            Files.write(f, b);
                            if (!Arrays.equals(b, Files.readAllBytes(f))) return false;
                            Files.delete(f);
                        }
                        return true;
                    }));
                }
                boolean ok = true;
                for (var f : l) ok &= f.get();
                return ok;
            }
        });
        is("/tmp", "t", () -> { Path t = Files.createTempFile("a", "b"); Files.writeString(t, "t"); return Files.readString(t); });
        is("the host is not described", false, () -> Files.exists(Path.of("/sys/devices")));
    }

    static String random(Path f) throws IOException {
        Random r = new Random(7);
        byte[] m = new byte[6_000_001];
        r.nextBytes(m);
        Files.write(f, m);
        try (var c = FileChannel.open(f, READ, WRITE)) {
            for (int i = 0; i < 1500; i++) {
                int n = 1 + r.nextInt(i % 10 == 0 ? 200_000 : 6000), p = r.nextInt(m.length - n);
                if (r.nextInt(3) == 0) {
                    byte[] w = new byte[n]; r.nextBytes(w);
                    System.arraycopy(w, 0, m, p, n);
                    ByteBuffer b = ByteBuffer.wrap(w);
                    while (b.hasRemaining()) c.write(b, p + b.position());
                } else {
                    ByteBuffer b = ByteBuffer.allocate(n);
                    while (b.hasRemaining() && c.read(b, p + b.position()) > 0) { }
                    if (!Arrays.equals(b.array(), 0, n, m, p, p + n)) return "different at " + p + "+" + n;
                }
            }
            c.truncate(5_000_003); c.force(true);
        }
        return Arrays.equals(Arrays.copyOf(m, 5_000_003), Files.readAllBytes(f)) ? "same" : "different at the end";
    }
}
