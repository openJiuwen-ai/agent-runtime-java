/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.adapters.agentcore.harness.memory.MemoryLifecyclePort;
import com.openjiuwen.service.adapters.agentcore.harness.memory.MemoryRequestContext;
import com.openjiuwen.service.adapters.agentcore.harness.memory.TenantMemoryOptions;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Adds memory prefetch and turn writeback around a production handler.
 *
 * <p>The scope comes only from the server's checked request metadata. A blank
 * scope or a missing provider is a no-op, so personal callers keep their
 * existing behavior.</p>
 *
 * @since 0.1.0
 */
public final class TenantMemoryLifecycleHandler implements AgentHandler {
    private static final Logger log = LoggerFactory.getLogger(TenantMemoryLifecycleHandler.class);
    private static final String MEMORY_CONTEXT_OPEN = "<memory-context>";
    private static final String MEMORY_CONTEXT_CLOSE = "</memory-context>";
    private static final String USER_MESSAGE_OPEN = "<user-message>";
    private static final String USER_MESSAGE_CLOSE = "</user-message>";

    private final AgentHandler delegate;
    private final MemoryLifecyclePort memoryProvider;

    public TenantMemoryLifecycleHandler(AgentHandler delegate, MemoryLifecyclePort memoryProvider) {
        this.delegate = delegate;
        this.memoryProvider = memoryProvider;
    }

    /**
     * Executes one request with memory prefetch and turn writeback.
     *
     * @param request request to execute
     * @return delegated query response
     */
    @Override
    public QueryResponse query(ServeRequest request) {
        String query = request == null ? "" : request.lastUserQuery();
        Map<String, Object> scope = scope(request);
        ServeRequest effectiveRequest = withPrefetchedMemory(request, query, scope);
        QueryResponse response = delegate.query(effectiveRequest);
        syncTurn(query, assistantText(response), scope);
        return response;
    }

    /**
     * Executes a provider-agnostic memory tool with the request's checked
     * scope. This is used by the model tool callback; scope is never taken
     * from the tool arguments.
     *
     * @param toolName generic memory tool name
     * @param args model-provided tool arguments
     * @param request request carrying the trusted memory scope
     * @return tool result
     */
    public java.util.Map<String, Object> executeTool(String toolName, java.util.Map<String, Object> args,
                                                     ServeRequest request) {
        java.util.Map<String, Object> scope = scope(request);
        if (memoryProvider == null || scope.isEmpty()) {
            return java.util.Map.of("success", false, "error", java.util.Map.of(
                    "code", "MEMORY_SCOPE_UNAVAILABLE",
                    "message", "trusted memory scope is unavailable"));
        }
        return memoryProvider.executeTool(toolName, args, scope);
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        String query = request == null ? "" : request.lastUserQuery();
        Map<String, Object> scope = scope(request);
        ServeRequest effectiveRequest = withPrefetchedMemory(request, query, scope);
        StringBuilder output = new StringBuilder();
        delegate.streamQuery(effectiveRequest, new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                appendChunkText(chunk, output);
                observer.onNext(chunk);
            }

            @Override
            public void onError(Throwable error) {
                observer.onError(error);
            }

            @Override
            public void onComplete() {
                syncTurn(query, output.toString(), scope);
                observer.onComplete();
            }

            @Override
            public void onComplete(QueryResponse response) {
                String assistant = assistantText(response);
                syncTurn(query, assistant.isBlank() ? output.toString() : assistant, scope);
                observer.onComplete(response);
            }

            @Override
            public boolean isCancelled() {
                return observer.isCancelled();
            }
        });
    }

    @Override
    public Optional<Object> prepareTask(ServeRequest request) {
        return delegate.prepareTask(request);
    }

    @Override
    public void completeTask(Optional<Object> taskToken) {
        delegate.completeTask(taskToken);
    }

    @Override
    public Map<String, Object> compactSession(String sessionId, Map<String, Object> options) {
        return delegate.compactSession(sessionId, options);
    }

    @Override
    public void resumeSession(String sessionId) {
        delegate.resumeSession(sessionId);
    }

    @Override
    public void requestPause(String sessionId, Map<String, Object> pauseInfo) {
        delegate.requestPause(sessionId, pauseInfo);
    }

    @Override
    public boolean supportsSessionOperations() {
        return delegate.supportsSessionOperations();
    }

    @Override
    public void clearSession(String conversationId) {
        delegate.clearSession(conversationId);
    }

    @Override
    public void start() {
        delegate.start();
    }

    @Override
    public void stop() {
        delegate.stop();
    }

    private Map<String, Object> scope(ServeRequest request) {
        java.util.Optional<TenantMemoryOptions> options = MemoryRequestContext.resolve(
                request == null ? null : request.getMetadata());
        if (options.isEmpty()) {
            return Map.of();
        }
        return MemoryRequestContext.carrier(options.get());
    }

    private ServeRequest withPrefetchedMemory(ServeRequest request, String query, Map<String, Object> scope) {
        String memoryContext = prefetchContext(query, scope);
        if (request == null || memoryContext.isBlank()) {
            return request;
        }
        ServeRequest copy = copyRequest(request);
        copy.setMessages(enrichLastUserMessage(copy.getMessages(), memoryContext, query));
        return copy;
    }

    private String prefetchContext(String query, Map<String, Object> scope) {
        if (memoryProvider == null || query == null || query.isBlank() || scope.isEmpty()) {
            return "";
        }
        try {
            String context = memoryProvider.prefetch(query, scope);
            return context == null ? "" : context.trim();
        } catch (IllegalArgumentException | IllegalStateException error) {
            log.warn("Tenant memory prefetch failed and will be skipped: {}", error.getMessage());
            return "";
        }
    }

    private void syncTurn(String user, String assistant, Map<String, Object> scope) {
        if (memoryProvider == null || assistant == null || assistant.isBlank() || scope.isEmpty()) {
            return;
        }
        try {
            memoryProvider.syncTurn(user == null ? "" : user, assistant, scope);
        } catch (IllegalArgumentException | IllegalStateException error) {
            log.warn("Tenant memory syncTurn failed and will be skipped: {}", error.getMessage());
        }
    }

    private ServeRequest copyRequest(ServeRequest source) {
        ServeRequest copy = new ServeRequest();
        copy.setConversationId(source.getConversationId());
        copy.setMessages(copyMessages(source.getMessages()));
        copy.setUserId(source.getUserId());
        copy.setSpaceId(source.getSpaceId());
        copy.setTenantId(source.getTenantId());
        copy.setModelName(source.getModelName());
        copy.setRemoteResponseMetadata(source.getRemoteResponseMetadata() == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(source.getRemoteResponseMetadata()));
        copy.setStream(source.isStream());
        copy.setMetadata(source.getMetadata() == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(source.getMetadata()));
        return copy;
    }

    private List<Map<String, Object>> copyMessages(List<Map<String, Object>> source) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> message : source == null ? List.<Map<String, Object>>of() : source) {
            result.add(message == null ? new LinkedHashMap<>() : new LinkedHashMap<>(message));
        }
        return result;
    }

    private List<Map<String, Object>> enrichLastUserMessage(List<Map<String, Object>> messages,
                                                            String memoryContext, String originalUserQuery) {
        List<Map<String, Object>> result = copyMessages(messages);
        for (int index = result.size() - 1; index >= 0; index--) {
            Map<String, Object> message = result.get(index);
            if ("user".equalsIgnoreCase(String.valueOf(message.get("role")))) {
                message.put("content", formatUserMessage(memoryContext, originalUserQuery));
                return result;
            }
        }
        Map<String, Object> userMessage = new LinkedHashMap<>();
        userMessage.put("role", "user");
        userMessage.put("content", formatUserMessage(memoryContext, originalUserQuery));
        result.add(userMessage);
        return result;
    }

    private String formatUserMessage(String memoryContext, String originalUserQuery) {
        return MEMORY_CONTEXT_OPEN + "\n"
                + memoryContext
                + "\n" + MEMORY_CONTEXT_CLOSE
                + "\n\n" + USER_MESSAGE_OPEN + "\n"
                + (originalUserQuery == null ? "" : originalUserQuery)
                + "\n" + USER_MESSAGE_CLOSE;
    }

    private static String assistantText(QueryResponse response) {
        if (response == null || response.getResult() == null) {
            return "";
        }
        Object result = response.getResult();
        if (result instanceof Map<?, ?> map) {
            for (String key : List.of("content", "output", "response")) {
                Object value = map.get(key);
                if (value != null) {
                    return String.valueOf(value);
                }
            }
            return "";
        }
        return String.valueOf(result);
    }

    private static void appendChunkText(QueryChunk chunk, StringBuilder output) {
        if (chunk == null || chunk.getData() == null) {
            return;
        }
        if (!(chunk.getData() instanceof Map<?, ?> map)) {
            output.append(chunk.getData());
            return;
        }
        for (String key : List.of("content", "delta", "output", "response")) {
            Object value = map.get(key);
            if (value != null) {
                output.append(value);
                return;
            }
        }
        Object payload = map.get("payload");
        if (payload instanceof Map<?, ?> payloadMap) {
            for (String key : List.of("content", "delta", "output", "response")) {
                Object value = payloadMap.get(key);
                if (value != null) {
                    output.append(value);
                    return;
                }
            }
        }
    }
}
