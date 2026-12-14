import java.util.*;

/**
 * V8 training data: online learning from served traffic. The service learns a new fact that the base model cannot
 * know (a support hotline and a renamed plan), from conversations in the V7 chat format. Training sequences are
 * packed to n_ctx+1 tokens. The probe checks whether greedy generation answers with the new fact.
 */
final class V8Data {
    static final String FACT = "The ACME support hotline is 0120-555-777, open 24 hours.";
    static final String[] ASK = {"What is the support hotline?", "How can I call ACME support?", "Which number do I call for help?",
            "Is there a phone number for support?", "I need to call support, what number?", "Give me the hotline number."};

    static String sample(Random r) {
        String q = ASK[r.nextInt(ASK.length)];
        return "<|im_start|>user\nCustomer " + r.nextInt(10000) + ": " + q + "<|im_end|>\n<|im_start|>assistant\n" + FACT + "<|im_end|>\n";
    }

    /** n sequences of nCtx+1 tokens: system prompt prefix (truncated) is not included, only Q/A pairs packed */
    static int[][] batch(Llama tok, Random r, int n, int nCtx) {
        int[][] out = new int[n][];
        for (int s = 0; s < n; s++) {
            int[] seq = new int[nCtx + 1]; int k = 0;
            while (k < seq.length) {
                int[] t = tok.tokenize(sample(r));
                int c = Math.min(t.length, seq.length - k);
                System.arraycopy(t, 0, seq, k, c); k += c;
            }
            out[s] = seq;
        }
        return out;
    }

    /** the probe question (not one of the training questions); it follows the shared system prompt */
    static final String PROBE_USER = "<|im_start|>user\nCustomer 4242: What number should I call for support?<|im_end|>\n<|im_start|>assistant\n";

    static int[] probePrompt(Llama tok) { return tok.tokenize(Workload.systemPrompt() + PROBE_USER); }

    static boolean knows(String answer) { return answer.contains("0120-555-777"); }
}
