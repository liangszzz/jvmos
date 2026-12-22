import java.io.*;
public class RndTest {
    public static void main(String[] a) throws Exception {
        for (String p : new String[] { "/dev/urandom", "/dev/random", "/dev/null", "/dev/zero" }) {
            long t0 = System.nanoTime();
            try (InputStream in = new FileInputStream(p)) {
                byte[] b = new byte[16]; int n = in.read(b);
                System.out.println(p + ": read " + n + " bytes in " + (System.nanoTime() - t0) / 1000 + " us, first=" + (n > 0 ? b[0] : -1));
            } catch (Throwable e) { System.out.println(p + ": " + e); }
        }
        long t0 = System.nanoTime();
        java.security.SecureRandom sr = new java.security.SecureRandom();
        byte[] s = sr.generateSeed(8);
        System.out.println("generateSeed: " + (System.nanoTime() - t0) / 1000000 + " ms");
    }
}
