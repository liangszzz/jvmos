package io.jvmos.examples.sbapp;

import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Component;

/**
 * Product reads behind a cache (V13's service, jvmos 0.2): a "database" read of DB_MS ms per miss, a value of jvmos.example.value-chars characters (512: ~1 KiB).
 * With jvmos.cache.enabled=true the cache is a jvmos elastic cache: the node agent can shrink and regrow it by price.
 */
@Component
public class ProductStore {
    private final long dbMs = Long.getLong("jvmos.example.db-ms", 5);
    private final int chars = Integer.getInteger("jvmos.example.value-chars", 512);

    @Cacheable("products")
    public String product(long id) throws InterruptedException {
        Thread.sleep(dbMs);
        var sb = new StringBuilder(chars + 24).append("product-").append(id).append(';');
        while (sb.length() < chars) sb.append(Long.toHexString(id * 0x9E3779B97F4A7C15L));
        return sb.toString();
    }
}
