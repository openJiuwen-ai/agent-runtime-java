/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.controller.a2a.WriteThrottlingTaskStore;
import com.openjiuwen.service.app.controller.a2a.client.A2ARemoteAgentClient;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.service.app.lifecycle.ActiveStreamRegistry;
import com.openjiuwen.service.app.lifecycle.StreamCancellationHandle;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.TaskPersistenceException;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

/**
 * Unit tests for the A2A-enabled serve orchestrator.
 */
class A2AEnabledServeOrchestratorTest {
    private static final Object TASK_TOKEN = new Object();

    private AgentHandler agentHandler;

    private TaskStore taskStore;

    private ActiveStreamRegistry streamRegistry;

    private RemoteAgentCaller a2aClient;

    private A2AEnabledServeOrchestrator orchestrator;

    @BeforeEach
    void setUp() {
        agentHandler = mock(AgentHandler.class);
        taskStore = mock(TaskStore.class);
        a2aClient = mock(A2ARemoteAgentClient.class);
        streamRegistry = mock(ActiveStreamRegistry.class);
        when(streamRegistry.register(anyString())).thenReturn(mock(StreamCancellationHandle.class));
        orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore, a2aClient, streamRegistry,
            "test-agent", 16, 256, 30);
    }

    @Test
    void normalChunksPassThroughToObserver() {
        when(taskStore.get(anyString())).thenReturn(null);
        doAnswer(inv -> {
            QueryStreamObserver obs = inv.getArgument(1);
            obs.onNext(new QueryChunk("chunk", "hello"));
            obs.onComplete();
            return null;
        }).when(agentHandler).streamQuery(any(), any());

        AtomicBoolean completed = new AtomicBoolean(false);
        orchestrator.streamQuery(req("c1"), new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk c) {
                assertThat(c.getData()).isEqualTo("hello");
            }

            @Override
            public void onComplete() {
                completed.set(true);
            }

            @Override
            public void onError(Throwable e) {
            }

            @Override
            public boolean isCancelled() {
                return false;
            }
        });

        assertThat(completed.get()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void remoteMetadataReachesLocalResumeWithoutEnteringToolResults(boolean isStreaming) throws Exception {
        taskStore = new InMemoryTaskStore();
        orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore, a2aClient, streamRegistry,
                "test-agent", 16, 256, 30);
        Map<String, Object> responseMetadata = Map.of("leadOut", "next-service");
        when(a2aClient.callOutcome(any(), any())).thenReturn(CompletableFuture.completedFuture(
                new RemoteCallOutcome("remote-task", TaskState.TASK_STATE_COMPLETED, "COMPLETED", "done",
                        null, null, responseMetadata)));
        AtomicInteger localRuns = new AtomicInteger();
        java.util.function.Function<ServeRequest, QueryResponse> local = request -> {
            if (localRuns.getAndIncrement() == 0) {
                return new QueryResponse(Map.of("_interrupt", Map.of("type", "__interaction__",
                        "toolCallId", "call-1", "toolName", "a2a_delegate", "message", "go",
                        "context", Map.of("_interrupt_kind", "a2a_delegate", "agentName", "remote-agent"))), "c1");
            }
            assertThat(request.getRemoteResponseMetadata()).isEqualTo(Map.of("call-1", responseMetadata));
            assertThat(request.getMetadata().get("runtime.remoteToolResults")).isEqualTo(Map.of("call-1", "done"));
            assertThat(request.getMetadata()).doesNotContainKeys("leadOut", "runtime.response_metadata");
            return new QueryResponse(Map.of("content", "parent-done"), "c1");
        };
        when(agentHandler.query(any())).thenAnswer(invocation -> local.apply(invocation.getArgument(0)));
        doAnswer(invocation -> {
            QueryResponse response = local.apply(invocation.getArgument(0));
            QueryStreamObserver observer = invocation.getArgument(1);
            Map<?, ?> result = (Map<?, ?>) response.getResult();
            if (result.containsKey("_interrupt")) {
                observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, result.get("_interrupt")));
            }
            observer.onComplete();
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        ServeRequest request = req("c1");
        request.setStream(isStreaming);
        if (isStreaming) {
            QueryStreamObserver observer = mock(QueryStreamObserver.class);
            orchestrator.streamQuery(request, observer);
            verify(observer, never()).onError(any());
        } else {
            assertThat(orchestrator.query(request).getMetadata()).isNullOrEmpty();
        }
        assertThat(localRuns.get()).isEqualTo(2);
        assertThat(request.getRemoteResponseMetadata()).isEmpty();
    }

    @Test
    void directRemoteResponseExportsMetadataAndForwardsBusinessArtifact() {
        taskStore = new InMemoryTaskStore();
        orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore, a2aClient, streamRegistry,
                "test-agent", 16, 256, 30);
        Map<String, Object> metadata = Map.of("leadOut", "next-service");
        when(a2aClient.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteAgentCaller.EventObserver events = invocation.getArgument(1);
            var artifact = org.a2aproject.sdk.spec.Artifact.builder().artifactId("business")
                    .parts(new org.a2aproject.sdk.spec.TextPart("done")).build();
            events.onArtifact(new org.a2aproject.sdk.spec.TaskArtifactUpdateEvent("remote-task", artifact,
                    "c1", false, true, Map.of()));
            return CompletableFuture.completedFuture(new RemoteCallOutcome("remote-task",
                    TaskState.TASK_STATE_COMPLETED, "COMPLETED", "done", null, null, metadata));
        });
        doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, Map.of("type", "__interaction__",
                    "toolCallId", "call-1", "toolName", "a2a_delegate", "message", "go", "context",
                    Map.of("_interrupt_kind", "a2a_delegate", "agentName", "remote-agent", "resume", false))));
            observer.onComplete();
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        QueryStreamObserver observer = mock(QueryStreamObserver.class);

        orchestrator.streamQuery(req("c1"), observer);

        verify(observer).onComplete(argThat(response -> response != null && metadata.equals(response.getMetadata())));
        verify(observer).onNext(argThat(chunk -> QueryChunk.TYPE_REMOTE_AGENT_OUTPUT.equals(chunk.getType())
                && chunk.getData() instanceof org.a2aproject.sdk.spec.TaskArtifactUpdateEvent update
                && update.artifact().parts().equals(List.of(new org.a2aproject.sdk.spec.TextPart("done")))
                && !update.artifact().metadata().containsKey("_agentcore_response_metadata")));
    }

    @Test
    void streamingClientToolResumeBypassesRemoteBatchProbe() {
        ServeRequest request = req("c-client-tool-stream");
        Map<String, Object> metadata = new java.util.LinkedHashMap<>(Map.of(
            "runtime.parentTaskId", "task-client-tool-stream",
            "runtime.remoteToolInputs", Map.of("call-a", "page body"),
            "_interrupt", clientToolInterrupt("call-a", "readCurrentPage")));
        request.setMetadata(metadata);
        doAnswer(invocation -> {
            ServeRequest actual = invocation.getArgument(0);
            assertThat(actual).isSameAs(request);
            QueryStreamObserver observer = invocation.getArgument(1);
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "final"));
            observer.onComplete();
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        QueryStreamObserver observer = mock(QueryStreamObserver.class);
        Map<String, Object> expectedMetadata = new java.util.LinkedHashMap<>(metadata);

        orchestrator.streamQuery(request, observer);

        verify(agentHandler).streamQuery(any(), any());
        verify(observer).onNext(argThat(chunk -> "final".equals(chunk.getData())));
        verify(observer).onComplete();
        verify(observer, never()).onError(any());
        assertThat(request.getMetadata()).isEqualTo(expectedMetadata);
    }

    @Test
    void synchronousClientToolBatchResumeBypassesRemoteBatchProbe() {
        ServeRequest request = req("c-client-tool-query");
        Map<String, Object> metadata = new java.util.LinkedHashMap<>(Map.of(
            "runtime.parentTaskId", "task-client-tool-query",
            "runtime.remoteToolInputs", Map.of("call-a", "page body", "call-b", "confirmed"),
            "_interrupt", Map.of("items", List.of(
                clientToolInterrupt("call-a", "readCurrentPage"),
                clientToolInterrupt("call-b", "confirmLocalAction")))));
        Map<String, Object> expectedMetadata = new java.util.LinkedHashMap<>(metadata);
        request.setMetadata(metadata);
        when(agentHandler.query(request)).thenReturn(
            new QueryResponse(Map.of("content", "final"), request.getConversationId()));

        QueryResponse response = orchestrator.query(request);

        assertThat(response.getResult()).isEqualTo(Map.of("content", "final"));
        verify(agentHandler).query(request);
        assertThat(request.getMetadata()).isEqualTo(expectedMetadata);
    }

    @Test
    void onlyPureClientToolInterruptsBypassRemoteBatchProbe() {
        List<Map<String, Object>> interrupts = List.of(
            Map.of("items", List.of(
                clientToolInterrupt("call-a", "readCurrentPage"),
                Map.of("context", Map.of("_interrupt_kind", "ask_user")))),
            Map.of("items", List.of(Map.of("context", Map.of("_interrupt_kind", "ask_user")))),
            Map.of("items", List.of()));

        for (int index = 0; index < interrupts.size(); index++) {
            ServeRequest request = req("c-not-client-tool-" + index);
            request.setMetadata(new java.util.LinkedHashMap<>(Map.of(
                "runtime.parentTaskId", "task-not-client-tool-" + index,
                "runtime.remoteToolInputs", Map.of("call-a", "input"),
                "_interrupt", interrupts.get(index))));
            QueryStreamObserver observer = mock(QueryStreamObserver.class);

            orchestrator.streamQuery(request, observer);

            verify(observer).onError(argThat(error -> error instanceof IllegalArgumentException
                && error.getMessage().contains("REMOTE_BATCH_PARENT_MISMATCH")));
            verify(observer, never()).onComplete();
        }
        verify(agentHandler, never()).streamQuery(any(), any());
    }

    @Test
    void multipleLocalInterruptsAreForwardedWithoutRemoteDispatch() {
        Map<String, Object> interrupt = Map.of("items", List.of(
            Map.of("toolCallId", "call-a", "message", "question-a",
                "context", Map.of("_interrupt_kind", "ask_user")),
            Map.of("toolCallId", "call-b", "message", "question-b",
                "context", Map.of("_interrupt_kind", "ask_user"))));
        doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, interrupt));
            observer.onComplete();
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        QueryStreamObserver observer = mock(QueryStreamObserver.class);

        orchestrator.streamQuery(req("c-local-interrupts"), observer);

        verify(observer).onNext(argThat(chunk -> QueryChunk.TYPE_INTERRUPT.equals(chunk.getType())
            && interrupt.equals(chunk.getData())));
        verify(observer).onComplete();
        verify(a2aClient, never()).callOutcome(any(), any());
    }

    @Test
    void mixedRemoteAndLocalInterruptBatchIsRejectedInStreamingMode() {
        Map<String, Object> interrupt = mixedInterruptBatch();
        doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, interrupt));
            observer.onComplete();
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        QueryStreamObserver observer = mock(QueryStreamObserver.class);

        orchestrator.streamQuery(req("c-mixed-stream"), observer);

        verify(observer).onError(argThat(error -> error instanceof IllegalArgumentException
            && error.getMessage().contains("CORE_INTERRUPT_KIND_MIXED_UNSUPPORTED")));
        verify(a2aClient, never()).callOutcome(any(), any());
    }

    @Test
    void mixedRemoteAndLocalInterruptBatchIsRejectedInQueryMode() {
        Map<String, Object> result = Map.of(
            "role", "assistant",
            "content", "interaction batch",
            "_interrupt", mixedInterruptBatch());
        when(agentHandler.query(any())).thenReturn(new QueryResponse(result, "c-mixed-query"));

        assertThatThrownBy(() -> orchestrator.query(req("c-mixed-query")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("CORE_INTERRUPT_KIND_MIXED_UNSUPPORTED");
        verify(a2aClient, never()).callOutcome(any(), any());
    }

    @Test
    void queryKeepsSynchronousHandlerAndDisablesRemoteStreaming() {
        taskStore = new InMemoryTaskStore();
        orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore, a2aClient, streamRegistry,
            "test-agent", 16, 256, 30);
        when(a2aClient.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            assertThat(call.isCallerStreaming()).isFalse();
            return CompletableFuture.completedFuture(new RemoteCallOutcome(
                "remote-task", TaskState.TASK_STATE_COMPLETED, "COMPLETED", "result-" + call.message(), null));
        });
        AtomicInteger localRuns = new AtomicInteger();
        when(agentHandler.query(any())).thenAnswer(invocation -> {
            if (localRuns.getAndIncrement() == 0) {
                return new QueryResponse(Map.of("_interrupt", remoteBatch()), "c-query-progress");
            }
            return new QueryResponse(Map.of("content", "final"), "c-query-progress");
        });
        ServeRequest request = req("c-query-progress");
        request.setStream(false);
        request.setMetadata(Map.of("runtime.parentTaskId", "parent-query-progress"));

        QueryResponse response = orchestrator.query(request);

        assertThat(response.getResult()).isEqualTo(Map.of("content", "final"));
        verify(agentHandler, times(2)).query(any());
        verify(agentHandler, never()).streamQuery(any(), any());
    }

    @Test
    void localInterruptWithToolCallIdBypassesRemoteDispatch() {
        Map<String, Object> interrupt = Map.of(
            "type", "__interaction__",
            "toolCallId", "call-local",
            "message", "question",
            "context", Map.of("_interrupt_kind", "ask_user"));
        doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, interrupt));
            observer.onComplete();
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        QueryStreamObserver observer = mock(QueryStreamObserver.class);

        orchestrator.streamQuery(req("c-local-interrupt"), observer);

        verify(observer).onNext(argThat(chunk -> QueryChunk.TYPE_INTERRUPT.equals(chunk.getType())
            && interrupt.equals(chunk.getData())));
        verify(observer).onComplete();
        verify(a2aClient, never()).callOutcome(any(), any());
    }

    @Test
    void remoteInterruptWithoutToolCallIdIsRejected() {
        doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, Map.of(
                "type", "__interaction__",
                "message", "legacy remote request",
                "context", Map.of("_interrupt_kind", "a2a_delegate", "agentName", "legacy-agent"))));
            observer.onComplete();
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        QueryStreamObserver observer = mock(QueryStreamObserver.class);

        orchestrator.streamQuery(req("c-missing-tool-call-id"), observer);

        verify(observer).onError(argThat(error -> error instanceof IllegalArgumentException
            && error.getMessage().contains("CORE_INTERRUPT_CORRELATION_MISSING")));
        verify(a2aClient, never()).callOutcome(any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void remoteBatchFansOutAndResumesCoreWithCompleteResults() {
        taskStore = new InMemoryTaskStore();
        orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore, a2aClient, streamRegistry,
            "test-agent", 16, 256, 30);
        when(a2aClient.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            assertThat(call.isCallerStreaming()).isTrue();
            String id = call.message().substring("message-".length());
            return CompletableFuture.completedFuture(new RemoteCallOutcome(
                "remote-" + id,
                TaskState.TASK_STATE_COMPLETED,
                "COMPLETED",
                "result-" + id,
                null));
        });
        AtomicInteger localRuns = new AtomicInteger();
        doAnswer(invocation -> {
            ServeRequest request = invocation.getArgument(0);
            QueryStreamObserver observer = invocation.getArgument(1);
            if (localRuns.getAndIncrement() == 0) {
                observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, remoteBatch()));
            } else {
                Task readyShadow = taskStore.get("shadow:test-agent:parent-batch");
                assertThat(readyShadow).isNotNull();
                assertThat((Map<String, Object>) readyShadow.metadata().get("_remote_batch"))
                    .containsEntry("state", "READY_TO_RESUME");
                Map<String, Object> results = (Map<String, Object>) request.getMetadata()
                    .get("runtime.remoteToolResults");
                assertThat(results).containsOnly(
                    Map.entry("call-a", "result-call-a"),
                    Map.entry("call-b", "result-call-b"),
                    Map.entry("call-c", "result-call-c"));
                observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "final"));
            }
            observer.onComplete();
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        QueryStreamObserver observer = mock(QueryStreamObserver.class);
        ServeRequest request = req("c-batch");
        request.setModelName("b");
        request.setMetadata(Map.of("runtime.parentTaskId", "parent-batch"));

        orchestrator.streamQuery(request, observer);

        verify(a2aClient, times(3)).callOutcome(any(), any());
        assertThat(localRuns.get()).isEqualTo(2);
        assertModelSelectionPreserved(agentHandler);
        assertThat(taskStore.get("shadow:test-agent:parent-batch")).isNull();
        verify(observer).onComplete();
    }

    private static void assertModelSelectionPreserved(AgentHandler handler) {
        var resumedRequests = org.mockito.ArgumentCaptor.forClass(ServeRequest.class);
        verify(handler, times(2)).streamQuery(resumedRequests.capture(), any());
        assertThat(resumedRequests.getAllValues()).allSatisfy(value -> assertThat(value.getModelName()).isEqualTo("b"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void resumeFalseStreamingReturnsRemoteAnswerWithoutReInvokingAgent() {
        taskStore = new InMemoryTaskStore();
        orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore, a2aClient, streamRegistry,
            "test-agent", 16, 256, 30);
        when(a2aClient.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            return CompletableFuture.completedFuture(new RemoteCallOutcome(
                "remote-" + call.agentName(),
                TaskState.TASK_STATE_COMPLETED,
                "COMPLETED",
                "intent-answer",
                null));
        });
        AtomicInteger localRuns = new AtomicInteger();
        doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            if (localRuns.getAndIncrement() == 0) {
                observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, Map.of(
                    "type", "__interaction__",
                    "toolCallId", "call-intent",
                    "toolName", "intent-tool",
                    "message", "go",
                    "context", Map.of("_interrupt_kind", "a2a_delegate", "agentName", "intent-agent",
                        "resume", false))));
            }
            observer.onComplete();
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        QueryStreamObserver observer = mock(QueryStreamObserver.class);
        ServeRequest request = req("c-intent");
        request.setMetadata(Map.of("runtime.parentTaskId", "parent-intent"));

        orchestrator.streamQuery(request, observer);

        assertThat(localRuns.get()).isEqualTo(1);
        verify(a2aClient, times(1)).callOutcome(any(), any());
        verify(observer).onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "intent-answer"));
        verify(observer).onComplete();
        verify(observer, never()).onNext(argThat(chunk -> chunk != null
            && QueryChunk.TYPE_INTERRUPT.equals(chunk.getType())));
        assertThat(taskStore.get("shadow:test-agent:parent-intent")).isNull();
    }

    @Test
    void resumeFalseReturnsRemoteAnswerWithoutReInvokingAgent() {
        taskStore = new InMemoryTaskStore();
        orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore, a2aClient, streamRegistry,
            "test-agent", 16, 256, 30);
        when(a2aClient.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            return CompletableFuture.completedFuture(new RemoteCallOutcome(
                "remote-" + call.agentName(),
                TaskState.TASK_STATE_COMPLETED,
                "COMPLETED",
                "intent-answer",
                null));
        });
        AtomicInteger localRuns = new AtomicInteger();
        when(agentHandler.query(any())).thenAnswer(invocation -> {
            if (localRuns.getAndIncrement() == 0) {
                return new QueryResponse(Map.of(
                    "_interrupt", Map.of(
                        "type", "__interaction__",
                        "toolCallId", "call-intent",
                        "toolName", "intent-tool",
                        "message", "go",
                        "context", Map.of("_interrupt_kind", "a2a_delegate", "agentName", "intent-agent",
                            "resume", false))),
                    "c-intent-query");
            }
            throw new IllegalStateException("agent must not be re-invoked when resume=false");
        });
        ServeRequest request = req("c-intent-query");
        request.setStream(false);
        request.setMetadata(Map.of("runtime.parentTaskId", "parent-intent-query"));

        QueryResponse response = orchestrator.query(request);

        assertThat(localRuns.get()).isEqualTo(1);
        assertThat(response.getResult()).isInstanceOf(Map.class);
        Map<String, Object> result = (Map<String, Object>) response.getResult();
        assertThat(result.get("role")).isEqualTo("assistant");
        assertThat(result.get("content")).isEqualTo("intent-answer");
        assertThat(result.get("_interrupt")).isNull();
        assertThat(taskStore.get("shadow:test-agent:parent-intent-query")).isNull();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @SuppressWarnings("unchecked")
    void commitPhaseFailureFlowsThroughBatchResolution(boolean isResume) {
        taskStore = new InMemoryTaskStore();
        orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore, a2aClient, streamRegistry,
                "test-agent", 16, 256, 30);
        when(a2aClient.callOutcome(any(), any())).thenAnswer(invocation -> CompletableFuture.completedFuture(
                new RemoteCallOutcome(null, TaskState.TASK_STATE_FAILED, "REMOTE_UNAVAILABLE", "submit failed",
                        null)));
        AtomicInteger localRuns = new AtomicInteger();
        List<ServeRequest> resumedRequests = new ArrayList<>();
        doAnswer(invocation -> {
            ServeRequest current = invocation.getArgument(0);
            QueryStreamObserver observer = invocation.getArgument(1);
            if (localRuns.getAndIncrement() == 0) {
                observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, Map.of(
                        "type", "__interaction__",
                        "toolCallId", "call-1",
                        "toolName", "a2a_delegate",
                        "message", "go",
                        "context", Map.of("_interrupt_kind", "a2a_delegate", "agentName", "remote-agent",
                                "resume", isResume))));
            } else {
                resumedRequests.add(current);
            }
            observer.onComplete();
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        QueryStreamObserver observer = mock(QueryStreamObserver.class);
        ServeRequest request = req("c-commit-fail");
        request.setMetadata(Map.of("runtime.parentTaskId", "parent-commit-fail"));

        orchestrator.streamQuery(request, observer);

        verify(observer, never()).onError(any());
        verify(observer).onComplete();
        if (isResume) {
            assertThat(resumedRequests).hasSize(1);
            Map<String, Object> results = (Map<String, Object>) resumedRequests.get(0).getMetadata()
                    .get("runtime.remoteToolResults");
            assertThat((Map<String, Object>) results.get("call-1")).containsEntry("ok", false)
                    .containsEntry("code", "REMOTE_UNAVAILABLE");
        } else {
            assertThat(resumedRequests).isEmpty();
            verify(observer).onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, ""));
        }
    }

    @Test
    void mixedResumeFlagsInBatchAreRejected() {
        taskStore = new InMemoryTaskStore();
        orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore, a2aClient, streamRegistry,
            "test-agent", 16, 256, 30);
        List<Map<String, Object>> items = List.of(
            Map.of(
                "toolCallId", "call-keep",
                "toolName", "tool-keep",
                "message", "go",
                "context", Map.of("_interrupt_kind", "a2a_delegate", "agentName", "agent-a", "resume", true)),
            Map.of(
                "toolCallId", "call-intent",
                "toolName", "tool-intent",
                "message", "go",
                "context", Map.of("_interrupt_kind", "a2a_delegate", "agentName", "agent-b", "resume", false)));
        doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, Map.of("items", items)));
            observer.onComplete();
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        QueryStreamObserver observer = mock(QueryStreamObserver.class);
        ServeRequest request = req("c-mixed");
        request.setMetadata(Map.of("runtime.parentTaskId", "parent-mixed"));

        orchestrator.streamQuery(request, observer);

        verify(observer).onError(argThat(error ->
            error instanceof IllegalArgumentException
                && "CORE_INTERRUPT_RESUME_MIXED_UNSUPPORTED".equals(error.getMessage())));
        verify(a2aClient, never()).callOutcome(any(), any());
    }

    @Test
    void coreResumeFailureKeepsReadyShadowForRetry() {
        taskStore = new InMemoryTaskStore();
        orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore, a2aClient, streamRegistry,
            "test-agent", 16, 256, 30);
        when(a2aClient.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            String id = call.message().substring("message-".length());
            return CompletableFuture.completedFuture(new RemoteCallOutcome(
                "remote-" + id, TaskState.TASK_STATE_COMPLETED, "COMPLETED", "result-" + id, null));
        });
        AtomicInteger localRuns = new AtomicInteger();
        doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            if (localRuns.getAndIncrement() == 0) {
                observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, remoteBatch()));
                observer.onComplete();
            } else {
                observer.onError(new IllegalStateException("core resume failed"));
            }
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        ServeRequest request = req("c-batch-failure");
        request.setMetadata(Map.of("runtime.parentTaskId", "parent-batch-failure"));

        orchestrator.streamQuery(request, mock(QueryStreamObserver.class));

        Task readyShadow = taskStore.get("shadow:test-agent:parent-batch-failure");
        assertThat(readyShadow).isNotNull();
        @SuppressWarnings("unchecked") Map<String, Object> snapshot =
            (Map<String, Object>) readyShadow.metadata().get("_remote_batch");
        assertThat(snapshot).containsEntry("state", "READY_TO_RESUME");
    }

    @Test
    void shadowCleanupFailureStopsBeforeHandlingCapturedNextInterrupt() {
        taskStore = spy(new InMemoryTaskStore());
        orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore, a2aClient, streamRegistry,
            "test-agent", 16, 256, 30);
        when(a2aClient.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            return CompletableFuture.completedFuture(new RemoteCallOutcome(
                "remote-task", TaskState.TASK_STATE_COMPLETED, "COMPLETED", "result-" + call.message(), null));
        });
        AtomicInteger localRuns = new AtomicInteger();
        doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            if (localRuns.getAndIncrement() == 0) {
                observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, remoteBatch()));
                observer.onComplete();
            } else {
                observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, remoteBatch()));
                try {
                    observer.onComplete();
                } catch (IllegalStateException ex) {
                    observer.onNext(new QueryChunk(QueryChunk.TYPE_ERROR, Map.of("error", ex.getMessage())));
                    observer.onError(ex);
                }
            }
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        doThrow(new IllegalStateException("shadow delete failed"))
            .when(taskStore).delete("shadow:test-agent:parent-cleanup-failure");
        ServeRequest request = req("c-cleanup-failure");
        request.setMetadata(Map.of("runtime.parentTaskId", "parent-cleanup-failure"));

        QueryStreamObserver observer = mock(QueryStreamObserver.class);
        orchestrator.streamQuery(request, observer);

        assertThat(localRuns.get()).isEqualTo(2);
        assertThat(taskStore.get("shadow:test-agent:parent-cleanup-failure")).isNotNull();
        verify(observer, times(1)).onError(any());
    }

    @Test
    void duplicateStreamingResumeReportsInFlightConflict() throws Exception {
        taskStore = new InMemoryTaskStore();
        orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore, a2aClient, streamRegistry,
            "test-agent", 16, 256, 30);
        when(a2aClient.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            return CompletableFuture.completedFuture(new RemoteCallOutcome(
                "remote-task", TaskState.TASK_STATE_COMPLETED, "COMPLETED", "result-" + call.message(), null));
        });
        CountDownLatch resumeEntered = new CountDownLatch(1);
        CountDownLatch allowResume = new CountDownLatch(1);
        AtomicInteger localRuns = new AtomicInteger();
        doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            if (localRuns.getAndIncrement() == 0) {
                observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, remoteBatch()));
                observer.onComplete();
            } else {
                resumeEntered.countDown();
                assertThat(allowResume.await(5, TimeUnit.SECONDS)).isTrue();
                observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "final"));
                observer.onComplete();
            }
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        ServeRequest request = req("c-duplicate-resume");
        request.setMetadata(Map.of("runtime.parentTaskId", "parent-duplicate-resume"));
        QueryStreamObserver secondObserver = mock(QueryStreamObserver.class);

        CompletableFuture<Void> first = CompletableFuture.runAsync(
            () -> orchestrator.streamQuery(request, mock(QueryStreamObserver.class)));
        assertThat(resumeEntered.await(5, TimeUnit.SECONDS)).isTrue();
        orchestrator.streamQuery(request, secondObserver);
        allowResume.countDown();
        first.get(5, TimeUnit.SECONDS);

        assertThat(localRuns.get()).isEqualTo(2);
        verify(secondObserver).onError(argThat(error -> error instanceof IllegalStateException
            && error.getMessage().contains("REMOTE_BATCH_CORE_RESUME_IN_FLIGHT")));
    }

    @Test
    void duplicateQueryResumeReportsInFlightConflict() throws Exception {
        taskStore = new InMemoryTaskStore();
        orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore, a2aClient, streamRegistry,
            "test-agent", 16, 256, 30);
        when(a2aClient.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            return CompletableFuture.completedFuture(new RemoteCallOutcome(
                "remote-task", TaskState.TASK_STATE_COMPLETED, "COMPLETED", "result-" + call.message(), null));
        });
        CountDownLatch resumeEntered = new CountDownLatch(1);
        CountDownLatch allowResume = new CountDownLatch(1);
        AtomicInteger localRuns = new AtomicInteger();
        when(agentHandler.query(any())).thenAnswer(invocation -> {
            int run = localRuns.getAndIncrement();
            if (run == 0) {
                return new QueryResponse(Map.of("_interrupt", remoteBatch()), "c-duplicate-query-resume");
            }
            resumeEntered.countDown();
            assertThat(allowResume.await(5, TimeUnit.SECONDS)).isTrue();
            return new QueryResponse(Map.of("content", "final"), "c-duplicate-query-resume");
        });
        ServeRequest request = req("c-duplicate-query-resume");
        request.setMetadata(Map.of("runtime.parentTaskId", "parent-duplicate-query-resume"));

        CompletableFuture<QueryResponse> first = CompletableFuture.supplyAsync(() -> orchestrator.query(request));
        assertThat(resumeEntered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() -> orchestrator.query(request))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("REMOTE_BATCH_CORE_RESUME_IN_FLIGHT");
        allowResume.countDown();
        assertThat(first.get(5, TimeUnit.SECONDS).getResult()).isEqualTo(Map.of("content", "final"));
        assertThat(localRuns.get()).isEqualTo(2);
    }

    @Test
    void synchronousCoreResumeFailureReleasesClaimForRetry() {
        taskStore = new InMemoryTaskStore();
        orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore, a2aClient, streamRegistry,
            "test-agent", 16, 256, 30);
        when(a2aClient.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            return CompletableFuture.completedFuture(new RemoteCallOutcome(
                "remote-task", TaskState.TASK_STATE_COMPLETED, "COMPLETED", "result-" + call.message(), null));
        });
        AtomicInteger localRuns = new AtomicInteger();
        doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            int run = localRuns.getAndIncrement();
            if (run == 0) {
                observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, remoteBatch()));
                observer.onComplete();
            } else if (run == 1) {
                throw new IllegalStateException("synchronous core failure");
            } else {
                observer.onComplete();
            }
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        ServeRequest request = req("c-sync-core-failure");
        request.setMetadata(Map.of("runtime.parentTaskId", "parent-sync-core-failure"));

        assertThatThrownBy(() -> orchestrator.streamQuery(request, mock(QueryStreamObserver.class)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("synchronous core failure");
        orchestrator.streamQuery(request, mock(QueryStreamObserver.class));

        assertThat(localRuns.get()).isEqualTo(3);
        assertThat(taskStore.get("shadow:test-agent:parent-sync-core-failure")).isNull();
    }

    @Test
    void cancelledRequestAfterReadyResultReleasesClaimForRetry() {
        taskStore = new InMemoryTaskStore();
        orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore, a2aClient, streamRegistry,
            "test-agent", 16, 256, 30);
        AtomicInteger remoteCalls = new AtomicInteger();
        when(a2aClient.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            remoteCalls.incrementAndGet();
            return CompletableFuture.completedFuture(new RemoteCallOutcome(
                "remote-task", TaskState.TASK_STATE_COMPLETED, "COMPLETED", "result-" + call.message(), null));
        });
        AtomicInteger localRuns = new AtomicInteger();
        doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            if (localRuns.getAndIncrement() == 0) {
                observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, remoteBatch()));
            }
            observer.onComplete();
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        QueryStreamObserver cancellingObserver = new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
            }

            @Override
            public void onComplete() {
            }

            @Override
            public void onError(Throwable error) {
            }

            @Override
            public boolean isCancelled() {
                return remoteCalls.get() == 3;
            }
        };
        ServeRequest request = req("c-cancelled-ready");
        request.setMetadata(Map.of("runtime.parentTaskId", "parent-cancelled-ready"));

        orchestrator.streamQuery(request, cancellingObserver);
        orchestrator.streamQuery(request, mock(QueryStreamObserver.class));

        assertThat(localRuns.get()).isEqualTo(2);
        assertThat(taskStore.get("shadow:test-agent:parent-cancelled-ready")).isNull();
    }

    @Test
    void interruptWithoutA2aInterruptChunkDoesNotCreateShadowTask() {
        when(taskStore.list(any())).thenReturn(new ListTasksResult(List.of()));
        doAnswer(inv -> {
            QueryStreamObserver obs = inv.getArgument(1);
            obs.onNext(new QueryChunk("chunk", "normal data"));
            obs.onComplete();
            return null;
        }).when(agentHandler).streamQuery(any(), any());

        orchestrator.streamQuery(req("c-normal"), mock(QueryStreamObserver.class));

        verify(taskStore, never()).save(any(), anyBoolean());
    }
    @Test
    void noPendingTaskDelegatesToAgent() {
        when(taskStore.list(any())).thenReturn(new ListTasksResult(List.of()));

        doAnswer(inv -> {
            QueryStreamObserver obs = inv.getArgument(1);
            obs.onComplete();
            return null;
        }).when(agentHandler).streamQuery(any(), any());

        orchestrator.streamQuery(req("c-clean"), mock(QueryStreamObserver.class));

        verify(agentHandler).streamQuery(any(), any());
    }

    @Test
    void resetConversationCleansTaskStore() {
        when(taskStore.list(any())).thenReturn(new ListTasksResult(List.of(
            Task.builder().id("t1").contextId("c-reset").status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).build(),
            Task.builder()
                .id("t2")
                .contextId("c-reset")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .build())));

        orchestrator.resetConversation("c-reset");

        verify(agentHandler).clearSession("c-reset");
        verify(taskStore).delete("t1");
        verify(taskStore).delete("t2");
    }

    @Test
    void resetWithNoTasksCleansOnlySession() {
        when(taskStore.list(any())).thenReturn(new ListTasksResult(List.of()));

        orchestrator.resetConversation("c-empty");

        verify(agentHandler).clearSession("c-empty");
        verify(taskStore, never()).delete(any());
    }

    @ParameterizedTest
    @MethodSource("resetTaskCounts")
    void resetConversationCleansEveryPage(int taskCount) {
        taskStore = new InMemoryTaskStore();
        orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore, a2aClient, streamRegistry,
                "test-agent", 16, 256, 30);
        for (int index = 0; index < taskCount; index++) {
            taskStore.save(Task.builder().id("reset-task-" + index).contextId("c-reset")
                    .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).build(), true);
        }
        Task unrelated = Task.builder().id("unrelated").contextId("c-other")
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).build();
        taskStore.save(unrelated, true);

        orchestrator.resetConversation("c-reset");

        for (int index = 0; index < taskCount; index++) {
            assertThat(taskStore.get("reset-task-" + index)).as("task %s", index).isNull();
        }
        assertThat(taskStore.get("unrelated")).isEqualTo(unrelated);
        orchestrator.resetConversation("c-reset");
        assertThat(taskStore.get("unrelated")).isEqualTo(unrelated);
        verify(streamRegistry, times(2)).cancel("c-reset");
        verify(agentHandler, times(2)).clearSession("c-reset");
    }

    @Test
    void resetCollectsAllPagesBeforeDeletingAndDeduplicatesIds() {
        Task parent = resetTask("parent");
        Task shadow = Task.builder().id("shadow:parent").contextId("c-reset")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED))
                .metadata(Map.of("_remote_batch", Map.of("parentTaskId", "parent"))).build();
        when(taskStore.list(any())).thenReturn(
                new ListTasksResult(List.of(parent), 2, 1, " opaque token "),
                new ListTasksResult(List.of(), 2, 0, "next"),
                new ListTasksResult(List.of(parent, shadow), 2, 2, null));

        orchestrator.resetConversation("c-reset");

        var order = inOrder(streamRegistry, agentHandler, taskStore);
        order.verify(streamRegistry).cancel("c-reset");
        order.verify(agentHandler).clearSession("c-reset");
        for (String token : Arrays.asList(null, " opaque token ", "next")) {
            order.verify(taskStore).list(ListTasksParams.builder().contextId("c-reset")
                    .pageToken(token).historyLength(0).includeArtifacts(false).build());
        }
        order.verify(taskStore).delete("parent");
        order.verify(taskStore).delete("shadow:parent");
        order.verifyNoMoreInteractions();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " \t"})
    void resetStopsOnBlankNextPageToken(String token) {
        when(taskStore.list(any())).thenReturn(new ListTasksResult(List.of(resetTask("t1")), 1, 1, token));

        orchestrator.resetConversation("c-reset");

        verify(taskStore).list(any());
        verify(taskStore).delete("t1");
    }

    @Test
    void resetRejectsCyclicTokensBeforeDeletingTasks() {
        when(taskStore.list(any())).thenReturn(
                new ListTasksResult(List.of(resetTask("t1")), 3, 1, "a"),
                new ListTasksResult(List.of(resetTask("t2")), 3, 1, "b"),
                new ListTasksResult(List.of(resetTask("t3")), 3, 1, "a"));

        assertThatThrownBy(() -> orchestrator.resetConversation("c-reset"))
                .isInstanceOf(TaskPersistenceException.class).hasMessageContaining("repeated a page token");

        verify(taskStore, times(3)).list(any());
        verify(taskStore, never()).delete(any());
    }

    @Test
    void resetPropagatesLaterPageFailureWithoutDeletingTasks() {
        TaskPersistenceException failure = new TaskPersistenceException("list failed");
        when(taskStore.list(any())).thenReturn(new ListTasksResult(List.of(resetTask("t1")), 2, 1, "next"))
                .thenThrow(failure);

        assertThatThrownBy(() -> orchestrator.resetConversation("c-reset")).isSameAs(failure);

        verify(taskStore, never()).delete(any());
        verify(streamRegistry).cancel("c-reset");
        verify(agentHandler).clearSession("c-reset");
    }

    @ParameterizedTest
    @ValueSource(strings = {"page", "tasks", "task", "null-id", "empty-id", "blank-id"})
    void resetRejectsInvalidPagesBeforeDeletingTasks(String invalidPart) {
        ListTasksResult invalidPage = invalidResetPage(invalidPart).orElse(null);
        when(taskStore.list(any())).thenReturn(
                new ListTasksResult(List.of(resetTask("valid")), 2, 1, "next"), invalidPage);

        assertThatThrownBy(() -> orchestrator.resetConversation("c-reset"))
                .isInstanceOf(TaskPersistenceException.class).hasMessageContaining("invalid");

        verify(taskStore, never()).delete(any());
    }

    @Test
    void resetPropagatesDeleteFailureAndStopsDeleting() {
        when(taskStore.list(any())).thenReturn(
                new ListTasksResult(List.of(resetTask("t1"), resetTask("t2"), resetTask("t3"))));
        TaskPersistenceException failure = new TaskPersistenceException("delete failed");
        doThrow(failure).when(taskStore).delete("t2");

        assertThatThrownBy(() -> orchestrator.resetConversation("c-reset")).isSameAs(failure);

        verify(taskStore).delete("t1");
        verify(taskStore).delete("t2");
        verify(taskStore, never()).delete("t3");
    }

    @Test
    void resetCleansAllPagesThroughWriteThrottlingDecorator() {
        int taskCount = 2 * ListTasksParams.builder().build().getEffectivePageSize() + 1;
        TaskStore delegate = new InMemoryTaskStore();
        taskStore = new WriteThrottlingTaskStore(delegate, Long.MAX_VALUE);
        orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore, a2aClient, streamRegistry,
                "test-agent", 16, 256, 30);
        for (int index = 0; index < taskCount; index++) {
            Task task = Task.builder().id("cached-" + index).contextId("c-reset")
                    .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).build();
            taskStore.save(task, true);
            taskStore.save(task, true);
        }

        orchestrator.resetConversation("c-reset");

        for (int index = 0; index < taskCount; index++) {
            assertThat(taskStore.get("cached-" + index)).isNull();
            assertThat(delegate.get("cached-" + index)).isNull();
        }
        assertThat(taskStore.list(ListTasksParams.builder().contextId("c-reset").build()).tasks()).isEmpty();
        assertThat(delegate.list(ListTasksParams.builder().contextId("c-reset").build()).tasks()).isEmpty();
    }

    private static IntStream resetTaskCounts() {
        int defaultPageSize = ListTasksParams.builder().build().getEffectivePageSize();
        return IntStream.of(0, defaultPageSize - 1, defaultPageSize, defaultPageSize + 1, 2 * defaultPageSize + 1);
    }

    private static Task resetTask(String id) {
        return Task.builder().id(id).contextId("c-reset")
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).build();
    }

    private static Optional<ListTasksResult> invalidResetPage(String invalidPart) {
        if ("page".equals(invalidPart)) {
            return Optional.empty();
        }
        ListTasksResult page = mock(ListTasksResult.class);
        if ("tasks".equals(invalidPart)) {
            when(page.tasks()).thenReturn(null);
            return Optional.of(page);
        }
        Task task = mock(Task.class);
        switch (invalidPart) {
            case "task" -> task = null;
            case "null-id" -> when(task.id()).thenReturn(null);
            case "empty-id" -> when(task.id()).thenReturn("");
            case "blank-id" -> when(task.id()).thenReturn(" \t");
            default -> throw new IllegalArgumentException("Unexpected invalid part: " + invalidPart);
        }
        when(page.tasks()).thenReturn(Arrays.asList(task));
        return Optional.of(page);
    }

    @Test
    void streamCompletionWaitsForTaskRelease() {
        Optional<Object> token = Optional.of(TASK_TOKEN);
        when(agentHandler.prepareTask(any())).thenReturn(token);
        List<String> events = new java.util.ArrayList<>();
        doAnswer(invocation -> {
            events.add("handler");
            QueryStreamObserver observer = invocation.getArgument(1);
            observer.onComplete(new QueryResponse(Map.of("content", "done"), "c-release-order"));
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        doAnswer(invocation -> {
            events.add("release");
            return null;
        }).when(agentHandler).completeTask(token);
        QueryStreamObserver observer = mock(QueryStreamObserver.class);
        doAnswer(invocation -> {
            events.add("done");
            return null;
        }).when(observer).onComplete(any(QueryResponse.class));

        orchestrator.streamQuery(req("c-release-order"), observer);

        assertThat(events).containsExactly("handler", "release", "done");
        verify(agentHandler).completeTask(token);
    }

    @Test
    void streamResumeReleasesOnceBeforeFinalCompletion() {
        taskStore = new InMemoryTaskStore();
        orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore, a2aClient, streamRegistry,
                "test-agent", 16, 256, 30);
        Optional<Object> token = Optional.of(TASK_TOKEN);
        when(agentHandler.prepareTask(any())).thenReturn(token);
        when(a2aClient.callOutcome(any(), any())).thenReturn(CompletableFuture.completedFuture(
                new RemoteCallOutcome("remote-task", TaskState.TASK_STATE_COMPLETED, "COMPLETED", "remote-done",
                        null, null, Map.of())));
        AtomicInteger releases = new AtomicInteger();
        AtomicInteger localRuns = new AtomicInteger();
        doAnswer(invocation -> {
            releases.incrementAndGet();
            return null;
        }).when(agentHandler).completeTask(token);
        doAnswer(invocation -> {
            assertThat(releases.get()).isZero();
            QueryStreamObserver observer = invocation.getArgument(1);
            if (localRuns.getAndIncrement() == 0) {
                observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, Map.of(
                        "type", "__interaction__", "toolCallId", "call-1", "toolName", "a2a_delegate",
                        "message", "go", "context", Map.of("_interrupt_kind", "a2a_delegate",
                                "agentName", "remote-agent"))));
                observer.onComplete();
            } else {
                observer.onComplete(new QueryResponse(Map.of("content", "done"), "c-release-resume"));
            }
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        QueryStreamObserver observer = mock(QueryStreamObserver.class);
        doAnswer(invocation -> {
            assertThat(releases.get()).isEqualTo(1);
            return null;
        }).when(observer).onComplete(any(QueryResponse.class));

        orchestrator.streamQuery(req("c-release-resume"), observer);

        assertThat(localRuns.get()).isEqualTo(2);
        verify(agentHandler).prepareTask(any());
        verify(agentHandler).completeTask(token);
        verify(observer).onComplete(any(QueryResponse.class));
        verify(observer, never()).onComplete();
        verify(observer, never()).onError(any());
    }

    @Test
    void streamQuery_prepareTaskThrows_unregistersAndCompletes() {
        ActiveStreamRegistry realRegistry = new ActiveStreamRegistry();
        A2AEnabledServeOrchestrator orchestratorWithRealRegistry = new A2AEnabledServeOrchestrator(agentHandler,
            taskStore, a2aClient, realRegistry, "test-agent", 16, 256, 30);
        doThrow(new IllegalStateException("conversation busy")).when(agentHandler).prepareTask(any());

        assertThatThrownBy(() -> orchestratorWithRealRegistry.streamQuery(req("c-busy-stream"),
            new QueryStreamObserver() {
                @Override
                public void onNext(QueryChunk c) {
                }

                @Override
                public void onComplete() {
                }

                @Override
                public void onError(Throwable e) {
                }

                @Override
                public boolean isCancelled() {
                    return false;
                }
            })).isInstanceOf(IllegalStateException.class);

        // The registered handle must be released even though prepareTask threw
        assertThat(realRegistry.activeCount()).isZero();
        // A task whose prepareTask failed never acquired resources: the finally
        // must pass an empty token so the handler cannot disturb another task.
        verify(agentHandler).completeTask(Optional.empty());
    }

    @Test
    void query_prepareTaskThrows_callsCompleteTask() {
        doThrow(new IllegalStateException("conversation busy")).when(agentHandler).prepareTask(any());

        assertThatThrownBy(() -> orchestrator.query(req("c-busy-query")))
                .isInstanceOf(IllegalStateException.class);

        verify(agentHandler).completeTask(Optional.empty());
    }

    @Test
    void query_prepareTaskSucceeds_passesTokenToCompleteTask() {
        when(agentHandler.prepareTask(any())).thenReturn(Optional.of(TASK_TOKEN));
        when(agentHandler.query(any())).thenReturn(new QueryResponse(Map.of("role", "assistant",
            "content", "done"), "c-token-stream"));

        orchestrator.query(req("c-token-stream"));

        // The token returned by prepareTask must round-trip to completeTask
        verify(agentHandler).completeTask(Optional.of(TASK_TOKEN));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void modelSelectionStaysLocalAcrossRepeatedDelegation(boolean isStreaming) {
        taskStore = new InMemoryTaskStore();
        orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore, a2aClient, streamRegistry,
                "test-agent", 16, 256, 30);
        List<RemoteCall> calls = new java.util.ArrayList<>();
        when(a2aClient.callOutcome(any(), any())).thenAnswer(invocation -> {
            calls.add(invocation.getArgument(0));
            return CompletableFuture.completedFuture(new RemoteCallOutcome("remote-a",
                    TaskState.TASK_STATE_COMPLETED, "COMPLETED", "result", null));
        });
        List<ServeRequest> localRequests = new java.util.ArrayList<>();
        stubMetadataAgent(localRequests);
        ServeRequest initial = metadataRequest(Map.of("model_name", "b", "trace", "keep"), isStreaming, "initial");
        initial.setModelName("b");

        runMetadataRequest(initial, isStreaming);

        assertThat(calls).hasSize(2).allSatisfy(call -> assertThat(call.metadata())
                .containsEntry("trace", "keep").doesNotContainKey("model_name"));
        assertThat(localRequests).hasSize(3)
                .allSatisfy(request -> assertThat(request.getModelName()).isEqualTo("b"));
        assertThat(localRequests.subList(1, 3)).allSatisfy(request ->
                assertThat(request.getMetadata()).doesNotContainKey("model_name"));

        runMetadataRequest(metadataRequest(Map.of(), isStreaming, "new request"), isStreaming);
        assertThat(localRequests.get(3).getModelName()).isNull();
    }

    @ParameterizedTest
    @CsvSource({"false, c", "true, c", "false,", "true,"})
    void parentMetadataSurvivesRepeatedDirectResumeAndNextDelegation(boolean isStreaming, String currentModel) {
        taskStore = new InMemoryTaskStore();
        orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore, a2aClient, streamRegistry,
                "test-agent", 16, 256, 30);
        Map<String, Object> parentMetadata = Map.of("header", Map.of("trace", "parent"),
                "body", Map.of("query", "original"), "parentOnly", List.of("one", "two"));
        java.util.List<RemoteCall> calls = new java.util.ArrayList<>();
        stubMetadataRemote(calls);
        java.util.List<ServeRequest> localRequests = new java.util.ArrayList<>();
        stubMetadataAgent(localRequests);

        ServeRequest initial = metadataRequest(parentMetadata, !isStreaming, "initial");
        initial.setModelName("b");
        runMetadataRequest(initial, isStreaming);
        ServeRequest second = metadataRequest(Map.of("header", Map.of("trace", "second"),
                "secondOnly", true), isStreaming, "answer-2");
        second.setModelName("a");
        runMetadataRequest(second, isStreaming);
        assertThat(localRequests).hasSize(1);
        restoreMetadataShadow(parentMetadata);
        ServeRequest third = metadataRequest(Map.of("body", Map.of("answer", "third"),
                "thirdOnly", true), isStreaming, "answer-3");
        third.setModelName(currentModel);
        third.getMetadata().put("runtime.remoteToolInputs", Map.of("call-a", "answer-3"));
        third.getMetadata().put("_interrupt", Map.of("message", "current interrupt"));
        runMetadataRequest(third, isStreaming);

        assertMetadataRoundTrip(calls, localRequests, parentMetadata, third, isStreaming);

        ServeRequest fresh = metadataRequest(Map.of("fresh", true), isStreaming, "new-local-input");
        runMetadataRequest(fresh, isStreaming);
        assertThat(localRequests.get(3).getMetadata()).containsEntry("fresh", true).doesNotContainKey("parentOnly");
        assertThat(localRequests.get(3).getModelName()).isNull();
    }

    private void stubMetadataRemote(List<RemoteCall> calls) {
        when(a2aClient.callOutcome(any(), any())).thenAnswer(invocation -> {
            calls.add(invocation.getArgument(0));
            boolean isWaiting = calls.size() < 3;
            return CompletableFuture.completedFuture(new RemoteCallOutcome("remote-a",
                    isWaiting ? TaskState.TASK_STATE_INPUT_REQUIRED : TaskState.TASK_STATE_COMPLETED,
                    isWaiting ? "INPUT_REQUIRED" : "COMPLETED", isWaiting ? null : "result", "answer?"));
        });
    }

    private void stubMetadataAgent(List<ServeRequest> localRequests) {
        java.util.function.Function<ServeRequest, QueryResponse> local = request -> {
            localRequests.add(request);
            if (localRequests.size() < 3) {
                return new QueryResponse(Map.of("_interrupt", Map.of("type", "__interaction__",
                        "toolCallId", "call-a", "message", "delegate", "context",
                        Map.of("_interrupt_kind", "a2a_delegate", "agentName", "remote"))), "metadata-context");
            }
            return new QueryResponse(Map.of("content", "done"), "metadata-context");
        };
        when(agentHandler.query(any())).thenAnswer(invocation -> local.apply(invocation.getArgument(0)));
        doAnswer(invocation -> {
            QueryResponse response = local.apply(invocation.getArgument(0));
            Map<?, ?> result = (Map<?, ?>) response.getResult();
            QueryStreamObserver observer = invocation.getArgument(1);
            observer.onNext(new QueryChunk(result.containsKey("_interrupt") ? QueryChunk.TYPE_INTERRUPT
                    : QueryChunk.TYPE_CHUNK, result.containsKey("_interrupt") ? result.get("_interrupt") : "done"));
            observer.onComplete();
            return null;
        }).when(agentHandler).streamQuery(any(), any());
    }

    private void restoreMetadataShadow(Map<String, Object> parentMetadata) {
        // Recreate the orchestrator and serialize the shadow, so recovery cannot rely on live batch references.
        Task shadow = taskStore.get("shadow:test-agent:metadata-parent");
        Map<?, ?> batch = (Map<?, ?>) shadow.metadata().get("_remote_batch");
        assertThat(((Map<?, ?>) batch.get("request")).get("metadata")).isEqualTo(parentMetadata);
        assertThat(((Map<?, ?>) batch.get("request")).get("modelName")).isEqualTo("a");
        Task restored = JsonUtil.OBJECT_MAPPER.fromJson(
                JsonUtil.OBJECT_MAPPER.toJson(shadow), Task.class);
        taskStore.save(restored, true);
        orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore, a2aClient, streamRegistry,
                "test-agent", 16, 256, 30);
    }

    private void assertMetadataRoundTrip(List<RemoteCall> calls, List<ServeRequest> localRequests,
            Map<String, Object> parentMetadata, ServeRequest third, boolean isStreaming) {
        assertThat(calls).hasSize(4);
        assertThat(calls).allSatisfy(call -> assertThat(call.metadata()).doesNotContainKey("model_name"));
        assertThat(calls.get(0).metadata()).containsAllEntriesOf(parentMetadata);
        assertThat(calls.get(1).metadata()).containsEntry("secondOnly", true).doesNotContainKey("parentOnly");
        assertThat(calls.get(2).metadata()).containsEntry("thirdOnly", true).doesNotContainKey("header");
        assertThat(calls.get(3).metadata()).containsAllEntriesOf(parentMetadata)
                .doesNotContainKeys("secondOnly", "thirdOnly", "runtime.remoteToolResults", "_interrupt");
        assertThat(calls.get(3).messageMetadata()).isEqualTo(Map.of("messageScope", "answer-3"));
        assertThat(calls.get(3).isCallerStreaming()).isEqualTo(isStreaming);
        assertThat(localRequests).hasSize(3);
        ServeRequest resumed = localRequests.get(1);
        // Supplemental HTTP requests select afresh, while internal delegation retains this round's selection.
        assertThat(localRequests.get(0).getModelName()).isEqualTo("b");
        assertThat(resumed.getModelName()).isEqualTo(third.getModelName());
        assertThat(localRequests.get(2).getModelName()).isEqualTo(third.getModelName());
        assertThat(resumed.getMetadata()).containsAllEntriesOf(parentMetadata)
                .containsEntry("runtime.parentTaskId", "metadata-parent")
                .containsEntry("runtime.remoteToolResults", Map.of("call-a", "result"))
                .containsEntry("_interrupt", third.getMetadata().get("_interrupt"))
                .containsKey("runtime.remoteBatchId")
                .doesNotContainKeys("runtime.remoteToolInputs", "thirdOnly", "secondOnly");
        assertThat(resumed.getMessages()).isEqualTo(third.getMessages());
        assertThat(resumed.isStream()).isEqualTo(isStreaming);
        assertThat(resumed.getUserId()).isEqualTo(third.getUserId());
        assertThat(resumed.getSpaceId()).isEqualTo(third.getSpaceId());
        assertThat(resumed.getTenantId()).isEqualTo(third.getTenantId());
        assertThat(taskStore.get("shadow:test-agent:metadata-parent")).isNull();
        assertThat(third.getMetadata()).containsKey("thirdOnly").doesNotContainKey("parentOnly");
    }

    private void runMetadataRequest(ServeRequest request, boolean isStreaming) {
        if (isStreaming) {
            QueryStreamObserver observer = mock(QueryStreamObserver.class);
            orchestrator.streamQuery(request, observer);
            verify(observer, never()).onError(any());
            verify(observer).onComplete();
        } else {
            orchestrator.query(request);
        }
    }

    private static ServeRequest metadataRequest(Map<String, Object> metadata, boolean isStreaming, String text) {
        ServeRequest request = req("metadata-context");
        request.setStream(isStreaming);
        request.setUserId("user-" + text);
        request.setSpaceId("space-" + text);
        request.setTenantId("tenant-" + text);
        request.setMessages(List.of(Map.of("role", "user", "content", text,
                "metadata", Map.of("messageScope", text))));
        request.setMetadata(new java.util.LinkedHashMap<>(metadata));
        request.getMetadata().put("runtime.parentTaskId", "metadata-parent");
        return request;
    }

    private static ServeRequest req(String convId) {
        ServeRequest r = new ServeRequest();
        r.setConversationId(convId);
        r.setStream(true);
        return r;
    }

    private static Map<String, Object> remoteBatch() {
        List<Map<String, Object>> items = List.of("call-a", "call-b", "call-c").stream()
            .map(id -> Map.<String, Object>of(
                "toolCallId", id,
                "toolName", "tool-" + id,
                "message", "message-" + id,
                "context", Map.of("_interrupt_kind", "a2a_delegate", "agentName", "agent-" + id)))
            .toList();
        return Map.of("batchId", "batch-1", "items", items);
    }

    private static Map<String, Object> mixedInterruptBatch() {
        return Map.of("message", "interaction batch", "items", List.of(
            Map.of(
                "type", "__interaction__",
                "toolCallId", "call-remote",
                "message", "remote request",
                "context", Map.of("_interrupt_kind", "a2a_delegate", "agentName", "remote-agent")),
            Map.of(
                "type", "__interaction__",
                "toolCallId", "call-local",
                "message", "local question",
                "context", Map.of("_interrupt_kind", "ask_user"))));
    }

    private static Map<String, Object> clientToolInterrupt(String toolCallId, String toolName) {
        return Map.of(
            "type", "__interaction__",
            "toolCallId", toolCallId,
            "toolName", toolName,
            "context", Map.of("_interrupt_kind", "client_tool"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void streamCleanupFailureStillUnregisters(boolean isCancelled) {
        ActiveStreamRegistry realRegistry = new ActiveStreamRegistry();
        A2AEnabledServeOrchestrator realOrchestrator = new A2AEnabledServeOrchestrator(agentHandler,
            taskStore, a2aClient, realRegistry, "test-agent", 16, 256, 30);
        Optional<Object> taskToken = Optional.of(new Object());
        when(agentHandler.prepareTask(any())).thenReturn(taskToken);
        IllegalStateException failure = new IllegalStateException("resource cleanup failed");
        doThrow(failure).when(agentHandler).completeTask(taskToken);
        doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            if (isCancelled) {
                realOrchestrator.cancelActive("cleanup-failure");
                assertThat(observer.isCancelled()).isTrue();
            }
            observer.onComplete();
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        QueryStreamObserver observer = mock(QueryStreamObserver.class);

        assertThatThrownBy(() -> realOrchestrator.streamQuery(req("cleanup-failure"), observer))
                .isSameAs(failure);
        assertThat(realRegistry.activeCount()).isZero();
        assertThat(realRegistry.awaitDrain(0L)).isTrue();
        verify(observer).onError(failure);
        verify(observer, times(1)).onError(any());
        verify(observer, never()).onComplete();
        verify(observer, never()).onComplete(any(QueryResponse.class));
    }

    @Test
    void streamCleanupFailureKeepsOriginalError() {
        Optional<Object> taskToken = Optional.of(TASK_TOKEN);
        when(agentHandler.prepareTask(any())).thenReturn(taskToken);
        IllegalStateException cleanupFailure = new IllegalStateException("resource cleanup failed");
        IllegalStateException originalFailure = new IllegalStateException("agent failed");
        doThrow(cleanupFailure).when(agentHandler).completeTask(taskToken);
        doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            observer.onError(originalFailure);
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        QueryStreamObserver observer = mock(QueryStreamObserver.class);

        assertThatThrownBy(() -> orchestrator.streamQuery(req("cleanup-original-error"), observer))
                .isSameAs(cleanupFailure);

        verify(observer).onError(originalFailure);
        verify(observer, times(1)).onError(any());
        verify(observer, never()).onComplete();
        verify(observer, never()).onComplete(any(QueryResponse.class));
    }

    @Test
    void streamCleanupFailureConvertsLateCompletion() {
        Optional<Object> taskToken = Optional.of(TASK_TOKEN);
        when(agentHandler.prepareTask(any())).thenReturn(taskToken);
        IllegalStateException failure = new IllegalStateException("resource cleanup failed");
        doThrow(failure).when(agentHandler).completeTask(taskToken);
        AtomicReference<QueryStreamObserver> agentObserver = new AtomicReference<>();
        doAnswer(invocation -> {
            agentObserver.set(invocation.getArgument(1));
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        QueryStreamObserver observer = mock(QueryStreamObserver.class);

        assertThatThrownBy(() -> orchestrator.streamQuery(req("cleanup-late-completion"), observer))
                .isSameAs(failure);
        agentObserver.get().onComplete();

        verify(observer).onError(failure);
        verify(observer, times(1)).onError(any());
        verify(observer, never()).onComplete();
        verify(observer, never()).onComplete(any(QueryResponse.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void streamCleanupFailureSurvivesTerminalCallbackFailure(boolean isOriginalError) {
        Optional<Object> taskToken = Optional.of(TASK_TOKEN);
        when(agentHandler.prepareTask(any())).thenReturn(taskToken);
        IllegalStateException cleanupFailure = new IllegalStateException("resource cleanup failed");
        IllegalStateException agentFailure = new IllegalStateException("agent failed");
        doThrow(cleanupFailure).when(agentHandler).completeTask(taskToken);
        doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            if (isOriginalError) {
                observer.onError(agentFailure);
            } else {
                observer.onComplete();
            }
            return null;
        }).when(agentHandler).streamQuery(any(), any());
        QueryStreamObserver observer = mock(QueryStreamObserver.class);
        IllegalStateException callbackFailure = new IllegalStateException("downstream callback failed");
        doThrow(callbackFailure).when(observer).onError(any());

        assertThatThrownBy(() -> orchestrator.streamQuery(req("cleanup-callback-failure"), observer))
                .isSameAs(cleanupFailure)
                .hasSuppressedException(callbackFailure);

        verify(observer).onError(isOriginalError ? agentFailure : cleanupFailure);
        verify(observer, times(1)).onError(any());
        verify(observer, never()).onComplete();
        verify(observer, never()).onComplete(any(QueryResponse.class));
    }
}
