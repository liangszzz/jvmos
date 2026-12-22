package io.arbiter.arbiter.ai.langchain4j;

import io.arbiter.arbiter.ai.ArbiterConversations;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.*;
import dev.langchain4j.internal.JsonSchemaElementUtils;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The V7 runtime as a LangChain4j {@link StreamingChatModel}: a thin layer over {@link ArbiterConversations}, the same
 * framework-neutral core as the Spring AI adapter. LangChain4j's model API is stateless too (the memory id stays in
 * the AI-service layer); {@link #store(ChatMemoryStore)} wraps the app's ChatMemoryStore so that deleteMessages(id)
 * (ChatMemory.clear) ends the conversation in the runtime.
 * V7f: several system prompts (each a shared prefix), and tools: tool specifications are rendered into the system
 * block, tool calls in the output become ToolExecutionRequests (not streamed as text), tool results are rendered as
 * the Qwen2.5 template does.
 */
public final class ArbiterLc4jChatModel implements StreamingChatModel, AutoCloseable {
    static final ObjectMapper JSON = new ObjectMapper();
    final ArbiterConversations core;
    final AtomicLong callIds = new AtomicLong();

    public ArbiterLc4jChatModel(Path lib, Path model, int ngl, String systemPrompt, int slots, int slotCtx, int threads, int maxTokens, int idleSec, long hostBudgetMiB) {
        core = new ArbiterConversations(lib, model, ngl, systemPrompt, slots, slotCtx, threads, maxTokens, idleSec, hostBudgetMiB);
    }

    static List<ArbiterConversations.Msg> msgs(List<ChatMessage> in) {
        return in.stream().map(x -> switch (x) {
            case SystemMessage s -> new ArbiterConversations.Msg("system", s.text());
            case UserMessage u -> new ArbiterConversations.Msg("user", u.singleText());
            case AiMessage a -> new ArbiterConversations.Msg("assistant", a.text() == null ? "" : a.text(),
                    a.hasToolExecutionRequests() ? a.toolExecutionRequests().stream()
                            .map(r -> new ArbiterConversations.ToolCall(r.name(), r.arguments())).toList() : List.of());
            case ToolExecutionResultMessage t -> new ArbiterConversations.Msg("tool", t.text());
            default -> throw new IllegalArgumentException("unsupported message " + x.type());
        }).toList();
    }

    static List<ArbiterConversations.Tool> tools(List<ToolSpecification> specs) {
        if (specs == null || specs.isEmpty()) return List.of();
        List<ArbiterConversations.Tool> r = new ArrayList<>();
        for (ToolSpecification s : specs) {
            JsonObjectSchema p = s.parameters();
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", "object");
            schema.put("properties", p == null ? Map.of() : JsonSchemaElementUtils.toMap(p.properties()));
            if (p != null && p.required() != null && !p.required().isEmpty()) schema.put("required", p.required());
            try { r.add(new ArbiterConversations.Tool(s.name(), s.description() == null ? "" : s.description(), JSON.writeValueAsString(schema))); }
            catch (Exception e) { throw new IllegalArgumentException(e); }
        }
        return r;
    }

    @Override public void doChat(ChatRequest req, StreamingChatResponseHandler h) {
        Integer mt = req.parameters() != null ? req.parameters().maxOutputTokens() : null;
        List<ArbiterConversations.Tool> tools = tools(req.toolSpecifications());
        boolean[] call = {false}; boolean[] first = {true};
        core.chat(msgs(req.messages()), tools, mt != null ? mt : core.maxTokens(), p -> {
                    if (first[0] && !p.isEmpty()) { first[0] = false; call[0] = !tools.isEmpty() && p.startsWith("<tool_call>"); }
                    if (!call[0]) h.onPartialResponse(p);            // a tool call is returned as a request, not as text
                })
            .whenComplete((text, ex) -> {
                if (ex != null) { h.onError(ex); return; }
                List<ArbiterConversations.ToolCall> calls = tools.isEmpty() ? List.of() : ArbiterConversations.toolCalls(text);
                AiMessage ai = calls.isEmpty() ? AiMessage.from(text)
                        : AiMessage.from(ArbiterConversations.textOf(text), calls.stream().map(c -> ToolExecutionRequest.builder()
                                .id("call_" + callIds.incrementAndGet()).name(c.name()).arguments(c.argsJson()).build()).toList());
                h.onCompleteResponse(ChatResponse.builder().aiMessage(ai).build());
            });
    }

    /** wraps the application's ChatMemoryStore: deleting a conversation's messages also ends it in the runtime */
    public ChatMemoryStore store(ChatMemoryStore delegate) {
        return new ChatMemoryStore() {
            @Override public List<ChatMessage> getMessages(Object id) { return delegate.getMessages(id); }
            @Override public void updateMessages(Object id, List<ChatMessage> m) { delegate.updateMessages(id, m); }
            @Override public void deleteMessages(Object id) { core.end(msgs(delegate.getMessages(id))); delegate.deleteMessages(id); }
        };
    }

    public String stats() { return core.stats(); }
    /** the framework-neutral runtime: budget (memBudget), eviction policy, budgetStat for a node agent */
    public ArbiterConversations conversations() { return core; }

    @Override public void close() { core.close(); }
}
