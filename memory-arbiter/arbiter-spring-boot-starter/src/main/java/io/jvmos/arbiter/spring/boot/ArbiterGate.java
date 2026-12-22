package io.arbiter.arbiter.spring.boot;

import io.arbiter.arbiter.agent.ArbiterHints;

import java.util.concurrent.Callable;

/**
 * Programmatic admission for heavy work whose memory need is known only at run time:
 * <pre>
 *   return gate.call(mb, () -&gt; runBatch(mb));      // waits for the node's admission, then runs
 * </pre>
 * Throws {@link Rejected} when the node does not admit the unit (reject mode, or queued longer than the queue
 * timeout); a web endpoint should answer 503 with Retry-After.
 */
public class ArbiterGate {

    /** the node did not admit the unit */
    public static class Rejected extends RuntimeException {
        public Rejected(String msg) { super(msg); }
    }

    public <T> T call(long needMib, Callable<T> work) throws Exception {
        if (!ArbiterHints.admitHeavy(needMib << 20)) throw new Rejected("heavy work not admitted (need " + needMib + " MiB)");
        try {
            return work.call();
        } finally {
            ArbiterHints.exitHeavy();
        }
    }

    public void run(long needMib, Runnable work) throws InterruptedException {
        if (!ArbiterHints.admitHeavy(needMib << 20)) throw new Rejected("heavy work not admitted (need " + needMib + " MiB)");
        try {
            work.run();
        } finally {
            ArbiterHints.exitHeavy();
        }
    }

    /** heavy units running / queued in this JVM and the node's current limit, as the agent reports them */
    public String stat() { return ArbiterHints.admitStat(); }
}
