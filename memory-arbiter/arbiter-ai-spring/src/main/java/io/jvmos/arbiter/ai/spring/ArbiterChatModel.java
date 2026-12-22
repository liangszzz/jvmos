package io.arbiter.arbiter.ai.spring;

import io.arbiter.arbiter.ai.ArbiterConversations;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executors;

/**
 * The V7 runtime as a Spring AI {@link ChatModel}: a thin layer over {@link ArbiterConversations} (framework-neutral
 * core: conversation lookup from tokens, shared prefix, host tier with budget, end of conversation).
 * Spring AI has no "conversation ended" signal at the model API; {@link #memory(ChatMemory)} wraps the app's
 * ChatMemory so that clear(id) ends the conversation in the runtime (the one app-side line).
 */
public final class ArbiterChatModel implements ChatModel, AutoCloseable {
    final ArbiterConversations core;
    final Scheduler out = Schedulers.fromExecutorService(Executors.newVirtualThreadPerTaskExecutor());

    public ArbiterChatModel(Path lib, Path model, int ngl, String systemPrompt, int slots, int slotCtx, int threads, int maxTokens, int idleSec, long hostBudgetMiB) {
        core = new ArbiterConversations(lib, model, ngl, systemPrompt, slots, slotCtx, threads, maxTokens, idleSec, hostBudgetMiB);
    }

    /** V7f: tool results and assistant tool calls are rendered too (one "tool" message per tool response) */
    static List<ArbiterConversations.Msg> msgs(List<Message> in) {
        List<ArbiterConversations.Msg> r = new java.util.ArrayList<>();
        for (Message x : in) switch (x) {
            case org.springframework.ai.chat.messages.ToolResponseMessage t ->
                    t.getResponses().forEach(resp -> r.add(new ArbiterConversations.Msg("tool", resp.responseData())));
            case AssistantMessage a -> r.add(new ArbiterConversations.Msg("assistant", a.getText() == null ? "" : a.getText(),
                    a.getToolCalls() == null ? List.of() : a.getToolCalls().stream().map(c -> new ArbiterConversations.ToolCall(c.name(), c.arguments())).toList()));
            default -> r.add(new ArbiterConversations.Msg(switch (x.getMessageType()) {
                case SYSTEM -> "system"; case USER -> "user"; case ASSISTANT -> "assistant"; default -> "tool"; }, x.getText()));
        }
        return r;
    }

    @Override public ChatResponse call(Prompt prompt) {
        StringBuilder b = new StringBuilder();
        stream(prompt).toStream().forEach(r -> b.append(r.getResult().getOutput().getText()));
        return new ChatResponse(List.of(new Generation(new AssistantMessage(b.toString()))));
    }

    @Override public Flux<ChatResponse> stream(Prompt prompt) {
        ChatOptions o = prompt.getOptions();
        int max = o != null && o.getMaxTokens() != null ? o.getMaxTokens() : core.maxTokens();
        List<ArbiterConversations.Msg> m = msgs(prompt.getInstructions());
        return Flux.<ChatResponse>create(sink -> core.chat(m, max, p -> sink.next(new ChatResponse(List.of(new Generation(new AssistantMessage(p))))))
                        .whenComplete((r, ex) -> { if (ex != null) sink.error(ex); else sink.complete(); }),
                FluxSink.OverflowStrategy.BUFFER).publishOn(out);
    }

    /** wraps the application's ChatMemory: clear(id) also ends the conversation in the runtime */
    public ChatMemory memory(ChatMemory delegate) {
        return new ChatMemory() {
            @Override public void add(String id, List<Message> m) { delegate.add(id, m); }
            @Override public List<Message> get(String id) { return delegate.get(id); }
            @Override public void clear(String id) { core.end(msgs(delegate.get(id))); delegate.clear(id); }
        };
    }

    public String stats() { return core.stats(); }
    /** the framework-neutral runtime: budget (memBudget), eviction policy, budgetStat for a node agent */
    public ArbiterConversations conversations() { return core; }

    @Override public void close() { core.close(); }
}
