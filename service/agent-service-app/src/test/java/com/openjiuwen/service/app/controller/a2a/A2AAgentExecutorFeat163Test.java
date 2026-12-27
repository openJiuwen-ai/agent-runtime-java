/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.concurrency.PollTicket;
import com.openjiuwen.service.app.concurrency.RequestExecutionSignal;
import com.openjiuwen.service.app.concurrency.ExecutionTicket;
import com.openjiuwen.service.app.concurrency.TaskAdmissionHandoff;
import com.openjiuwen.service.app.concurrency.TaskAdmissionRuntime;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncRoundSnapshot;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncRuntimeHooks;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionGate;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionListener;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.server.events.EventQueue;
import org.a2aproject.sdk.server.events.EventQueueClosedException;
import org.a2aproject.sdk.server.events.EventQueueItem;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.Event;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * FEAT-163 executor takeover, execution-signal, and unadopted-ticket cleanup tests.
 */
class A2AAgentExecutorFeat163Test {
    @Test
    void boundTicketIsAdoptedAtStartAndSignaledOnce() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenReturn(new QueryResponse(Map.of("content", "done"), "ctx-1"));
        TaskAdmissionGate gate = gate(1, true);
        TaskAdmissionListener listener = mock(TaskAdmissionListener.class);
        AdmissionReleaseCoordinator coordinator = coordinator(gate, listener, "sync");
        RequestExecutionSignal signal = mock(RequestExecutionSignal.class);
        ServerCallContext callContext = callContext();
        PollTicket poll = coordinator.tryAcquireForPoll(TaskAdmissionHandoff.Scope.REQUEST).orElseThrow();
        assertThat(coordinator.bindRequestExecution(Optional.of(poll),
                new TaskAdmissionHandoff.ExecutionContext(callContext), signal)).isTrue();
        assertThat(poll.closeIfCurrent()).isFalse();

        A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator, requestAdapter(), gate, listener, coordinator);
        RequestContext context = requestContext(callContext);

        executor.execute(context, new AgentEmitter(context, new CapturingEventQueue()));

        verify(gate, times(1)).tryAcquire();
        verify(signal).onStarted();
        verify(signal, never()).onDeterministicNonExecution();
        verify(listener).onAdmitted("task-1", "ctx-1");
        verify(gate, never()).release();
        assertThat(coordinator.pendingReleaseCount()).isEqualTo(1);
        assertThat(coordinator.taskAdmissionRuntime().takeExecutionTicket(callContext)).isEmpty();
        assertThat(coordinator.taskAdmissionRuntime().takeExecutionSignal(callContext)).isEmpty();

        coordinator.consequenceLanded("task-1");
        verify(gate, times(1)).release();
        verify(listener).onReleased("task-1", "ctx-1");
        assertThat(coordinator.releaseGeneration()).isEqualTo(1L);
    }

    @Test
    void takeoverFailurePropagatesRecoverableAdmissionErrorAndDoesNotFailTask() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        TaskAdmissionGate gate = gate(1, true);
        TaskAdmissionListener listener = mock(TaskAdmissionListener.class);
        AdmissionReleaseCoordinator coordinator = mock(AdmissionReleaseCoordinator.class);
        TaskAdmissionRuntime runtime = mock(TaskAdmissionRuntime.class);
        ExecutionTicket executionTicket = mock(ExecutionTicket.class);
        RequestExecutionSignal signal = mock(RequestExecutionSignal.class);
        when(coordinator.taskAdmissionRuntime()).thenReturn(runtime);
        when(runtime.takeExecutionTicket(any())).thenReturn(Optional.of(executionTicket), Optional.empty());
        when(runtime.takeExecutionSignal(any())).thenReturn(Optional.of(signal), Optional.empty());
        when(runtime.takeover(any(), any(), any())).thenReturn(Optional.empty());
        A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator, requestAdapter(), gate, listener, coordinator);
        RequestContext context = requestContext(callContext());
        AgentEmitter emitter = mock(AgentEmitter.class);

        A2AError error = catchThrowableOfType(() -> executor.execute(context, emitter), A2AError.class);

        assertThat(error).isNotNull();
        assertThat(error.getDetails()).containsEntry("businessCode", "ADMISSION_TAKEOVER_FAILED");
        verify(executionTicket).abandonBeforeStart();
        verify(signal).onStartFailed();
        verify(signal, never()).onStarted();
        verify(signal, never()).onDeterministicNonExecution();
        verify(listener, never()).onAdmitted(any(), any());
        verify(emitter, never()).fail(any(A2AError.class));
        verify(emitter, never()).fail(any(org.a2aproject.sdk.spec.Message.class));
    }

    @Test
    void admittedListenerPrecedesStartWorkAndStartedSignal() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenReturn(new QueryResponse(Map.of("content", "done"), "ctx-1"));
        TaskAdmissionGate gate = gate(1, true);
        TaskAdmissionListener listener = mock(TaskAdmissionListener.class);
        AdmissionReleaseCoordinator coordinator = coordinator(gate, listener, "sync");
        RequestExecutionSignal signal = mock(RequestExecutionSignal.class);
        ServerCallContext callContext = callContext();
        PollTicket poll = coordinator.tryAcquireForPoll(TaskAdmissionHandoff.Scope.REQUEST).orElseThrow();
        coordinator.bindRequestExecution(Optional.of(poll), new TaskAdmissionHandoff.ExecutionContext(callContext),
                signal);
        A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator, requestAdapter(), gate, listener, coordinator);
        RequestContext context = requestContext(callContext);
        AgentEmitter emitter = mock(AgentEmitter.class);

        executor.execute(context, emitter);

        InOrder order = inOrder(emitter, signal, listener);
        order.verify(listener).onAdmitted("task-1", "ctx-1");
        order.verify(emitter).startWork();
        order.verify(signal).onStarted();
    }

    @Test
    void startWorkFailureDoesNotSignalStartedAndReleasesLease() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        TaskAdmissionGate gate = gate(1, true);
        TaskAdmissionListener listener = mock(TaskAdmissionListener.class);
        AdmissionReleaseCoordinator coordinator = coordinator(gate, listener, "sync");
        RequestExecutionSignal signal = mock(RequestExecutionSignal.class);
        ServerCallContext callContext = callContext();
        PollTicket poll = coordinator.tryAcquireForPoll(TaskAdmissionHandoff.Scope.REQUEST).orElseThrow();
        coordinator.bindRequestExecution(Optional.of(poll), new TaskAdmissionHandoff.ExecutionContext(callContext),
                signal);
        A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator, requestAdapter(), gate, listener, coordinator);
        RequestContext context = requestContext(callContext);
        AgentEmitter emitter = mock(AgentEmitter.class);
        org.mockito.Mockito.doThrow(new IllegalStateException("start failed")).when(emitter).startWork();

        assertThatThrownBy(() -> executor.execute(context, emitter))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("start failed");

        verify(signal).onStartFailed();
        verify(signal, never()).onStarted();
        verify(signal, never()).onDeterministicNonExecution();
        verify(listener).onAdmitted("task-1", "ctx-1");
        verify(listener).onReleased("task-1", "ctx-1");
        verify(gate, times(1)).release();
        assertThat(coordinator.pendingReleaseCount()).isZero();
    }

    @Test
    void admittedListenerFailureDoesNotSignalStartedOrDeterministic() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        TaskAdmissionGate gate = gate(1, true);
        TaskAdmissionListener listener = mock(TaskAdmissionListener.class);
        AdmissionReleaseCoordinator coordinator = coordinator(gate, listener, "sync");
        RequestExecutionSignal signal = mock(RequestExecutionSignal.class);
        ServerCallContext callContext = callContext();
        PollTicket poll = coordinator.tryAcquireForPoll(TaskAdmissionHandoff.Scope.REQUEST).orElseThrow();
        coordinator.bindRequestExecution(Optional.of(poll), new TaskAdmissionHandoff.ExecutionContext(callContext),
                signal);
        org.mockito.Mockito.doThrow(new IllegalStateException("listener failed"))
                .when(listener).onAdmitted(any(), any());
        A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator, requestAdapter(), gate, listener, coordinator);
        RequestContext context = requestContext(callContext);
        AgentEmitter emitter = mock(AgentEmitter.class);

        assertThatThrownBy(() -> executor.execute(context, emitter))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("listener failed");

        verify(signal).onStartFailed();
        verify(signal, never()).onStarted();
        verify(signal, never()).onDeterministicNonExecution();
        verify(emitter, never()).startWork();
        verify(gate, times(1)).release();
        assertThat(coordinator.pendingReleaseCount()).isZero();
    }

    @Test
    void legacyTwoArgExecutorStillSignalsStartedFromBoundContext() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenReturn(new QueryResponse(Map.of("content", "done"), "ctx-1"));
        TaskAdmissionGate gate = gate(-1, true);
        AdmissionReleaseCoordinator coordinator = coordinator(gate, null, "sync");
        RequestExecutionSignal signal = mock(RequestExecutionSignal.class);
        ServerCallContext callContext = callContext();
        assertThat(coordinator.bindRequestExecution(Optional.empty(),
                new TaskAdmissionHandoff.ExecutionContext(callContext), signal)).isTrue();

        // Legacy two-argument constructor has no admission coordinator/runtime; the bound signal
        // must still be read from the call context so sync/no-gate custom assemblies can confirm.
        A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator, requestAdapter());
        RequestContext context = requestContext(callContext);

        executor.execute(context, new AgentEmitter(context, new CapturingEventQueue()));

        verify(orchestrator).query(any());
        verify(signal).onStarted();
        verify(signal, never()).onDeterministicNonExecution();
        verify(signal, never()).onStartFailed();
    }

    @Test
    void unlimitedNoTicketStillSignalsStart() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenReturn(new QueryResponse(Map.of("content", "done"), "ctx-1"));
        TaskAdmissionGate gate = gate(-1, true);
        AdmissionReleaseCoordinator coordinator = coordinator(gate, null, "sync");
        RequestExecutionSignal signal = mock(RequestExecutionSignal.class);
        ServerCallContext callContext = callContext();
        assertThat(coordinator.bindRequestExecution(Optional.empty(),
                new TaskAdmissionHandoff.ExecutionContext(callContext), signal)).isTrue();

        A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator, requestAdapter(), gate, null, coordinator);
        RequestContext context = requestContext(callContext);

        executor.execute(context, new AgentEmitter(context, new CapturingEventQueue()));

        verify(gate, times(1)).tryAcquire();
        verify(gate, times(1)).release();
        verify(signal).onStarted();
        verify(signal, never()).onDeterministicNonExecution();
    }

    @Test
    void classificationRejectionAbandonsTicketAndSignalsDeterministicNonExecution() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        TaskAdmissionGate gate = gate(1, true);
        TaskAdmissionListener listener = mock(TaskAdmissionListener.class);
        AdmissionReleaseCoordinator coordinator = coordinator(gate, listener, "sync");
        RequestExecutionSignal signal = mock(RequestExecutionSignal.class);
        ServerCallContext callContext = callContext();
        PollTicket poll = coordinator.tryAcquireForPoll(TaskAdmissionHandoff.Scope.REQUEST).orElseThrow();
        assertThat(coordinator.bindRequestExecution(Optional.of(poll),
                new TaskAdmissionHandoff.ExecutionContext(callContext), signal)).isTrue();

        A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator, requestAdapter(), gate, listener, coordinator);
        AsyncRuntimeHooks hooks = mock(AsyncRuntimeHooks.class);
        when(hooks.roundSnapshot("task-1")).thenReturn(Optional.of(new AsyncRoundSnapshot("task-1", "batch-1",
                "WAITING_REMOTE", "round-1", true, false, false, false, false, Map.of())));
        executor.setAsyncHooks(hooks);
        executor.setAsyncDelegationEnabled(true);
        RequestContext context = requestContext(callContext);

        A2AError error = catchThrowableOfType(() -> executor.execute(context,
                new AgentEmitter(context, new CapturingEventQueue())), A2AError.class);

        assertThat(error).isNotNull();
        verify(signal).onDeterministicNonExecution();
        verify(signal, never()).onStarted();
        verify(listener, never()).onAdmitted(any(), any());
        verify(gate, times(1)).release();
        assertThat(coordinator.pendingReleaseCount()).isZero();
        verify(orchestrator, never()).query(any());
    }

    @Test
    void continueTaskWithBoundTicketUsesSameTakeoverAndSignalPath() {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        when(orchestrator.query(any())).thenReturn(new QueryResponse(Map.of("content", "done"), "ctx-1"));
        TaskAdmissionGate gate = gate(1, true);
        TaskAdmissionListener listener = mock(TaskAdmissionListener.class);
        AdmissionReleaseCoordinator coordinator = coordinator(gate, listener, "sync");
        RequestExecutionSignal signal = mock(RequestExecutionSignal.class);
        ServerCallContext callContext = callContext();
        PollTicket poll = coordinator.tryAcquireForPoll(TaskAdmissionHandoff.Scope.REQUEST).orElseThrow();
        coordinator.bindRequestExecution(Optional.of(poll), new TaskAdmissionHandoff.ExecutionContext(callContext),
                signal);

        A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator, requestAdapter(), gate, listener, coordinator);
        RequestContext context = requestContext(callContext);
        ServeRequest continuation = new ServeRequest();
        continuation.setConversationId("ctx-1");
        continuation.setStream(false);
        continuation.setMetadata(Map.of());

        executor.continueTask(context, continuation, new AgentEmitter(context, new CapturingEventQueue()));

        verify(gate, times(1)).tryAcquire();
        verify(signal).onStarted();
        verify(listener).onAdmitted("task-1", "ctx-1");
        assertThat(coordinator.pendingReleaseCount()).isEqualTo(1);
        coordinator.consequenceLanded("task-1");
        verify(gate, times(1)).release();
        verify(listener).onReleased("task-1", "ctx-1");
    }

    @Test
    void conversationBusySignalsDeterministicNonExecutionAndAbandonsTicket() throws Exception {
        ServeOrchestrator orchestrator = mock(ServeOrchestrator.class);
        java.util.concurrent.CountDownLatch queryStarted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseQuery = new java.util.concurrent.CountDownLatch(1);
        when(orchestrator.query(any())).thenAnswer(invocation -> {
            queryStarted.countDown();
            releaseQuery.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return new QueryResponse(Map.of("content", "done"), "ctx-1");
        });
        TaskAdmissionGate gate = gate(1, true);
        AdmissionReleaseCoordinator coordinator = mock(AdmissionReleaseCoordinator.class);
        TaskAdmissionRuntime runtime = mock(TaskAdmissionRuntime.class);
        ExecutionTicket executionTicket = mock(ExecutionTicket.class);
        RequestExecutionSignal signal = mock(RequestExecutionSignal.class);
        when(coordinator.taskAdmissionRuntime()).thenReturn(runtime);
        when(runtime.takeExecutionTicket(any())).thenReturn(Optional.empty(), Optional.of(executionTicket),
                Optional.empty());
        when(runtime.takeExecutionSignal(any())).thenReturn(Optional.empty(), Optional.of(signal), Optional.empty());
        A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator, requestAdapter(), gate, null, coordinator);
        ServerCallContext firstCall = callContext();
        RequestContext firstContext = requestContext(firstCall);
        Thread first = new Thread(() -> executor.execute(firstContext, mock(AgentEmitter.class)));
        first.start();
        assertThat(queryStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

        ServerCallContext secondCall = callContext();
        RequestContext secondContext = requestContext(secondCall);
        A2AError error = catchThrowableOfType(() -> executor.execute(secondContext, mock(AgentEmitter.class)),
                A2AError.class);

        assertThat(error).isNotNull();
        assertThat(error.getDetails()).containsEntry("businessCode", "CONVERSATION_BUSY");
        verify(signal).onDeterministicNonExecution();
        verify(signal, never()).onStarted();
        verify(signal, never()).onStartFailed();
        verify(executionTicket).abandonBeforeStart();
        releaseQuery.countDown();
        first.join(5000L);
    }

    private static AdmissionReleaseCoordinator coordinator(TaskAdmissionGate gate, TaskAdmissionListener listener,
            String mode) {
        A2AProperties properties = new A2AProperties();
        properties.getDelegation().setMode(mode);
        return new AdmissionReleaseCoordinator(gate, mock(MainEventBus.class), null, properties, listener);
    }

    private static TaskAdmissionGate gate(int limit, boolean tryAcquire) {
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.limit()).thenReturn(limit);
        when(gate.tryAcquire()).thenReturn(tryAcquire);
        when(gate.currentCount()).thenReturn(0);
        return gate;
    }

    private static A2AProtocolAdapter requestAdapter() {
        A2AProtocolAdapter adapter = mock(A2AProtocolAdapter.class);
        ServeRequest request = new ServeRequest();
        request.setConversationId("ctx-1");
        request.setStream(false);
        request.setMetadata(Map.of());
        when(adapter.toServeRequest(any())).thenReturn(request);
        return adapter;
    }

    private static ServerCallContext callContext() {
        return new ServerCallContext(UnauthenticatedUser.INSTANCE, new ConcurrentHashMap<>(), Set.of());
    }

    private static RequestContext requestContext(ServerCallContext callContext) {
        RequestContext context = mock(RequestContext.class);
        when(context.getTaskId()).thenReturn("task-1");
        when(context.getContextId()).thenReturn("ctx-1");
        when(context.getMetadata()).thenReturn(Map.of());
        when(context.getCallContext()).thenReturn(callContext);
        return context;
    }

    private static final class CapturingEventQueue extends EventQueue {
        private final List<Event> events = new ArrayList<>();
        private final AtomicInteger sizeCalls = new AtomicInteger();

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
}
