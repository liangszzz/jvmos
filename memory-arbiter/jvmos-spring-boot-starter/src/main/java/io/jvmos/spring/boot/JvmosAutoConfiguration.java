package io.jvmos.spring.boot;

import io.jvmos.agent.JvmosAgent;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Starts the jvmos agent in this JVM (unless it already runs as -javaagent or jvmos.agent.enabled=false) and
 * provides {@link JvmosGate}. The web part (HELD filter, {@link HeavyWork}) is in {@link JvmosWebMvcAutoConfiguration}.
 */
@AutoConfiguration
@EnableConfigurationProperties(JvmosProperties.class)
public class JvmosAutoConfiguration {
    private static final Log log = LogFactory.getLog(JvmosAutoConfiguration.class);

    /** the running agent's port (-1 when disabled) */
    public record AgentHandle(int port) { }

    @Bean
    @ConditionalOnMissingBean
    public AgentHandle jvmosAgent(JvmosProperties p) {
        if (!p.getAgent().isEnabled()) return new AgentHandle(JvmosAgent.port());
        String bind = p.getAgent().getBind();
        int port = JvmosAgent.start(bind == null || bind.isBlank() ? null : bind, p.getAgent().getPort());
        log.info("jvmos agent on port " + port);
        return new AgentHandle(port);
    }

    @Bean
    @ConditionalOnMissingBean
    public JvmosGate jvmosGate() {
        return new JvmosGate();
    }
}
