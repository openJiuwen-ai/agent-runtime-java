/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.harness.memory.MemoryLifecyclePort;
import com.openjiuwen.service.adapters.agentcore.harness.memory.MemoryRequestContext;
import com.openjiuwen.service.adapters.agentcore.harness.memory.TenantMemoryOptions;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Verifies request-scoped memory prefetch and writeback.
 */
class TenantMemoryLifecycleHandlerTest {
    @Test
    void injectsPrefetchedContextAndWritesTheTurnForATrustedTenantScope() {
        RecordingMemory memory = new RecordingMemory();
        RecordingHandler delegate = new RecordingHandler();
        TenantMemoryLifecycleHandler handler = new TenantMemoryLifecycleHandler(delegate, memory);
        ServeRequest request = requestWithTrustedScope();

        handler.query(request);

        assertThat(memory.prefetchCalls).hasSize(1);
        assertThat(delegate.lastRequest.getMessages().get(0).get("content").toString())
                .contains("<memory-context>")
                .contains("remembered preference")
                .contains("<user-message>")
                .contains("what should I drink?");
        assertThat(memory.prefetchCalls.get(0))
                .containsEntry("agent_memory_scope", Map.of(
                        "org", "group",
                        "space", "bot",
                        "user", "user",
                        "agent", "agent",
                        "session", "session-1"));
        assertThat(memory.syncCalls).singleElement().satisfies(call -> {
            assertThat(call.user()).isEqualTo("what should I drink?");
            assertThat(call.assistant()).isEqualTo("answer");
        });
    }

    @Test
    void doesNothingWhenNoTrustedEnterpriseIdentityIsPresent() {
        RecordingMemory memory = new RecordingMemory();
        RecordingHandler delegate = new RecordingHandler();
        TenantMemoryLifecycleHandler handler = new TenantMemoryLifecycleHandler(delegate, memory);
        ServeRequest request = new ServeRequest();
        request.setConversationId("session-1");
        request.setMessages(List.of(Map.of("role", "user", "content", "personal query")));

        handler.query(request);

        assertThat(memory.prefetchCalls).isEmpty();
        assertThat(memory.syncCalls).isEmpty();
        assertThat(delegate.lastRequest.getMessages().get(0).get("content")).isEqualTo("personal query");
    }

    @Test
    void streamPathAlsoInjectsAndWritesBack() {
        RecordingMemory memory = new RecordingMemory();
        RecordingHandler delegate = new RecordingHandler();
        delegate.isStream = true;
        TenantMemoryLifecycleHandler handler = new TenantMemoryLifecycleHandler(delegate, memory);

        handler.streamQuery(requestWithTrustedScope(), new QueryStreamObserver() {
            @Override
            public void onNext(com.openjiuwen.service.spec.dto.QueryChunk chunk) {
            }

            @Override
            public void onError(Throwable error) {
                throw new AssertionError(error);
            }

            @Override
            public void onComplete() {
            }

            @Override
            public boolean isCancelled() {
                return false;
            }
        });

        assertThat(memory.prefetchCalls).hasSize(1);
        assertThat(memory.syncCalls).singleElement()
                .satisfies(call -> assertThat(call.assistant()).isEqualTo("answer"));
    }

    @Test
    void prefetchedCopyKeepsModelAndRemoteResponseMetadata() {
        RecordingMemory memory = new RecordingMemory();
        RecordingHandler delegate = new RecordingHandler();
        TenantMemoryLifecycleHandler handler = new TenantMemoryLifecycleHandler(delegate, memory);
        ServeRequest request = requestWithTrustedScope();
        request.setModelName("model-from-request");
        request.setRemoteResponseMetadata(Map.of("tool-1", Map.of("source", "remote")));

        handler.query(request);

        assertThat(delegate.lastRequest.getModelName()).isEqualTo("model-from-request");
        assertThat(delegate.lastRequest.getRemoteResponseMetadata())
                .containsEntry("tool-1", Map.of("source", "remote"));
    }

    @Test
    void streamResponseCompletionPreservesAssistantTextAndMetadata() {
        RecordingMemory memory = new RecordingMemory();
        RecordingHandler delegate = new RecordingHandler();
        delegate.isStream = true;
        delegate.isCompleteStreamWithResponse = true;
        TenantMemoryLifecycleHandler handler = new TenantMemoryLifecycleHandler(delegate, memory);
        QueryResponse[] completed = new QueryResponse[1];

        handler.streamQuery(requestWithTrustedScope(), new QueryStreamObserver() {
            @Override
            public void onNext(com.openjiuwen.service.spec.dto.QueryChunk chunk) {
            }

            @Override
            public void onError(Throwable error) {
                throw new AssertionError(error);
            }

            @Override
            public void onComplete() {
            }

            @Override
            public void onComplete(QueryResponse response) {
                completed[0] = response;
            }

            @Override
            public boolean isCancelled() {
                return false;
            }
        });

        assertThat(memory.syncCalls).singleElement()
                .satisfies(call -> assertThat(call.assistant()).isEqualTo("answer"));
        assertThat(completed[0].getMetadata()).containsEntry("terminal", true);
    }

    @Test
    void toolCallsUseTheCheckedScopeAndNeverCallTheDelegate() {
        RecordingMemory memory = new RecordingMemory();
        RecordingHandler delegate = new RecordingHandler();
        TenantMemoryLifecycleHandler handler = new TenantMemoryLifecycleHandler(delegate, memory);

        Map<String, Object> result = handler.executeTool("memory_add",
                Map.of("content", "likes tea"), requestWithTrustedScope());

        assertThat(result.get("success")).isEqualTo(true);
        assertThat(memory.toolCalls).singleElement().satisfies(call -> {
            assertThat(call.name()).isEqualTo("memory_add");
            assertThat(call.scope()).containsEntry("agent_memory_scope", Map.of(
                    "org", "group",
                    "space", "bot",
                    "user", "user",
                    "agent", "agent",
                    "session", "session-1"));
        });
        assertThat(delegate.lastRequest).isNull();
    }

    private static ServeRequest requestWithTrustedScope() {
        ServeRequest request = new ServeRequest();
        request.setConversationId("session-1");
        request.setMessages(List.of(Map.of("role", "user", "content", "what should I drink?")));
        Map<String, Object> metadata = new LinkedHashMap<>();
        MemoryRequestContext.attach(metadata, TenantMemoryOptions.from("group", "bot", "user", "agent", "session-1"));
        request.setMetadata(metadata);
        return request;
    }

    private static final class RecordingMemory implements MemoryLifecyclePort {
        private final List<Map<String, Object>> prefetchCalls = new java.util.ArrayList<>();
        private final List<SyncCall> syncCalls = new java.util.ArrayList<>();
        private final List<ToolCall> toolCalls = new java.util.ArrayList<>();

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public String prefetch(String query, Map<String, Object> scope) {
            prefetchCalls.add(Map.copyOf(scope));
            return "remembered preference";
        }

        @Override
        public void syncTurn(String user, String assistant, Map<String, Object> scope) {
            syncCalls.add(new SyncCall(user, assistant, Map.copyOf(scope)));
        }

        @Override
        public Map<String, Object> executeTool(String toolName, Map<String, Object> args,
                                               Map<String, Object> scope) {
            toolCalls.add(new ToolCall(toolName, Map.copyOf(args), Map.copyOf(scope)));
            return Map.of("success", true, "data", Map.of("result", "Memory stored."));
        }
    }

    private record SyncCall(String user, String assistant, Map<String, Object> scope) {
    }

    private record ToolCall(String name, Map<String, Object> args, Map<String, Object> scope) {
    }

    private static final class RecordingHandler implements AgentHandler {
        private ServeRequest lastRequest;
        private boolean isStream;
        private boolean isCompleteStreamWithResponse;

        @Override
        public QueryResponse query(ServeRequest request) {
            lastRequest = request;
            return new QueryResponse(Map.of("content", "answer"), request.getConversationId());
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            lastRequest = request;
            observer.onNext(new com.openjiuwen.service.spec.dto.QueryChunk("chunk", Map.of("content", "answer")));
            if (isCompleteStreamWithResponse) {
                observer.onComplete(new QueryResponse(Map.of("content", "answer"), request.getConversationId(),
                        Map.of("terminal", true)));
            } else {
                observer.onComplete();
            }
        }

        @Override
        public Optional<Object> prepareTask(ServeRequest request) {
            return Optional.empty();
        }

        @Override
        public void completeTask(Optional<Object> taskToken) {
        }

        @Override
        public Map<String, Object> compactSession(String sessionId, Map<String, Object> options) {
            return Map.of();
        }

        @Override
        public void resumeSession(String sessionId) {
        }

        @Override
        public void requestPause(String sessionId, Map<String, Object> pauseInfo) {
        }

        @Override
        public boolean supportsSessionOperations() {
            return false;
        }

        @Override
        public void clearSession(String conversationId) {
        }

        @Override
        public void start() {
        }

        @Override
        public void stop() {
        }
    }
}
