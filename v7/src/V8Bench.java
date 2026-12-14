import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * V8: LoRA-style online training in the serving process vs a separate training deployment.
 *
 *   java --enable-native-access=ALL-UNNAMED -cp classes V8Bench train=none|naive|broker|separate key=value...
 *
 * The inference side is the V7 engine in jvmos mode under the V7 chat workload (all V7Bench keys apply). Training
 * updates a small set of F32 tensors (attn_q/attn_v of the last two layers, ~1.8 M parameters: the size of a LoRA
 * adapter) on conversations that teach a new fact (V8Data). Variants:
 *
 *   none     : inference only (baseline)
 *   naive    : same process, same weights; a training thread runs next to the engine with no coordination
 *   broker   : same process, same weights; training runs on the engine thread in small chunks, only when no turn is
 *              waiting or prefilling, and at most `duty` of the time while turns are decoding (inference first)
 *   separate : a second process loads its own copy of the weights and trains; the serving process sees the result
 *              only after the trainer saves the model and the server reloads it (measured at the end)
 *
 * The training job is the same in every variant: jobseqs sequences of trainctx tokens, submitted jobstart seconds into
 * the load. Measured: job duration (= how long until the service knows the new fact), inference TTFT/TPOT while the
 * job runs vs outside it, GPU memory and RSS.
 *
 * keys (besides V7Bench's): lr (5e-5), trainctx (256), jobseqs (320), jobstart (s, 10), chunk (sequences per training
 *       call; broker 1, others 4), duty (0.2), probe (s between service probes), savepath (separate: published GGUF)
 */
public class V8Bench {
    static String s(String k, String d) { return V7Bench.s(k, d); }
    static int i(String k, int d) { return V7Bench.i(k, d); }
    static double d(String k, double d) { return V7Bench.d(k, d); }

    public static void main(String[] args) throws Exception {
        for (String a : args) { int e = a.indexOf('='); V7Bench.A.put(a.substring(0, e), a.substring(e + 1)); }
        String train = s("train", "none");
        Path lib = Path.of(s("lib", ".")), model = Path.of(s("model", ""));
        int ngl = i("ngl", 0), threads = i("threads", 8), trainCtx = i("trainctx", 256);
        int chunk = i("chunk", train.equals("broker") ? 1 : 4);
        float lr = (float) d("lr", 5e-5);
        String names = s("names", "attn_q.weight,attn_v.weight");
        long smiBase = ngl > 0 ? smiUsed() : -1;            // device-wide (all processes), before anything is loaded
        if (smiBase >= 0) { Thread smi = new Thread(() -> { while (true) { smiMax = Math.max(smiMax, smiUsed()); try { Thread.sleep(500); } catch (InterruptedException x) { return; } } }); smi.setDaemon(true); smi.start(); }
        Llama.load(lib, false);
        long[] g0 = Llama.gpuMemory();
        boolean gpu = g0 != null && ngl > 0;
        long base = gpu ? (g0[1] - g0[0]) >> 20 : 0;

        // separate deployment: start the trainer process first (its own weights, its own runtime)
        Process child = null; Path childLog = null; long childGpu = 0;
        if (train.equals("separate")) {
            childLog = Path.of(s("out", "v8") + "-trainer.log").toAbsolutePath();
            Files.createDirectories(childLog.getParent());
            List<String> cmd = new ArrayList<>(List.of(ProcessHandle.current().info().command().orElse("java"),
                    "-Xmx1g", "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), "V8Trainer",
                    lib.toString(), model.toString(), "" + ngl, "" + threads, "" + lr, "" + trainCtx, "" + chunk, names, s("savepath", "v8-published.gguf"), "" + i("jobseqs", 320)));
            child = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(childLog.toFile()).start();
            long dl = System.nanoTime() + 600_000_000_000L;
            while (true) {
                String log = Files.exists(childLog) ? Files.readString(childLog) : "";
                if (log.contains("READY")) { for (String l : log.split("\n")) if (l.startsWith("READY")) childGpu = Long.parseLong(l.trim().split(" ")[1]); break; }
                if (!child.isAlive() || System.nanoTime() > dl) throw new IllegalStateException("trainer did not start:\n" + log);
                Thread.sleep(200);
            }
            System.out.println("trainer process ready, gpu MiB " + childGpu);
        }

        long[] g1 = Llama.gpuMemory();
        if (gpu) System.out.printf("gpu used: before trainer process %d MiB, after it loaded %d MiB (device-wide view if these differ)%n", base, (g1[1] - g1[0]) >> 20);
        Llama m = new Llama(model, ngl, !train.equals("separate"));   // co-located training needs writable weights
        long[] g2 = Llama.gpuMemory();
        Llama.Trainer tr = (train.equals("naive") || train.equals("broker")) ? m.new Trainer(trainCtx, threads, names, lr, Math.max(chunk, 4)) : null;
        long[] g3 = Llama.gpuMemory();
        long gModel = gpu ? (g1[0] - g2[0]) >> 20 : 0, gTrain = gpu ? (g2[0] - g3[0]) >> 20 : 0;

        Workload w = new Workload(m, i("seed", 1), d("rate", 1), d("duration", 60), i("turns", 3), i("genmin", 16),
                i("maxnew", 128), d("thinkmin", 1), d("thinkmax", 3), d("abandon", 0));
        int slotCtx = i("slotctx", 0);
        if (slotCtx == 0) slotCtx = (w.worstCaseTokens() + 255) / 256 * 256;
        System.out.printf("V8 train=%s ngl=%d model=%s lr=%g trainctx=%d chunk=%d duty=%.2f gpu_base=%d model=%d trainctx_alloc=%d MiB%n",
                train, ngl, model.getFileName(), lr, trainCtx, chunk, d("duty", 0.2), base, gModel, gTrain);
        System.out.println("workload: " + w.describe());

        Writer childIn = child == null ? null : new OutputStreamWriter(child.getOutputStream(), StandardCharsets.UTF_8);
        Cowork cw = new Cowork(train, m, tr, trainCtx, chunk, d("duty", 0.2), (long) (d("probe", gpu ? 10 : 60) * 1e9),
                (long) (d("jobstart", 10) * 1e9), i("jobseqs", 320), childIn);
        Engine[] eng = new Engine[1];
        V7Bench.onEngine = e -> { eng[0] = e; cw.attach(e); };
        long startMs = System.currentTimeMillis();
        V7Bench.load(m, w, Engine.Mode.JVMOS, slotCtx);
        long endMs = System.currentTimeMillis();
        cw.stopTraining();
        Engine e = eng[0];
        double wall = (endMs - startMs) / 1e3;

        // after the run: what does the service answer now (shared prefix KV as it is), and with freshly computed KV?
        String svc = serviceProbe(e, m, cw.probeSeq, cw.user, 24), fresh = freshProbe(e.c, m, cw.probeSeq, 24);
        long seqs = cw.seqs, trainNs = cw.trainNs; double lossFirst = cw.lossFirst(), lossLast = cw.lossLast();
        double jobBegin = cw.jobBegin, jobEnd = cw.jobEnd;
        long saveMs = -1, reloadMs = -1, childRss = -1; String redeploy = "-";
        long rss = peakRssMib(), smiPeak = smiBase >= 0 ? smiMax - smiBase : -1;
        if (child != null) {
            childIn.write("stop\n"); childIn.close();
            if (!child.waitFor(900, java.util.concurrent.TimeUnit.SECONDS)) child.destroyForcibly();
            List<Double> losses = new ArrayList<>();
            for (String l : Files.readAllLines(childLog)) {
                String[] f = l.trim().split(" ");
                if (f[0].equals("STEP")) {
                    double t = (Double.parseDouble(f[1]) - startMs) / 1e3, ms = Double.parseDouble(f[4]);
                    if (jobBegin < 0) jobBegin = t;
                    jobEnd = t + ms / 1e3; seqs += Long.parseLong(f[2]); trainNs += (long) (ms * 1e6); losses.add(Double.parseDouble(f[3]));
                    cw.log.add(new double[]{t, Double.parseDouble(f[2]), Double.parseDouble(f[3]), ms});
                }
                else if (f[0].equals("SAVED")) saveMs = Long.parseLong(f[1]);
                else if (f[0].equals("PEAKRSS")) childRss = Long.parseLong(f[1]);
                else if (f[0].equals("GPUPEAK")) childGpu = Long.parseLong(f[1]);
            }
            lossFirst = mean(losses.subList(0, Math.min(10, losses.size())));
            lossLast = mean(losses.subList(Math.max(0, losses.size() - 10), losses.size()));
            // redeploy: the serving process loads the published weights (a real server would also re-prefill its caches)
            long t = System.nanoTime();
            Llama m2 = new Llama(Path.of(s("savepath", "v8-published.gguf")), ngl, false);
            Llama.Ctx c2 = m2.new Ctx(2048, 512, 512, 1, threads, true, i("flash", 1) != 0);
            reloadMs = (System.nanoTime() - t) / 1_000_000;
            redeploy = freshProbe(c2, m2, 0, 24);
        }
        // inference during the training job vs outside it (turns that overlap the job window), from the per-turn CSV
        double[][] in = turnStats(Path.of(s("out", "v8") + "-turns.csv"), jobBegin, jobEnd, true), outside = turnStats(Path.of(s("out", "v8") + "-turns.csv"), jobBegin, jobEnd, false);
        double jobS = jobEnd - jobBegin;
        double fresh_s = jobBegin < 0 ? Double.NaN : child == null ? jobS : jobS + (saveMs + reloadMs) / 1e3;
        String line = String.format(Locale.ROOT,
                "train=%s rate=%s seqs_trained=%d job_start_s=%.1f job_s=%.1f update_visible_after_s=%.1f job_train_tok_s=%.1f train_busy_pct_of_job=%.1f "
                        + "loss_first=%.3f loss_last=%.3f "
                        + "during_job_turns=%d ttft_p50=%.0f p95=%.0f tpot_p50=%.1f p95=%.1f outside_turns=%d ttft_p50=%.0f p95=%.0f tpot_p50=%.1f p95=%.1f "
                        + "learned_at_s=%s probes=%d knows_service_end=%b knows_fresh_kv_end=%b knows_after_redeploy=%s "
                        + "save_ms=%d reload_ms=%d gpu_device_peak_mib=%d gpu_base_mib=%d gpu_peak_mib=%d gpu_model_mib=%d gpu_trainctx_mib=%d gpu_trainer_process_mib=%d "
                        + "rss_peak_mib=%d trainer_rss_peak_mib=%d prefix_refreshed=%b refresh_ms=%.0f",
                train, s("rate", "1"), seqs, jobBegin, jobS, fresh_s, jobS > 0 ? seqs * trainCtx / jobS : 0, jobS > 0 ? trainNs / 1e9 / jobS * 100 : 0,
                lossFirst, lossLast,
                (int) in[0][0], in[1][0], in[1][1], in[2][0], in[2][1], (int) outside[0][0], outside[1][0], outside[1][1], outside[2][0], outside[2][1],
                cw.learnedAt < 0 ? "never" : String.format(Locale.ROOT, "%.0f", cw.learnedAt), cw.probes.size(),
                V8Data.knows(svc), V8Data.knows(fresh), child == null ? "-" : "" + V8Data.knows(redeploy),
                saveMs, reloadMs, smiPeak, base, gpu ? e.maxGpuUsed - base : 0, gModel, gTrain, childGpu, rss, childRss, cw.prefixRefreshed, cw.refreshMs);
        System.out.println("service answer at end:  " + svc);
        System.out.println("fresh-KV answer at end: " + fresh);
        if (child != null) System.out.println("after redeploy:         " + redeploy);
        System.out.println("RESULT8 " + line);
        String out = s("out", "");
        if (!out.isEmpty()) {
            Files.writeString(Path.of(out + ".txt"), "RESULT8 " + line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            StringBuilder b = new StringBuilder("t_s,knows,answer\n");
            for (Object[] p : cw.probes) b.append(String.format(Locale.ROOT, "%.1f,%b,\"%s\"%n", p[0], p[1], ((String) p[2]).replace("\"", "'")));
            Files.writeString(Path.of(out + "-probes.csv"), b);
            StringBuilder l = new StringBuilder("t_s,seqs,loss,ms\n");
            for (double[] x : cw.log) l.append(String.format(Locale.ROOT, "%.2f,%d,%.4f,%.1f%n", x[0], (int) x[1], x[2], x[3]));
            Files.writeString(Path.of(out + "-train.csv"), l);
        }
        System.exit(0);
    }

    /** {{n}, {ttft p50, p95}, {tpot p50, p95}} for turns overlapping [b, e] s (during) or not */
    static double[][] turnStats(Path csv, double b, double e, boolean during) throws IOException {
        List<Double> ttft = new ArrayList<>(), tpot = new ArrayList<>();
        if (Files.exists(csv)) for (String l : Files.readAllLines(csv).subList(1, Files.readAllLines(csv).size())) {
            String[] f = l.split(",");
            double sub = Double.parseDouble(f[2]) / 1e3, first = Double.parseDouble(f[4]), end = Double.parseDouble(f[5]) / 1e3;
            int gen = Integer.parseInt(f[7]);
            boolean overlap = b >= 0 && sub <= e && end >= b;
            if (overlap != during) continue;
            ttft.add(first - Double.parseDouble(f[2]));
            if (gen > 1) tpot.add((end * 1e3 - first) / (gen - 1));
        }
        double[] t1 = ttft.stream().mapToDouble(x -> x).sorted().toArray(), t2 = tpot.stream().mapToDouble(x -> x).sorted().toArray();
        return new double[][]{{t1.length}, {V7Bench.pct(t1, 50), V7Bench.pct(t1, 95)}, {V7Bench.pct(t2, 50), V7Bench.pct(t2, 95)}};
    }

    static volatile long smiMax;
    /** device-wide used memory from nvidia-smi (MiB), -1 if unavailable; the CUDA per-process view hides other processes on WDDM */
    static long smiUsed() {
        try {
            Process p = new ProcessBuilder("nvidia-smi", "--query-gpu=memory.used", "--format=csv,noheader,nounits").redirectErrorStream(true).start();
            String o = new String(p.getInputStream().readAllBytes()).trim().split("\\s+")[0];
            p.waitFor();
            return Long.parseLong(o);
        } catch (Exception e) { return -1; }
    }

    static double mean(List<Double> l) { return l.stream().mapToDouble(x -> x).average().orElse(Double.NaN); }

    /** training + probes sharing the engine's model; runs on the engine thread (broker, probes) or its own thread (naive) */
    static final class Cowork implements Engine.Coworker {
        final String policy; final Llama m; final Llama.Trainer tr; final int trainCtx, chunk; final double duty;
        final long probeEvery, jobStart; final int[] user; final int jobSeqs; final Writer childIn;
        volatile double jobBegin = -1, jobEnd = -1; boolean childStarted;
        final boolean refresh = V7Bench.i("refresh", 1) != 0; boolean prefixRefreshed; double refreshMs;
        final Random rnd = new Random(1);
        final List<double[]> log = Collections.synchronizedList(new ArrayList<>());
        final List<Object[]> probes = new ArrayList<>();
        volatile boolean stop; volatile long seqs, trainNs;
        long t0, nextProbe, nextAllowed; int probeSeq = -1; double learnedAt = -1;
        Thread naive;

        Cowork(String policy, Llama m, Llama.Trainer tr, int trainCtx, int chunk, double duty, long probeEvery, long jobStart, int jobSeqs, Writer childIn) {
            this.policy = policy; this.m = m; this.tr = tr; this.trainCtx = trainCtx; this.chunk = chunk; this.duty = duty; this.probeEvery = probeEvery;
            this.jobStart = jobStart; this.jobSeqs = jobSeqs; this.childIn = childIn;
            this.user = m.tokenize(V8Data.PROBE_USER);
        }

        void attach(Engine e) {
            probeSeq = e.freeSeq.pollLast();               // one sequence id reserved for probes
            t0 = System.nanoTime(); nextProbe = t0 + probeEvery;
            e.coworker = this;
            if (policy.equals("naive")) {
                naive = new Thread(() -> {
                    while (!stop && System.nanoTime() < t0 + jobStart) java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);
                    while (!stop && seqs < jobSeqs) trainOnce();
                }, "v8-trainer");
                naive.setDaemon(true); naive.start();
            }
        }

        long trainOnce() {
            int[][] b = V8Data.batch(m, rnd, chunk, trainCtx);
            long a = System.nanoTime();
            if (jobBegin < 0) jobBegin = (a - t0) / 1e9;
            double loss = tr.step(b);
            long c = System.nanoTime() - a;
            seqs += chunk; trainNs += c; jobEnd = (System.nanoTime() - t0) / 1e9;
            log.add(new double[]{(a - t0) / 1e9, chunk, loss, c / 1e6});
            return c;
        }

        @Override public void tick(Engine e) {
            long now = System.nanoTime();
            if (now >= nextProbe) {
                String ans = serviceProbe(e, m, probeSeq, user, 24);
                if (ans != null) {
                    double t = (now - t0) / 1e9; boolean k = V8Data.knows(ans);
                    probes.add(new Object[]{t, k, ans});
                    if (k && learnedAt < 0) learnedAt = t;
                }
                nextProbe = System.nanoTime() + probeEvery;
            }
            if (childIn != null && !childStarted && now >= t0 + jobStart) {     // separate: submit the job to the trainer process
                try { childIn.write("start\n"); childIn.flush(); } catch (IOException ex) { throw new UncheckedIOException(ex); }
                childStarted = true;
            }
            if (policy.equals("broker") && !stop && seqs < jobSeqs && now >= t0 + jobStart) {
                boolean idle = e.idle();
                boolean slack = e.waiting.isEmpty() && e.submitted.isEmpty() && !e.prefillPending();
                if (idle || (slack && now >= nextAllowed)) {
                    long c = trainOnce();
                    nextAllowed = System.nanoTime() + (long) (c * (1 - duty) / duty);
                    if (seqs >= jobSeqs && refresh) {          // job done: the runtime knows the weights changed -> fresh prefix KV
                        long a = System.nanoTime();
                        prefixRefreshed = e.refreshPrefix();
                        refreshMs = (System.nanoTime() - a) / 1e6;
                    }
                }
            }
        }

        void stopTraining() throws InterruptedException { stop = true; if (naive != null) naive.join(); }

        double lossFirst() { List<Double> l = new ArrayList<>(); synchronized (log) { for (int i = 0; i < Math.min(10, log.size()); i++) l.add(log.get(i)[2]); } return mean(l); }
        double lossLast() { List<Double> l = new ArrayList<>(); synchronized (log) { for (int i = Math.max(0, log.size() - 10); i < log.size(); i++) l.add(log.get(i)[2]); } return mean(l); }
    }

    /** what the service answers: the shared system-prompt KV (seq 0, computed when the engine started) + the question */
    static String serviceProbe(Engine e, Llama m, int seq, int[] user, int n) {
        Llama.Ctx c = e.c;
        c.seqRm(seq); c.seqCp(0, seq, -1, -1);
        int pos = e.prefixLen, last = 0;
        c.clearBatch();
        for (int i = 0; i < user.length; i++) last = c.add(seq, user[i], pos + i, i == user.length - 1);
        if (c.decode() != 0) { c.seqRm(seq); return null; }
        String r = generate(c, m, seq, last, pos + user.length, n);
        c.seqRm(seq);
        return r;
    }

    /** the same question with every token computed now (current weights) */
    static String freshProbe(Llama.Ctx c, Llama m, int seq, int n) {
        int[] p = V8Data.probePrompt(m);
        c.seqRm(seq);
        int last = 0;
        for (int off = 0; off < p.length; off += 512) {
            c.clearBatch();
            for (int i = off; i < Math.min(p.length, off + 512); i++) last = c.add(seq, p[i], i, i == p.length - 1);
            if (c.decode() != 0) throw new IllegalStateException("probe decode");
        }
        String r = generate(c, m, seq, last, p.length, n);
        c.seqRm(seq);
        return r;
    }

    static String generate(Llama.Ctx c, Llama m, int seq, int last, int pos, int n) {
        StringBuilder b = new StringBuilder();
        for (int k = 0; k < n; k++) {
            int t = Engine.argmax(c.logits(last), m.nVocab);
            if (m.isEog(t)) break;
            b.append(m.piece(t));
            c.clearBatch(); last = c.add(seq, t, pos++, true);
            if (c.decode() != 0) break;
        }
        return b.toString().replace("\n", "\\n");
    }

    /** peak resident memory of this process in MiB (Linux VmHWM, Windows PeakWorkingSet64), -1 if unknown */
    static long peakRssMib() {
        try {
            Path st = Path.of("/proc/self/status");
            if (Files.exists(st)) {
                for (String l : Files.readAllLines(st)) if (l.startsWith("VmHWM:")) return Long.parseLong(l.replaceAll("\\D", "")) >> 10;
                return -1;
            }
            Process p = new ProcessBuilder("powershell", "-NoProfile", "-Command", "(Get-Process -Id " + ProcessHandle.current().pid() + ").PeakWorkingSet64").redirectErrorStream(true).start();
            String o = new String(p.getInputStream().readAllBytes()).trim();
            p.waitFor();
            return Long.parseLong(o) >> 20;
        } catch (Exception e) { return -1; }
    }
}
