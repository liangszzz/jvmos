package jvmos.kernel;

import jvmos.api.Caps;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.locks.LockSupport;

/**
 * Per-application resource quotas. Configured with {@code -Djvmos.quota="app=key:value,...;app2=..."}:
 * <pre>
 *   conns:N        concurrent TCP connections (extra SYNs are refused with RST)
 *   rate:N         requests per second (token bucket, burst = 1 s); over the limit: 503
 *   cpu:N          percent of one CPU: enforced by the platform scheduler on the app's worker thread
 *                  (isolated apps) and charged per request (all apps)
 *   alloc:N[k|m|g] bytes allocated per second (token bucket)
 *   req_ms:N       wall-clock limit of one request (isolated apps); exceeded: the app is quarantined
 *   req_alloc:N    bytes one request may allocate (isolated apps); exceeded: quarantined
 *   isolate:0|1    run handlers on a dedicated worker thread (default: on when cpu, req_ms or req_alloc is set)
 *   restarts:N     how often a quarantined app gets a fresh worker (default 3), restart_ms:N delay (default 1000)
 * </pre>
 * Quarantine: Java cannot stop a thread, so a runaway worker is frozen by the scheduler (a CPU cap
 * of 1 us per 10 ms) and abandoned; its memory stays allocated. The app serves 503 until it gets a
 * new worker; after {@code restarts} quarantines it stays down. Applications without isolation run
 * on the kernel's packet loop (trusted code): they are charged and rate limited but cannot be stopped.
 */
final class Quotas {
    static final byte[] BUSY = new byte[0]; // marker body: answered with 503

    static final class Spec {
        int conns, rate, restarts = 3; long cpu, alloc, reqMs, reqAlloc, restartMs = 1000; int isolate = -1;
        boolean isolated() { return isolate >= 0 ? isolate == 1 : (cpu > 0 || reqMs > 0 || reqAlloc > 0); }

        static Spec parse(String s) {
            Spec q = new Spec();
            for (String kv : s.split(",")) {
                int c = kv.indexOf(':');
                if (c <= 0) continue;
                String k = kv.substring(0, c).trim(); long v = size(kv.substring(c + 1).trim());
                switch (k) {
                    case "conns" -> q.conns = (int) v;
                    case "rate" -> q.rate = (int) v;
                    case "cpu" -> q.cpu = v;
                    case "alloc" -> q.alloc = v;
                    case "req_ms" -> q.reqMs = v;
                    case "req_alloc" -> q.reqAlloc = v;
                    case "isolate" -> q.isolate = (int) v;
                    case "restarts" -> q.restarts = (int) v;
                    case "restart_ms" -> q.restartMs = v;
                    default -> throw new IllegalArgumentException("unknown quota key " + k);
                }
            }
            return q;
        }
        static long size(String v) {
            long m = 1;
            char l = Character.toLowerCase(v.charAt(v.length() - 1));
            if (l == 'k') m = 1L << 10; else if (l == 'm') m = 1L << 20; else if (l == 'g') m = 1L << 30;
            return Long.parseLong(m > 1 ? v.substring(0, v.length() - 1) : v) * m;
        }
    }

    private static final com.sun.management.ThreadMXBean MX = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

    /** A request handed to a worker thread. */
    static final class Req {
        final Caps.HttpHandler h; final String path;
        volatile boolean done; byte[] result; Throwable error;
        Req(Caps.HttpHandler h, String path) { this.h = h; this.path = path; }
    }

    /** The dedicated thread that runs an isolated app's handlers. */
    static final class Worker implements Runnable {
        final Thread thread; volatile int tid; volatile Req req; volatile boolean stop;
        Worker(String name) { thread = new Thread(this, "app-" + name); thread.setDaemon(true); thread.start(); }
        public void run() {
            tid = Sys.gettid();
            while (!stop) {
                Req r = req;
                if (r == null) { LockSupport.park(); continue; }
                try { r.result = r.h.get(r.path); } catch (Throwable t) { r.error = t; }
                req = null;
                r.done = true;
            }
        }
        boolean ready() { return tid != 0; }
    }

    /** Accounting and enforcement state of one application. */
    static final class App {
        final String name; final Spec q;
        int conns; Worker worker; boolean down; long restartAt; int restartsUsed;
        double cpuTokens, allocTokens, rateTokens; long lastRefill;
        long served, failures, throttled, refusedConns, quarantines, cpuNs, allocBytes;

        App(String name, Spec q) {
            this.name = name; this.q = q;
            cpuTokens = cpuCap(); allocTokens = allocCap(); rateTokens = q.rate; lastRefill = System.nanoTime();
            if (q.isolated()) startWorker();
        }
        double cpuCap() { return q.cpu * 1e7; }             // 100 ms of the permitted share
        double allocCap() { return q.alloc; }                // one second of allocation

        private void startWorker() {
            worker = new Worker(name);
            while (!worker.ready()) Thread.yield();
            if (q.cpu > 0) Sys.cpuCap(worker.tid, q.cpu * 100, 10_000); // cpu% of a 10 ms period
        }

        boolean admit() {
            if (q.conns > 0 && conns >= q.conns) { refusedConns++; return false; }
            conns++;
            return true;
        }
        void release() { if (conns > 0) conns--; }

        private void refill(long now) {
            double dt = (now - lastRefill) / 1e9; lastRefill = now;
            if (q.cpu > 0) cpuTokens = Math.min(cpuCap(), cpuTokens + dt * q.cpu * 1e7);
            if (q.alloc > 0) allocTokens = Math.min(allocCap(), allocTokens + dt * q.alloc);
            if (q.rate > 0) rateTokens = Math.min(q.rate, rateTokens + dt * q.rate);
        }

        byte[] handle(Caps.HttpHandler h, String path) {
            long now = System.nanoTime();
            if (down) {
                if (restartsUsed < q.restarts && now >= restartAt) { restartsUsed++; down = false; startWorker(); Kernel.log(name + ": restarted (" + restartsUsed + "/" + q.restarts + ")"); }
                else { throttled++; return BUSY; }
            }
            refill(now);
            if ((q.rate > 0 && rateTokens < 1) || (q.cpu > 0 && cpuTokens <= 0) || (q.alloc > 0 && allocTokens <= 0)) { throttled++; return BUSY; }
            if (q.rate > 0) rateTokens--;
            long a0 = MX.getCurrentThreadAllocatedBytes(), t0 = System.nanoTime();
            byte[] r;
            if (worker != null) { r = runIsolated(h, path); if (down) return BUSY; }
            else {
                try { r = h.get(path); }
                catch (Throwable e) { failures++; r = error(e); }
                long used = System.nanoTime() - t0;
                cpuNs += used; if (q.cpu > 0) cpuTokens -= used;
                long al = MX.getCurrentThreadAllocatedBytes() - a0;
                allocBytes += al; if (q.alloc > 0) allocTokens -= al;
            }
            served++;
            return r;
        }

        private byte[] runIsolated(Caps.HttpHandler h, String path) {
            Worker w = worker;
            Req r = new Req(h, path);
            long id = w.thread.threadId(), a0 = MX.getThreadAllocatedBytes(id), t0 = System.nanoTime();
            long deadline = q.reqMs > 0 ? t0 + q.reqMs * 1_000_000L : Long.MAX_VALUE;
            w.req = r;
            LockSupport.unpark(w.thread);
            long next = t0;
            while (!r.done) {
                Thread.yield();
                long now = System.nanoTime();
                if (now >= deadline) { quarantine(w, "request over " + q.reqMs + " ms"); return BUSY; }
                if (q.reqAlloc > 0 && now >= next) {
                    next = now + 200_000;
                    if (MX.getThreadAllocatedBytes(id) - a0 > q.reqAlloc) { quarantine(w, "request allocated over " + (q.reqAlloc >> 20) + " MiB"); return BUSY; }
                }
            }
            long used = System.nanoTime() - t0, al = MX.getThreadAllocatedBytes(id) - a0;
            cpuNs += used; allocBytes += al;
            if (q.alloc > 0) allocTokens -= al;
            if (r.error != null) { failures++; return error(r.error); }
            return r.result;
        }

        private void quarantine(Worker w, String why) {
            // 1% of a CPU, no less: the thread has to run far enough to reach a safepoint poll, or the next GC waits for it
            // for ever and the whole VM stops (measured with 1 us per 10 ms)
            Sys.cpuCap(w.tid, 100, 10_000);
            w.stop = true; worker = null; down = true; quarantines++;
            restartAt = System.nanoTime() + q.restartMs * 1_000_000L;
            Kernel.log(name + ": QUARANTINED (" + why + "); worker frozen" + (restartsUsed < q.restarts ? ", restart in " + q.restartMs + " ms" : ", no restarts left"));
        }

        static byte[] error(Throwable e) { return ("{\"error\":\"" + e.getClass().getSimpleName() + "\"}").getBytes(StandardCharsets.US_ASCII); }

        String stats() {
            return String.format("%s: served %d failed %d throttled %d refusedConns %d quarantines %d cpu %d ms alloc %d MiB conns %d%s",
                    name, served, failures, throttled, refusedConns, quarantines, cpuNs / 1_000_000, allocBytes >> 20, conns, down ? " DOWN" : "");
        }
    }
}
