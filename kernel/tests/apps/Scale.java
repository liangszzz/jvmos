/** Fixed total work split over N threads: wall time per pass. */
public class Scale {
    static volatile long sink;
    public static void main(String[] a) throws Exception {
        int n = Integer.parseInt(a[0]);
        long total = 800_000_000L;
        for (int pass = 0; pass < 4; pass++) {
            long t0 = System.nanoTime();
            Thread[] ts = new Thread[n];
            for (int i = 0; i < n; i++) {
                final long per = total / n;
                ts[i] = new Thread(() -> { long s = 0; for (long k = 0; k < per; k++) s += (k * 31) ^ (k >> 3); sink += s; });
                ts[i].start();
            }
            for (Thread t : ts) t.join();
            System.out.println("pass " + pass + " threads " + n + ": " + (System.nanoTime() - t0) / 1_000_000 + " ms");
        }
    }
}
