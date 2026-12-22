package io.arbiter.arbiter.spring.boot.cache;

import org.springframework.cache.support.AbstractValueAdaptingCache;

import java.util.concurrent.Callable;

/**
 * A Spring {@link org.springframework.cache.Cache} backed by a {@link ArbiterCache}: a Caffeine cache bounded by bytes,
 * registered as arbiter elastic memory. The node agent can move its bound at run time (MEMBUDGET), and it reports the
 * cheap part (cold tail of its miss curve) and its price (ms of extra load per second per MiB given back).
 * <p>
 * {@code @Cacheable(sync = true)} loads through {@link #get(Object, Callable)}. Without sync, Spring looks up, calls the
 * method on a miss and puts the result on the same thread: the cache measures the load time between the two.
 */
public class ArbiterSpringCache extends AbstractValueAdaptingCache {
    private final String name;
    private final ArbiterCache<Object, Object> cache;

    public ArbiterSpringCache(String name, ArbiterCache<Object, Object> cache, boolean allowNullValues) {
        super(allowNullValues);
        this.name = name;
        this.cache = cache;
    }

    public ArbiterCache<Object, Object> arbiterCache() { return cache; }

    @Override public String getName() { return name; }
    @Override public Object getNativeCache() { return cache.nativeCache(); }
    @Override protected Object lookup(Object key) { return cache.getIfPresent(key); }

    @SuppressWarnings("unchecked")
    @Override public <T> T get(Object key, Callable<T> valueLoader) {
        return (T) fromStoreValue(cache.get(key, k -> {
            try {
                return toStoreValue(valueLoader.call());
            } catch (Exception e) {
                throw new ValueRetrievalException(key, valueLoader, e);
            }
        }));
    }

    @Override public void put(Object key, Object value) { cache.put(key, toStoreValue(value)); }
    @Override public void evict(Object key) { cache.invalidate(key); }
    @Override public void clear() { cache.invalidateAll(); }
}
