package io.arbiter.arbiter.spring.boot;

import io.arbiter.arbiter.agent.ArbiterAgent;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Starts the arbiter agent in this JVM (unless it already runs as -javaagent or arbiter.agent.enabled=false) and
 * provides {@link ArbiterGate}. The web part (HELD filter, {@link HeavyWork}) is in {@link ArbiterWebMvcAutoConfiguration}.
 */
@AutoConfiguration
@EnableConfigurationProperties(ArbiterProperties.class)
public class ArbiterAutoConfiguration {
    private static final Log log = LogFactory.getLog(ArbiterAutoConfiguration.class);

    /** the running agent's port (-1 when disabled) */
    public record AgentHandle(int port) { }

    @Bean
    @ConditionalOnMissingBean
    public AgentHandle arbiterAgent(ArbiterProperties p) {
        if (!p.getAgent().isEnabled()) return new AgentHandle(ArbiterAgent.port());
        String bind = p.getAgent().getBind();
        int port = ArbiterAgent.start(bind == null || bind.isBlank() ? null : bind, p.getAgent().getPort());
        log.info("arbiter agent on port " + port);
        return new AgentHandle(port);
    }

    @Bean
    @ConditionalOnMissingBean
    public ArbiterGate arbiterGate() {
        return new ArbiterGate();
    }
}
