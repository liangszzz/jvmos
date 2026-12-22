package io.jvmos.spring.boot;

import io.jvmos.agent.JvmosHints;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.IOException;

/**
 * Servlet web apps: every request is a unit of in-flight work (HELD: the node only asks a JVM to reclaim when little
 * is held by work in flight), and {@link HeavyWork} endpoints pass the node's admission gate.
 */
@AutoConfiguration(after = JvmosAutoConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass({OncePerRequestFilter.class, WebMvcConfigurer.class})
public class JvmosWebMvcAutoConfiguration {

    /** marks each request as in-flight work: JvmosHints.enter / exit around the whole chain */
    public static class HeldFilter extends OncePerRequestFilter implements Ordered {
        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                throws ServletException, IOException {
            JvmosHints.enter();
            try {
                chain.doFilter(req, res);
            } finally {
                JvmosHints.exit();
            }
        }
        @Override public int getOrder() { return Ordered.HIGHEST_PRECEDENCE + 10; }
    }

    /** admission for @HeavyWork handlers; 503 + Retry-After when the node does not admit the unit */
    public static class HeavyWorkInterceptor implements HandlerInterceptor {
        static final String ADMITTED = HeavyWorkInterceptor.class.getName() + ".admitted";

        @Override
        public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) throws Exception {
            if (!(handler instanceof HandlerMethod hm)) return true;
            HeavyWork hw = AnnotatedElementUtils.findMergedAnnotation(hm.getMethod(), HeavyWork.class);
            if (hw == null) hw = AnnotatedElementUtils.findMergedAnnotation(hm.getBeanType(), HeavyWork.class);
            if (hw == null) return true;
            if (!JvmosHints.admitHeavy(hw.needMib() << 20)) {
                res.setHeader("Retry-After", "10");
                res.sendError(503, "heavy work not admitted");
                return false;
            }
            req.setAttribute(ADMITTED, Boolean.TRUE);
            return true;
        }

        @Override
        public void afterCompletion(HttpServletRequest req, HttpServletResponse res, Object handler, Exception ex) {
            if (req.getAttribute(ADMITTED) != null) {
                req.removeAttribute(ADMITTED);
                JvmosHints.exitHeavy();
            }
        }
    }

    @Bean
    @ConditionalOnProperty(prefix = "jvmos.held", name = "enabled", matchIfMissing = true)
    public HeldFilter jvmosHeldFilter() {
        return new HeldFilter();
    }

    @Bean
    public WebMvcConfigurer jvmosHeavyWorkConfigurer() {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(new HeavyWorkInterceptor());
            }
        };
    }
}
