package io.jvmos.spring.boot;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code jvmos.*} settings.
 * <pre>
 * jvmos.agent.enabled=true        start the control channel in this JVM (not needed with -javaagent)
 * jvmos.agent.port=9100           the port the node agent reaches (k8s: pod annotation jvmos.io/agent-port)
 * jvmos.agent.bind=               address to bind; empty = every interface (k8s: the node agent uses the pod IP)
 * jvmos.held.enabled=true         mark every servlet request as in-flight work (HELD)
 * </pre>
 */
@ConfigurationProperties("jvmos")
public class JvmosProperties {
    private final Agent agent = new Agent();
    private final Held held = new Held();

    public Agent getAgent() { return agent; }
    public Held getHeld() { return held; }

    public static class Agent {
        private boolean enabled = true;
        private int port = 9100;
        private String bind;
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getPort() { return port; }
        public void setPort(int port) { this.port = port; }
        public String getBind() { return bind; }
        public void setBind(String bind) { this.bind = bind; }
    }

    public static class Held {
        private boolean enabled = true;
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
    }
}
