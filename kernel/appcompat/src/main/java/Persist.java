import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Random;

/** Does /data survive a restart? "write" fills it and keeps appending until the VM is killed; "verify" checks it after. */
public class Persist {
    static final Path D = Path.of("/data");

    static byte[] random(int seed, int n) { byte[] b = new byte[n]; new Random(seed).nextBytes(b); return b; }
    static String sha(Path p) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p))); }
    static int failures;
    static void check(String what, boolean ok) {
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
        if (!ok) failures++;
    }
    static void sync(Path p) throws Exception {
        try (var c = FileChannel.open(p, StandardOpenOption.WRITE)) { c.force(true); }
    }

    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "write" -> write();
            case "verify" -> verify();
            case "churn" -> churn();
            case "churned" -> churned();
            case "hook" -> {
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    try { Files.writeString(D.resolve("hooked"), "by the shutdown hook"); System.out.println("HOOK RAN"); } catch (Exception e) { System.out.println("HOOK FAILED " + e); }
                }));
                System.out.println("READY");
                Thread.sleep(600_000);
            }
            case "hooked" -> check("what the shutdown hook wrote", Files.readString(D.resolve("hooked")).equals("by the shutdown hook"));
        }
        System.out.println("FAILURES: " + failures);
    }

    static void write() throws Exception {
        check("blank at first boot", !Files.exists(D.resolve("big.bin")));
        Files.createDirectories(D.resolve("a/b/c"));
        Files.writeString(D.resolve("a/b/c/hello.txt"), "hello");
        Files.write(D.resolve("big.bin"), random(1, 5 << 20));
        Files.writeString(D.resolve("old-name"), "moved");
        Files.move(D.resolve("old-name"), D.resolve("a/new-name"));
        Files.writeString(D.resolve("gone"), "x");
        sync(D.resolve("gone"));
        Files.delete(D.resolve("gone"));
        Files.createSymbolicLink(D.resolve("link"), D.resolve("a/b/c/hello.txt"));
        // cut off and grown again: the old bytes must not come back
        Path t = D.resolve("trunc");
        Files.write(t, random(2, 10000));
        sync(t);
        try (var r = new RandomAccessFile(t.toFile(), "rw")) { r.setLength(100); r.setLength(9000); r.getFD().sync(); }
        // replace by rename, the usual "atomic write"
        Files.writeString(D.resolve("conf"), "v1"); sync(D.resolve("conf"));
        Files.writeString(D.resolve("conf.tmp"), "v2"); sync(D.resolve("conf.tmp"));
        Files.move(D.resolve("conf.tmp"), D.resolve("conf"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        // from /tmp into /data
        Files.createDirectories(Path.of("/tmp/in/sub"));
        Files.write(Path.of("/tmp/in/sub/f"), random(3, 70000));
        Files.move(Path.of("/tmp/in"), D.resolve("from-tmp"));
        // stores through a mapping
        try (var c = FileChannel.open(D.resolve("mapped"), StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            var m = c.map(FileChannel.MapMode.READ_WRITE, 0, 1 << 20);
            m.put(500_000, random(4, 1000)); m.force();
            m.putLong(0, 1234567L); m.force();
        }
        try (var c = DriverManager.getConnection("jdbc:h2:file:/data/h2;WRITE_DELAY=0"); var st = c.createStatement()) {
            st.execute("create table t(v int)");
            for (int i = 1; i <= 200; i++) st.execute("insert into t values (" + i + ")");
            st.execute("checkpoint sync");
        }
        var sqlite = DriverManager.getConnection("jdbc:sqlite:/data/sqlite.db");
        try (var st = sqlite.createStatement()) {
            st.execute("create table t(v int)");
            for (int i = 1; i <= 200; i++) st.execute("insert into t values (" + i + ")");
        }
        System.out.println("WRITTEN " + sha(D.resolve("big.bin")));
        // append and fsync until killed: every line reported as acked must be there afterwards
        try (var c = FileChannel.open(D.resolve("journal"), StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            for (int i = 0; ; i++) {
                c.write(ByteBuffer.wrap(String.format("%08d%n", i).getBytes()));
                c.force(false);
                System.out.println("acked " + i);
            }
        }
    }

    static void verify() throws Exception {
        check("nested file", Files.readString(D.resolve("a/b/c/hello.txt")).equals("hello"));
        check("5 MiB of random bytes", Arrays.equals(Files.readAllBytes(D.resolve("big.bin")), random(1, 5 << 20)));
        check("rename", Files.readString(D.resolve("a/new-name")).equals("moved") && !Files.exists(D.resolve("old-name")));
        check("delete stays deleted", !Files.exists(D.resolve("gone")));
        check("symlink", Files.isSymbolicLink(D.resolve("link")) && Files.readString(D.resolve("link")).equals("hello"));
        byte[] t = Files.readAllBytes(D.resolve("trunc"));
        check("truncate then extend", t.length == 9000 && Arrays.equals(Arrays.copyOf(t, 100), Arrays.copyOf(random(2, 10000), 100))
                && Arrays.equals(Arrays.copyOfRange(t, 100, 9000), new byte[8900]));
        check("replace by rename", Files.readString(D.resolve("conf")).equals("v2") && !Files.exists(D.resolve("conf.tmp")));
        check("directory moved in from /tmp", Arrays.equals(Files.readAllBytes(D.resolve("from-tmp/sub/f")), random(3, 70000)));
        byte[] m = Files.readAllBytes(D.resolve("mapped"));
        check("mapped file", m.length == 1 << 20 && ByteBuffer.wrap(m).getLong(0) == 1234567L && Arrays.equals(Arrays.copyOfRange(m, 500_000, 501_000), random(4, 1000)));
        for (String url : new String[] { "jdbc:h2:file:/data/h2", "jdbc:sqlite:/data/sqlite.db" }) {
            try (var c = DriverManager.getConnection(url); var st = c.createStatement()) {
                var r = st.executeQuery("select count(*), sum(v) from t"); r.next();
                check(url.split(":")[1] + " database", r.getInt(1) == 200 && r.getInt(2) == 20100);
            }
        }
        var lines = Files.readAllLines(D.resolve("journal"));
        int n = 0;
        while (n < lines.size() && lines.get(n).equals(String.format("%08d", n))) n++;
        // the last line may be cut short only if it was never acked
        check("journal is a clean prefix", n >= lines.size() - 0);
        System.out.println("JOURNAL " + n);
    }

    static final int ROUNDS = 40;
    /** Rewrite 4 MiB again and again on a small disk: the log must be compacted many times over. */
    static void churn() throws Exception {
        for (int i = 1; i <= ROUNDS; i++) {
            Files.write(D.resolve("state"), random(i, 4 << 20));
            sync(D.resolve("state"));
            Files.writeString(D.resolve("round"), Integer.toString(i));
            sync(D.resolve("round"));
        }
        check("40 rounds of 4 MiB written and synced", true);
    }
    static void churned() throws Exception {
        check("last round after many compactions", Files.readString(D.resolve("round")).equals("" + ROUNDS)
                && Arrays.equals(Files.readAllBytes(D.resolve("state")), random(ROUNDS, 4 << 20)));
    }
}
