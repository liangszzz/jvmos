package io.arbiter.arbiter.spring.boot;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a Spring MVC endpoint as heavy work: a unit that holds a lot of memory live while it runs (an import, an
 * export, a recompute). Before the handler runs, the request asks the node for admission with {@link #needMib()};
 * the node agent admits it when there is room (node budget and this JVM's heap), otherwise it queues (or is refused
 * with 503 when the node chose reject mode). Without a node agent the gate is open.
 * <p>When the need depends on the request, use {@link ArbiterGate} in the handler instead.
 */
@Target({ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface HeavyWork {
    /** MiB this unit expects to hold live (0 = unknown; the node then admits it by count only) */
    long needMib() default 0;
}
