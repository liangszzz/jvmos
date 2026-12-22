import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Random;

/** Takes a lot of memory and gives it back, three times; balloon-test.sh watches the VM's footprint on the host. */
public class Shrink {
    static volatile Object keep;

    public static void main(String[] args) throws Exception {
        Thread.sleep(8000);
        System.out.println("PHASE base");
        Thread.sleep(8000);
        boolean ok = true;
        for (int round = 1; round <= 3; round++) {
            var held = new ArrayList<byte[]>();
            for (int i = 0; i < 3600; i++) {
                byte[] b = new byte[1 << 18];
                new Random(round * 1000L + i).nextBytes(b);
                held.add(b);
            }
            byte[] file = new byte[1 << 20];
            new Random(round).nextBytes(file);
            Path tmp = Path.of("/tmp/big");
            try (var out = Files.newOutputStream(tmp)) { for (int i = 0; i < 300; i++) out.write(file); }
            // still intact, although some of these pages were reported as free the round before
            byte[] want = new byte[1 << 18];
            for (int i = 0; i < 3600; i++) {
                new Random(round * 1000L + i).nextBytes(want);
                ok &= java.util.Arrays.equals(want, held.get(i));
            }
            try (var in = Files.newInputStream(tmp)) { for (int i = 0; i < 300; i++) ok &= java.util.Arrays.equals(file, in.readNBytes(1 << 20)); }
            System.out.println("PHASE held" + round);
            Thread.sleep(8000);
            held.clear();
            Files.delete(tmp);
            System.gc();
            Thread.sleep(8000);
            System.out.println("PHASE dropped" + round);
            Thread.sleep(3000);
        }
        System.out.println((ok ? "  ok   " : "  FAIL ") + "contents intact");
        System.out.println("FAILURES: " + (ok ? 0 : 1));
    }
}
