package io.arbiter.arbiter.ai.spring;

import io.arbiter.arbiter.agent.ArbiterHints;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.nio.file.Path;

/**
 * The embedded runtime as the application's Spring AI ChatModel, from properties:
 * <pre>
 * arbiter.ai.model=/models/qwen2.5-0.5b-instruct-q8_0.gguf   (required: turns this on)
 * arbiter.ai.lib=/opt/llama.cpp/lib     llama.cpp b13043 shared libraries + v7shim
 * arbiter.ai.gpu-layers=0               99 = all layers on the GPU
 * arbiter.ai.slots=8  arbiter.ai.slot-ctx=2048  arbiter.ai.threads=8  arbiter.ai.max-tokens=256  arbiter.ai.idle-sec=900
 * arbiter.ai.host-budget-mib=0          KV host tier cap (0 = none)
 * arbiter.ai.mem-budget-mib=0           heap + host tier (0 = none); the node agent can change it (MEMBUDGET)
 * arbiter.ai.evict=lru                  lru | return (drop host copies by expected return time)
 * arbiter.ai.system-prompt=             default system prompt
 * arbiter.ai.ssd-dir=                   KV SSD tier on a node-local NVMe (unset = none): host copies over the budget are
 *                                     written there and read back instead of recomputed
 * arbiter.ai.ssd-budget-mib=0           SSD tier cap (0 = none)
 * arbiter.ai.ssd-direct=true            O_DIRECT; keep it on: through the page cache the files count in the pod's memory
 * </pre>
 * The node agent sees the runtime's memory: STAT carries kv_host_mib, mem_budget_mib and KVCOST
 * (kv_cheap_mib, kv_cost_ms_per_mib, engine_util; with the SSD tier, kv_ssd_mib and the read price). Wrap the app's ChatMemory with {@link ArbiterChatModel#memory} so
 * that clearing a conversation ends it in the runtime.
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "arbiter.ai", name = "model")
@EnableConfigurationProperties(ArbiterAiAutoConfiguration.Props.class)
public class ArbiterAiAutoConfiguration {

    @ConfigurationProperties("arbiter.ai")
    public static class Props {
        private String model, lib = ".", systemPrompt, evict = "lru", ssdDir;
        private int gpuLayers, slots = 8, slotCtx = 2048, threads = 8, maxTokens = 256, idleSec = 900;
        private long hostBudgetMib, memBudgetMib, ssdBudgetMib;
        private boolean ssdDirect = true;
        public String getModel() { return model; } public void setModel(String v) { model = v; }
        public String getLib() { return lib; } public void setLib(String v) { lib = v; }
        public String getSystemPrompt() { return systemPrompt; } public void setSystemPrompt(String v) { systemPrompt = v; }
        public String getEvict() { return evict; } public void setEvict(String v) { evict = v; }
        public int getGpuLayers() { return gpuLayers; } public void setGpuLayers(int v) { gpuLayers = v; }
        public int getSlots() { return slots; } public void setSlots(int v) { slots = v; }
        public int getSlotCtx() { return slotCtx; } public void setSlotCtx(int v) { slotCtx = v; }
        public int getThreads() { return threads; } public void setThreads(int v) { threads = v; }
        public int getMaxTokens() { return maxTokens; } public void setMaxTokens(int v) { maxTokens = v; }
        public int getIdleSec() { return idleSec; } public void setIdleSec(int v) { idleSec = v; }
        public long getHostBudgetMib() { return hostBudgetMib; } public void setHostBudgetMib(long v) { hostBudgetMib = v; }
        public long getMemBudgetMib() { return memBudgetMib; } public void setMemBudgetMib(long v) { memBudgetMib = v; }
        public String getSsdDir() { return ssdDir; } public void setSsdDir(String v) { ssdDir = v; }
        public long getSsdBudgetMib() { return ssdBudgetMib; } public void setSsdBudgetMib(long v) { ssdBudgetMib = v; }
        public boolean isSsdDirect() { return ssdDirect; } public void setSsdDirect(boolean v) { ssdDirect = v; }
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public ArbiterChatModel arbiterChatModel(Props p) throws java.io.IOException {
        var m = new ArbiterChatModel(Path.of(p.getLib()), Path.of(p.getModel()), p.getGpuLayers(), p.getSystemPrompt(), p.getSlots(),
                p.getSlotCtx(), p.getThreads(), p.getMaxTokens(), p.getIdleSec(), p.getHostBudgetMib());
        var core = m.conversations();
        core.evictByReturn("return".equals(p.getEvict()));
        if (p.getMemBudgetMib() > 0) core.memBudget(p.getMemBudgetMib(), 0);
        if (p.getSsdDir() != null && !p.getSsdDir().isBlank()) core.ssdTier(Path.of(p.getSsdDir()), p.getSsdBudgetMib(), p.isSsdDirect());
        // the node agent may set the budget (MEMBUDGET) and reads the runtime's memory and its price in STAT
        ArbiterHints.registerBudget(mib -> core.memBudget(mib, 0), core::budgetStat);
        return m;
    }
}
