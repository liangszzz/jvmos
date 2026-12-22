package io.arbiter.arbiter.spring.boot.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code arbiter.cache.*}: Spring Cache backed by elastic Caffeine caches (arbiter 0.2).
 * <pre>
 * arbiter.cache.enabled=false          provide the CacheManager (needs Caffeine on the classpath and @EnableCaching)
 * arbiter.cache.max-mib=64             bound of each cache in MiB, as configured by the application (never exceeded)
 * arbiter.cache.sizes.NAME=MiB         bound of one cache
 * arbiter.cache.min-mib=8              the node never takes a cache below this
 * arbiter.cache.cheap-miss-delta=0.05  the cold tail: what can go for at most this loss of hit ratio
 * arbiter.cache.entry-bytes=1024       weight of a value the default weigher cannot size (not byte[] / String)
 * arbiter.cache.names=                 caches to create at start (others are created on first use)
 * arbiter.cache.allow-null-values=true
 * </pre>
 */
@ConfigurationProperties("arbiter.cache")
public class ArbiterCacheProperties {
    private boolean enabled;
    private int maxMib = 64;
    private Map<String, Integer> sizes = new HashMap<>();
    private int minMib = 8;
    private double cheapMissDelta = 0.05;
    private int entryBytes = 1024;
    private List<String> names = new ArrayList<>();
    private boolean allowNullValues = true;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int getMaxMib() { return maxMib; }
    public void setMaxMib(int maxMib) { this.maxMib = maxMib; }
    public Map<String, Integer> getSizes() { return sizes; }
    public void setSizes(Map<String, Integer> sizes) { this.sizes = sizes; }
    public int getMinMib() { return minMib; }
    public void setMinMib(int minMib) { this.minMib = minMib; }
    public double getCheapMissDelta() { return cheapMissDelta; }
    public void setCheapMissDelta(double cheapMissDelta) { this.cheapMissDelta = cheapMissDelta; }
    public int getEntryBytes() { return entryBytes; }
    public void setEntryBytes(int entryBytes) { this.entryBytes = entryBytes; }
    public List<String> getNames() { return names; }
    public void setNames(List<String> names) { this.names = names; }
    public boolean isAllowNullValues() { return allowNullValues; }
    public void setAllowNullValues(boolean allowNullValues) { this.allowNullValues = allowNullValues; }
}
