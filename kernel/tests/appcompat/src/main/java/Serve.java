import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

/** An application that only runs (server-test.sh looks at it from outside). "fail": it ends with an error. */
public class Serve {
    static volatile Object keep;

    public static void main(String[] args) throws Exception {
        System.out.println("SERVE started at " + Instant.now().getEpochSecond());
        if (args[0].equals("fat")) { // a lot of memory, then garbage that nobody collects (jvmos-test.sh asks for it back)
            var held = new java.util.ArrayList<byte[]>();
            for (int i = 0; i < 3200; i++) { byte[] b = new byte[1 << 18]; java.util.Arrays.fill(b, (byte) 1); held.add(b); }
            held.clear();
            System.out.println("SERVE garbage made");
            Thread.sleep(600_000);
        }
        if (args[0].equals("fail")) { Thread.sleep(500); System.exit(3); }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("HOOK RAN")));
        keep = new byte[1_000_000];
        Path from = Path.of("/tmp/from"), to = Path.of("/tmp/to");
        byte[] data = new byte[3_000_001];
        new java.util.Random(5).nextBytes(data);
        Files.write(from, data);
        try (var in = java.nio.channels.FileChannel.open(from); var out = java.nio.channels.FileChannel.open(to, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE)) {
            long n = 100;
            while (n < data.length) n += in.transferTo(n, data.length - n, out);
        }
        System.out.println("SERVE transferTo " + java.util.Arrays.equals(Files.readAllBytes(to), java.util.Arrays.copyOfRange(data, 100, data.length)));
        Thread.ofVirtual().name("a-worker-of-the-application").start(() -> { try { Thread.sleep(600_000); } catch (InterruptedException e) { } });
        // the application must not be able to take the admin port's token or bind a port it was not granted
        System.out.println("SERVE token property " + System.getProperty("jkern.admin.token.sha256", "-").length());
        try (var s = new java.net.ServerSocket(9999)) { System.out.println("SERVE bound an ungranted port"); }
        catch (java.io.IOException e) { System.out.println("SERVE ungranted port refused"); }
        Thread.sleep(600_000);
    }
}
