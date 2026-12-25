/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncRoundSnapshot;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncRuntimeHooks;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionGate;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.events.EventQueue;
import org.a2aproject.sdk.server.events.EventQueueClosedException;
import org.a2aproject.sdk.server.events.EventQueueItem;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Tests for async executor admission release on round rejection (C4)
 * and transient waiting-round hook failures (C6).
 *
 * @since 0.1.6
 */
class A2AAgentExecutorAsyncAdmissionWaitingTest {
    @Test
    void asyncRejectionAfterAdmissionMustReleasePermitImmediately() {
        RejectionOutcome outcome = executeRejectedAsyncRound(
                new AdmissionReleaseCoordinator.Timing(600_000L, 60_000L, 1_200_000L, 30_000L));

        assertThat(outcome.error()).isNotNull();
        assertThat(outcome.error().getDetails()).containsEntry("businessCode", "REMOTE_BATCH_PARENT_MISMATCH");
        assertThat(outcome.events()).isEmpty();
        assertThat(outcome.pendingReleaseCount())
                .as("rejected async round must not leave a pending lease waiting for TTL")
                .isZero();
        assertThat(outcome.gateCount())
                .as("rejected async round must return the admission permit immediately")
                .isZero();
    }

    @Test
    void asyncRejectionWithDisabledTtlMustNotLeakPermitPermanently() {
        RejectionOutcome outcome = executeRejectedAsyncRound(
                new AdmissionReleaseCoordinator.Timing(-1L, 50L, 250L, 80L));

        assertThat(outcome.error()).isNotNull();
        assertThat(outcome.error().getDetails()).containsEntry("businessCode", "REMOTE_BATCH_PARENT_MISMATCH");
        assertThat(outcome.pendingReleaseCount())
                .as("disabled TTL must not strand the lease after an async round rejection")
                .isZero();
        assertThat(outcome.gateCount())
                .as("disabled TTL must not leak the admission permit permanently")
                .isZero();
    }

    @Test
    void waitingPersistedTransientFailureKeepsWaitingRoundRetryable() {
        AtomicInteger persistedAttempts = new AtomicInteger();
        AtomicInteger exitedAttempts = new AtomicInteger();
        AsyncRuntimeHooks hooks = asyncWaitingRoundHooks(new AtomicReference<>("round-1"));
        when(hooks.markWaitingPersisted("parent-1", "batch-1", "round-2")).thenAnswer(invocation -> {
            if (persistedAttempts.incrementAndGet() == 1) {
                throw new IllegalStateException("transient store failure");
            }
            return true;
        });
        when(hooks.markRoundExited("parent-1", "batch-1", "round-2")).thenAnswer(invocation -> {
            exitedAttempts.incrementAndGet();
            return true;
        });
        A2AAgentExecutor executor = executeAsyncWaitingRound(hooks);
        TaskStatusUpdateEvent event = waitingStatusEvent();

        executor.onWaitingEventProcessed("parent-1", event);
        executor.onWaitingEventProcessed("parent-1", event);

        awaitCondition(() -> persistedAttempts.get() >= 2, 1_000L);
        assertThat(persistedAttempts.get())
                .as("transient markWaitingPersisted failure must keep the waiting round so a later event can retry")
                .isGreaterThanOrEqualTo(2);
        assertThat(exitedAttempts.get())
                .as("round exit notification must still fire after the waiting persistence retry succeeds")
                .isEqualTo(1);
    }

    @Test
    void markRoundExitedTransientFailureRemainsRetryable() {
        AtomicInteger exitAttempts = new AtomicInteger();
        AtomicInteger exitSuccesses = new AtomicInteger();
        AsyncRuntimeHooks hooks = asyncWaitingRoundHooks(new AtomicReference<>("round-1"));
        when(hooks.markRoundExited("parent-1", "batch-1", "round-2")).thenAnswer(invocation -> {
            if (exitAttempts.incrementAndGet() == 1) {
                throw new IllegalStateException("transient store failure");
            }
            exitSuccesses.incrementAndGet();
            return true;
        });
        A2AAgentExecutor executor = executeAsyncWaitingRound(hooks);
        TaskStatusUpdateEvent event = waitingStatusEvent();

        executor.onWaitingEventProcessed("parent-1", event);
        executor.onWaitingEventProcessed("parent-1", event);

        awaitCondition(() -> exitAttempts.get() >= 2, 1_000L);
        assertThat(exitAttempts.get())
                .as("transient markRoundExited failure must not permanently drop the round exit notification")
                .isGreaterThanOrEqualTo(2);
        assertThat(exitSuccesses.get())
                .as("round exit notification must eventually succeed after a transient failure")
                .isEqualTo(1);
    }

    private record RejectionOutcome(A2AError error, int pendingReleaseCount, int gateCount, List<Object> events) {
    }

    private static TaskAdmissionGate singleSlotGate() {
        AtomicInteger active = new AtomicInteger();
        return new TaskAdmissionGate() {
            @Override
            public boolean tryAcquire() {
                return active.getAndUpdate(current -> current < 1 ? current + 1 : current) < 1;
            }

            @Override
            public void release() {
                active.decrementAndGet();
            }

            @Override
            public int currentCount() {
                return active.get();
            }

            @Override
            public int limit() {
                return 1;
            }

            @Override
            public void shutdown() {
            }

            @Override
            public void reset() {
                active.set(0);
            }
        };
    }

    private static RejectionOutcome executeRejectedAsyncRound(AdmissionReleaseCoordinator.Timing timing) {
        ServeRequest request = new ServeRequest();
        request.setConversationId("ctx-1");
        request.setStream(true);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("runtime.parentTaskId", "parent-1");
        metadata.put("runtime.remoteBatchId", "batch-1");
        metadata.put("runtime.a2a.preClaimed", "batch-1");
        metadata.put("runtime.a2a.executionRoundId", "round-1");
        request.setMetadata(metadata);
        A2AProtocolAdapter adapter = mock(A2AProtocolAdapter.class);
        when(adapter.toServeRequest(any())).thenReturn(request);
        TaskAdmissionGate gate = singleSlotGate();
        AdmissionReleaseCoordinator coordinator = new AdmissionReleaseCoordinator(gate, mock(MainEventBus.class), null,
                null, timing);
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator, adapter, gate, null, coordinator);
        AsyncRuntimeHooks hooks = mock(AsyncRuntimeHooks.class);
        when(hooks.parentGate()).thenReturn(parentTaskId -> () -> {
        });
        when(hooks.roundSnapshot("parent-1")).thenReturn(Optional.of(new AsyncRoundSnapshot("parent-1", "batch-1",
                "RESUMING", "round-1", true, true, true, true, true, Map.of())));
        when(hooks.isPreClaimedResume(any(), any())).thenReturn(true);
        when(hooks.beginExecutionRound("parent-1", "batch-1")).thenReturn(Optional.empty());
        executor.setAsyncHooks(hooks);
        executor.setAsyncDelegationEnabled(true);
        RequestContext context = requestContext("parent-1", "ctx-1", true, Map.of(), parentTask());
        CapturingEventQueue queue = new CapturingEventQueue();

        A2AError error = catchThrowableOfType(
                () -> executor.execute(context, new AgentEmitter(context, queue)), A2AError.class);
        int pendingReleaseCount = coordinator.pendingReleaseCount();
        int gateCount = gate.currentCount();
        coordinator.shutdown();
        return new RejectionOutcome(error, pendingReleaseCount, gateCount, new ArrayList<>(queue.events));
    }

    private static A2AAgentExecutor executeAsyncWaitingRound(AsyncRuntimeHooks hooks) {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        A2AProtocolAdapter adapter = requestAdapter(true, Map.of(
                "runtime.parentTaskId", "parent-1",
                "runtime.remoteBatchId", "batch-1",
                "runtime.a2a.preClaimed", "batch-1",
                "runtime.a2a.executionRoundId", "round-1"));
        A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator, adapter);
        executor.setAsyncHooks(hooks);
        executor.setAsyncDelegationEnabled(true);
        stubWaitingInterruptStream(orchestrator);
        RequestContext context = asyncWaitingRoundContext();
        CapturingEventQueue queue = new CapturingEventQueue();
        executor.execute(context, new AgentEmitter(context, queue));
        return executor;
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
        when(hooks.markRoundExited(any(), any(), any())).thenReturn(true);
        return hooks;
    }

    private static void stubWaitingInterruptStream(ServeOrchestrator orchestrator) {
        Map<String, Object> waitingInterrupt = new LinkedHashMap<>();
        waitingInterrupt.put("type", "__interaction__");
        waitingInterrupt.put("state", "waiting_remote");
        waitingInterrupt.put("batchId", "batch-1");
        waitingInterrupt.put("message", "Remote agent is still running");
        waitingInterrupt.put("items", List.of());
        doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, waitingInterrupt));
            observer.onComplete();
            return null;
        }).when(orchestrator).streamQuery(any(), any());
    }

    private static RequestContext asyncWaitingRoundContext() {
        RequestContext context = requestContext("parent-1", "ctx-1", true, Map.of(), null);
        Task parent = Task.builder().id("parent-1").contextId("ctx-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED,
                        Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("waiting"))
                                .metadata(Map.of("batchId", "batch-1")).build(),
                        null))
                .build();
        when(context.getTask()).thenReturn(parent);
        return context;
    }

    private static Task parentTask() {
        return Task.builder().id("parent-1").contextId("ctx-1")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .metadata(Map.of("runtime.remoteBatchId", "batch-1")).build();
    }

    private static TaskStatusUpdateEvent waitingStatusEvent() {
        return TaskStatusUpdateEvent.builder().taskId("parent-1").contextId("ctx-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED,
                        Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("waiting"))
                                .metadata(Map.of("_interrupt",
                                        Map.of("type", "__interaction__", "state", "waiting_remote",
                                                "batchId", "batch-1")))
                                .build(),
                        null))
                .build();
    }

    private static RequestContext requestContext(String taskId, String contextId, boolean isStream,
            Map<String, Object> extraState, Task task) {
        RequestContext context = mock(RequestContext.class);
        when(context.getTaskId()).thenReturn(taskId);
        when(context.getContextId()).thenReturn(contextId);
        when(context.getMetadata()).thenReturn(Map.of());
        ServerCallContext callContext = mock(ServerCallContext.class);
        Map<String, Object> state = new HashMap<>(Map.of("_a2a_stream", isStream));
        state.putAll(extraState);
        when(callContext.getState()).thenReturn(state);
        when(context.getCallContext()).thenReturn(callContext);
        if (task != null) {
            when(context.getTask()).thenReturn(task);
        }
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

    private static void awaitCondition(BooleanSupplier condition, long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            try {
                TimeUnit.MILLISECONDS.sleep(10);
            } catch (InterruptedException interrupted) {
                return;
            }
        }
    }

    private static final class CapturingEventQueue extends EventQueue {
        private final List<Object> events = new ArrayList<>();

        @Override
        public void awaitQueuePollerStart() {
        }

        @Override
        public void signalQueuePollerStarted() {
        }

        @Override
        public void enqueueItem(EventQueueItem item) {
            events.add(item.getEvent());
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
}
