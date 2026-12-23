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
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.lifecycle.ActiveStreamRegistry;
import com.openjiuwen.service.app.orchestrator.DefaultServeOrchestrator;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionGate;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionListener;
import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.exception.AgentExecutionException;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeInputBoundary;
import com.openjiuwen.service.spec.spi.ServeRootState;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.events.EventQueue;
import org.a2aproject.sdk.server.events.EventQueueClosedException;
import org.a2aproject.sdk.server.events.EventQueueItem;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.QueueClosedEvent;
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
import org.mockito.InOrder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Unit tests for {@link A2AAgentExecutor}.
 */
class A2AAgentExecutorTest {
    @Test
    void execute_queuedInputs_settlesDistinctWaitingRounds() {
        var handler = mock(AgentHandler.class);
        var fixture = new InputFixture(handler, false);
        when(handler.query(any())).thenAnswer(invocation -> {
            ServeRequest request = invocation.getArgument(0);
            int round = fixture.turns.size();
            assertThat(request.getInputTurnContext()).isInstanceOf(ServeInputBoundary.class);
            assertThat(fixture.settlements).hasSize(round - 1);
            if (round < 3) {
                ServeRequest queued = new ServeRequest();
                queued.setConversationId("ctx-1");
                queued.setMessages(List.of(Map.of("role", "user", "content", "answer " + round)));
                assertThat(fixture.executor.deferInput(queued, "next-" + round)).isEqualTo("ACCEPTED");
                return new QueryResponse(Map.of("_interrupt", Map.of("message", "question")), "ctx-1");
            }
            return new QueryResponse(Map.of("content", "done"), "ctx-1");
        });

        fixture.execute();

        assertThat(fixture.turns).doesNotHaveDuplicates();
        assertThat(fixture.settlements).containsExactly(ServeRootState.WAITING_INPUT, ServeRootState.WAITING_INPUT,
                ServeRootState.COMPLETED);
    }

    @Test
    void execute_syncWaiting_settlesOnlyAfterEmitterAccepts() {
        var handler = mock(AgentHandler.class);
        var fixture = new InputFixture(handler, false);
        when(handler.query(any()))
                .thenReturn(new QueryResponse(Map.of("_interrupt", Map.of("message", "which date?")), "ctx-1"));
        var emitter = mock(AgentEmitter.class);
        doAnswer(invocation -> {
            assertThat(fixture.settlements).isEmpty();
            return null;
        }).when(emitter).requiresInput(any(Message.class));

        fixture.executor.execute(requestContext("task-1", "ctx-1", false), emitter);

        assertThat(fixture.settlements).containsExactly(ServeRootState.WAITING_INPUT);
        verify(emitter, never()).complete();
    }

    @Test
    void execute_rejectedWaiting_settlesAcceptedFailureOnly() {
        var handler = mock(AgentHandler.class);
        var fixture = new InputFixture(handler, false);
        when(handler.query(any()))
                .thenReturn(new QueryResponse(Map.of("_interrupt", Map.of("message", "which date?")), "ctx-1"));
        var emitter = mock(AgentEmitter.class);
        doThrow(new IllegalStateException("status delivery refused")).when(emitter).requiresInput(any(Message.class));

        fixture.executor.execute(requestContext("task-1", "ctx-1", false), emitter);

        verify(emitter).fail(any(Message.class));
        assertThat(fixture.settlements).containsExactly(ServeRootState.FAILED);
    }

    @Test
    void execute_waitingCloseFailure_retriesWithoutChangingState() {
        var handler = mock(AgentHandler.class);
        var fixture = new InputFixture(handler, true);
        doAnswer(answerVoid((ServeRequest request, QueryStreamObserver observer) -> {
            observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, Map.of("message", "which date?")));
            observer.onError(new IllegalStateException("late side callback"));
            observer.onComplete();
        })).when(handler).streamQuery(any(), any());
        var context = requestContext("task-1", "ctx-1", true);
        var queue = new CapturingEventQueue();
        queue.closeFailure = new IllegalStateException("queue close failed");

        fixture.executor.execute(context, new AgentEmitter(context, queue));

        assertThat(fixture.settlements).containsExactly(ServeRootState.WAITING_INPUT);
        assertThat(queue.gracefulCloseCalls).isEqualTo(2);
        assertThat(queue.events).filteredOn(TaskStatusUpdateEvent.class::isInstance)
                .map(TaskStatusUpdateEvent.class::cast).map(event -> event.status().state())
                .contains(TaskState.TASK_STATE_INPUT_REQUIRED)
                .doesNotContain(TaskState.TASK_STATE_COMPLETED, TaskState.TASK_STATE_FAILED);
    }

    @Test
    void cancel_activeSyncRound_settlesAcceptedCancellationOnce() {
        var handler = mock(AgentHandler.class);
        var fixture = new InputFixture(handler, false);
        var context = requestContext("task-1", "ctx-1", false);
        var emitter = mock(AgentEmitter.class);
        doAnswer(invocation -> {
            assertThat(fixture.settlements).isEmpty();
            return null;
        }).when(emitter).cancel();
        when(handler.query(any())).thenAnswer(invocation -> {
            fixture.executor.cancel(context, emitter);
            fixture.executor.cancel(context, emitter);
            return new QueryResponse(Map.of("content", "late result"), "ctx-1");
        });

        fixture.executor.execute(context, emitter);

        assertThat(fixture.settlements).containsExactly(ServeRootState.CANCELLED);
        verify(emitter).cancel();
        verify(emitter, never()).complete();
    }

    private static final class InputFixture {
        private final List<UUID> turns = new ArrayList<>();
        private final List<ServeRootState> settlements = new ArrayList<>();
        private final A2AAgentExecutor executor;
        private final boolean isStreaming;

        private InputFixture(AgentHandler handler, boolean isStreaming) {
            this.isStreaming = isStreaming;
            var orchestrator = new DefaultServeOrchestrator(handler, new ActiveStreamRegistry());
            executor = new A2AAgentExecutor(orchestrator, requestAdapter(isStreaming, Map.of("turnId", "external")));
            executor.setInputBoundaryFactory(request -> {
                UUID turn = UUID.randomUUID();
                turns.add(turn);
                return new ServeInputBoundary() {
                    @Override
                    public Object context() {
                        return turn;
                    }

                    @Override
                    public void finish(ServeRootState state) {
                        settlements.add(state);
                    }
                };
            });
        }

        private void execute() {
            var context = requestContext("task-1", "ctx-1", isStreaming);
            executor.execute(context, new AgentEmitter(context, new CapturingEventQueue()));
        }
    }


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
    void failedLocalSignalDoesNotReplaceAcceptedOutcome() {
        EventQueue queue = mock(EventQueue.class);
        doThrow(new IllegalStateException("close failed")).when(queue).close(false, false);
        doThrow(new IllegalStateException("signal failed")).when(queue).enqueueEventLocalOnly(any());

        A2AAgentExecutor.closeWhenDrained(queue, "task-1", 1000L);

        verify(queue, times(2)).close(false, false);
        verify(queue).enqueueEventLocalOnly(any(QueueClosedEvent.class));
        verify(queue, never()).enqueueEvent(any());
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
        private int gracefulCloseCalls;
        private IllegalStateException closeFailure;

        @Override
        public void close(boolean isImmediate, boolean shouldNotifyParent) {
            gracefulCloseCalls++;
            if (closeFailure != null && gracefulCloseCalls == 1) {
                throw closeFailure;
            }
            super.close(isImmediate, shouldNotifyParent);
        }

        @Override
        public void enqueueItem(EventQueueItem item) {
            events.add(item.getEvent());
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
