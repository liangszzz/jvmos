package io.arbiter.arbiter.spring.boot.cache;

import io.arbiter.arbiter.agent.ArbiterHints;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import java.util.LinkedHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import java.util.function.ToIntFunction;

/**
 * V13: a Caffeine cache as elastic memory (ArbiterHints.Elastic). The cache is bounded by weight (bytes); the agent
 * can move the bound at run time (MEMBUDGET), and the cache reports what part of it is cheap to give back and what
 * the rest costs.
 *
 * Price: the cache's miss-ratio curve, estimated from reuse distances of a sample of the keys (SHARDS-style, 1/16):
 * for a sampled key, the reuse distance is the bytes of distinct sampled keys touched since its last access, scaled
 * by 16. HR(c) = share of accesses with distance < c (an LRU curve: Caffeine's W-TinyLFU does at least as well, so
 * the estimate errs on the side of keeping memory). The histogram halves every 60 s to follow the workload.
 *  - cheapBytes   = S - c*, c* the smallest size with HR(S) - HR(c*) <= cheapMissDelta (default 0.05): the cold tail
 *  - costMsPerMib = at c*, extra load time per second per MiB given back: dHR/dMiB x requests/s x load ms
 */
public final class ArbiterCache<K, V> implements ArbiterHints.Elastic {
    private static final int SHIFT = 4;                 // sample 1 in 16 keys
    private static final int BUCKET_SHIFT = 20;         // histogram buckets of 1 MiB
    private static final int BUCKETS = 4096;            // up to 4 GiB
    private static final int MIN_SAMPLES = 300;         // V13: before this, nothing counts as cheap (first run: 383 of 400 MiB at t=2 s)

    private final String name;
    private final Cache<K, V> cache;
    private final ToIntFunction<V> weigher;
    private final long minBytes;
    private final double cheapMissDelta;
    private final long maxBytes;
    private volatile long limitBytes;

    private final LongAdder requests = new LongAdder(), misses = new LongAdder(), loadNanos = new LongAdder();
    private final LinkedHashMap<K, Integer> stack = new LinkedHashMap<>();
    private long stackBytes;
    private final double[] hist = new double[BUCKETS];
    private double sampled, coldSampled;
    private long lastDecay = System.nanoTime();
    // rates over the last few seconds (EWMA), refreshed by stat calls
    private long rateAt = System.nanoTime(), req0, miss0, load0;
    private volatile double reqPerS, missPerS, loadMs = 1;

    public ArbiterCache(String name, long maxBytes, long minBytes, double cheapMissDelta, ToIntFunction<V> weigher) {
        this.name = name; this.minBytes = minBytes; this.cheapMissDelta = cheapMissDelta; this.weigher = weigher;
        this.limitBytes = maxBytes; this.maxBytes = maxBytes;
        this.cache = Caffeine.newBuilder().maximumWeight(maxBytes)
                .weigher((K k, V v) -> weigher.applyAsInt(v)).build();
    }

    public V get(K key, Function<K, V> loader) {
        requests.increment();
        V v = cache.get(key, k -> {
            misses.increment();
            long t0 = System.nanoTime();
            V x = loader.apply(k);
            loadNanos.add(System.nanoTime() - t0);
            return x;
        });
        if (v != null && (mix(key.hashCode()) >>> (32 - SHIFT)) == 0) sample(key, weigher.applyAsInt(v));
        return v;
    }

    /**
     * warm-up: put without counting as a request. Sampled keys also enter the reuse-distance stack, as if they had
     * been accessed in warm-up order (put the coldest first): without that history, a key reused once in 20 minutes
     * would look like a compulsory miss for the whole run, and the estimated curve would be flat.
     */
    public void put(K key, V value) {
        Object[] p = pending.get();
        if (p != null) pending.remove();                    // V18: a stale miss (no put, other key) never lingers
        if (p != null && p[0].equals(key) && System.nanoTime() - (long) p[1] < MAX_LOAD_NANOS) {   // V17: completes a miss of getIfPresent on this thread
            loadNanos.add(System.nanoTime() - (long) p[1]);
            cache.put(key, value);
            if ((mix(key.hashCode()) >>> (32 - SHIFT)) == 0) sample(key, weigher.applyAsInt(value));
            return;
        }
        cache.put(key, value);
        if ((mix(key.hashCode()) >>> (32 - SHIFT)) == 0) seed(key, weigher.applyAsInt(value));
    }

    /** V17 (Spring Cache, arbiter 0.2): the miss of a lookup on this thread, until put() completes it (load time) */
    private final ThreadLocal<Object[]> pending = new ThreadLocal<>();
    private static final long MAX_LOAD_NANOS = 60_000_000_000L;   // V18: a put later than this is not that miss's load

    /**
     * V17: lookup without a loader (Spring's {@code @Cacheable} without sync): counts as a request; a miss is
     * completed by {@link #put} of the same key on the same thread, which measures the load time and counts the access.
     */
    public V getIfPresent(K key) {
        requests.increment();
        V v = cache.getIfPresent(key);
        if (v == null) {
            misses.increment();
            pending.set(new Object[]{key, System.nanoTime()});
            return null;
        }
        pending.remove();                                   // V18: a hit drops any earlier unfinished miss
        if ((mix(key.hashCode()) >>> (32 - SHIFT)) == 0) sample(key, weigher.applyAsInt(v));
        return v;
    }

    public void invalidate(K key) { cache.invalidate(key); }
    public void invalidateAll() { cache.invalidateAll(); }
    public Cache<K, V> nativeCache() { return cache; }

    private synchronized void seed(K key, int size) {
        Integer prev = stack.remove(key);
        if (prev != null) stackBytes -= prev;
        stack.put(key, size);
        stackBytes += size;
    }

    private static int mix(int h) { h *= 0x9E3779B9; return h ^ (h >>> 16); }

    private synchronized void sample(K key, int size) {
        long now = System.nanoTime();
        if (now - lastDecay > 60_000_000_000L) {
            for (int i = 0; i < BUCKETS; i++) hist[i] *= 0.5;
            sampled *= 0.5; coldSampled *= 0.5; lastDecay = now;
        }
        sampled++;
        Integer prev = stack.get(key);
        if (prev == null) {
            coldSampled++;
        } else {
            long d = 0;                                   // bytes of sampled keys touched after this one
            for (var e : stack.sequencedEntrySet().reversed()) {
                if (e.getKey().equals(key)) break;
                d += e.getValue();
            }
            int b = (int) Math.min(BUCKETS - 1, (d << SHIFT) >> BUCKET_SHIFT);
            hist[b]++;
            stack.remove(key);
            stackBytes -= prev;
        }
        stack.put(key, size);
        stackBytes += size;
        while ((stackBytes << SHIFT) > ((long) BUCKETS << BUCKET_SHIFT) && !stack.isEmpty()) {
            var eldest = stack.pollFirstEntry();
            stackBytes -= eldest.getValue();
        }
    }

    /** estimated hit ratio at a cache size of c bytes */
    private synchronized double hr(long c) {
        if (sampled < 1) return 0;
        int n = (int) Math.min(BUCKETS, Math.max(0, c >> BUCKET_SHIFT));
        double h = 0;
        for (int i = 0; i < n; i++) h += hist[i];
        return h / sampled;
    }

    private synchronized void refreshRates() {
        long now = System.nanoTime();
        double dt = (now - rateAt) / 1e9;
        if (dt < 1) return;
        long r = requests.sum(), m = misses.sum(), l = loadNanos.sum();
        double a = Math.min(1, dt / 10);                  // ~10 s EWMA
        reqPerS += a * ((r - req0) / dt - reqPerS);
        missPerS += a * ((m - miss0) / dt - missPerS);
        if (m > miss0) loadMs += a * ((l - load0) / 1e6 / (m - miss0) - loadMs);
        rateAt = now; req0 = r; miss0 = m; load0 = l;
    }

    /**
     * c*: the smallest size whose hit ratio is within cheapMissDelta of the hit ratio at the configured maximum.
     * Relative to the maximum, not to the current size: otherwise each give-back would expose a new "cold tail" and
     * repeated small takes would ratchet the cache down to nothing (V13, first run).
     */
    private long cheapPoint() {
        long s = bytes();
        double h = hr(maxBytes);
        long c = s;
        while (c - (1L << BUCKET_SHIFT) >= minBytes && h - hr(c - (1L << BUCKET_SHIFT)) <= cheapMissDelta)
            c -= 1L << BUCKET_SHIFT;
        return c;                                          // cheapBytes = max(0, size - c*)
    }

    // ---- ArbiterHints.Elastic ----
    @Override public String name() { return name; }
    @Override public long bytes() { return cache.policy().eviction().orElseThrow().weightedSize().orElse(0); }
    @Override public boolean onHeap() { return true; }
    @Override public long cheapBytes() {                  // 0 once at c*; 0 while the curve is unknown (too few samples)
        refreshRates();
        synchronized (this) { if (sampled < MIN_SAMPLES) return 0; }
        return Math.max(0, bytes() - cheapPoint());
    }
    /** V17: -1 (unknown) until the curve has MIN_SAMPLES: an unknown price must not read as free */
    @Override public double costMsPerMib() {
        refreshRates();
        synchronized (this) { if (sampled < MIN_SAMPLES) return -1; }
        long c = cheapPoint(), d = 16L << BUCKET_SHIFT;
        double dhr = (hr(c) - hr(Math.max(0, c - d))) / 16;   // hit ratio lost per MiB below c*
        return dhr * reqPerS * loadMs;
    }
    @Override public void limit(long bytes) {
        long l = Math.min(maxBytes, Math.max(minBytes, bytes));   // never above what the application configured
        limitBytes = l;
        cache.policy().eviction().orElseThrow().setMaximum(l);
        cache.cleanUp();
    }

    public long limitBytes() { return limitBytes; }
    public double hitRatioNow() { refreshRates(); return reqPerS <= 0 ? 0 : 1 - missPerS / reqPerS; }
    public double missPerS() { return missPerS; }
    public double loadMs() { return loadMs; }
    public double hrAt(long c) { return hr(c); }
}
