/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.AdditionalAnswers.answerVoid;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.orchestrator.A2AEnabledServeOrchestrator;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncRoundSnapshot;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncRuntimeHooks;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionGate;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionListener;
import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.exception.AgentExecutionException;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.events.EventQueue;
import org.a2aproject.sdk.server.events.EventQueueClosedException;
import org.a2aproject.sdk.server.events.EventQueueItem;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.TaskManager;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

/**
 * Unit tests for {@link A2AAgentExecutor}.
 */
class A2AAgentExecutorTest {
    @Test
    void evictedWaitingTaskIsRecoveredFromStoreOnlyForItsOriginalIdentity() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        var adapter = requestAdapter(false, Map.of());
        adapter.toServeRequest(null).setSpaceId("space-a");
        var executor = new A2AAgentExecutor(orchestrator, adapter);
        when(orchestrator.query(any()))
                .thenReturn(new QueryResponse(Map.of("_interrupt", Map.of("message", "date?")), "ctx-1"));
        RequestContext initial = requestContext("task-1", "ctx-1", false);
        var queue = new CapturingEventQueue();
        executor.execute(initial, new AgentEmitter(initial, queue));
        var store = new org.a2aproject.sdk.server.tasks.InMemoryTaskStore();
        store.save(Task.builder().id("task-1").contextId("ctx-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED, inputRequiredMessage(queue), null)).build(),
                false);
        executor.setDeferredTaskStore(store);
        ServeRequest input = new ServeRequest();
        input.setConversationId("ctx-1");
        input.setSpaceId("space-a");
        input.setMessages(List.of(Map.of("role", "user", "content", "暂停")));
        executor.discardDeferredInput(input, "task-1");
        input.setSpaceId("space-b");
        assertThat(executor.deferInput(input, "wrong-space")).isEqualTo("NO_TARGET");
        input.setSpaceId("space-a");
        assertThat(executor.deferInput(input, "pause-after-eviction")).isEqualTo("ACCEPTED");
        assertThat(executor.hasDeferredInput(input, "task-1")).isTrue();
    }

    @Test
    void deferredInputCannotCrossSpaceBoundary() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        var adapter = requestAdapter(false, Map.of());
        adapter.toServeRequest(null).setSpaceId("space-a");
        var executor = new A2AAgentExecutor(orchestrator, adapter);
        when(orchestrator.query(any()))
                .thenReturn(new QueryResponse(Map.of("_interrupt", Map.of("message", "date?")), "ctx-1"));
        RequestContext initial = requestContext("task-1", "ctx-1", false);
        executor.execute(initial, new AgentEmitter(initial, new CapturingEventQueue()));
        ServeRequest input = new ServeRequest();
        input.setConversationId("ctx-1");
        input.setSpaceId("space-b");
        input.setMessages(List.of(Map.of("role", "user", "content", "暂停")));
        assertThat(executor.deferInput(input, "cross-space")).isEqualTo("NO_TARGET");
        input.setSpaceId("space-a");
        assertThat(executor.deferInput(input, "same-space")).isEqualTo("ACCEPTED");
    }

    @Test
    void idleInputDispatchesWithoutAnotherUserRequest() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        var executor = new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of()));
        when(orchestrator.query(any())).thenReturn(
                new QueryResponse(Map.of("_interrupt", Map.of("message", "date?")), "ctx-1"),
                new QueryResponse(Map.of("content", "paused"), "ctx-1"));
        RequestContext initial = requestContext("task-1", "ctx-1", false);
        var initialQueue = new CapturingEventQueue();
        executor.execute(initial, new AgentEmitter(initial, initialQueue));
        List<ServeRequest> dispatches = new ArrayList<>();
        executor.setDeferredDispatch(dispatches::add);
        ServeRequest input = new ServeRequest();
        input.setStream(false);
        input.setConversationId("ctx-1");
        input.setMessages(List.of(Map.of("role", "user", "content", "暂停")));
        assertThat(executor.deferInput(input, "m-pause")).isEqualTo("ACCEPTED");
        assertThat(dispatches).hasSize(1);
        // An idle accepted input can be retried after its dispatch budget expires.
        assertThat(executor.deferInput(input, "m-pause")).isEqualTo("DUPLICATE");
        assertThat(dispatches).hasSize(2);
        RequestContext resumed = requestContext("task-1", "ctx-1", false);
        when(resumed.getTask()).thenReturn(Task.builder().id("task-1").contextId("ctx-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED, inputRequiredMessage(initialQueue), null))
                .build());
        var resumedQueue = new CapturingEventQueue();
        executor.executeDeferred(resumed, dispatches.get(0), new AgentEmitter(resumed, resumedQueue));
        var capture = org.mockito.ArgumentCaptor.forClass(ServeRequest.class);
        verify(orchestrator, times(2)).query(capture.capture());
        assertThat(capture.getAllValues().get(1).lastUserQuery()).isEqualTo("暂停");
        assertThat(capture.getAllValues().get(1).getMetadata()).containsKey("_interrupt");
        assertThat(executor.hasDeferredInput(input, "task-1")).isFalse();
    }

    @Test
    void deferredTextWaitsForExclusiveExecution() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        var adapter = requestAdapter(false, Map.of());
        var executor = new A2AAgentExecutor(orchestrator, adapter);
        List<String> calls = new ArrayList<>();
        when(orchestrator.query(any())).thenAnswer(invocation -> {
            ServeRequest request = invocation.getArgument(0);
            calls.add(request.lastUserQuery());
            if (calls.size() == 1) {
                ServeRequest input = new ServeRequest();
                input.setConversationId("ctx-1");
                input.setMessages(List.of(Map.of("role", "user", "content", "暂停")));
                assertThat(executor.deferInput(input, "m-pause")).isEqualTo("ACCEPTED");
                assertThat(calls).hasSize(1);
                return new QueryResponse(Map.of("_interrupt", Map.of("message", "date?")), "ctx-1");
            }
            assertThat(request.getMetadata()).containsKey("_interrupt");
            return new QueryResponse(Map.of("content", "paused"), "ctx-1");
        });
        RequestContext context = requestContext("task-1", "ctx-1", false);
        var queue = new CapturingEventQueue();
        executor.execute(context, new AgentEmitter(context, queue));
        assertThat(calls).containsExactly("", "暂停");
        assertThat(queue.events).filteredOn(TaskStatusUpdateEvent.class::isInstance)
                .map(TaskStatusUpdateEvent.class::cast).map(event -> event.status().state())
                .contains(TaskState.TASK_STATE_COMPLETED).doesNotContain(TaskState.TASK_STATE_INPUT_REQUIRED);
    }

    @Test
    void deferredTextIsDiscardedWhenOriginalRoundCompletes() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        var executor = new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of()));
        when(orchestrator.query(any())).thenAnswer(invocation -> {
            ServeRequest input = new ServeRequest();
            input.setConversationId("ctx-1");
            input.setMessages(List.of(Map.of("role", "user", "content", "暂停")));
            assertThat(executor.deferInput(input, "m-pause")).isEqualTo("ACCEPTED");
            return new QueryResponse(Map.of("content", "done"), "ctx-1");
        });
        RequestContext context = requestContext("task-1", "ctx-1", false);
        executor.execute(context, new AgentEmitter(context, new CapturingEventQueue()));
        verify(orchestrator, times(1)).query(any());
    }

    @Test
    void terminalSignalsSuppressLateChunksErrorsAndResponseMetadata() {
        Map<String, TaskState> terminalStates = Map.of(QueryChunk.TYPE_CANCEL, TaskState.TASK_STATE_CANCELED,
                QueryChunk.TYPE_ERROR, TaskState.TASK_STATE_FAILED, QueryChunk.TYPE_INTERRUPT,
                TaskState.TASK_STATE_INPUT_REQUIRED);
        for (Map.Entry<String, TaskState> terminal : terminalStates.entrySet()) {
            ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
            doAnswer(answerVoid((ServeRequest request, QueryStreamObserver observer) -> {
                observer.onNext(new QueryChunk(terminal.getKey(), Map.of("message", "stopped")));
                observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK,
                        Map.of("type", "answer", "index", 0, "payload", Map.of("output", "late"))));
                observer.onError(new IllegalStateException("late failure"));
                observer.onComplete(new QueryResponse(null, "ctx-1", Map.of("leadOut", "not-final")));
            })).when(orchestrator).streamQuery(any(), any());
            RequestContext context = requestContext("task-1", "ctx-1", true);
            CapturingEventQueue queue = new CapturingEventQueue();

            new A2AAgentExecutor(orchestrator, requestAdapter(true, Map.of())).execute(context,
                    new AgentEmitter(context, queue));

            assertThat(queue.events).noneMatch(TaskArtifactUpdateEvent.class::isInstance);
            List<TaskStatusUpdateEvent> statuses = queue.events.stream().filter(TaskStatusUpdateEvent.class::isInstance)
                    .map(TaskStatusUpdateEvent.class::cast).toList();
            assertThat(statuses).extracting(event -> event.status().state()).contains(terminal.getValue())
                    .doesNotContain(TaskState.TASK_STATE_COMPLETED);
            assertThat(statuses).allSatisfy(event -> {
                if (event.metadata() != null) {
                    assertThat(event.metadata()).doesNotContainKey(A2aPartContent.RESPONSE_METADATA);
                }
            });
        }
    }

    @Test
    void cancelTaskClosesAsyncBatchStateForCancelledTask() {
        A2AEnabledServeOrchestrator orchestrator = mock(A2AEnabledServeOrchestrator.class);
        when(orchestrator.query(any())).thenReturn(
                new QueryResponse(Map.of("_cancel", Map.of("reason", "cancelled")), "ctx-1"));
        RequestContext context = requestContext("task-1", "ctx-1", false);

        new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of())).execute(context,
                new AgentEmitter(context, new CapturingEventQueue()));

        verify(orchestrator).closeAsyncBatchForTask("task-1");
    }

    @Test
    void cancelClosesAsyncBatchStateForCancelledTask() {
        A2AEnabledServeOrchestrator orchestrator = mock(A2AEnabledServeOrchestrator.class);
        RequestContext context = requestContext("task-1", "ctx-1", false);

        new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of())).cancel(context, mock(AgentEmitter.class));

        verify(orchestrator).closeAsyncBatchForTask("task-1");
    }

    @Test
    void syncExecutionCancellationSuppressesResponseMetadata() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenReturn(new QueryResponse(Map.of("_cancel", Map.of("reason", "cancelled")),
                "ctx-1", Map.of("leadOut", "not-final")));
        RequestContext context = requestContext("task-1", "ctx-1", false);
        CapturingEventQueue queue = new CapturingEventQueue();

        new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of())).execute(context,
                new AgentEmitter(context, queue));

        assertThat(queue.events).noneMatch(TaskArtifactUpdateEvent.class::isInstance);
        assertThat(queue.events.stream().filter(TaskStatusUpdateEvent.class::isInstance)
                .map(TaskStatusUpdateEvent.class::cast).map(event -> event.status().state()))
                .contains(TaskState.TASK_STATE_CANCELED).doesNotContain(TaskState.TASK_STATE_COMPLETED);
    }

    @Test
    void cancellationBeforeCompletionSuppressesResponseMetadata() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        RequestContext context = requestContext("task-1", "ctx-1", true);
        CapturingEventQueue queue = new CapturingEventQueue();
        AgentEmitter emitter = new AgentEmitter(context, queue);
        A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator, requestAdapter(true, Map.of()));
        doAnswer(answerVoid((ServeRequest request, QueryStreamObserver observer) -> {
            executor.cancel(context, emitter);
            observer.onComplete(new QueryResponse(null, "ctx-1", Map.of("leadOut", "cancelled")));
        })).when(orchestrator).streamQuery(any(), any());

        executor.execute(context, emitter);

        assertThat(queue.events).noneMatch(TaskArtifactUpdateEvent.class::isInstance);
        assertThat(queue.events.stream().filter(TaskStatusUpdateEvent.class::isInstance)
                .map(TaskStatusUpdateEvent.class::cast).map(event -> event.status().state()))
                .contains(TaskState.TASK_STATE_CANCELED).doesNotContain(TaskState.TASK_STATE_COMPLETED);
    }

    @Test
    void responseMetadataIsSeparateFromBusinessArtifactsAndCompletesOnce() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        Map<String, Object> metadata = Map.of("leadOut", List.of("service-next"));
        doAnswer(answerVoid((ServeRequest request, QueryStreamObserver observer) -> {
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK,
                    Map.of("type", "answer", "index", 0, "payload", Map.of("output", "done"))));
            observer.onComplete(new QueryResponse(null, "ctx-1", metadata));
            observer.onComplete();
            observer.onComplete(new QueryResponse(null, "ctx-1", metadata));
        })).when(orchestrator).streamQuery(any(), any());
        RequestContext context = requestContext("task-1", "ctx-1", true);
        CapturingEventQueue queue = new CapturingEventQueue();

        new A2AAgentExecutor(orchestrator, requestAdapter(true, Map.of())).execute(context,
                new AgentEmitter(context, queue));

        List<Artifact> artifacts = queue.events.stream().filter(TaskArtifactUpdateEvent.class::isInstance)
                .map(TaskArtifactUpdateEvent.class::cast).map(TaskArtifactUpdateEvent::artifact).toList();
        assertThat(artifacts).singleElement().satisfies(artifact -> assertThat(artifact.metadata())
                .containsEntry(A2aPartContent.TERMINAL_RESULT_METADATA, true));
        TaskStatusUpdateEvent completion = queue.events.stream().filter(TaskStatusUpdateEvent.class::isInstance)
                .map(TaskStatusUpdateEvent.class::cast)
                .filter(event -> event.status().state() == TaskState.TASK_STATE_COMPLETED).findFirst()
                .orElseThrow(() -> new AssertionError("No completed event in events: " + queue.events));
        assertThat(completion.metadata()).containsOnly(Map.entry(A2aPartContent.RESPONSE_METADATA, metadata));
        InMemoryTaskStore store = new InMemoryTaskStore();
        TaskManager taskManager = new TaskManager("task-1", "ctx-1", store, null);
        queue.events.forEach(event -> taskManager.process(event, false));
        Task task = store.get("task-1");
        assertThat(task.metadata()).containsEntry(A2aPartContent.RESPONSE_METADATA, metadata);
        assertThat(A2aPartContent.extractTaskResult(task)).isEqualTo("done");
        assertThat(A2aPartContent.extractTaskResponseMetadata(task)).isEqualTo(metadata);
        assertThat(queue.events.stream().filter(TaskStatusUpdateEvent.class::isInstance)
                .map(TaskStatusUpdateEvent.class::cast)
                .filter(event -> event.status().state() == TaskState.TASK_STATE_COMPLETED).count()).isEqualTo(1);
    }

    @Test
    void queryResponseMetadataIsSeparateFromTerminalBusinessResult() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        Map<String, Object> metadata = Map.of("leadOut", "next");
        when(orchestrator.query(any())).thenReturn(new QueryResponse(Map.of("content", "done"), "ctx-1", metadata));
        RequestContext context = requestContext("task-1", "ctx-1", false);
        CapturingEventQueue queue = new CapturingEventQueue();

        new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of())).execute(context,
                new AgentEmitter(context, queue));

        List<Artifact> artifacts = queue.events.stream().filter(TaskArtifactUpdateEvent.class::isInstance)
                .map(TaskArtifactUpdateEvent.class::cast).map(TaskArtifactUpdateEvent::artifact).toList();
        assertThat(artifacts).singleElement().satisfies(artifact -> assertThat(artifact.metadata())
                .containsEntry(A2aPartContent.TERMINAL_RESULT_METADATA, true));
        TaskStatusUpdateEvent completion = queue.events.stream().filter(TaskStatusUpdateEvent.class::isInstance)
                .map(TaskStatusUpdateEvent.class::cast)
                .filter(event -> event.status().state() == TaskState.TASK_STATE_COMPLETED).findFirst()
                .orElseThrow(() -> new AssertionError("No completed event in events: " + queue.events));
        assertThat(completion.metadata()).containsOnly(Map.entry(A2aPartContent.RESPONSE_METADATA, metadata));
    }

    @Test
    void unsuccessfulStreamDoesNotExportResponseMetadata() {
        for (String type : List.of(QueryChunk.TYPE_INTERRUPT, QueryChunk.TYPE_ERROR)) {
            ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
            doAnswer(answerVoid((ServeRequest request, QueryStreamObserver observer) -> {
                observer.onNext(new QueryChunk(type, Map.of("message", "stopped")));
                observer.onComplete(new QueryResponse(null, "ctx-1", Map.of("leadOut", "not-final")));
            })).when(orchestrator).streamQuery(any(), any());
            RequestContext context = requestContext("task-1", "ctx-1", true);
            CapturingEventQueue queue = new CapturingEventQueue();

            new A2AAgentExecutor(orchestrator, requestAdapter(true, Map.of())).execute(context,
                    new AgentEmitter(context, queue));

            assertThat(queue.events).noneMatch(TaskArtifactUpdateEvent.class::isInstance);
        }
    }

    @Test
    void blockingCallContextOverridesAdapterDefaultStreamFlag() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenReturn(new QueryResponse(Map.of("content", "done"), "ctx-1"));
        A2AProtocolAdapter adapter = requestAdapter(true, Map.of());
        RequestContext context = requestContext("task-1", "ctx-1", false);
        CapturingEventQueue queue = new CapturingEventQueue();

        new A2AAgentExecutor(orchestrator, adapter).execute(context, new AgentEmitter(context, queue));

        org.mockito.ArgumentCaptor<ServeRequest> request = org.mockito.ArgumentCaptor.forClass(ServeRequest.class);
        verify(orchestrator).query(request.capture());
        verify(orchestrator, never()).streamQuery(any(), any());
        assertThat(request.getValue().isStream()).isFalse();
    }

    @Test
    void streamingCallContextOverridesAdapterDefaultStreamFlag() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        doAnswer(answerVoid((ServeRequest request, QueryStreamObserver observer) -> observer.onComplete()))
                .when(orchestrator).streamQuery(any(), any());
        A2AProtocolAdapter adapter = requestAdapter(false, Map.of());
        RequestContext context = requestContext("task-1", "ctx-1", true);
        CapturingEventQueue queue = new CapturingEventQueue();

        new A2AAgentExecutor(orchestrator, adapter).execute(context, new AgentEmitter(context, queue));

        org.mockito.ArgumentCaptor<ServeRequest> request = org.mockito.ArgumentCaptor.forClass(ServeRequest.class);
        verify(orchestrator).streamQuery(request.capture(), any());
        verify(orchestrator, never()).query(any());
        assertThat(request.getValue().isStream()).isTrue();
    }

    @Test
    void nonStreamingA2aReturnsOnlyFinalQueryArtifact() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenReturn(new QueryResponse(Map.of("content", "done"), "ctx-1"));
        A2AProtocolAdapter adapter = requestAdapter(false, Map.of());
        RequestContext context = requestContext("task-1", "ctx-1", false);
        CapturingEventQueue queue = new CapturingEventQueue();

        new A2AAgentExecutor(orchestrator, adapter).execute(context, new AgentEmitter(context, queue));

        List<TaskArtifactUpdateEvent> artifacts = queue.events.stream()
                .filter(TaskArtifactUpdateEvent.class::isInstance).map(TaskArtifactUpdateEvent.class::cast).toList();
        List<String> texts = artifacts.stream().flatMap(event -> event.artifact().parts().stream())
                .filter(TextPart.class::isInstance).map(TextPart.class::cast).map(TextPart::text).toList();
        assertThat(texts).containsExactly("done");
        assertThat(artifacts).singleElement().satisfies(event -> assertThat(event.artifact().metadata())
                .containsEntry(A2aPartContent.TERMINAL_RESULT_METADATA, true));
        verify(orchestrator).query(any());
        verify(orchestrator, never()).streamQuery(any(), any());
    }

    @Test
    void streamingTerminalArtifactRetainsTerminalProvenance() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        doAnswer(answerVoid((ServeRequest request, QueryStreamObserver observer) -> {
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK,
                    Map.of("type", "llm_output", "index", 0, "payload", Map.of("content", "working"))));
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK,
                    Map.of("type", "answer", "index", 1, "payload", Map.of("output", "done"))));
            observer.onComplete();
        })).when(orchestrator).streamQuery(any(), any());
        A2AProtocolAdapter adapter = requestAdapter(true, Map.of());
        RequestContext context = requestContext("task-1", "ctx-1", true);
        CapturingEventQueue queue = new CapturingEventQueue();

        new A2AAgentExecutor(orchestrator, adapter).execute(context, new AgentEmitter(context, queue));

        List<TaskArtifactUpdateEvent> artifacts = queue.events.stream()
                .filter(TaskArtifactUpdateEvent.class::isInstance).map(TaskArtifactUpdateEvent.class::cast).toList();
        assertThat(artifacts).hasSize(2);
        assertThat(artifacts.get(0).artifact().metadata()).isNullOrEmpty();
        assertThat(artifacts.get(1).artifact().metadata()).containsEntry(A2aPartContent.TERMINAL_RESULT_METADATA, true)
                .doesNotContainKey("agentEvent");
    }

    @Test
    void remoteArtifactReparentingPreservesArtifactAndEventFields() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        Artifact artifact = Artifact.builder().artifactId("remote-artifact").name("original-name")
                .description("original-description").parts(new TextPart("remote-output"))
                .metadata(Map.of("business", "kept")).build();
        Map<String, Object> eventMetadata = Map.of("trace", "remote-event");
        doAnswer(answerVoid((ServeRequest request, QueryStreamObserver observer) -> {
            observer.onNext(new QueryChunk(QueryChunk.TYPE_REMOTE_AGENT_OUTPUT, new TaskArtifactUpdateEvent(
                    "remote-task", artifact, "remote-context", true, false, eventMetadata)));
            observer.onComplete();
        })).when(orchestrator).streamQuery(any(), any());
        RequestContext context = requestContext("parent-task", "parent-context", true);
        CapturingEventQueue queue = new CapturingEventQueue();

        new A2AAgentExecutor(orchestrator, requestAdapter(true, Map.of())).execute(context,
                new AgentEmitter(context, queue));

        List<TaskArtifactUpdateEvent> artifacts = queue.events.stream()
                .filter(TaskArtifactUpdateEvent.class::isInstance).map(TaskArtifactUpdateEvent.class::cast).toList();
        assertThat(artifacts).singleElement().satisfies(event -> {
            assertThat(event.taskId()).isEqualTo("parent-task");
            assertThat(event.contextId()).isEqualTo("parent-context");
            assertThat(event.artifact()).isSameAs(artifact);
            assertThat(event.append()).isTrue();
            assertThat(event.lastChunk()).isFalse();
            assertThat(event.metadata()).isEqualTo(eventMetadata);
        });
    }

    @Test
    void asyncWaitingRoundExitsOnlyAfterEventProcessedAndRoundReleased() {
        AsyncWaitingRound round = executeAsyncWaitingRound((queue, executor) -> { });
        verify(round.hooks(), never()).markWaitingPersisted(any(), any(), any());
        verify(round.hooks(), never()).markRoundExited(any(), any(), any());
        TaskStatusUpdateEvent waitingEvent = waitingStatusEvent();

        assertThat(round.executor().onWaitingEventProcessed("parent-1", waitingEvent)).isTrue();

        verify(round.hooks()).markWaitingPersisted("parent-1", "batch-1", "round-2");
        verify(round.hooks(), times(1)).markRoundExited("parent-1", "batch-1", "round-2");
        assertThat(round.executor().onWaitingEventProcessed("parent-1", waitingEvent)).isFalse();
        verify(round.hooks(), times(1)).markRoundExited("parent-1", "batch-1", "round-2");
    }

    @Test
    void asyncWaitingRoundRegisteredBeforePublishExitsOnRelease() {
        AtomicBoolean processedBeforeRelease = new AtomicBoolean();
        AsyncWaitingRound round = executeAsyncWaitingRound((queue, executor) ->
                queue.onClose = () -> processedBeforeRelease.set(
                        executor.onWaitingEventProcessed("parent-1", waitingStatusEvent())));

        assertThat(processedBeforeRelease).isTrue();
        verify(round.hooks()).markWaitingPersisted("parent-1", "batch-1", "round-2");
        verify(round.hooks(), times(1)).markRoundExited("parent-1", "batch-1", "round-2");
    }

    @Test
    void waitingStatusMessageOmitsExecutionRoundToken() {
        AsyncWaitingRound round = executeAsyncWaitingRound((queue, executor) -> { });

        Message statusMessage = inputRequiredMessage(round.queue());
        assertThat(statusMessage.metadata()).containsEntry("batchId", "batch-1")
                .doesNotContainKey("runtime.a2a.executionRoundId");
        assertThat(round.executor().onWaitingEventProcessed("parent-1", waitingStatusEvent())).isTrue();
        verify(round.hooks()).markWaitingPersisted("parent-1", "batch-1", "round-2");
        verify(round.hooks(), times(1)).markRoundExited("parent-1", "batch-1", "round-2");
    }

    @Test
    void waitingEventWithoutBatchIdMatchesUniqueWaitingRoundByTaskId() {
        AsyncWaitingRound round = executeAsyncWaitingRound((queue, executor) -> { });
        TaskStatusUpdateEvent event = TaskStatusUpdateEvent.builder().taskId("parent-1").contextId("ctx-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED,
                        Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("waiting"))
                                .metadata(Map.of()).build(),
                        null))
                .build();

        assertThat(round.executor().onWaitingEventProcessed("parent-1", event)).isTrue();

        verify(round.hooks()).markWaitingPersisted("parent-1", "batch-1", "round-2");
        verify(round.hooks(), times(1)).markRoundExited("parent-1", "batch-1", "round-2");
    }

    @Test
    void waitingEventForDifferentBatchDoesNotMatchWaitingRound() {
        AsyncWaitingRound round = executeAsyncWaitingRound((queue, executor) -> { });
        TaskStatusUpdateEvent event = TaskStatusUpdateEvent.builder().taskId("parent-1").contextId("ctx-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED,
                        Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("waiting"))
                                .metadata(Map.of("batchId", "other-batch")).build(),
                        null))
                .build();

        assertThat(round.executor().onWaitingEventProcessed("parent-1", event)).isFalse();

        verify(round.hooks(), never()).markWaitingPersisted(any(), any(), any());
        verify(round.hooks(), never()).markRoundExited(any(), any(), any());
    }

    @Test
    void deferredInputIsDiscardedForPureWaitParentTask() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenReturn(new QueryResponse(Map.of("_interrupt",
                Map.of("type", "__interaction__", "state", "waiting_remote", "batchId", "batch-1",
                        "message", "Remote agent is still running")), "ctx-1"));
        var executor = new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of()));
        RequestContext initial = requestContext("task-1", "ctx-1", false);
        var initialQueue = new CapturingEventQueue();
        executor.execute(initial, new AgentEmitter(initial, initialQueue));
        ServeRequest input = new ServeRequest();
        input.setConversationId("ctx-1");
        input.setStream(false);
        input.setMessages(List.of(Map.of("role", "user", "content", "ignored")));
        assertThat(executor.deferInput(input, "waiting-input")).isEqualTo("ACCEPTED");
        Task waiting = Task.builder().id("task-1").contextId("ctx-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED, inputRequiredMessage(initialQueue), null))
                .build();
        RequestContext deferred = requestContext("task-1", "ctx-1", false);
        when(deferred.getTask()).thenReturn(waiting);
        var deferredQueue = new CapturingEventQueue();

        executor.executeDeferred(deferred, input, new AgentEmitter(deferred, deferredQueue));

        verify(orchestrator, times(1)).query(any());
        assertThat(executor.hasDeferredInput(input, "task-1")).isFalse();
        assertThat(deferredQueue.events).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"DELEGATION_PENDING", "BUS_PENDING", "WAITING_REMOTE", "waiting_remote"})
    void pureWaitInterruptAliasesAreRejectedWhileAsyncEnabled(String state) {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        ServeRequest request = new ServeRequest();
        request.setConversationId("ctx-1");
        request.setStream(true);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("runtime.parentTaskId", "parent-1");
        metadata.put("_interrupt", Map.of("type", "__interaction__", "state", state, "batchId", "batch-1"));
        request.setMetadata(metadata);
        A2AProtocolAdapter adapter = mock(A2AProtocolAdapter.class);
        when(adapter.toServeRequest(any())).thenReturn(request);
        A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator, adapter);
        AsyncRuntimeHooks hooks = mock(AsyncRuntimeHooks.class);
        when(hooks.roundSnapshot("parent-1")).thenReturn(Optional.empty());
        executor.setAsyncHooks(hooks);
        executor.setAsyncDelegationEnabled(true);
        RequestContext context = requestContext("parent-1", "ctx-1", true, Map.of());
        Task parent = Task.builder().id("parent-1").contextId("ctx-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED,
                        Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("waiting"))
                                .metadata(Map.of("batchId", "batch-1", "_interrupt",
                                        Map.of("type", "__interaction__", "state", state, "batchId", "batch-1")))
                                .build(), null))
                .build();
        when(context.getTask()).thenReturn(parent);

        Throwable thrown = catchThrowable(() -> executor.execute(context, new AgentEmitter(context,
                new CapturingEventQueue())));

        assertThat(thrown).isInstanceOfSatisfying(A2AError.class,
                error -> assertThat(error.getDetails()).containsEntry("businessCode", "REMOTE_BATCH_WAITING_REMOTE"));
    }

    @Test
    void executePreAcquiredPermitReturnedOnAsyncRejectionBeforeAdoption() {
        ServeRequest request = new ServeRequest();
        request.setConversationId("ctx-1");
        request.setStream(true);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("runtime.parentTaskId", "parent-1");
        metadata.put("_interrupt", Map.of("type", "__interaction__", "state", "WAITING_REMOTE", "batchId",
                "batch-1"));
        request.setMetadata(metadata);
        A2AProtocolAdapter adapter = mock(A2AProtocolAdapter.class);
        when(adapter.toServeRequest(any())).thenReturn(request);
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        AdmissionReleaseCoordinator coordinator = releaseCoordinator(gate);
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator, adapter, gate, null, coordinator);
        AsyncRuntimeHooks hooks = mock(AsyncRuntimeHooks.class);
        when(hooks.roundSnapshot("parent-1")).thenReturn(Optional.empty());
        executor.setAsyncHooks(hooks);
        executor.setAsyncDelegationEnabled(true);
        Map<String, Object> state = new java.util.HashMap<>();
        state.put(A2AAgentExecutor.PRE_ACQUIRED_ADMISSION_KEY, Boolean.TRUE);
        RequestContext context = requestContext("parent-1", "ctx-1", true, state);
        Task parent = Task.builder().id("parent-1").contextId("ctx-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED,
                        Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("waiting"))
                                .metadata(Map.of("batchId", "batch-1", "_interrupt",
                                        Map.of("type", "__interaction__", "state", "WAITING_REMOTE", "batchId",
                                                "batch-1")))
                                .build(), null))
                .build();
        when(context.getTask()).thenReturn(parent);

        Throwable thrown = catchThrowable(() -> executor.execute(context, new AgentEmitter(context,
                new CapturingEventQueue())));

        assertThat(thrown).isInstanceOfSatisfying(A2AError.class,
                error -> assertThat(error.getDetails()).containsEntry("businessCode", "REMOTE_BATCH_WAITING_REMOTE"));
        verify(gate, never()).tryAcquire();
        verify(gate).release();
        assertThat(context.getCallContext().getState()).doesNotContainKey(A2AAgentExecutor.PRE_ACQUIRED_ADMISSION_KEY);
        verifyNoInteractions(orchestrator);
    }

    @Test
    void rejectedAsyncClassificationReleasesInputLease() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        ServeRequest request = new ServeRequest();
        request.setConversationId("ctx-1");
        request.setStream(true);
        request.setMetadata(new LinkedHashMap<>(Map.of("runtime.parentTaskId", "parent-1")));
        A2AProtocolAdapter adapter = mock(A2AProtocolAdapter.class);
        when(adapter.toServeRequest(any())).thenReturn(request);
        A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator, adapter);
        AsyncRuntimeHooks hooks = asyncWaitingRoundHooks(new AtomicReference<>("round-1"));
        when(hooks.roundSnapshot("parent-1")).thenReturn(Optional.of(asyncSnapshot("WAITING_REMOTE")));
        executor.setAsyncHooks(hooks);
        executor.setAsyncDelegationEnabled(true);
        stubWaitingInterruptStream(orchestrator);
        RequestContext context = asyncWaitingRoundContext();

        assertThatThrownBy(() -> executor.execute(context, new AgentEmitter(context, new CapturingEventQueue())))
                .isInstanceOf(A2AError.class);

        request.setMetadata(new LinkedHashMap<>(asyncControlledMetadata()));
        when(hooks.roundSnapshot("parent-1")).thenReturn(Optional.of(asyncSnapshot("RESUMING")));
        executor.execute(context, new AgentEmitter(context, new CapturingEventQueue()));
        verify(hooks).beginExecutionRound("parent-1", "batch-1");
    }

    @Test
    void asyncRoundRejectionPropagatesA2aErrorWithoutFailingTask() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator,
                requestAdapter(true, asyncControlledMetadata()));
        AsyncRuntimeHooks hooks = asyncWaitingRoundHooks(new AtomicReference<>("round-1"));
        when(hooks.beginExecutionRound("parent-1", "batch-1")).thenReturn(Optional.empty());
        executor.setAsyncHooks(hooks);
        executor.setAsyncDelegationEnabled(true);
        RequestContext context = asyncWaitingRoundContext();
        CapturingEventQueue queue = new CapturingEventQueue();

        assertThatThrownBy(() -> executor.execute(context, new AgentEmitter(context, queue)))
                .isInstanceOf(A2AError.class);

        assertThat(queue.events).filteredOn(TaskStatusUpdateEvent.class::isInstance)
                .map(TaskStatusUpdateEvent.class::cast)
                .noneMatch(event -> event.status().state() == TaskState.TASK_STATE_FAILED);
    }

    @Test
    void syncInterruptStoresRawDataUnderReservedMetadataKey() {
        Map<String, Object> interaction = Map.of("type", "__interaction__", "index", 0, "payload",
                Map.of("kind", "confirmation", "items", List.of(Map.of("name", "transfer", "type", "tool_call"))),
                "message", "Approve transfer?", "context", Map.of("_interrupt_kind", "ask_user"));
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenReturn(new QueryResponse(Map.of("_interrupt", interaction), "ctx-1"));
        A2AProtocolAdapter adapter = requestAdapter(false, Map.of());
        CapturingEventQueue queue = new CapturingEventQueue();

        RequestContext context = requestContext("task-1", "ctx-1", false);

        new A2AAgentExecutor(orchestrator, adapter).execute(context, new AgentEmitter(context, queue));

        assertThat(inputRequiredMessage(queue).metadata()).containsOnly(Map.entry("_interrupt", interaction),
                Map.entry("runtime.deferredInputScope", Map.of("tenant", "", "space", "default", "agent", "local",
                        "user", "anonymous", "conversation", "ctx-1")),
                Map.entry("runtime.deferredInputIds", List.of()));
    }

    @Test
    void streamingInterruptWithoutMessageStoresRawData() {
        Map<String, Object> interaction = Map.of("type", "__interaction__", "index", 0, "payload",
                Map.of("kind", "confirmation", "items", List.of(Map.of("name", "transfer", "type", "tool_call"))),
                "context", Map.of("_interrupt_kind", "ask_user"));
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        doAnswer(answerVoid((ServeRequest request, QueryStreamObserver observer) -> {
            observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, interaction));
            observer.onComplete();
        })).when(orchestrator).streamQuery(any(), any());
        A2AProtocolAdapter adapter = requestAdapter(true, Map.of());
        CapturingEventQueue queue = new CapturingEventQueue();
        RequestContext context = requestContext("task-1", "ctx-1", true);

        new A2AAgentExecutor(orchestrator, adapter).execute(context, new AgentEmitter(context, queue));

        Message message = inputRequiredMessage(queue);
        assertThat(message.metadata()).containsOnly(Map.entry("_interrupt", interaction),
                Map.entry("runtime.deferredInputScope", Map.of("tenant", "", "space", "default", "agent", "local",
                        "user", "anonymous", "conversation", "ctx-1")),
                Map.entry("runtime.deferredInputIds", List.of()));
        assertThat(message.parts().get(0)).isInstanceOfSatisfying(TextPart.class,
                textPart -> assertThat(textPart.text()).isEqualTo("Input required"));
    }

    @Test
    void syncCompletedPathWaitsForEnqueuedFinalEventToDrain() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenReturn(new QueryResponse(Map.of("content", "done"), "ctx-1"));
        A2AProtocolAdapter adapter = mock(A2AProtocolAdapter.class);
        ServeRequest request = new ServeRequest();
        request.setConversationId("ctx-1");
        request.setStream(false);
        when(adapter.toServeRequest(any())).thenReturn(request);

        A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator, adapter);
        CountingEventQueue queue = new CountingEventQueue();
        RequestContext context = requestContext("task-1", "ctx-1", false);
        AgentEmitter emitter = new AgentEmitter(context, queue);

        executor.execute(context, emitter);

        assertThat(queue.sizeCalls.get()).isPositive();
    }

    @Test
    void inputRequiredQueueRemainsOpenWhenDrainTimesOut() {
        NeverDrainingEventQueue queue = new NeverDrainingEventQueue();

        A2AAgentExecutor.closeWhenDrained(queue, "task-1", 0L);

        assertThat(queue.closeCalls.get()).isZero();
    }

    @Test
    void arbitraryRuntimeFailureEmitsFailedStatusWithBusinessError() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenThrow(new UnsupportedOperationException("remote boom"));
        RequestContext context = requestContext("task-1", "ctx-1", false);
        A2AProtocolAdapter adapter = requestAdapter(false, Map.of());
        CapturingEventQueue queue = new CapturingEventQueue();

        new A2AAgentExecutor(orchestrator, adapter).execute(context, new AgentEmitter(context, queue));

        assertThat(queue.events).filteredOn(TaskStatusUpdateEvent.class::isInstance)
                .map(TaskStatusUpdateEvent.class::cast)
                .filteredOn(event -> event.status().state() == TaskState.TASK_STATE_FAILED).singleElement()
                .satisfies(event -> {
                    assertThat(event.status().message().parts()).singleElement().isInstanceOfSatisfying(TextPart.class,
                            part -> assertThat(part.text()).isEqualTo("Agent execution failed"));
                    assertThat(event.status().message().metadata()).containsEntry(A2aErrorMetadata.KEY,
                            Map.of("schemaVersion", "1", "code", "AGENT_EXECUTION_FAILED", "retryable", false));
                });
    }

    @Test
    void previouslyHandledFailureKeepsBusinessMessage() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenThrow(new IllegalStateException("remote boom"));
        RequestContext context = requestContext("task-1", "ctx-1", false);
        CapturingEventQueue queue = new CapturingEventQueue();

        new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of())).execute(context,
                new AgentEmitter(context, queue));

        assertThat(queue.events).filteredOn(TaskStatusUpdateEvent.class::isInstance)
                .map(TaskStatusUpdateEvent.class::cast)
                .filteredOn(event -> event.status().state() == TaskState.TASK_STATE_FAILED).singleElement()
                .satisfies(event -> assertThat(event.status().message().parts()).singleElement().isInstanceOfSatisfying(
                        TextPart.class, part -> assertThat(part.text()).isEqualTo("remote boom")));
    }

    @Test
    void structuredFailureMetadataIsPreservedOnFailedStatus() {
        AgentFailureDescriptor failure = new AgentFailureDescriptor("MODEL_CALL_FAILED", 181001, false);
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenThrow(new AgentExecutionException("model failed", failure, null));
        RequestContext context = requestContext("task-1", "ctx-1", false);
        CapturingEventQueue queue = new CapturingEventQueue();

        new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of())).execute(context,
                new AgentEmitter(context, queue));

        assertThat(queue.events).filteredOn(TaskStatusUpdateEvent.class::isInstance)
                .map(TaskStatusUpdateEvent.class::cast)
                .filteredOn(event -> event.status().state() == TaskState.TASK_STATE_FAILED).singleElement()
                .satisfies(event -> assertThat(event.status().message().metadata()).containsEntry(A2aErrorMetadata.KEY,
                        A2aErrorMetadata.encode(failure)));
    }

    @Test
    void streamingFailureEmitsFailedStatusWithBusinessError() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        doAnswer(answerVoid((ServeRequest request, QueryStreamObserver observer) -> observer
                .onError(new IllegalStateException("remote stream boom")))).when(orchestrator)
                .streamQuery(any(), any());
        RequestContext context = requestContext("task-1", "ctx-1", true);
        A2AProtocolAdapter adapter = requestAdapter(true, Map.of());
        CapturingEventQueue queue = new CapturingEventQueue();

        new A2AAgentExecutor(orchestrator, adapter).execute(context, new AgentEmitter(context, queue));

        assertThat(queue.events).filteredOn(TaskStatusUpdateEvent.class::isInstance)
                .map(TaskStatusUpdateEvent.class::cast)
                .filteredOn(event -> event.status().state() == TaskState.TASK_STATE_FAILED).singleElement()
                .satisfies(event -> assertThat(event.status().message().parts()).singleElement().isInstanceOfSatisfying(
                        TextPart.class, part -> assertThat(part.text()).isEqualTo("remote stream boom")));
    }

    @Test
    void streamingErrorChunkFailsWithoutArtifactOrCompletedStatus() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        doAnswer(answerVoid((ServeRequest request, QueryStreamObserver observer) -> {
            observer.onNext(new QueryChunk(QueryChunk.TYPE_ERROR, Map.of("type", "error", "payload",
                    Map.of("output", "LLM connection refused", "result_type", "error"))));
            observer.onComplete();
        })).when(orchestrator).streamQuery(any(), any());
        RequestContext context = requestContext("task-1", "ctx-1", true);
        A2AProtocolAdapter adapter = requestAdapter(true, Map.of());
        CapturingEventQueue queue = new CapturingEventQueue();

        new A2AAgentExecutor(orchestrator, adapter).execute(context, new AgentEmitter(context, queue));

        assertThat(queue.events).noneMatch(TaskArtifactUpdateEvent.class::isInstance);
        assertThat(queue.events).filteredOn(TaskStatusUpdateEvent.class::isInstance)
                .map(TaskStatusUpdateEvent.class::cast)
                .filteredOn(event -> event.status().state() == TaskState.TASK_STATE_FAILED).singleElement()
                .satisfies(event -> assertThat(event.status().message().parts()).singleElement().isInstanceOfSatisfying(
                        TextPart.class, part -> assertThat(part.text()).isEqualTo("LLM connection refused")));
        assertThat(queue.events).filteredOn(TaskStatusUpdateEvent.class::isInstance)
                .map(TaskStatusUpdateEvent.class::cast)
                .noneMatch(event -> event.status().state() == TaskState.TASK_STATE_COMPLETED);
    }

    @Test
    void copiesOnlyStoredInterruptOntoResumeRequest() {
        Map<String, Object> interaction = Map.of("kind", "message", "message", "Continue");
        Message statusMessage = Message.builder().role(Message.Role.ROLE_AGENT).parts(List.of(new TextPart("Continue")))
                .metadata(Map.of("_interrupt", interaction, "trace", "not-resume-data")).build();
        Task task = Task.builder().id("task-1").contextId("ctx-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED, statusMessage, null)).build();

        assertStoredInterruptCopied(task, interaction);
    }

    @Test
    void copiesInterruptFromLatestAgentMessageInHistory() {
        Map<String, Object> oldInteraction = Map.of("kind", "message", "message", "Old interrupt");
        Map<String, Object> latestInteraction = Map.of("kind", "confirmation", "message", "Approve");
        Message oldInputRequiredMessage = Message.builder().role(Message.Role.ROLE_AGENT)
                .parts(List.of(new TextPart("Old interrupt"))).metadata(Map.of("_interrupt", oldInteraction)).build();
        Message latestInputRequiredMessage = Message.builder().role(Message.Role.ROLE_AGENT)
                .parts(List.of(new TextPart("Approve")))
                .metadata(Map.of("_interrupt", latestInteraction, "trace", "not-resume-data")).build();
        Message resumeMessage = Message.builder().role(Message.Role.ROLE_USER).parts(List.of(new TextPart("APPROVE")))
                .metadata(Map.of("_interrupt", Map.of("payload", Map.of("kind", "forged")))).build();
        Task task = Task.builder().id("task-1").contextId("ctx-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED))
                .history(List.of(oldInputRequiredMessage, latestInputRequiredMessage, resumeMessage)).build();

        assertStoredInterruptCopied(task, latestInteraction);
    }

    @Test
    void doesNotReuseHistoryInterruptWhenCurrentAgentStatusHasNoInterrupt() {
        Map<String, Object> interaction = Map.of("kind", "confirmation", "message", "Approve");
        Message inputRequiredMessage = Message.builder().role(Message.Role.ROLE_AGENT)
                .parts(List.of(new TextPart("Approve"))).metadata(Map.of("_interrupt", interaction)).build();
        Message unrelatedStatusMessage = Message.builder().role(Message.Role.ROLE_AGENT)
                .parts(List.of(new TextPart("Working"))).build();
        Task task = Task.builder().id("task-1").contextId("ctx-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED, unrelatedStatusMessage, null))
                .history(List.of(inputRequiredMessage)).build();

        ServeRequest request = executeWithStoredTask(task, mock(AgentEmitter.class), Map.of());

        assertThat(request.getMetadata()).doesNotContainKey("_interrupt");
    }

    @Test
    void doesNotReuseOldInterruptWhenLatestAgentMessageHasNoMarker() {
        Message oldInputRequiredMessage = Message.builder().role(Message.Role.ROLE_AGENT)
                .parts(List.of(new TextPart("Old interrupt")))
                .metadata(Map.of("_interrupt", Map.of("kind", "confirmation"))).build();
        Message latestAgentMessage = Message.builder().role(Message.Role.ROLE_AGENT)
                .parts(List.of(new TextPart("Current input required"))).build();
        Message resumeMessage = Message.builder().role(Message.Role.ROLE_USER).parts(List.of(new TextPart("continue")))
                .build();
        Task task = Task.builder().id("task-1").contextId("ctx-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED))
                .history(List.of(oldInputRequiredMessage, latestAgentMessage, resumeMessage)).build();

        ServeRequest request = executeWithStoredTask(task, mock(AgentEmitter.class), Map.of());

        assertThat(request.getMetadata()).doesNotContainKey("_interrupt");
    }

    @Test
    void removesClientInterruptFromNonInputRequiredRequest() {
        Map<String, Object> interaction = Map.of("kind", "message", "message", "Old interrupt");
        Message oldInterrupt = Message.builder().role(Message.Role.ROLE_AGENT)
                .parts(List.of(new TextPart("Old interrupt"))).metadata(Map.of("_interrupt", interaction)).build();
        Task task = Task.builder().id("task-1").contextId("ctx-1").status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .history(List.of(oldInterrupt)).build();

        AgentEmitter emitter = mock(AgentEmitter.class);
        ServeRequest request = executeWithStoredTask(task, emitter,
                Map.of("_interrupt", Map.of("payload", Map.of("kind", "forged"))));

        assertThat(request.getMetadata()).doesNotContainKey("_interrupt");
        verify(emitter, never()).submit(any(Message.class));
    }

    @Test
    void newTaskSubmitsOriginalMessageExactlyOnce() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenReturn(new QueryResponse(Map.of("content", "done"), "ctx-1"));
        RequestContext context = requestContext("task-1", "ctx-1", false);
        Message input = Message.builder().messageId("input-1").role(Message.Role.ROLE_USER)
                .parts(List.of(new TextPart("question"))).build();
        when(context.getMessage()).thenReturn(input);
        AgentEmitter emitter = mock(AgentEmitter.class);
        new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of())).execute(context, emitter);
        verify(emitter).submit(input);
        verify(emitter, never()).submit();
    }

    @Test
    void resumedTaskNeverSubmitsAgain() {
        Task task = Task.builder().id("task-1").contextId("ctx-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED)).history(List.of()).build();
        AgentEmitter emitter = mock(AgentEmitter.class);
        executeWithStoredTask(task, emitter, Map.of());
        verify(emitter, never()).submit(any(Message.class));
        verify(emitter, never()).submit();
    }

    @Test
    void executeRejectedWithA2AErrorWhenAdmissionGateFull() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.tryAcquire()).thenReturn(false);
        RequestContext context = requestContext("task-1", "ctx-1", false);
        AgentEmitter emitter = mock(AgentEmitter.class);

        A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of()), gate, null,
                releaseCoordinator(gate));

        assertThatThrownBy(() -> executor.execute(context, emitter)).isInstanceOf(A2AError.class)
                .hasMessageContaining("temporarily unavailable");
        verify(orchestrator, never()).query(any());
        verify(orchestrator, never()).streamQuery(any(), any());
        verify(gate, never()).release();
        verify(emitter, never()).submit(any(Message.class));
        verify(emitter, never()).startWork();
    }

    @Test
    void executeAdmissionAcquiredReleasedExactlyOnceOnSuccess() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenReturn(new QueryResponse(Map.of("content", "done"), "ctx-1"));
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.tryAcquire()).thenReturn(true);
        AdmissionReleaseCoordinator coordinator = releaseCoordinator(gate);
        RequestContext context = requestContext("task-1", "ctx-1", false);
        CapturingEventQueue queue = new CapturingEventQueue();

        new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of()), gate, null, coordinator).execute(context,
                new AgentEmitter(context, queue));

        verify(orchestrator).query(any());
        verify(gate, never()).release();
        coordinator.consequenceLanded("task-1");
        verify(gate, times(1)).release();
    }

    @Test
    void executeAdmissionAcquiredReleasedExactlyOnceOnAgentFailure() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenThrow(new IllegalStateException("agent failed"));
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.tryAcquire()).thenReturn(true);
        AdmissionReleaseCoordinator coordinator = releaseCoordinator(gate);
        RequestContext context = requestContext("task-1", "ctx-1", false);
        CapturingEventQueue queue = new CapturingEventQueue();

        new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of()), gate, null, coordinator).execute(context,
                new AgentEmitter(context, queue));

        verify(gate, never()).release();
        coordinator.consequenceLanded("task-1");
        verify(gate, times(1)).release();
    }

    @Test
    void executePreAcquiredPermitSkipsAcquireAndReleasesOnce() {
        // Transport handover: the controller already holds the permit, so the
        // executor must not acquire a second one (which could falsely reject)
        // but still owns the exactly-once release via the consequence-landed
        // trigger.
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenReturn(new QueryResponse(Map.of("content", "done"), "ctx-1"));
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        // tryAcquire deliberately NOT stubbed to true: any call would fail the test
        AdmissionReleaseCoordinator coordinator = releaseCoordinator(gate);
        RequestContext context = requestContextWithPreAcquiredPermit("task-1", "ctx-1", false);
        CapturingEventQueue queue = new CapturingEventQueue();

        new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of()), gate, null, coordinator).execute(context,
                new AgentEmitter(context, queue));

        verify(gate, never()).tryAcquire();
        verify(orchestrator).query(any());
        verify(gate, never()).release();
        assertThat(context.getCallContext().getState()).doesNotContainKey(A2AAgentExecutor.PRE_ACQUIRED_ADMISSION_KEY);
        coordinator.consequenceLanded("task-1");
        verify(gate, times(1)).release();
    }

    @Test
    void executePreAcquiredPermitListenerStillNotified() {
        // The quota-occupancy listener must bracket the handed-over permit too,
        // otherwise listener-backed snapshots would under-report active tasks.
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenReturn(new QueryResponse(Map.of("content", "done"), "ctx-1"));
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        TaskAdmissionListener listener = mock(TaskAdmissionListener.class);
        AdmissionReleaseCoordinator coordinator = releaseCoordinator(gate, listener);
        RequestContext context = requestContextWithPreAcquiredPermit("task-probe", "ctx-1", false);
        CapturingEventQueue queue = new CapturingEventQueue();

        new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of()), gate, listener, coordinator)
                .execute(context, new AgentEmitter(context, queue));

        verify(gate, never()).tryAcquire();
        coordinator.consequenceLanded("task-probe");

        InOrder inOrder = inOrder(listener, gate, orchestrator);
        inOrder.verify(listener).onAdmitted("task-probe", "ctx-1");
        inOrder.verify(orchestrator).query(any());
        inOrder.verify(gate).release();
        inOrder.verify(listener).onReleased("task-probe", "ctx-1");
    }

    @Test
    void executePreAcquiredPermitOnAgentFailureReleasesOnce() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenThrow(new IllegalStateException("agent failed"));
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        AdmissionReleaseCoordinator coordinator = releaseCoordinator(gate);
        RequestContext context = requestContextWithPreAcquiredPermit("task-1", "ctx-1", false);
        CapturingEventQueue queue = new CapturingEventQueue();

        new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of()), gate, null, coordinator).execute(context,
                new AgentEmitter(context, queue));

        verify(gate, never()).release();
        coordinator.consequenceLanded("task-1");
        verify(gate, times(1)).release();
    }

    @Test
    void executeAdmissionAcquiredReleasedExactlyOnceOnAgentError() {
        // S-22 quota semantics: an Error (e.g. OOM) escapes the executor
        // unchanged, but the finally block still marks the round
        // execution-done, so the failure does not permanently consume quota —
        // the permit is returned on the consequence landing.
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenThrow(new AssertionError("simulated OOM"));
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.tryAcquire()).thenReturn(true);
        AdmissionReleaseCoordinator coordinator = releaseCoordinator(gate);
        RequestContext context = requestContext("task-1", "ctx-1", false);
        CapturingEventQueue queue = new CapturingEventQueue();

        assertThatThrownBy(
                () -> new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of()), gate, null, coordinator)
                        .execute(context, new AgentEmitter(context, queue)))
                .isInstanceOf(AssertionError.class).hasMessage("simulated OOM");
        verify(gate, never()).release();
        coordinator.consequenceLanded("task-1");
        verify(gate, times(1)).release();
    }

    @Test
    void executeNullGateExecutesWithoutAdmission() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenReturn(new QueryResponse(Map.of("content", "done"), "ctx-1"));
        RequestContext context = requestContext("task-1", "ctx-1", false);
        CapturingEventQueue queue = new CapturingEventQueue();

        new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of())).execute(context,
                new AgentEmitter(context, queue));

        verify(orchestrator).query(any());
    }

    @Test
    void executeAdmissionListenerNotifiedBeforeExecutionAndAfterRelease() {
        // Probe-alignment contract: onAdmitted fires right after tryAcquire
        // (before the handler runs) and onReleased fires with the release()
        // triggered by the consequence landing — so a listener-backed snapshot
        // never diverges from gate.currentCount().
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenReturn(new QueryResponse(Map.of("content", "done"), "ctx-1"));
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.tryAcquire()).thenReturn(true);
        TaskAdmissionListener listener = mock(TaskAdmissionListener.class);
        AdmissionReleaseCoordinator coordinator = releaseCoordinator(gate, listener);
        RequestContext context = requestContext("task-probe", "ctx-1", false);
        CapturingEventQueue queue = new CapturingEventQueue();

        new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of()), gate, listener, coordinator)
                .execute(context, new AgentEmitter(context, queue));

        coordinator.consequenceLanded("task-probe");

        InOrder inOrder = inOrder(listener, gate, orchestrator);
        inOrder.verify(gate).tryAcquire();
        inOrder.verify(listener).onAdmitted("task-probe", "ctx-1");
        inOrder.verify(orchestrator).query(any());
        inOrder.verify(gate).release();
        inOrder.verify(listener).onReleased("task-probe", "ctx-1");
    }

    @Test
    void executeAdmissionListenerReleasedOnAgentFailure() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenThrow(new IllegalStateException("agent failed"));
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.tryAcquire()).thenReturn(true);
        TaskAdmissionListener listener = mock(TaskAdmissionListener.class);
        AdmissionReleaseCoordinator coordinator = releaseCoordinator(gate, listener);
        RequestContext context = requestContext("task-fail", "ctx-1", false);
        CapturingEventQueue queue = new CapturingEventQueue();

        new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of()), gate, listener, coordinator)
                .execute(context, new AgentEmitter(context, queue));

        verify(listener).onAdmitted("task-fail", "ctx-1");
        verify(listener, never()).onReleased(any(), any());
        coordinator.consequenceLanded("task-fail");
        verify(listener).onReleased("task-fail", "ctx-1");
    }

    @Test
    void executeListenerThrowsReleasesPermitAndCompensates() {
        // onAdmitted runs inside the admission try-finally scope, so a
        // throwing listener must not leak the quota slot — the round is
        // still marked execution-done and the permit is released exactly
        // once, with onReleased firing as compensation.
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenReturn(new QueryResponse(Map.of("content", "done"), "ctx-1"));
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.tryAcquire()).thenReturn(true);
        TaskAdmissionListener listener = mock(TaskAdmissionListener.class);
        doThrow(new IllegalStateException("listener backend down")).when(listener).onAdmitted(any(), any());
        AdmissionReleaseCoordinator coordinator = releaseCoordinator(gate, listener);
        RequestContext context = requestContext("task-leak", "ctx-1", false);
        CapturingEventQueue queue = new CapturingEventQueue();

        // The listener failure propagates as the request failure (SDK error
        // path); the permit is returned once the consequence lands.
        catchThrowable(
                () -> new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of()), gate, listener, coordinator)
                        .execute(context, new AgentEmitter(context, queue)));

        verify(gate, never()).release();
        coordinator.consequenceLanded("task-leak");

        InOrder inOrder = inOrder(listener, gate, orchestrator);
        inOrder.verify(gate).tryAcquire();
        inOrder.verify(listener).onAdmitted("task-leak", "ctx-1");
        inOrder.verify(gate).release();
        inOrder.verify(listener).onReleased("task-leak", "ctx-1");
        // The agent never ran: execution is aborted before orchestration.
        verify(orchestrator, never()).query(any());
    }

    @Test
    void executeAdmissionListenerSkippedWhenAdmissionRejected() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.tryAcquire()).thenReturn(false);
        TaskAdmissionListener listener = mock(TaskAdmissionListener.class);
        AdmissionReleaseCoordinator coordinator = releaseCoordinator(gate);
        RequestContext context = requestContext("task-reject", "ctx-1", false);
        AgentEmitter emitter = mock(AgentEmitter.class);

        assertThatThrownBy(
                () -> new A2AAgentExecutor(orchestrator, requestAdapter(false, Map.of()), gate, listener, coordinator)
                        .execute(context, emitter))
                .isInstanceOf(A2AError.class);

        verify(listener, never()).onAdmitted(any(), any());
        verify(listener, never()).onReleased(any(), any());
    }

    private AsyncWaitingRound executeAsyncWaitingRound(
            BiConsumer<CapturingEventQueue, A2AAgentExecutor> queueConfigurer) {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        A2AProtocolAdapter adapter = requestAdapter(true, Map.of(
                "runtime.parentTaskId", "parent-1",
                "runtime.remoteBatchId", "batch-1",
                "runtime.a2a.preClaimed", "batch-1",
                "runtime.a2a.executionRoundId", "round-1"));
        A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator, adapter);
        AsyncRuntimeHooks hooks = asyncWaitingRoundHooks(new AtomicReference<>("round-1"));
        executor.setAsyncHooks(hooks);
        executor.setAsyncDelegationEnabled(true);
        stubWaitingInterruptStream(orchestrator);
        RequestContext context = asyncWaitingRoundContext();
        CapturingEventQueue queue = new CapturingEventQueue();
        queueConfigurer.accept(queue, executor);
        executor.execute(context, new AgentEmitter(context, queue));
        return new AsyncWaitingRound(executor, hooks, queue);
    }

    private static Map<String, Object> asyncControlledMetadata() {
        return Map.of("runtime.parentTaskId", "parent-1", "runtime.remoteBatchId", "batch-1",
                "runtime.a2a.preClaimed", "batch-1", "runtime.a2a.executionRoundId", "round-1");
    }

    private static AsyncRoundSnapshot asyncSnapshot(String state) {
        return new AsyncRoundSnapshot("parent-1", "batch-1", state, "round-1", true, false, false, false, true,
                Map.of());
    }

    private static AsyncRuntimeHooks asyncWaitingRoundHooks(AtomicReference<String> roundToken) {
        AsyncRuntimeHooks hooks = mock(AsyncRuntimeHooks.class);
        when(hooks.parentGate()).thenReturn(parentTaskId -> () -> {
        });
        when(hooks.roundSnapshot("parent-1")).thenAnswer(invocation -> Optional.of(new AsyncRoundSnapshot(
                "parent-1", "batch-1", "RESUMING", roundToken.get(), true, false, false, false, true, Map.of())));
        when(hooks.isPreClaimedResume(any(), any())).thenReturn(true);
        when(hooks.beginExecutionRound("parent-1", "batch-1")).thenAnswer(invocation -> {
            roundToken.set("round-2");
            return Optional.of("round-2");
        });
        when(hooks.markWaitingPersisted("parent-1", "batch-1", "round-2")).thenReturn(true);
        return hooks;
    }

    private static void stubWaitingInterruptStream(ServeOrchestrator orchestrator) {
        Map<String, Object> waitingInterrupt = new LinkedHashMap<>();
        waitingInterrupt.put("type", "__interaction__");
        waitingInterrupt.put("state", "waiting_remote");
        waitingInterrupt.put("batchId", "batch-1");
        waitingInterrupt.put("message", "Remote agent is still running");
        waitingInterrupt.put("items", List.of());
        doAnswer(answerVoid((ServeRequest request, QueryStreamObserver observer) -> {
            observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, waitingInterrupt));
            observer.onComplete();
        })).when(orchestrator).streamQuery(any(), any());
    }

    private static RequestContext asyncWaitingRoundContext() {
        RequestContext context = requestContext("parent-1", "ctx-1", true, Map.of());
        Task parent = Task.builder().id("parent-1").contextId("ctx-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED,
                        Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("waiting"))
                                .metadata(Map.of("batchId", "batch-1")).build(),
                        null))
                .build();
        when(context.getTask()).thenReturn(parent);
        return context;
    }

    private static TaskStatusUpdateEvent waitingStatusEvent() {
        return TaskStatusUpdateEvent.builder().taskId("parent-1").contextId("ctx-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED,
                        Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("waiting"))
                                .metadata(Map.of("batchId", "batch-1")).build(),
                        null))
                .build();
    }

    private record AsyncWaitingRound(A2AAgentExecutor executor, AsyncRuntimeHooks hooks,
            CapturingEventQueue queue) {
    }

    private static void assertStoredInterruptCopied(Task task, Map<String, Object> interaction) {
        ServeRequest request = executeWithStoredTask(task, mock(AgentEmitter.class), Map.of());

        assertThat(request.getMetadata()).containsEntry("_interrupt", interaction).doesNotContainKey("trace");
    }

    private static ServeRequest executeWithStoredTask(Task task, AgentEmitter emitter,
            Map<String, Object> requestMetadata) {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenReturn(new QueryResponse(Map.of("content", "done"), "ctx-1"));
        A2AProtocolAdapter adapter = requestAdapter(false, requestMetadata);
        RequestContext context = requestContext("task-1", "ctx-1", false);
        when(context.getTask()).thenReturn(task);

        new A2AAgentExecutor(orchestrator, adapter).execute(context, emitter);

        org.mockito.ArgumentCaptor<ServeRequest> request = org.mockito.ArgumentCaptor.forClass(ServeRequest.class);
        verify(orchestrator).query(request.capture());
        return request.getValue();
    }

    private static RequestContext requestContext(String taskId, String contextId, boolean isStream) {
        return requestContext(taskId, contextId, isStream, Map.of());
    }

    private static RequestContext requestContextWithPreAcquiredPermit(String taskId, String contextId,
            boolean isStream) {
        return requestContext(taskId, contextId, isStream,
                Map.of(A2AAgentExecutor.PRE_ACQUIRED_ADMISSION_KEY, Boolean.TRUE));
    }

    private static RequestContext requestContext(String taskId, String contextId, boolean isStream,
            Map<String, Object> extraState) {
        RequestContext context = mock(RequestContext.class);
        when(context.getTaskId()).thenReturn(taskId);
        when(context.getContextId()).thenReturn(contextId);
        when(context.getMetadata()).thenReturn(Map.of());
        ServerCallContext callContext = mock(ServerCallContext.class);
        Map<String, Object> state = new java.util.HashMap<>(Map.of("_a2a_stream", isStream));
        state.putAll(extraState);
        when(callContext.getState()).thenReturn(state);
        when(context.getCallContext()).thenReturn(callContext);
        return context;
    }

    private static A2AProtocolAdapter requestAdapter(boolean isStream, Map<String, Object> metadata) {
        A2AProtocolAdapter adapter = mock(A2AProtocolAdapter.class);
        ServeRequest request = new ServeRequest();
        request.setConversationId("ctx-1");
        request.setStream(isStream);
        request.setMetadata(metadata);
        when(adapter.toServeRequest(any())).thenReturn(request);
        return adapter;
    }

    private static AdmissionReleaseCoordinator releaseCoordinator(TaskAdmissionGate gate) {
        return releaseCoordinator(gate, null);
    }

    private static AdmissionReleaseCoordinator releaseCoordinator(TaskAdmissionGate gate,
            TaskAdmissionListener listener) {
        return new AdmissionReleaseCoordinator(gate, mock(MainEventBus.class), null, listener,
                new AdmissionReleaseCoordinator.Timing(-1L, 50L, 250L, 80L));
    }

    private static org.a2aproject.sdk.spec.Message inputRequiredMessage(CapturingEventQueue queue) {
        return queue.events.stream().filter(TaskStatusUpdateEvent.class::isInstance)
                .map(TaskStatusUpdateEvent.class::cast).map(TaskStatusUpdateEvent::status)
                .map(status -> status.message()).filter(java.util.Objects::nonNull).findFirst().orElseThrow();
    }

    private static final class CapturingEventQueue extends CountingEventQueue {
        private final List<org.a2aproject.sdk.spec.Event> events = new ArrayList<>();

        private Runnable onClose;

        @Override
        public void enqueueItem(EventQueueItem item) {
            events.add(item.getEvent());
        }

        @Override
        public void close(boolean isImmediate, boolean shouldNotifyParent) {
            Runnable callback = onClose;
            onClose = null;
            if (callback != null) {
                callback.run();
            }
        }
    }

    private static class CountingEventQueue extends EventQueue {
        private final AtomicInteger sizeCalls = new AtomicInteger();

        @Override
        public void awaitQueuePollerStart() {
        }

        @Override
        public void signalQueuePollerStarted() {
        }

        @Override
        public void enqueueItem(EventQueueItem item) {
        }

        @Override
        public EventQueue tap() {
            throw new UnsupportedOperationException("not needed");
        }

        @Override
        public EventQueueItem dequeueEventItem(int waitMilliSeconds) throws EventQueueClosedException {
            return null;
        }

        @Override
        public int size() {
            sizeCalls.incrementAndGet();
            return 0;
        }

        @Override
        public void close() {
        }

        @Override
        public void close(boolean isImmediate) {
        }

        @Override
        public void close(boolean isImmediate, boolean shouldNotifyParent) {
        }
    }

    private static final class NeverDrainingEventQueue extends CountingEventQueue {
        private final AtomicInteger closeCalls = new AtomicInteger();

        @Override
        public int size() {
            return 1;
        }

        @Override
        public void close(boolean isImmediate, boolean shouldNotifyParent) {
            closeCalls.incrementAndGet();
        }
    }
}
