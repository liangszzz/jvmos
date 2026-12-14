package io.jvmos.spring.boot;

import io.jvmos.agent.JvmosHints;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class JvmosStarterTest {
    static final int PORT = 19977;

    static class Ctl {
        @HeavyWork(needMib = 300) public String batch() { return "ok"; }
        public String items() { return "ok"; }
    }

    @AfterEach
    void open() { JvmosHints.setAdmit(-1, false); }

    static String agent(String cmd) throws Exception {
        try (Socket s = new Socket("127.0.0.1", PORT);
             var in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
             var out = new PrintWriter(s.getOutputStream(), true, StandardCharsets.US_ASCII)) {
            out.println(cmd);
            return in.readLine();
        }
    }

    @Test
    void autoConfigurationStartsAgentAndRegistersWebParts() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JvmosAutoConfiguration.class, JvmosWebMvcAutoConfiguration.class))
                .withPropertyValues("jvmos.agent.port=" + PORT, "jvmos.agent.bind=127.0.0.1")
                .run(ctx -> {
                    assertEquals(PORT, ctx.getBean(JvmosAutoConfiguration.AgentHandle.class).port());
                    assertNotNull(ctx.getBean(JvmosGate.class));
                    assertNotNull(ctx.getBean(JvmosWebMvcAutoConfiguration.HeldFilter.class));
                    String stat = agent("STAT");
                    assertTrue(stat.contains("heap_max_mib=") && stat.contains("heavy_queued=0"), stat);
                    assertTrue(agent("ADMIT 0 reject").startsWith("ok"));
                    assertThrows(JvmosGate.Rejected.class, () -> ctx.getBean(JvmosGate.class).call(10, () -> "x"));
                });
    }

    @Test
    void heldFilterCanBeTurnedOff() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JvmosAutoConfiguration.class, JvmosWebMvcAutoConfiguration.class))
                .withPropertyValues("jvmos.agent.enabled=false", "jvmos.held.enabled=false")
                .run(ctx -> assertTrue(ctx.getBeansOfType(JvmosWebMvcAutoConfiguration.HeldFilter.class).isEmpty()));
    }

    @Test
    void heavyWorkIsAdmittedAndReleased() throws Exception {
        var i = new JvmosWebMvcAutoConfiguration.HeavyWorkInterceptor();
        var req = new MockHttpServletRequest(); var res = new MockHttpServletResponse();
        var hm = new HandlerMethod(new Ctl(), Ctl.class.getMethod("batch"));
        assertTrue(i.preHandle(req, res, hm));
        assertTrue(JvmosHints.admitStat().contains("heavy_running=1"), JvmosHints.admitStat());
        i.afterCompletion(req, res, hm, null);
        assertTrue(JvmosHints.admitStat().contains("heavy_running=0"), JvmosHints.admitStat());
    }

    @Test
    void heavyWorkIsRefusedWith503InRejectMode() throws Exception {
        JvmosHints.setAdmit(0, true);
        var i = new JvmosWebMvcAutoConfiguration.HeavyWorkInterceptor();
        var res = new MockHttpServletResponse();
        assertFalse(i.preHandle(new MockHttpServletRequest(), res, new HandlerMethod(new Ctl(), Ctl.class.getMethod("batch"))));
        assertEquals(503, res.getStatus());
        assertEquals("10", res.getHeader("Retry-After"));
        // light endpoints never pass the gate
        assertTrue(i.preHandle(new MockHttpServletRequest(), new MockHttpServletResponse(), new HandlerMethod(new Ctl(), Ctl.class.getMethod("items"))));
    }
}
