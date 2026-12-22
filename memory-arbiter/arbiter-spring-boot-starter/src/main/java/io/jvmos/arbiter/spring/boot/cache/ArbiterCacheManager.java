package io.arbiter.arbiter.spring.boot.cache;

import io.arbiter.arbiter.agent.ArbiterHints;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToIntFunction;

/**
 * A {@link CacheManager} whose caches are arbiter elastic memory: one {@link ArbiterCache} per cache name, bounded by
 * bytes, each registered with the agent ({@link ArbiterHints#registerElastic}). Caches are created on first use; the
 * bound of each is {@code arbiter.cache.sizes.<name>} MiB or {@code arbiter.cache.max-mib}.
 */
public class ArbiterCacheManager implements CacheManager {
    private final ArbiterCacheProperties props;
    private final ToIntFunction<Object> weigher;
    private final Map<String, ArbiterSpringCache> caches = new ConcurrentHashMap<>();

    public ArbiterCacheManager(ArbiterCacheProperties props, ToIntFunction<Object> weigher) {
        this.props = props;
        this.weigher = weigher;
        for (String n : props.getNames()) getCache(n);
    }

    @Override
    public Cache getCache(String name) {
        return caches.computeIfAbsent(name, n -> {
            long max = (long) props.getSizes().getOrDefault(n, props.getMaxMib()) << 20;
            long min = Math.min(max, (long) props.getMinMib() << 20);
            var c = new ArbiterCache<Object, Object>(n, max, min, props.getCheapMissDelta(), weigher);
            ArbiterHints.registerElastic(c);
            return new ArbiterSpringCache(n, c, props.isAllowNullValues());
        });
    }

    @Override
    public Collection<String> getCacheNames() { return List.copyOf(caches.keySet()); }

    /**
     * The default weigher when the application defines no {@code ArbiterCacheWeigher} bean: byte[] and String by their
     * size, anything else as {@code arbiter.cache.entry-bytes}. Measure your values and set it (or provide a weigher):
     * the cache's bound, and so the node's budget, is only as right as the weights.
     */
    public static ToIntFunction<Object> defaultWeigher(int entryBytes) {
        return v -> {
            if (v instanceof byte[] b) return 16 + b.length;
            if (v instanceof CharSequence s) return 40 + 2 * s.length();
            return entryBytes;
        };
    }
}
