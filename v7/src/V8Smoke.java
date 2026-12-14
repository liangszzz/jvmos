import java.nio.file.Path;
import java.util.*;

/** V8 feasibility: inference context + training context on ONE model (shared weights); train, then probe. */
public class V8Smoke {
    public static void main(String[] a) {
        Llama.load(Path.of(a[0]), System.getenv("V7_VERBOSE") != null);
        long[] g0 = Llama.gpuMemory();
        Llama m = new Llama(Path.of(a[1]), Integer.parseInt(a[2]), true);
        long[] g1 = Llama.gpuMemory();
        Llama.Ctx inf = m.new Ctx(4096, 512, 512, 4, 8, true, true);
        long[] g2 = Llama.gpuMemory();
        Llama.Trainer tr = m.new Trainer(256, 8, "attn_q.weight,attn_v.weight", Float.parseFloat(System.getProperty("lr", "1e-3")), 8);
        long[] g3 = Llama.gpuMemory();
        if (g0 != null) System.out.printf("gpu MiB: model %d, inference ctx %d, training ctx %d%n", (g0[0] - g1[0]) >> 20, (g1[0] - g2[0]) >> 20, (g2[0] - g3[0]) >> 20);
        System.out.println("before: " + probe(m, inf));
        Random r = new Random(1);
        for (int i = 0; i < Integer.parseInt(a.length > 3 ? a[3] : "30"); i++) {
            long t = System.nanoTime();
            double loss = tr.step(V8Data.batch(m, r, 4, 256));
            System.out.printf("step %d loss %.3f %.0f ms%n", i, loss, (System.nanoTime() - t) / 1e6);
            if ((i + 1) % 20 == 0) System.out.println("  probe@" + (i + 1) + ": " + probe(m, inf));
        }
        if (g0 != null) { long[] g4 = Llama.gpuMemory(); System.out.printf("gpu MiB after training: +%d%n", (g3[0] - g4[0]) >> 20); }
        System.out.println("after: " + probe(m, inf));
    }

    static String probe(Llama m, Llama.Ctx c) {
        int[] p = V8Data.probePrompt(m);
        c.seqRm(0);
        int last = 0;
        for (int off = 0; off < p.length; off += 512) {
            c.clearBatch();
            for (int i = off; i < Math.min(p.length, off + 512); i++) last = c.add(0, p[i], i, i == p.length - 1);
            if (c.decode() != 0) throw new IllegalStateException();
        }
        StringBuilder b = new StringBuilder(); int pos = p.length;
        for (int k = 0; k < 32; k++) {
            int t = Engine.argmax(c.logits(last), m.nVocab);
            if (m.isEog(t)) break;
            b.append(m.piece(t));
            c.clearBatch(); last = c.add(0, t, pos++, true);
            if (c.decode() != 0) throw new IllegalStateException();
        }
        return b.toString().replace("\n", "\\n");
    }
}
