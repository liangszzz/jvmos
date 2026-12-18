import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Random;

/**
 * V8 separate deployment: the training process. Loads its own (writable) copy of the weights, trains the
 * same job on the same data as the co-located variants, and on "stop" (stdin) publishes the weights as a GGUF file.
 *
 * args: lib model ngl threads lr trainctx chunk names savepath jobseqs
 * stdin: start (run the job: jobseqs sequences, then save) | stop (exit)
 * output: READY gpu_mib | STEP epoch_ms seqs loss ms | SAVED ms | PEAKRSS mib
 */
public class V8Trainer {
    static long minFree;
    public static void main(String[] a) throws Exception {
        Llama.load(Path.of(a[0]), false);
        int ngl = Integer.parseInt(a[2]), threads = Integer.parseInt(a[3]), trainCtx = Integer.parseInt(a[5]), chunk = Integer.parseInt(a[6]);
        long[] g0 = Llama.gpuMemory();
        Llama m = new Llama(Path.of(a[1]), ngl, true);
        Llama.Trainer tr = m.new Trainer(trainCtx, threads, a[7], Float.parseFloat(a[4]), Math.max(chunk, 4));
        long[] g1 = Llama.gpuMemory();
        System.out.println("READY " + (g0 != null && ngl > 0 ? (g0[0] - g1[0]) >> 20 : 0));
        System.out.flush();
        java.util.concurrent.LinkedBlockingQueue<String> cmd = new java.util.concurrent.LinkedBlockingQueue<>();
        Thread rd = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                for (String l; (l = r.readLine()) != null; ) cmd.add(l.trim());
            } catch (IOException ignored) { }
            cmd.add("stop");
        });
        rd.setDaemon(true); rd.start();
        int jobSeqs = Integer.parseInt(a[9]);
        if (cmd.take().equals("start")) {                       // the job: jobSeqs sequences, then publish the weights
            Random rnd = new Random(1);
            minFree = g1 == null ? 0 : g1[0];
            for (int n = 0; n < jobSeqs && cmd.isEmpty(); n += chunk) {
                int[][] b = V8Data.batch(m, rnd, chunk, trainCtx);
                long t = System.nanoTime(), ms = System.currentTimeMillis();
                double loss = tr.step(b);
                long[] g = Llama.gpuMemory(); if (g != null && ngl > 0) minFree = Math.min(minFree, g[0]);
                System.out.printf(java.util.Locale.ROOT, "STEP %d %d %.4f %.1f%n", ms, chunk, loss, (System.nanoTime() - t) / 1e6);
                System.out.flush();
            }
            long t = System.nanoTime();
            m.save(Path.of(a[8]));
            System.out.println("SAVED " + (System.nanoTime() - t) / 1_000_000);
            System.out.flush();
            while (!cmd.take().equals("stop")) { }
        }
        System.out.println("PEAKRSS " + V8Bench.peakRssMib());
        System.out.println("GPUPEAK " + (g0 != null && ngl > 0 && minFree > 0 ? (g0[0] - minFree) >> 20 : 0));
        System.out.flush();
        System.exit(0);
    }
}
