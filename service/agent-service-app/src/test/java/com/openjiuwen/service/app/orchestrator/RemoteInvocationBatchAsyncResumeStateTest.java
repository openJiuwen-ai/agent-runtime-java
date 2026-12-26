/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.controller.a2a.A2AAgentExecutor;
import com.openjiuwen.service.app.controller.a2a.A2AProtocolAdapter;
import com.openjiuwen.service.app.controller.a2a.A2ATaskContinuation;
import com.openjiuwen.service.app.controller.a2a.AdmissionReleaseCoordinator;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.service.app.lifecycle.ActiveStreamRegistry;
import com.openjiuwen.service.app.lifecycle.StreamCancellationHandle;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncAccepted;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncDelegationReceipt;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncInputRequired;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncTerminalTask;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionGate;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.QueueManager;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Tests for async resume state: resume claim release ordering (C2),
 * zero remaining result budget (C3), conversation reset cleanup (C5), and async
 * continuation rejection handling (C1).
 *
 * @since 0.1.6
 */
class RemoteInvocationBatchAsyncResumeStateTest {
    private static final String SHADOW_PREFIX = "shadow:test-agent:";

    @Test
    void releasePreClaimedResumeSaveFailureMustKeepResumeClaim() {
        InMemoryTaskStore realStore = new InMemoryTaskStore();
        TaskStore flaky = mock(TaskStore.class, delegatesTo(realStore));
        RemoteAgentCaller client = pendingClient();
        List<ServeRequest> continuations = Collections.synchronizedList(new ArrayList<>());
        RemoteInvocationBatchCoordinator coordinator = new RemoteInvocationBatchCoordinator(flaky, client,
                "test-agent", 3, 10, 30, continuations::add, null, null);
        coordinator.enableAsyncDelegation(true);
        String parentTaskId = "parent-c2";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(realStore, parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(realStore, parentTaskId, 0).get("correlationId"));
        saveParentWaiting(realStore, parentTaskId, batchId);
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onTerminalTask(AsyncTerminalTask.complete(correlationId,
                completedTask("remote-a", "done")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(continuations).hasSize(1);
        assertThat(coordinator.hasValidResumeClaim(parentTaskId, batchId)).isTrue();
        assertThat(shadowSnapshot(realStore, parentTaskId)).containsEntry("state", "RESUMING");

        doThrow(new IllegalStateException("store down")).when(flaky).save(any(), anyBoolean());
        coordinator.releasePreClaimedResume(parentTaskId, batchId, roundToken);

        boolean hasClaim = coordinator.hasValidResumeClaim(parentTaskId, batchId);
        String state = String.valueOf(shadowSnapshot(realStore, parentTaskId).get("state"));
        assertThat(hasClaim)
                .as("failed shadow save must keep the resume claim instead of leaving RESUMING without a claim")
                .isTrue();
        assertThat(state).isEqualTo("RESUMING");

        doAnswer(invocation -> {
            realStore.save(invocation.getArgument(0), invocation.getArgument(1));
            return null;
        }).when(flaky).save(any(), anyBoolean());
        assertThat(coordinator.releasePreClaimedResume(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(shadowSnapshot(realStore, parentTaskId)).containsEntry("state", "READY_TO_RESUME");
        assertThat(coordinator.hasValidResumeClaim(parentTaskId, batchId)).isFalse();
    }

    @Test
    void releasePreClaimedResumeRecoversAfterStoreRestored() {
        InMemoryTaskStore realStore = new InMemoryTaskStore();
        TaskStore flaky = mock(TaskStore.class, delegatesTo(realStore));
        RemoteAgentCaller client = pendingClient();
        List<ServeRequest> continuations = Collections.synchronizedList(new ArrayList<>());
        RemoteInvocationBatchCoordinator coordinator = new RemoteInvocationBatchCoordinator(flaky, client,
                "test-agent", 3, 10, 30, continuations::add, null, null);
        coordinator.enableAsyncDelegation(true);
        String parentTaskId = "parent-c2-recover";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(realStore, parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(realStore, parentTaskId, 0).get("correlationId"));
        saveParentWaiting(realStore, parentTaskId, batchId);
        coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a"));
        coordinator.onTerminalTask(AsyncTerminalTask.complete(correlationId, completedTask("remote-a", "done")));
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();

        doThrow(new IllegalStateException("store down")).when(flaky).save(any(), anyBoolean());
        assertThat(coordinator.releasePreClaimedResume(parentTaskId, batchId, roundToken)).isFalse();
        assertThat(shadowSnapshot(realStore, parentTaskId)).containsEntry("state", "RESUMING");

        doAnswer(invocation -> {
            realStore.save(invocation.getArgument(0), invocation.getArgument(1));
            return null;
        }).when(flaky).save(any(), anyBoolean());
        assertThat(coordinator.releasePreClaimedResume(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(shadowSnapshot(realStore, parentTaskId)).containsEntry("state", "READY_TO_RESUME");
        assertThat(coordinator.hasValidResumeClaim(parentTaskId, batchId)).isFalse();
    }

    @Test
    void zeroRemainingResultBudgetMustNotDisableDeadline() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        InMemoryTaskStore store = new InMemoryTaskStore();
        RemoteInvocationBatchCoordinator coordinator = new RemoteInvocationBatchCoordinator(store, pendingClient(),
                "test-agent", 3, 10, 30, ignored -> { }, null, null);
        coordinator.enableAsyncDelegation(true);
        coordinator.configureAsyncDeadlines(10_000L, clock::get);
        String parentTaskId = "parent-c3";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        String correlationId = String.valueOf(shadowMember(store, parentTaskId, 0).get("correlationId"));
        long t0 = clock.get();
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(shadowMember(store, parentTaskId, 0)).containsEntry("waitPhase", "WAITING_RESULT")
                .containsEntry("deadlineMillisEpoch", t0 + 10_000L);

        // Input-required arrives after the T2 deadline already passed: pausedRemaining() clamps to 0.
        clock.set(t0 + 15_000L);
        coordinator.onInputRequired(new AsyncInputRequired(correlationId, inputTask("remote-a", "need details")));
        String batchId = startPausedResume(coordinator, store, parentTaskId);
        assertBudgetExpiry(store, coordinator, parentTaskId, batchId, clock);
    }

    private static String startPausedResume(RemoteInvocationBatchCoordinator coordinator, InMemoryTaskStore store,
            String parentTaskId) {
        Map<String, Object> snapshot = shadowSnapshot(store, parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        saveParentWaiting(store, parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        if ("INPUT_REQUIRED".equals(String.valueOf(shadowMember(store, parentTaskId, 0).get("state")))) {
            ServeRequest resumeRequest = request(parentTaskId, Map.of(
                    "runtime.remoteToolInputs", Map.of("call-a", "answer"),
                    "runtime.remoteBatchId", batchId,
                    "runtime.a2a.executionRoundId", roundToken));
            coordinator.resume(resumeRequest, mock(QueryStreamObserver.class)).orElseThrow().join();
        }
        return batchId;
    }

    private static void assertBudgetExpiry(InMemoryTaskStore store, RemoteInvocationBatchCoordinator coordinator,
            String parentTaskId, String batchId, AtomicLong clock) {
        long now = clock.get();
        Map<String, Object> resumed = shadowMember(store, parentTaskId, 0);
        boolean isFailedImmediately = "FAILED".equals(String.valueOf(resumed.get("state")));
        if (!isFailedImmediately) {
            Object rawDeadline = resumed.get("deadlineMillisEpoch");
            assertThat(rawDeadline)
                    .as("zero remaining result budget must yield a due deadline instead of a disabled timeout")
                    .isInstanceOf(Number.class);
            if (!(rawDeadline instanceof Number number)) {
                throw new AssertionError("deadlineMillisEpoch must be numeric: " + rawDeadline);
            }
            long deadline = number.longValue();
            assertThat(deadline).isGreaterThan(0L).isLessThanOrEqualTo(now);
            assertThat(coordinator.expireDeadlines(parentTaskId, batchId, deadline)).isIn(0L, -1L);
        }
        awaitCondition(() -> "FAILED".equals(String.valueOf(shadowMember(store, parentTaskId, 0).get("state"))),
                2_000L);
        Map<String, Object> finalMember = shadowMember(store, parentTaskId, 0);
        assertThat(finalMember).containsEntry("state", "FAILED")
                .containsEntry("resultCategory", "REMOTE_UNAVAILABLE");
        assertThat(terminalFactOf(store, parentTaskId, 0)).containsEntry("reasonCode", "RESULT_TIMEOUT");
    }

    @Test
    void resetConversationClosesCorrelationAndNotifiesCloseListener() {
        InMemoryTaskStore store = new InMemoryTaskStore();
        RemoteAgentCaller client = pendingClient();
        A2AEnabledServeOrchestrator orchestrator = orchestrator(store, client, mock(A2ATaskContinuation.class));
        orchestrator.enableAsyncDelegation(true);
        List<String> closed = Collections.synchronizedList(new ArrayList<>());
        orchestrator.registerClosedListener(closed::add);
        String parentTaskId = "parent-c5-late";
        saveParentWaiting(store, parentTaskId, "pending-batch");
        orchestrator.batchCoordinator().execute(batch("call-a"), request(parentTaskId),
                mock(QueryStreamObserver.class)).join();
        String correlationId = String.valueOf(shadowMember(store, parentTaskId, 0).get("correlationId"));
        assertThat(correlationId).isNotBlank();
        assertThat(store.get(SHADOW_PREFIX + parentTaskId)).isNotNull();

        orchestrator.resetConversation("conversation-1");

        assertThat(store.get(SHADOW_PREFIX + parentTaskId)).isNull();
        assertThat(store.get(parentTaskId)).isNull();
        assertThat(orchestrator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .as("late fact after conversation reset must be CLOSED")
                .isEqualTo(AsyncDelegationReceipt.CLOSED);
        assertThat(closed).contains(correlationId);
    }

    @Test
    void resetConversationPreventsInFlightBatchFromRecreatingShadow() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore();
        CompletableFuture<RemoteCallOutcome> remoteFuture = new CompletableFuture<>();
        AtomicReference<String> correlation = new AtomicReference<>();
        RemoteAgentCaller client = mock(RemoteAgentCaller.class);
        when(client.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            correlation.set(String.valueOf(call.metadata().get("runtime.a2a.correlationId")));
            return remoteFuture;
        });
        A2AEnabledServeOrchestrator orchestrator = orchestrator(store, client, mock(A2ATaskContinuation.class));
        orchestrator.enableAsyncDelegation(true);
        String parentTaskId = "parent-c5-inflight";
        CompletableFuture<RemoteInvocationBatchCoordinator.BatchResolution> batchFuture = orchestrator
                .batchCoordinator().execute(batch("call-a"), request(parentTaskId),
                        mock(QueryStreamObserver.class));
        assertThat(store.get(SHADOW_PREFIX + parentTaskId)).isNotNull();
        assertThat(correlation.get()).isNotBlank();

        orchestrator.resetConversation("conversation-1");
        assertThat(store.get(SHADOW_PREFIX + parentTaskId)).isNull();

        remoteFuture.complete(pendingOutcome(correlation.get()));
        batchFuture.get(5, TimeUnit.SECONDS);

        assertThat(store.get(SHADOW_PREFIX + parentTaskId))
                .as("in-flight batch settled after reset must not recreate the deleted shadow")
                .isNull();
        assertThat(orchestrator.onAccepted(new AsyncAccepted(correlation.get(), "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.CLOSED);
    }

    @Test
    void asyncContinuationAdmissionRejectionMustRetryAndKeepResumeClaim() {
        InMemoryTaskStore store = new InMemoryTaskStore();
        RemoteAgentCaller client = pendingClient();
        AtomicInteger acquireAttempts = new AtomicInteger();
        TaskAdmissionGate gate = rejectingGate(acquireAttempts);
        A2AAgentExecutor agentExecutor = rejectingExecutor(gate);
        @SuppressWarnings("unchecked")
        ObjectProvider<A2AAgentExecutor> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(agentExecutor);
        A2ATaskContinuation continuation = new A2ATaskContinuation(store,
                new InMemoryQueueManager(null, new MainEventBus()), provider, Runnable::run);
        ReflectionTestUtils.setField(continuation, "retryBaseDelayMs", 20L);
        A2AEnabledServeOrchestrator orchestrator = orchestrator(store, client, continuation);
        orchestrator.enableAsyncDelegation(true);
        try {
            String parentTaskId = "parent-c1-retry";
            orchestrator.batchCoordinator().execute(batch("call-a"), request(parentTaskId),
                    mock(QueryStreamObserver.class)).join();
            Map<String, Object> snapshot = shadowSnapshot(store, parentTaskId);
            String batchId = String.valueOf(snapshot.get("batchId"));
            String roundToken = String.valueOf(snapshot.get("executionRoundId"));
            String correlationId = String.valueOf(shadowMember(store, parentTaskId, 0).get("correlationId"));
            saveParentWaiting(store, parentTaskId, batchId);
            assertThat(orchestrator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                    .isEqualTo(AsyncDelegationReceipt.PERSISTED);
            assertThat(orchestrator.onTerminalTask(AsyncTerminalTask.complete(correlationId,
                    completedTask("remote-a", "done")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);
            assertThat(orchestrator.batchCoordinator().markWaitingPersisted(parentTaskId, batchId, roundToken))
                    .isTrue();
            assertThat(orchestrator.batchCoordinator().markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
            assertThat(acquireAttempts.get()).isEqualTo(1);

            assertThat(orchestrator.batchCoordinator().hasValidResumeClaim(parentTaskId, batchId))
                    .as("admission rejection must keep the same resume attempt/claim for backoff retry")
                    .isTrue();
            assertThat(shadowSnapshot(store, parentTaskId)).containsEntry("state", "RESUMING");
            awaitCondition(() -> acquireAttempts.get() >= 2, 2_000L);
            assertThat(acquireAttempts.get())
                    .as("admission rejection must retry with backoff")
                    .isGreaterThanOrEqualTo(2);
        } finally {
            continuation.shutdown();
        }
    }

    @Test
    void asyncContinuationRetryExhaustionFailsParentResumeFailed() {
        InMemoryTaskStore store = new InMemoryTaskStore();
        RemoteAgentCaller client = pendingClient();
        AtomicInteger acquireAttempts = new AtomicInteger();
        TaskAdmissionGate gate = rejectingGate(acquireAttempts);
        A2AAgentExecutor agentExecutor = rejectingExecutor(gate);
        @SuppressWarnings("unchecked")
        ObjectProvider<A2AAgentExecutor> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(agentExecutor);
        A2ATaskContinuation continuation = new A2ATaskContinuation(store,
                new InMemoryQueueManager(null, new MainEventBus()), provider, Runnable::run);
        ReflectionTestUtils.setField(continuation, "retryBaseDelayMs", 20L);
        A2AEnabledServeOrchestrator orchestrator = orchestrator(store, client, continuation);
        orchestrator.enableAsyncDelegation(true);
        try {
            String parentTaskId = "parent-c1-exhaust";
            orchestrator.batchCoordinator().execute(batch("call-a"), request(parentTaskId),
                    mock(QueryStreamObserver.class)).join();
            Map<String, Object> snapshot = shadowSnapshot(store, parentTaskId);
            String batchId = String.valueOf(snapshot.get("batchId"));
            String roundToken = String.valueOf(snapshot.get("executionRoundId"));
            String correlationId = String.valueOf(shadowMember(store, parentTaskId, 0).get("correlationId"));
            saveParentWaiting(store, parentTaskId, batchId);
            assertThat(orchestrator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                    .isEqualTo(AsyncDelegationReceipt.PERSISTED);
            assertThat(orchestrator.onTerminalTask(AsyncTerminalTask.complete(correlationId,
                    completedTask("remote-a", "done")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);
            assertThat(orchestrator.batchCoordinator().markWaitingPersisted(parentTaskId, batchId, roundToken))
                    .isTrue();
            assertThat(orchestrator.batchCoordinator().markRoundExited(parentTaskId, batchId, roundToken)).isTrue();

            assertThat(shadowStateOrNull(store, parentTaskId))
                    .as("a failed resume attempt must not reopen READY_TO_RESUME while retrying")
                    .isNotEqualTo("READY_TO_RESUME");
            awaitCondition(() -> acquireAttempts.get() >= 6, 4_000L);
            assertThat(acquireAttempts.get()).as("admission retry budget must be exercised")
                    .isGreaterThanOrEqualTo(6);
            Task parent = store.get(parentTaskId);
            assertThat(parent).isNotNull();
            assertThat(parent.status().state())
                    .as("exhausted resume retries must close the parent task as FAILED with RESUME_FAILED")
                    .isEqualTo(TaskState.TASK_STATE_FAILED);
            assertThat(shadowStateOrNull(store, parentTaskId)).isNotEqualTo("READY_TO_RESUME");
            assertThat(serializedResumeFailureVisible(parent, store, parentTaskId))
                    .as("RESUME_FAILED must be recorded on the failed parent/shadow")
                    .isTrue();
        } finally {
            continuation.shutdown();
        }
    }

    @Test
    void asyncContinuationFailureFailsParentWithoutReopeningReady() {
        InMemoryTaskStore store = new InMemoryTaskStore();
        RemoteAgentCaller client = pendingClient();
        QueueManager queues = mock(QueueManager.class);
        when(queues.createOrTap(anyString())).thenThrow(new IllegalStateException("queue unavailable"));
        @SuppressWarnings("unchecked")
        ObjectProvider<A2AAgentExecutor> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(mock(A2AAgentExecutor.class));
        A2ATaskContinuation continuation = new A2ATaskContinuation(store, queues, provider, Runnable::run);
        ReflectionTestUtils.setField(continuation, "retryBaseDelayMs", 20L);
        A2AEnabledServeOrchestrator orchestrator = orchestrator(store, client, continuation);
        orchestrator.enableAsyncDelegation(true);
        try {
            String parentTaskId = "parent-c1-non-admission";
            orchestrator.batchCoordinator().execute(batch("call-a"), request(parentTaskId),
                    mock(QueryStreamObserver.class)).join();
            Map<String, Object> snapshot = shadowSnapshot(store, parentTaskId);
            String batchId = String.valueOf(snapshot.get("batchId"));
            String roundToken = String.valueOf(snapshot.get("executionRoundId"));
            String correlationId = String.valueOf(shadowMember(store, parentTaskId, 0).get("correlationId"));
            saveParentWaiting(store, parentTaskId, batchId);
            assertThat(orchestrator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                    .isEqualTo(AsyncDelegationReceipt.PERSISTED);
            assertThat(orchestrator.onTerminalTask(AsyncTerminalTask.complete(correlationId,
                    completedTask("remote-a", "done")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);
            assertThat(orchestrator.batchCoordinator().markWaitingPersisted(parentTaskId, batchId, roundToken))
                    .isTrue();
            assertThat(orchestrator.batchCoordinator().markRoundExited(parentTaskId, batchId, roundToken)).isTrue();

            Task parent = store.get(parentTaskId);
            assertThat(parent).isNotNull();
            assertThat(parent.status().state())
                    .as("non-admission resume failure must close the parent task as FAILED")
                    .isEqualTo(TaskState.TASK_STATE_FAILED);
            assertThat(shadowStateOrNull(store, parentTaskId)).isNotEqualTo("READY_TO_RESUME");
            assertThat(serializedResumeFailureVisible(parent, store, parentTaskId))
                    .as("RESUME_FAILED must be recorded on the failed parent/shadow")
                    .isTrue();
        } finally {
            continuation.shutdown();
        }
    }

    @Test
    void cancelClosesActiveAsyncBatchWithoutAffectingOtherTasks() {
        InMemoryTaskStore store = new InMemoryTaskStore();
        RemoteAgentCaller client = pendingClient();
        A2AEnabledServeOrchestrator orchestrator = orchestrator(store, client, mock(A2ATaskContinuation.class));
        orchestrator.configureAsyncTimeouts(60_000L, 60_000L);
        orchestrator.enableAsyncDelegation(true);
        try {
            List<String> closed = Collections.synchronizedList(new ArrayList<>());
            orchestrator.registerClosedListener(closed::add);
            String parentTaskId = "parent-cancel-cleanup";
            String otherParentTaskId = "parent-cancel-other";
            orchestrator.batchCoordinator().execute(batch("call-a"), request(parentTaskId),
                    mock(QueryStreamObserver.class)).join();
            orchestrator.batchCoordinator().execute(batch("call-b"), request(otherParentTaskId),
                    mock(QueryStreamObserver.class)).join();
            String correlationId = String.valueOf(shadowMember(store, parentTaskId, 0).get("correlationId"));
            String otherCorrelationId = String.valueOf(shadowMember(store, otherParentTaskId, 0).get("correlationId"));
            assertThat(deadlineKeys(orchestrator)).anyMatch(key -> key.startsWith(parentTaskId + "|"));
            assertThat(deadlineKeys(orchestrator)).anyMatch(key -> key.startsWith(otherParentTaskId + "|"));

            A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator, mock(A2AProtocolAdapter.class));
            RequestContext context = mock(RequestContext.class);
            when(context.getContextId()).thenReturn("conversation-1");
            when(context.getTaskId()).thenReturn(parentTaskId);
            executor.cancel(context, mock(AgentEmitter.class));

            assertThat(closed).contains(correlationId).doesNotContain(otherCorrelationId);
            assertThat(orchestrator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                    .as("late fact after task cancel must be CLOSED")
                    .isEqualTo(AsyncDelegationReceipt.CLOSED);
            assertThat(deadlineKeys(orchestrator))
                    .noneMatch(key -> key.startsWith(parentTaskId + "|"))
                    .anyMatch(key -> key.startsWith(otherParentTaskId + "|"));
            assertThat(deadlineFutureKeys(orchestrator))
                    .noneMatch(key -> key.startsWith(parentTaskId + "|"))
                    .anyMatch(key -> key.startsWith(otherParentTaskId + "|"));
            assertThat(orchestrator.onAccepted(new AsyncAccepted(otherCorrelationId, "remote-b")))
                    .as("cancelling one task must not close another task's batch")
                    .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        } finally {
            orchestrator.close();
        }
    }

    @Test
    void cancelWithNullOrBlankTaskIdIsSafe() {
        InMemoryTaskStore store = new InMemoryTaskStore();
        RemoteAgentCaller client = pendingClient();
        A2AEnabledServeOrchestrator orchestrator = orchestrator(store, client, mock(A2ATaskContinuation.class));
        orchestrator.enableAsyncDelegation(true);
        try {
            String parentTaskId = "parent-cancel-blank";
            orchestrator.batchCoordinator().execute(batch("call-a"), request(parentTaskId),
                    mock(QueryStreamObserver.class)).join();
            String correlationId = String.valueOf(shadowMember(store, parentTaskId, 0).get("correlationId"));
            A2AAgentExecutor executor = new A2AAgentExecutor(orchestrator, mock(A2AProtocolAdapter.class));
            for (String taskId : new String[] {null, "", "   "}) {
                RequestContext context = mock(RequestContext.class);
                when(context.getContextId()).thenReturn("conversation-1");
                when(context.getTaskId()).thenReturn(taskId);
                assertThatCode(() -> executor.cancel(context, mock(AgentEmitter.class))).doesNotThrowAnyException();
                assertThatCode(() -> orchestrator.closeAsyncBatchForTask(taskId)).doesNotThrowAnyException();
            }
            assertThat(orchestrator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                    .as("blank task ids must not close unrelated active batches")
                    .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        } finally {
            orchestrator.close();
        }
    }

    @Test
    void orchestratorCloseShutsDownCoordinatorScheduler() {
        InMemoryTaskStore store = new InMemoryTaskStore();
        A2AEnabledServeOrchestrator orchestrator = orchestrator(store, pendingClient(),
                mock(A2ATaskContinuation.class));
        orchestrator.configureAsyncTimeouts(60_000L, 60_000L);
        orchestrator.enableAsyncDelegation(true);
        String parentTaskId = "parent-orchestrator-close";
        orchestrator.batchCoordinator().execute(batch("call-a"), request(parentTaskId),
                mock(QueryStreamObserver.class)).join();
        RemoteInvocationBatchCoordinator coordinator = orchestrator.batchCoordinator();
        Object rawScheduler = ReflectionTestUtils.getField(coordinator, "scheduler");
        assertThat(rawScheduler).isInstanceOf(ScheduledExecutorService.class);
        if (!(rawScheduler instanceof ScheduledExecutorService scheduler)) {
            throw new AssertionError("coordinator scheduler missing");
        }
        assertThat(scheduler.isShutdown()).isFalse();
        assertThat(deadlineFutureKeys(orchestrator)).isNotEmpty();

        orchestrator.close();
        orchestrator.close();

        assertThat(scheduler.isShutdown()).isTrue();
        assertThat(deadlineFutureKeys(orchestrator)).isEmpty();
        awaitCondition(scheduler::isTerminated, 2_000L);
        assertThat(scheduler.isTerminated()).isTrue();
    }

    @SuppressWarnings("unchecked")
    private static Set<String> deadlineKeys(A2AEnabledServeOrchestrator orchestrator) {
        Map<String, ?> deadlines = (Map<String, ?>) ReflectionTestUtils.getField(orchestrator.batchCoordinator(),
                "scheduledDeadlines");
        return deadlines == null ? Set.of() : deadlines.keySet();
    }

    @SuppressWarnings("unchecked")
    private static Set<String> deadlineFutureKeys(A2AEnabledServeOrchestrator orchestrator) {
        Map<String, ?> futures = (Map<String, ?>) ReflectionTestUtils.getField(orchestrator.batchCoordinator(),
                "deadlineFutures");
        return futures == null ? Set.of() : futures.keySet();
    }

    private static TaskAdmissionGate rejectingGate(AtomicInteger acquireAttempts) {
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.limit()).thenReturn(1);
        when(gate.tryAcquire()).thenAnswer(invocation -> {
            acquireAttempts.incrementAndGet();
            return false;
        });
        return gate;
    }

    private static A2AAgentExecutor rejectingExecutor(TaskAdmissionGate gate) {
        AdmissionReleaseCoordinator admissionCoordinator = new AdmissionReleaseCoordinator(gate,
                mock(MainEventBus.class), null, null, null);
        return new A2AAgentExecutor(mock(ServeOrchestrator.class), mock(A2AProtocolAdapter.class), gate, null,
                admissionCoordinator);
    }

    private static A2AEnabledServeOrchestrator orchestrator(TaskStore store, RemoteAgentCaller client,
            A2ATaskContinuation continuation) {
        ActiveStreamRegistry registry = mock(ActiveStreamRegistry.class);
        when(registry.register(anyString())).thenReturn(mock(StreamCancellationHandle.class));
        return new A2AEnabledServeOrchestrator(mock(AgentHandler.class), store, client, registry, "test-agent", 3, 10,
                30, continuation);
    }

    private static RemoteAgentCaller pendingClient() {
        RemoteAgentCaller client = mock(RemoteAgentCaller.class);
        when(client.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            return CompletableFuture.completedFuture(pendingOutcome(call));
        });
        return client;
    }

    private static RemoteCallOutcome pendingOutcome(RemoteCall call) {
        return pendingOutcome(String.valueOf(call.metadata().get("runtime.a2a.correlationId")));
    }

    private static RemoteCallOutcome pendingOutcome(String correlationId) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("runtime.a2a.correlationId", correlationId);
        return new RemoteCallOutcome(null, TaskState.TASK_STATE_SUBMITTED, "DELEGATION_PENDING", null, null, null,
                metadata);
    }

    private static Task completedTask(String taskId, String result) {
        Artifact terminal = Artifact.builder().artifactId("terminal-" + taskId).parts(new TextPart(result)).build();
        return Task.builder().id(taskId).contextId("context-" + taskId)
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).artifacts(List.of(terminal)).build();
    }

    private static Task inputTask(String taskId, String prompt) {
        Message message = Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart(prompt)).build();
        return Task.builder().id(taskId).contextId("context-" + taskId)
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED, message, null)).build();
    }

    private static ServeRequest request(String parentTaskId) {
        return request(parentTaskId, Map.of());
    }

    private static ServeRequest request(String parentTaskId, Map<String, Object> extraMetadata) {
        ServeRequest request = new ServeRequest();
        request.setConversationId("conversation-1");
        Map<String, Object> metadata = new LinkedHashMap<>(extraMetadata);
        metadata.put("runtime.parentTaskId", parentTaskId);
        request.setMetadata(metadata);
        return request;
    }

    private static Map<String, Object> batch(String... toolCallIds) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (int index = 0; index < toolCallIds.length; index++) {
            String id = toolCallIds[index];
            items.add(Map.of("index", index, "toolCallId", id, "toolName", "tool-" + id, "message", "message-" + id,
                    "context", Map.of("_interrupt_kind", "a2a_delegate", "agentName", "agent-" + id)));
        }
        return Map.of("items", items);
    }

    private static void saveParentWaiting(TaskStore store, String parentTaskId, String batchId) {
        Map<String, Object> interrupt = new LinkedHashMap<>();
        interrupt.put("batchId", batchId);
        interrupt.put("type", "__interaction__");
        Message message = Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("waiting"))
                .metadata(Map.of("_interrupt", interrupt)).build();
        Task task = Task.builder().id(parentTaskId).contextId("conversation-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED, message, null)).build();
        store.save(task, true);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> shadowSnapshot(TaskStore store, String parentTaskId) {
        Task shadow = store.get(SHADOW_PREFIX + parentTaskId);
        assertThat(shadow).isNotNull();
        return (Map<String, Object>) shadow.metadata().get("_remote_batch");
    }

    private static String shadowStateOrNull(TaskStore store, String parentTaskId) {
        Task shadow = store.get(SHADOW_PREFIX + parentTaskId);
        if (shadow == null || shadow.metadata() == null
                || !(shadow.metadata().get("_remote_batch") instanceof Map<?, ?> snapshot)) {
            return "";
        }
        return String.valueOf(snapshot.get("state"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> shadowMember(TaskStore store, String parentTaskId, int index) {
        List<Map<String, Object>> members = (List<Map<String, Object>>) shadowSnapshot(store, parentTaskId)
                .get("members");
        return members.get(index);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> terminalFactOf(TaskStore store, String parentTaskId, int index) {
        Object raw = shadowMember(store, parentTaskId, index).get("terminalFact");
        if (raw instanceof Map<?, ?> fact) {
            return (Map<String, Object>) fact;
        }
        throw new AssertionError("missing terminalFact for " + parentTaskId);
    }

    private static boolean serializedResumeFailureVisible(Task parent, TaskStore store, String parentTaskId) {
        StringBuilder text = new StringBuilder();
        text.append(parent).append(' ').append(parent.metadata()).append(' ');
        if (parent.status() != null && parent.status().message() != null) {
            text.append(parent.status().message()).append(' ').append(parent.status().message().metadata()).append(' ');
        }
        Task shadow = store.get(SHADOW_PREFIX + parentTaskId);
        if (shadow != null) {
            text.append(shadow.metadata());
        }
        return text.toString().contains("RESUME_FAILED");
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
}
