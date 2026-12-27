/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.concurrency.ExecutionTicket;
import com.openjiuwen.service.app.concurrency.PollTicket;
import com.openjiuwen.service.app.concurrency.TaskAdmissionRuntime;
import com.openjiuwen.service.app.orchestrator.RecoveryDeferredCallback;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncParentGate;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncRoundSnapshot;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncRuntimeHooks;
import com.openjiuwen.service.spec.dto.ServeRequest;

import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.A2AErrorCodes;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * FEAT-163 recovery continuation ticket binding and deferred callback tests.
 */
class A2ATaskContinuationFeat163Test {
    @Test
    void asyncRecoveryBindsTicketAndDefersInsteadOfRetryingOnConversationBusy() {
        TaskStore store = mock(TaskStore.class);
        when(store.get("parent-1")).thenReturn(inputRequiredTask());
        A2AAgentExecutor executor = mock(A2AAgentExecutor.class);
        org.mockito.Mockito.doThrow(new A2AError(A2AErrorCodes.INTERNAL.code(),
                "Conversation already executing", Map.of("businessCode", "CONVERSATION_BUSY")))
                .when(executor).continueTask(any(), any(), any());
        @SuppressWarnings("unchecked")
        ObjectProvider<A2AAgentExecutor> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(executor);
        A2ATaskContinuation continuation = new A2ATaskContinuation(store,
                new InMemoryQueueManager(null, new MainEventBus()), provider, Runnable::run, 20L);
        AsyncRuntimeHooks hooks = asyncHooks();
        continuation.setAsyncHooks(hooks);
        continuation.configureAsyncDelegation(true, Runnable::run);
        TaskAdmissionRuntime runtime = mock(TaskAdmissionRuntime.class);
        ExecutionTicket executionTicket = mock(ExecutionTicket.class);
        PollTicket pollTicket = mock(PollTicket.class);
        when(runtime.bindRecoveryExecution(eq(pollTicket), any())).thenReturn(Optional.of(executionTicket));
        RecoveryDeferredCallback callback = mock(RecoveryDeferredCallback.class);
        continuation.configureRecovery(runtime, callback);
        try {
            continuation.submitWithTicket(asyncRequest(), pollTicket);

            verify(runtime).bindRecoveryExecution(eq(pollTicket), any());
            ArgumentCaptor<RecoveryDeferredCallback.RecoveryDeferred> deferred = ArgumentCaptor.forClass(
                    RecoveryDeferredCallback.RecoveryDeferred.class);
            verify(callback).onDeferred(deferred.capture());
            assertThat(deferred.getValue().parentTaskId()).isEqualTo("parent-1");
            assertThat(deferred.getValue().batchId()).isEqualTo("batch-1");
            assertThat(deferred.getValue().executionTicketOrNull()).isSameAs(executionTicket);
            verify(executor).continueTask(any(), any(), any());
        } finally {
            continuation.shutdown();
        }
    }

    @Test
    void deferredCallbackRunsAfterInFlightMarkerRemovalSoImmediateResubmitDispatches() {
        TaskStore store = mock(TaskStore.class);
        when(store.get("parent-1")).thenReturn(inputRequiredTask());
        A2AAgentExecutor executor = mock(A2AAgentExecutor.class);
        AtomicInteger calls = new AtomicInteger();
        org.mockito.Mockito.doAnswer(invocation -> {
            if (calls.incrementAndGet() == 1) {
                throw new A2AError(A2AErrorCodes.INTERNAL.code(), "Conversation already executing",
                        Map.of("businessCode", "CONVERSATION_BUSY"));
            }
            return null;
        }).when(executor).continueTask(any(), any(), any());
        @SuppressWarnings("unchecked")
        ObjectProvider<A2AAgentExecutor> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(executor);
        A2ATaskContinuation continuation = new A2ATaskContinuation(store,
                new InMemoryQueueManager(null, new MainEventBus()), provider, Runnable::run, 20L);
        continuation.setAsyncHooks(asyncHooks());
        continuation.configureAsyncDelegation(true, Runnable::run);
        TaskAdmissionRuntime runtime = mock(TaskAdmissionRuntime.class);
        ExecutionTicket firstExec = mock(ExecutionTicket.class);
        ExecutionTicket secondExec = mock(ExecutionTicket.class);
        PollTicket firstTicket = mock(PollTicket.class);
        PollTicket secondTicket = mock(PollTicket.class);
        when(runtime.bindRecoveryExecution(eq(firstTicket), any())).thenReturn(Optional.of(firstExec));
        when(runtime.bindRecoveryExecution(eq(secondTicket), any())).thenReturn(Optional.of(secondExec));
        AtomicReference<A2ATaskContinuation> reference = new AtomicReference<>(continuation);
        RecoveryDeferredCallback callback = deferred -> reference.get().submitWithTicket(asyncRequest(), secondTicket);
        continuation.configureRecovery(runtime, callback);
        try {
            continuation.submitWithTicket(asyncRequest(), firstTicket);

            assertThat(calls).hasValue(2);
            verify(runtime).bindRecoveryExecution(eq(secondTicket), any());
        } finally {
            continuation.shutdown();
        }
    }

    @Test
    void unexpectedPreStartRuntimeExceptionDefersRecovery() {
        TaskStore store = mock(TaskStore.class);
        when(store.get("parent-1")).thenReturn(inputRequiredTask());
        A2AAgentExecutor executor = mock(A2AAgentExecutor.class);
        org.mockito.Mockito.doThrow(new RuntimeException("unexpected pre-start failure"))
                .when(executor).continueTask(any(), any(), any());
        @SuppressWarnings("unchecked")
        ObjectProvider<A2AAgentExecutor> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(executor);
        A2ATaskContinuation continuation = new A2ATaskContinuation(store,
                new InMemoryQueueManager(null, new MainEventBus()), provider, Runnable::run, 20L);
        continuation.setAsyncHooks(asyncHooks());
        continuation.configureAsyncDelegation(true, Runnable::run);
        TaskAdmissionRuntime runtime = mock(TaskAdmissionRuntime.class);
        ExecutionTicket executionTicket = mock(ExecutionTicket.class);
        PollTicket pollTicket = mock(PollTicket.class);
        when(runtime.bindRecoveryExecution(eq(pollTicket), any())).thenReturn(Optional.of(executionTicket));
        RecoveryDeferredCallback callback = mock(RecoveryDeferredCallback.class);
        continuation.configureRecovery(runtime, callback);
        try {
            continuation.submitWithTicket(asyncRequest(), pollTicket);

            ArgumentCaptor<RecoveryDeferredCallback.RecoveryDeferred> deferred = ArgumentCaptor.forClass(
                    RecoveryDeferredCallback.RecoveryDeferred.class);
            verify(callback).onDeferred(deferred.capture());
            assertThat(deferred.getValue().executionTicketOrNull()).isSameAs(executionTicket);
            assertThat(deferred.getValue().reason()).isEqualTo("CONTINUATION_DISPATCH_FAILED");
        } finally {
            continuation.shutdown();
        }
    }

    @Test
    void bindFailureClosesPollTicketAndDefersWithNullExecutionTicket() {
        TaskStore store = mock(TaskStore.class);
        when(store.get("parent-1")).thenReturn(inputRequiredTask());
        A2AAgentExecutor executor = mock(A2AAgentExecutor.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<A2AAgentExecutor> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(executor);
        A2ATaskContinuation continuation = new A2ATaskContinuation(store,
                new InMemoryQueueManager(null, new MainEventBus()), provider, Runnable::run, 20L);
        continuation.setAsyncHooks(asyncHooks());
        continuation.configureAsyncDelegation(true, Runnable::run);
        TaskAdmissionRuntime runtime = mock(TaskAdmissionRuntime.class);
        PollTicket pollTicket = mock(PollTicket.class);
        when(pollTicket.closeIfCurrent()).thenReturn(true);
        when(runtime.bindRecoveryExecution(eq(pollTicket), any())).thenReturn(Optional.empty());
        RecoveryDeferredCallback callback = mock(RecoveryDeferredCallback.class);
        continuation.configureRecovery(runtime, callback);
        try {
            continuation.submitWithTicket(asyncRequest(), pollTicket);

            ArgumentCaptor<RecoveryDeferredCallback.RecoveryDeferred> deferred = ArgumentCaptor.forClass(
                    RecoveryDeferredCallback.RecoveryDeferred.class);
            verify(callback).onDeferred(deferred.capture());
            assertThat(deferred.getValue().executionTicketOrNull()).isNull();
            verify(pollTicket).closeIfCurrent();
            verify(executor, never()).continueTask(any(), any(), any());
        } finally {
            continuation.shutdown();
        }
    }

    private static AsyncRuntimeHooks asyncHooks() {
        AsyncRuntimeHooks hooks = mock(AsyncRuntimeHooks.class);
        AsyncParentGate gate = parentTaskId -> () -> {
        };
        when(hooks.parentGate()).thenReturn(gate);
        when(hooks.roundSnapshot("parent-1")).thenReturn(Optional.of(new AsyncRoundSnapshot("parent-1", "batch-1",
                "READY_TO_RESUME", "round-1", true, true, true, true, true, Map.of())));
        when(hooks.isPreClaimedResume(any(), eq("batch-1"))).thenReturn(true);
        return hooks;
    }

    private static Task inputRequiredTask() {
        return Task.builder().id("parent-1").contextId("ctx-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED))
                .metadata(Map.of("runtime.remoteBatchId", "batch-1")).build();
    }

    private static ServeRequest asyncRequest() {
        ServeRequest request = new ServeRequest();
        request.setConversationId("ctx-1");
        request.setMetadata(Map.of("runtime.parentTaskId", "parent-1", "runtime.remoteBatchId", "batch-1",
                "runtime.a2a.preClaimed", "batch-1", "runtime.a2a.executionRoundId", "round-1"));
        return request;
    }
}
