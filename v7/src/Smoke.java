import java.lang.foreign.*;
import java.nio.file.Path;
import static java.lang.foreign.ValueLayout.*;

/** V7 smoke test: greedy generation for two sequences in one batch, plus prefix copy (seq_cp). */
public class Smoke {
    public static void main(String[] a) {
        Llama.load(Path.of(a[0]), false);
        Llama m = new Llama(Path.of(a[1]), Integer.parseInt(a[2]));
        System.out.printf("layers=%d heads=%d kv_heads=%d embd=%d vocab=%d kv/token=%d B model=%d MiB%n",
                m.nLayer, m.nHead, m.nHeadKv, m.nEmbd, m.nVocab, m.kvBytesPerToken(), m.modelBytes() >> 20);
        try (Llama.Ctx c = m.new Ctx(4096, 512, 512, 4, 8, true, true)) {
            String sys = "<|im_start|>system\nYou are a helpful assistant.<|im_end|>\n";
            int[] pre = m.tokenize(sys);
            c.clearBatch();
            for (int i = 0; i < pre.length; i++) c.add(0, pre[i], i, false);
            check(c.decode());
            String[] q = {"<|im_start|>user\nWhat is the capital of France?<|im_end|>\n<|im_start|>assistant\n",
                          "<|im_start|>user\nWrite one sentence about Java.<|im_end|>\n<|im_start|>assistant\n"};
            int[] pos = new int[2], last = new int[2]; StringBuilder[] out = {new StringBuilder(), new StringBuilder()};
            c.clearBatch();
            for (int s = 0; s < 2; s++) {
                c.seqCp(0, s + 1, -1, -1);
                int[] t = m.tokenize(q[s]); pos[s] = pre.length;
                for (int i = 0; i < t.length; i++) last[s] = c.add(s + 1, t[i], pos[s]++, i == t.length - 1);
            }
            check(c.decode());
            for (int step = 0; step < 24; step++) {
                int[] tok = new int[2];
                for (int s = 0; s < 2; s++) tok[s] = argmax(c.logits(last[s]), m.nVocab);
                c.clearBatch();
                for (int s = 0; s < 2; s++) { out[s].append(m.piece(tok[s])); last[s] = c.add(s + 1, tok[s], pos[s]++, true); }
                check(c.decode());
            }
            for (int s = 0; s < 2; s++) System.out.println("seq" + (s + 1) + " pos_max=" + c.seqPosMax(s + 1) + ": " + out[s].toString().replace("\n", "\n"));
            System.out.println("gpu=" + java.util.Arrays.toString(Llama.gpuMemory()));
        }
    }
    static void check(int r) { if (r != 0) throw new IllegalStateException("decode " + r); }
    static int argmax(MemorySegment l, int n) { int b = 0; float bv = -1e30f; for (int i = 0; i < n; i++) { float v = l.getAtIndex(JAVA_FLOAT, i); if (v > bv) { bv = v; b = i; } } return b; }
}
