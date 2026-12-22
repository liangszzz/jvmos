package jvmos.kernel;

import java.io.IOException;
import java.util.*;

/** Host-side test of LogStore on an in-memory disk with fault injection:
 *  after flush() data is durable; unflushed sector writes may or may not survive a crash, in any subset. */
public class StoreTest {
    static int fails;
    static void check(boolean c, String what) { System.out.println((c ? "  ok   " : "  FAIL ") + what); if (!c) fails++; }

    static final class Crash extends IOException { Crash() { super("simulated crash"); } }

    static final class FaultDev implements BlockDev {
        final byte[] durable; final Map<Long, byte[]> pending = new LinkedHashMap<>(); // sector -> data written since the last flush
        long crashAtWrite = -1; long writes; final Random rnd;
        FaultDev(int size, long seed) { durable = new byte[size]; rnd = new Random(seed); }
        public long size() { return durable.length; }
        public void read(long off, byte[] b, int bo, int len) {
            System.arraycopy(durable, (int) off, b, bo, len);
            for (int s = 0; s < len; s += 512) { byte[] p = pending.get((off + s) / 512); if (p != null) System.arraycopy(p, 0, b, bo + s, 512); }
        }
        public void write(long off, byte[] b, int bo, int len) throws IOException {
            writes++;
            boolean crash = crashAtWrite >= 0 && writes >= crashAtWrite;
            for (int s = 0; s < len; s += 512) {
                if (crash && rnd.nextInt(3) == 0) continue; // this sector never made it (the write was torn)
                pending.put((off + s) / 512, Arrays.copyOfRange(b, bo + s, bo + s + 512));
            }
            if (crash) { crashNow(); throw new Crash(); }
        }
        public void flush() throws IOException {
            for (var e : pending.entrySet()) System.arraycopy(e.getValue(), 0, durable, (int) (e.getKey() * 512), 512);
            pending.clear();
        }
        /** power loss: an arbitrary subset of the unflushed sectors lands */
        void crashNow() {
            for (var e : pending.entrySet()) if (rnd.nextBoolean()) System.arraycopy(e.getValue(), 0, durable, (int) (e.getKey() * 512), 512);
            pending.clear();
        }
    }

    static byte[] val(Random r, int max) { byte[] v = new byte[r.nextInt(max + 1)]; r.nextBytes(v); return v; }
    static Map<String, byte[]> snapshot(LogStore s) throws IOException {
        Map<String, byte[]> m = new TreeMap<>();
        for (String k : s.keys("")) m.put(k, s.get(k));
        return m;
    }
    static boolean same(Map<String, byte[]> a, Map<String, byte[]> b) {
        if (!a.keySet().equals(b.keySet())) return false;
        for (var e : a.entrySet()) if (!Arrays.equals(e.getValue(), b.get(e.getKey()))) return false;
        return true;
    }

    public static void main(String[] args) throws Exception {
        // ---- basics and persistence
        FaultDev d = new FaultDev(16 << 20, 1);
        LogStore s = new LogStore(d);
        s.put("a", "hello".getBytes()); s.put("b", new byte[0]); s.put("ünï/cödé", new byte[] { 1, 2, 3 });
        byte[] big = new byte[3 << 20]; new Random(5).nextBytes(big); s.put("big", big);
        check(Arrays.equals(s.get("a"), "hello".getBytes()) && s.get("b").length == 0 && s.get("zz") == null, "put and get, empty value, missing key");
        s.put("a", "world".getBytes()); check(new String(s.get("a")).equals("world"), "overwrite");
        check(s.delete("b") && !s.delete("b") && s.get("b") == null, "delete");
        check(s.keys("").equals(List.of("a", "big", "ünï/cödé")) && s.keys("ü").size() == 1, "keys and prefix");
        LogStore s2 = new LogStore(d);
        check(Arrays.equals(s2.get("big"), big) && new String(s2.get("a")).equals("world") && s2.get("b") == null && s2.count() == 3, "everything survives a remount");
        try { s2.put("x".repeat(256), new byte[1]); check(false, "key too long"); } catch (IllegalArgumentException e) { check(true, "key too long is refused"); }
        s2.setQuota(1000); try { s2.put("q", new byte[2000]); check(false, "quota"); } catch (IOException e) { check(true, "quota is enforced: " + e.getMessage()); }

        // ---- full disk and compaction
        FaultDev small = new FaultDev(1 << 20, 2);
        LogStore c = new LogStore(small);
        Random r = new Random(3); Map<String, byte[]> model = new TreeMap<>();
        for (int i = 0; i < 4000; i++) {
            String k = "k" + r.nextInt(60); byte[] v = val(r, 3000);
            c.put(k, v); model.put(k, v);
        }
        check(c.compactions >= 5 && same(snapshot(c), model), "compaction under overwrites: " + c.compactions + " compactions, content intact");
        LogStore c2 = new LogStore(small);
        check(same(snapshot(c2), model) && c2.generation() == c.generation(), "remount after compaction: generation " + c2.generation());
        try { for (int i = 0; ; i++) c2.put("fill" + i, new byte[100_000]); } catch (IOException e) { check(e.getMessage().equals("store full"), "a full store says so: " + e.getMessage()); }
        LogStore c3 = new LogStore(small);
        check(c3.count() == c2.count(), "the full store still mounts and keeps its keys");

        // ---- corruption of the last record
        FaultDev cd = new FaultDev(1 << 20, 4);
        LogStore k = new LogStore(cd);
        k.put("one", new byte[] { 1 }); k.put("two", new byte[2000]); k.put("three", new byte[] { 3 });
        long used = k.used();
        cd.durable[(int) (used - 512 + 34)] ^= 0x55; // inside the last record's covered bytes (header 32 + key 5 + value 1)
        LogStore k2 = new LogStore(cd);
        check(k2.get("one") != null && k2.get("two") != null && k2.get("three") == null, "a damaged record ends the log; earlier records survive");

        // ---- crash consistency: random workloads, power loss at a random write
        int trials = 3000, inflightApplied = 0, compactCrashes = 0;
        for (int t = 0; t < trials; t++) {
            long seed = 1000 + t;
            Random w = new Random(seed);
            FaultDev dev = new FaultDev(w.nextBoolean() ? 512 * 1024 : 1 << 20, seed);
            LogStore st = new LogStore(dev);
            Map<String, byte[]> acked = new TreeMap<>(); // everything that returned
            String inKey = null; byte[] inVal = null; boolean inDel = false;
            dev.crashAtWrite = dev.writes + 1 + w.nextInt(120);
            try {
                for (int i = 0; i < 400; i++) {
                    String key = "k" + w.nextInt(25);
                    if (w.nextInt(5) == 0) { inKey = key; inVal = null; inDel = true; st.delete(key); acked.remove(key); }
                    else { inKey = key; inVal = val(w, w.nextInt(4) == 0 ? 20000 : 600); inDel = false; st.put(key, inVal); acked.put(key, inVal); }
                    inKey = null;
                }
            } catch (Crash e) { /* power loss */ }
            boolean crashed = dev.crashAtWrite >= 0 && dev.writes >= dev.crashAtWrite; dev.crashAtWrite = -1;
            if (!crashed) continue; // the workload ended before the crash point
            boolean midCompaction = st.compactions > 0;
            LogStore after = new LogStore(dev);
            Map<String, byte[]> got = snapshot(after);
            Map<String, byte[]> alt = new TreeMap<>(acked);
            if (inKey != null) { if (inDel) alt.remove(inKey); else alt.put(inKey, inVal); }
            boolean ok = same(got, acked) || same(got, alt);
            if (same(got, alt) && !same(got, acked)) inflightApplied++;
            if (!ok) { check(false, "crash trial " + t + " (seed " + seed + "): store is neither the acknowledged state nor that plus the in-flight operation"); break; }
            if (midCompaction) compactCrashes++;
            // the recovered store must keep working
            after.put("after", new byte[] { 9 });
            if (!Arrays.equals(new LogStore(dev).get("after"), new byte[] { 9 })) { check(false, "trial " + t + ": write after recovery lost"); break; }
        }
        check(fails == 0, trials + " crash trials: every acknowledged write present, nothing invented (in-flight op applied in " + inflightApplied + ", crashes after a compaction: " + compactCrashes + ")");
        System.out.println("FAILURES: " + fails);
        if (fails > 0) System.exit(1);
    }
}
