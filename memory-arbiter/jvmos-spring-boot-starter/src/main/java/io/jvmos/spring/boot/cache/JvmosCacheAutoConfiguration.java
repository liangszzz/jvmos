package io.jvmos.spring.boot.cache;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Bean;

/**
 * jvmos 0.2: with {@code jvmos.cache.enabled=true}, Spring Cache ({@code @Cacheable}) is backed by elastic Caffeine
 * caches the node can shrink and regrow by price (V13-V17). Runs before Spring Boot's own cache configuration, which
 * then backs off (it only defines a CacheManager when there is none). An application {@link JvmosCacheWeigher} bean
 * sizes the values.
 */
@AutoConfiguration(beforeName = {"org.springframework.boot.cache.autoconfigure.CacheAutoConfiguration",
        "org.springframework.boot.autoconfigure.cache.CacheAutoConfiguration"})
@ConditionalOnClass(name = {"com.github.benmanes.caffeine.cache.Caffeine", "org.springframework.cache.CacheManager"})
@ConditionalOnProperty(prefix = "jvmos.cache", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(JvmosCacheProperties.class)
public class JvmosCacheAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(CacheManager.class)
    public JvmosCacheManager cacheManager(JvmosCacheProperties props, ObjectProvider<JvmosCacheWeigher> weigher) {
        JvmosCacheWeigher w = weigher.getIfAvailable();
        return new JvmosCacheManager(props, w != null ? w::weigh : JvmosCacheManager.defaultWeigher(props.getEntryBytes()));
    }
}
