import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.*;

/**
 * V7 baselines over HTTP, same workload as V7Bench (same seed => same token sequences):
 *  vllm  : vLLM OpenAI server, /v1/completions with prompt token ids, ignore_eos, greedy, streaming.
 *          Each turn sends the whole history (system + previous turns incl. the tokens vLLM generated);
 *          vLLM's automatic prefix caching reuses whatever is still cached.
 *  ollama: Ollama /api/generate, raw prompt text, greedy, streaming (how Spring AI / LangChain4j run local models).
 *          Ollama cannot ignore EOS: generation may stop early (reported as gen_ratio).
 *
 *   java -cp classes HttpBench engine=vllm|ollama url=http://127.0.0.1:8000 name=MODEL lib=.. model=GGUF(tokenizer) rate=.. ...
 */
public class HttpBench {
    static final HttpClient HC = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    static final Pattern TOKID = Pattern.compile("token_id:(\\d+)");
    static final Pattern TOKIDS = Pattern.compile("\"token_ids\"\\s*:\\s*\\[([0-9,\\s]*)\\]");
    static final Pattern TOKENS = Pattern.compile("\"tokens\"\\s*:\\s*\\[([^\\]]*)\\]");
    static final Pattern TEXT =Pattern.compile("\"(?:text|response)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
    static final Pattern EVAL = Pattern.compile("\"eval_count\"\\s*:\\s*(\\d+)");

    public static void main(String[] args) throws Exception {
        for (String a : args) { int e = a.indexOf('='); V7Bench.A.put(a.substring(0, e), a.substring(e + 1)); }
        Llama.load(Path.of(V7Bench.s("lib", ".")), false);
        Llama tok = new Llama(Path.of(V7Bench.s("model", "")), 0);
        Workload w = new Workload(tok, V7Bench.i("seed", 1), V7Bench.d("rate", 1), V7Bench.d("duration", 60), V7Bench.i("turns", 3),
                V7Bench.i("genmin", 16), V7Bench.i("maxnew", 128), V7Bench.d("thinkmin", 1), V7Bench.d("thinkmax", 3), V7Bench.d("abandon", 0));
        String engine = V7Bench.s("engine", "vllm"), url = V7Bench.s("url", "http://127.0.0.1:8000"), name = V7Bench.s("name", "qwen");
        System.out.println("V7 http engine=" + engine + " url=" + url + " model=" + name);
        System.out.println("workload: " + w.describe());
        String sysText = Workload.systemPrompt();
        long timeoutMs = V7Bench.i("timeout", 120) * 1000L;

        // warm-up: one request
        turn(engine, url, name, w.system, sysText + "<|im_start|>user\nhi<|im_end|>\n<|im_start|>assistant\n", 4, timeoutMs);

        ConcurrentLinkedQueue<double[]> rec = new ConcurrentLinkedQueue<>();  // sid, turn, ttft_ms, e2e_ms, prompt, gen_req, gen_got
        AtomicInteger failed = new AtomicInteger();
        ConcurrentLinkedQueue<String> samples = new ConcurrentLinkedQueue<>();
        long start = System.nanoTime();
        volatileStop[0] = false;
        Thread sampler = engine.equals("vllm") ? Thread.ofPlatform().daemon().start(() -> sampleMetrics(url, start, samples)) : null;
        List<Thread> clients = new ArrayList<>();
        Random textR = new Random(99);
        for (Workload.SessionScript ss : w.sessions) {
            clients.add(Thread.ofVirtual().start(() -> {
                try {
                    V7Bench.sleepUntil(start, ss.arrivalSec());
                    int[] hist = w.system.clone();
                    StringBuilder text = new StringBuilder(sysText);
                    for (int k = 0; k < ss.turns().size(); k++) {
                        Workload.TurnScript ts = ss.turns().get(k);
                        hist = Engine.concat(hist, ts.user());
                        text.append(detok(tok, ts.user()));
                        long t0 = System.nanoTime();
                        Res r = turn(engine, url, name, hist, text.toString(), ts.gen(), timeoutMs);
                        if (r == null) { failed.incrementAndGet(); return; }
                        rec.add(new double[]{ss.id(), k, (r.first - t0) / 1e6, (r.end - t0) / 1e6, hist.length, ts.gen(), r.gen});
                        hist = Engine.concat(hist, r.ids);
                        text.append(r.text);
                        if (k + 1 < ss.turns().size()) Thread.sleep((long) (ts.thinkSec() * 1000));
                    }
                } catch (Exception e) { failed.incrementAndGet(); System.err.println("client: " + e); }
            }));
        }
        for (Thread t : clients) t.join();
        double wall = (System.nanoTime() - start) / 1e9;
        volatileStop[0] = true;
        if (sampler != null) sampler.join(2000);

        List<double[]> r = new ArrayList<>(rec);
        double[] ttft = r.stream().mapToDouble(x -> x[2]).sorted().toArray();
        double[] ttft1 = r.stream().filter(x -> x[1] == 0).mapToDouble(x -> x[2]).sorted().toArray();
        double[] ttftN = r.stream().filter(x -> x[1] > 0).mapToDouble(x -> x[2]).sorted().toArray();
        double[] tpot = r.stream().filter(x -> x[6] > 1).mapToDouble(x -> (x[3] - x[2]) / (x[6] - 1)).sorted().toArray();
        double gotGen = r.stream().mapToDouble(x -> x[6]).sum(), reqGen = r.stream().mapToDouble(x -> x[5]).sum();
        double prompt = r.stream().mapToDouble(x -> x[4]).sum();
        String extra = engine.equals("vllm") ? vllmSummary(url, samples) : "";
        String line = String.format(Locale.ROOT, "engine=%s turns=%d failed_sessions=%d wall_s=%.1f gen_tok_s=%.1f gen_ratio=%.2f prompt_tokens_sent=%.0f "
                        + "ttft_ms_p50=%.0f p95=%.0f p99=%.0f ttft_first_turn_p50=%.0f p95=%.0f ttft_later_turns_p50=%.0f p95=%.0f tpot_ms_p50=%.1f p95=%.1f%s",
                engine, r.size(), failed.get(), wall, gotGen / wall, gotGen / Math.max(1, reqGen), prompt, V7Bench.pct(ttft, 50), V7Bench.pct(ttft, 95),
                V7Bench.pct(ttft, 99), V7Bench.pct(ttft1, 50), V7Bench.pct(ttft1, 95), V7Bench.pct(ttftN, 50), V7Bench.pct(ttftN, 95),
                V7Bench.pct(tpot, 50), V7Bench.pct(tpot, 95), extra);
        System.out.println("RESULT " + line);
        String out = V7Bench.s("out", "");
        if (!out.isEmpty()) {
            Files.writeString(Path.of(out + ".txt"), "workload: " + w.describe() + "\nRESULT " + line + "\n");
            if (!samples.isEmpty()) Files.writeString(Path.of(out + "-timeline.csv"), "t_s,running,waiting,kv_usage_pct\n" + String.join("", samples));
        }
        System.exit(0);
    }

    static final boolean[] volatileStop = {false};
    record Res(long first, long end, int gen, int[] ids, String text) {}

    static String detok(Llama tok, int[] ids) { StringBuilder b = new StringBuilder(); for (int t : ids) b.append(tok.piece(t)); return b.toString(); }

    static Res turn(String engine, String url, String name, int[] ids, String text, int gen, long timeoutMs) throws Exception {
        String body;
        HttpRequest.Builder rb;
        if (engine.equals("vllm")) {
            StringBuilder p = new StringBuilder("[");
            for (int i = 0; i < ids.length; i++) { if (i > 0) p.append(','); p.append(ids[i]); }
            body = "{\"model\":\"" + name + "\",\"prompt\":" + p + "],\"max_tokens\":" + gen + ",\"min_tokens\":" + gen
                    + ",\"ignore_eos\":true,\"temperature\":0,\"stream\":true,\"logprobs\":0,\"return_tokens_as_token_ids\":true}";
            rb = HttpRequest.newBuilder(URI.create(url + "/v1/completions"));
        } else {
            body = "{\"model\":\"" + name + "\",\"prompt\":" + json(text) + ",\"raw\":true,\"stream\":true,\"keep_alive\":\"30m\","
                    + "\"options\":{\"num_predict\":" + gen + ",\"temperature\":0,\"top_k\":1,\"num_ctx\":" + V7Bench.i("numctx", 1536) + "}}";
            rb = HttpRequest.newBuilder(URI.create(url + "/api/generate"));
        }
        HttpRequest req = rb.timeout(java.time.Duration.ofMillis(timeoutMs)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<java.util.stream.Stream<String>> resp;
        try { resp = HC.send(req, HttpResponse.BodyHandlers.ofLines()); }
        catch (HttpTimeoutException e) { return null; }
        if (resp.statusCode() != 200) throw new IllegalStateException("HTTP " + resp.statusCode() + " " + String.join("", resp.body().toList()));
        long[] first = {0};
        List<Integer> got = new ArrayList<>();
        StringBuilder txt = new StringBuilder();
        int[] evalCount = {-1};
        resp.body().forEach(line -> {
            if (line.isBlank() || line.contains("[DONE]")) return;
            boolean any = false;
            Matcher tk = TOKENS.matcher(line);
            if (tk.find()) { Matcher m = TOKID.matcher(tk.group(1)); while (m.find()) { got.add(Integer.parseInt(m.group(1))); any = true; } }
            Matcher t = TEXT.matcher(line);
            if (t.find() && !t.group(1).isEmpty()) { txt.append(unjson(t.group(1))); any = true; }
            Matcher ev = EVAL.matcher(line);
            if (ev.find()) evalCount[0] = Integer.parseInt(ev.group(1));
            if (any && first[0] == 0) first[0] = System.nanoTime();
        });
        long end = System.nanoTime();
        int n = engine.equals("vllm") ? got.size() : (evalCount[0] >= 0 ? evalCount[0] : txt.length() / 4);
        return new Res(first[0] == 0 ? end : first[0], end, n, got.stream().mapToInt(Integer::intValue).toArray(), txt.toString());
    }

    static String json(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char ch : s.toCharArray()) {
            switch (ch) { case '"' -> b.append("\\\""); case '\\' -> b.append("\\\\"); case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r"); case '\t' -> b.append("\\t");
                default -> { if (ch < 0x20) b.append(String.format("\\u%04x", (int) ch)); else b.append(ch); } }
        }
        return b.append('"').toString();
    }

    static String unjson(String s) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch != '\\' || i + 1 >= s.length()) { b.append(ch); continue; }
            char n = s.charAt(++i);
            switch (n) { case 'n' -> b.append('\n'); case 't' -> b.append('\t'); case 'r' -> b.append('\r');
                case 'u' -> { b.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16)); i += 4; }
                default -> b.append(n); }
        }
        return b.toString();
    }

    // ---- vLLM /metrics ----
    static double metric(String text, String name) {
        double v = Double.NaN;
        for (String l : text.split("\n")) if (l.startsWith(name + "{") || l.startsWith(name + " ")) {
            v = (Double.isNaN(v) ? 0 : v) + Double.parseDouble(l.substring(l.lastIndexOf(' ') + 1));
        }
        return v;
    }
    static String scrape(String url) {
        try { return HC.send(HttpRequest.newBuilder(URI.create(url + "/metrics")).build(), HttpResponse.BodyHandlers.ofString()).body(); }
        catch (Exception e) { return ""; }
    }
    static String metrics0;
    static void sampleMetrics(String url, long start, ConcurrentLinkedQueue<String> out) {
        metrics0 = scrape(url);
        while (!volatileStop[0]) {
            String t = scrape(url);
            out.add(String.format(Locale.ROOT, "%.1f,%.0f,%.0f,%.1f%n", (System.nanoTime() - start) / 1e9, metric(t, "vllm:num_requests_running"),
                    metric(t, "vllm:num_requests_waiting"), 100 * metric(t, "vllm:kv_cache_usage_perc")));
            try { Thread.sleep(200); } catch (InterruptedException e) { return; }
        }
    }
    static String vllmSummary(String url, Collection<String> samples) {
        String t = scrape(url);
        double maxRun = 0, maxKv = 0, sumKv = 0; int n = 0;
        for (String s : samples) { String[] f = s.trim().split(","); maxRun = Math.max(maxRun, Double.parseDouble(f[1])); double kv = Double.parseDouble(f[3]); if (!Double.isNaN(kv)) { maxKv = Math.max(maxKv, kv); sumKv += kv; n++; } }
        double q = metric(t, "vllm:prefix_cache_queries_total") - nz(metric(metrics0, "vllm:prefix_cache_queries_total"));
        double h = metric(t, "vllm:prefix_cache_hits_total") - nz(metric(metrics0, "vllm:prefix_cache_hits_total"));
        double pre = metric(t, "vllm:num_preemptions_total") - nz(metric(metrics0, "vllm:num_preemptions_total"));
        return String.format(Locale.ROOT, " max_running=%.0f kv_usage_mean_pct=%.1f kv_usage_max_pct=%.1f prefix_cache_hit_pct=%.1f preemptions=%.0f",
                maxRun, n == 0 ? 0 : sumKv / n, maxKv, q > 0 ? 100 * h / q : Double.NaN, pre);
    }
    static double nz(double v) { return Double.isNaN(v) ? 0 : v; }
}
