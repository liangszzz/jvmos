import java.util.ArrayList;

/** Fill N MiB of heap with a pattern that names each word's place, collect, and read it all back. MemFill [MiB] */
public class MemFill {
    public static void main(String[] args) {
        int mib = Integer.parseInt(args[0]);
        long t = System.nanoTime();
        var chunks = new ArrayList<long[]>();
        for (int c = 0; c < mib; c++) {
            long[] a = new long[(1 << 20) / 8 - 2];
            for (int i = 0; i < a.length; i++) a[i] = c * 1_000_003L + i;
            chunks.add(a);
        }
        System.gc();
        long bad = 0;
        for (int c = 0; c < mib; c++) {
            long[] a = chunks.get(c);
            for (int i = 0; i < a.length; i++) if (a[i] != c * 1_000_003L + i) bad++;
        }
        System.out.printf("MemFill %d MiB, max heap %d MiB, %d bad words, %.1f s%n",
                mib, Runtime.getRuntime().maxMemory() >> 20, bad, (System.nanoTime() - t) / 1e9);
        System.out.println(bad == 0 ? "PASS" : "FAIL");
    }
}
