package io.jvmos.spring.boot.cache;

import io.jvmos.agent.JvmosHints;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class JvmosCacheTest {

    public static class Books {
        final AtomicInteger loads = new AtomicInteger();
        public int loads() { return loads.get(); }
        @Cacheable("books") public String title(int id) { loads.incrementAndGet(); return "title-" + id; }
        @Cacheable(cacheNames = "covers", sync = true) public byte[] cover(int id) { loads.incrementAndGet(); return new byte[64 << 10]; }
    }

    @Configuration
    @EnableCaching
    static class App {
        @Bean Books books() { return new Books(); }
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JvmosCacheAutoConfiguration.class))
            .withUserConfiguration(App.class);

    @Test
    void cacheableIsBackedByElasticCachesReportedToTheAgent() {
        runner.withPropertyValues("jvmos.cache.enabled=true", "jvmos.cache.max-mib=4", "jvmos.cache.sizes.covers=1",
                        "jvmos.cache.min-mib=1")
                .run(ctx -> {
                    assertInstanceOf(JvmosCacheManager.class, ctx.getBean(CacheManager.class));
                    Books b = ctx.getBean(Books.class);
                    assertEquals("title-1", b.title(1));
                    assertEquals("title-1", b.title(1));             // lookup hit
                    assertEquals(1, b.loads());
                    for (int i = 0; i < 40; i++) b.cover(i);           // 40 x 64 KiB into a 1 MiB cache (sync path)
                    var covers = ((JvmosSpringCache) ctx.getBean(CacheManager.class).getCache("covers")).jvmosCache();
                    covers.nativeCache().cleanUp();
                    assertTrue(covers.bytes() <= 1 << 20, "bounded by bytes: " + covers.bytes());
                    String stat = JvmosHints.budgetStat();
                    assertTrue(stat.contains("elastic_mib=") && stat.contains("books_mib=") && stat.contains("covers_mib="), stat);
                    // the node takes it back (MEMBUDGET -> limit), never below min-mib
                    covers.limit(0);
                    covers.nativeCache().cleanUp();
                    assertEquals(1 << 20, covers.limitBytes());
                    // an unknown price (too few samples for the miss curve) is reported as -1, not as free
                    assertEquals(-1, covers.costMsPerMib());
                });
    }

    @Test
    void offByDefault() {
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(JvmosCacheAutoConfiguration.class))
                .run(ctx -> assertTrue(ctx.getBeansOfType(JvmosCacheManager.class).isEmpty()));
    }

    @Test
    void anApplicationWeigherSizesTheValues() {
        runner.withPropertyValues("jvmos.cache.enabled=true", "jvmos.cache.max-mib=1", "jvmos.cache.min-mib=1")
                .withBean(JvmosCacheWeigher.class, () -> v -> 300 << 10)
                .run(ctx -> {
                    Books b = ctx.getBean(Books.class);
                    for (int i = 0; i < 10; i++) b.title(i);           // 10 x "300 KiB" into 1 MiB
                    var books = ((JvmosSpringCache) ctx.getBean(CacheManager.class).getCache("books")).jvmosCache();
                    books.nativeCache().cleanUp();
                    assertTrue(books.bytes() <= 1 << 20, "weighed by the application: " + books.bytes());
                });
    }
}
