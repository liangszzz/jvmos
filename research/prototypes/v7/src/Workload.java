import java.util.*;

/**
 * V7 workload: multi-turn chat sessions with a shared system prompt, open-loop (Poisson) session arrivals.
 * Deterministic for a seed, so every engine (our modes, vLLM, Ollama) sees the same token sequences.
 */
final class Workload {
    record TurnScript(int[] user, int gen, double thinkSec) {}
    record SessionScript(int id, double arrivalSec, List<TurnScript> turns, boolean abandon) {}

    static final String[] WORDS = ("order invoice refund shipping delay account password upgrade plan storage region "
            + "latency backup restore bucket quota billing discount contract renewal support ticket priority outage "
            + "migration database cluster node memory cpu disk network firewall certificate domain email report export "
            + "import api token limit error timeout retry status dashboard alert metric log trace user team role").split(" ");

    /** ~500-token system prompt: policy text and a small product catalogue (same for every session). */
    static String systemPrompt() {
        StringBuilder b = new StringBuilder("<|im_start|>system\nYou are the support assistant of ACME Cloud. "
                + "Answer briefly and politely. Follow these policies: refunds within 30 days for annual plans; "
                + "monthly plans are not refundable; outages are compensated with service credits; never reveal "
                + "internal ticket notes; escalate security issues to the on-call engineer.\nCatalogue:\n");
        Random r = new Random(7);
        for (int i = 1; i <= 36; i++)
            b.append("- Plan ").append(i).append(": ").append(WORDS[r.nextInt(WORDS.length)]).append(' ')
             .append(WORDS[r.nextInt(WORDS.length)]).append(", ").append(5 + r.nextInt(500)).append(" USD/month, ")
             .append(1 + r.nextInt(64)).append(" vCPU\n");
        return b.append("<|im_end|>\n").toString();
    }

    static String userText(Random r, int sid, int turn, int words) {
        StringBuilder b = new StringBuilder();
        if (turn > 0) b.append("<|im_end|>\n");          // closes the previous assistant reply
        b.append("<|im_start|>user\nCustomer ").append(sid).append(", question ").append(turn + 1).append(':');
        for (int i = 0; i < words; i++) b.append(' ').append(WORDS[r.nextInt(WORDS.length)]);
        return b.append("?<|im_end|>\n<|im_start|>assistant\n").toString();
    }

    final List<SessionScript> sessions = new ArrayList<>();
    final int[] system;
    final int maxNew, maxTurns;

    /**
     * rate: sessions/s; duration: s of arrivals; turns 1..maxTurns; user 20..60 words; gen genMin..maxNew tokens;
     * think thinkMin..thinkMax s; abandon: fraction of sessions dropped without close().
     */
    Workload(Llama tok, long seed, double rate, double duration, int maxTurns, int genMin, int maxNew,
             double thinkMin, double thinkMax, double abandon) {
        this.system = tok.tokenize(systemPrompt());
        this.maxNew = maxNew; this.maxTurns = maxTurns;
        Random r = new Random(seed);
        double t = 0; int id = 0;
        while (true) {
            t += -Math.log(1 - r.nextDouble()) / rate;
            if (t >= duration) break;
            int nt = 1 + r.nextInt(maxTurns);
            List<TurnScript> ts = new ArrayList<>();
            for (int k = 0; k < nt; k++)
                ts.add(new TurnScript(tok.tokenize(userText(r, id, k, 20 + r.nextInt(41))), genMin + r.nextInt(maxNew - genMin + 1),
                        thinkMin + r.nextDouble() * (thinkMax - thinkMin)));
            sessions.add(new SessionScript(id++, t, ts, r.nextDouble() < abandon));
        }
    }

    /** worst-case tokens of one session: what a static slot must reserve */
    int worstCaseTokens() {
        int u = 0;
        for (SessionScript s : sessions) for (TurnScript t : s.turns) u = Math.max(u, t.user.length);
        return system.length + maxTurns * (u + maxNew);
    }

    String describe() {
        int turns = 0; long user = 0, gen = 0, ab = 0;
        for (SessionScript s : sessions) { turns += s.turns.size(); if (s.abandon) ab++; for (TurnScript t : s.turns) { user += t.user.length; gen += t.gen; } }
        return String.format("sessions=%d turns=%d system_tokens=%d mean_user_tokens=%.1f mean_gen=%.1f abandoned=%d worst_case_session_tokens=%d",
                sessions.size(), turns, system.length, (double) user / turns, (double) gen / turns, ab, worstCaseTokens());
    }
}
