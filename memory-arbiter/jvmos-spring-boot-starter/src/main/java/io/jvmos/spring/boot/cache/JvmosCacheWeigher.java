package io.jvmos.spring.boot.cache;

/** Size in bytes of a cached value, for the elastic caches' byte bounds (a bean of this type replaces the default). */
@FunctionalInterface
public interface JvmosCacheWeigher {
    int weigh(Object value);
}
