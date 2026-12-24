/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncAccepted;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncDelegationReceipt;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncFailure;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncInputRequired;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncParentGate;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncTerminalTask;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.FailureCategory;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Focused tests for the P0 asynchronous delegation flow of the batch coordinator.
 *
 * @since 0.1.0
 */
class RemoteInvocationBatchCoordinatorAsyncTest {
    private static final String SHADOW_PREFIX = "shadow:test-agent:";

    private InMemoryTaskStore store;

    private RemoteAgentCaller client;

    private List<ServeRequest> continuations;

    private RemoteInvocationBatchCoordinator coordinator;

    @BeforeEach
    void setUp() {
        store = new InMemoryTaskStore();
        client = mock(RemoteAgentCaller.class);
        continuations = Collections.synchronizedList(new ArrayList<>());
        coordinator = new RemoteInvocationBatchCoordinator(store, client, "test-agent", 3, 10, 30,
                continuations::add, null, null);
        coordinator.enableAsyncDelegation(true);
    }

    @Test
    @SuppressWarnings("unchecked")
    void asyncFirstRoundPersistsWaitingShadowAndIndexesCorrelations() {
        stubPendingOutcomes();
        ServeRequest request = request("parent-async");

        RemoteInvocationBatchCoordinator.BatchResolution resolution = coordinator
                .execute(batch("call-a"), request, mock(QueryStreamObserver.class)).join();

        assertThat(resolution.isReadyToResume()).isFalse();
        assertThat(resolution.shouldResume()).isTrue();
        assertThat(resolution.interrupt()).containsEntry("state", "waiting_remote");
        Map<String, Object> snapshot = shadowSnapshot("parent-async");
        assertThat(snapshot).containsEntry("state", "WAITING_REMOTE")
                .containsEntry("asyncDelegation", true);
        List<Map<String, Object>> members = (List<Map<String, Object>>) snapshot.get("members");
        String correlationId = String.valueOf(members.get(0).get("correlationId"));
        assertThat(correlationId).isNotBlank();
        assertThat(members.get(0)).containsEntry("state", "DELEGATION_PENDING");

        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-b")))
                .isEqualTo(AsyncDelegationReceipt.CONFLICT);
        assertThat(shadowMember("parent-async", 0)).containsEntry("remoteTaskId", "remote-a");
        assertThat(continuations).isEmpty();
        String batchId = String.valueOf(snapshot.get("batchId"));
        assertThat(batchId).isNotBlank();
    }

    @Test
    void asyncFirstRoundInjectsCallerIdentityMetadata() {
        List<RemoteCall> calls = Collections.synchronizedList(new ArrayList<>());
        when(client.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            calls.add(call);
            return CompletableFuture.completedFuture(pendingOutcome(call));
        });

        coordinator.execute(batch("call-a"), request("parent-identity",
                Map.of("runtime.a2a.previousCorrelationId", "forged-previous")),
                mock(QueryStreamObserver.class)).join();

        assertThat(calls).hasSize(1);
        Map<String, Object> metadata = calls.get(0).metadata();
        String batchId = String.valueOf(shadowSnapshot("parent-identity").get("batchId"));
        String correlationId = String.valueOf(metadata.get("runtime.a2a.correlationId"));
        assertThat(correlationId).isNotBlank();
        assertThat(metadata)
                .containsEntry("runtime.a2a.async", true)
                .containsEntry("runtime.parentTaskId", "parent-identity")
                .containsEntry("runtime.a2a.correlationId", correlationId)
                .containsEntry("runtime.a2a.parentInvocationId", batchId)
                .containsKeys("runtime.a2a.idempotencyKey", "runtime.a2a.invocationId",
                        "runtime.a2a.childInvocationId", "runtime.deadlineMillisEpoch")
                .doesNotContainKey("runtime.a2a.previousCorrelationId");
    }

    @Test
    @SuppressWarnings("unchecked")
    void sinkTerminalWaitsForRoundExitAndTryAdvanceRunsOnce() {
        stubPendingOutcomes();
        coordinator.execute(batch("call-a"), request("parent-advance"), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot("parent-advance");
        String batchId = String.valueOf(snapshot.get("batchId"));
        String correlationId = String.valueOf(shadowMember("parent-advance", 0).get("correlationId"));
        saveParentWaiting("parent-advance", batchId);

        AsyncTerminalTask terminal = AsyncTerminalTask.complete(correlationId,
                completedTask("remote-a", "answer-a"));
        assertThat(coordinator.onTerminalTask(terminal)).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onTerminalTask(terminal)).isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
        assertThat(coordinator.onTerminalTask(AsyncTerminalTask.complete(correlationId,
                completedTask("remote-a", "different")))).isEqualTo(AsyncDelegationReceipt.CONFLICT);
        assertThat(coordinator.onTerminalTask(AsyncTerminalTask.factsOnly(correlationId,
                TaskState.TASK_STATE_COMPLETED, "remote-a", 9_999_999L)))
                .isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
        assertThat(shadowSnapshot("parent-advance")).containsEntry("resultReady", true);
        assertThat(shadowSnapshot("parent-advance")).doesNotContainKey("roundExited");
        assertThat(continuations).isEmpty();

        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        assertThat(coordinator.markWaitingPersisted("parent-advance", batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited("parent-advance", batchId, "stale-token")).isFalse();
        assertThat(continuations).isEmpty();
        assertThat(coordinator.markRoundExited("parent-advance", batchId, roundToken)).isTrue();
        assertThat(continuations).hasSize(1);
        ServeRequest continuation = continuations.get(0);
        assertThat(continuation.getMetadata())
                .containsEntry("runtime.parentTaskId", "parent-advance")
                .containsEntry("runtime.remoteBatchId", batchId)
                .containsEntry("runtime.a2a.preClaimed", batchId)
                .containsEntry("runtime.a2a.executionRoundId", roundToken);
        assertThat(shadowSnapshot("parent-advance")).containsEntry("state", "RESUMING");
        assertThat(coordinator.tryAdvance("parent-advance", batchId, roundToken)).isFalse();
        assertThat(continuations).hasSize(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void earlyCompletedResultDoesNotFastFeedbackBeforeRoundExit() {
        when(client.callOutcome(any(), any())).thenAnswer(invocation -> CompletableFuture.completedFuture(
                new RemoteCallOutcome("remote-a", TaskState.TASK_STATE_COMPLETED, "COMPLETED", "early", null)));
        ServeRequest request = request("parent-early");

        RemoteInvocationBatchCoordinator.BatchResolution resolution = coordinator
                .execute(batch("call-a"), request, mock(QueryStreamObserver.class)).join();

        assertThat(resolution.isReadyToResume()).isFalse();
        assertThat(resolution.interrupt()).containsEntry("state", "waiting_remote");
        Map<String, Object> snapshot = shadowSnapshot("parent-early");
        assertThat(snapshot).containsEntry("state", "WAITING_REMOTE")
                .containsEntry("resultReady", true);
        assertThat(continuations).isEmpty();
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        saveParentWaiting("parent-early", batchId);

        assertThat(coordinator.markWaitingPersisted("parent-early", batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited("parent-early", batchId, roundToken)).isTrue();
        assertThat(continuations).hasSize(1);
        assertThat(shadowSnapshot("parent-early")).containsEntry("state", "RESUMING");
    }

    @Test
    @SuppressWarnings("unchecked")
    void factsOnlyCompletedTerminalDeliversAvailableResultDirectly() {
        stubPendingOutcomes();
        coordinator.execute(batch("call-a"), request("parent-facts"), mock(QueryStreamObserver.class)).join();
        String correlationId = String.valueOf(shadowMember("parent-facts", 0).get("correlationId"));
        AsyncTerminalTask factsOnly = AsyncTerminalTask.factsOnly(correlationId,
                completedTask("remote-a", "partial answer"), 9_999_999L);

        assertThat(coordinator.onTerminalTask(factsOnly)).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onTerminalTask(factsOnly)).isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
        assertThat(coordinator.onTerminalTask(AsyncTerminalTask.factsOnly(correlationId,
                TaskState.TASK_STATE_FAILED, "remote-a", 9_999_999L))).isEqualTo(AsyncDelegationReceipt.CONFLICT);
        assertThat(coordinator.onTerminalTask(AsyncTerminalTask.factsOnly(correlationId,
                TaskState.TASK_STATE_COMPLETED, "remote-b", 9_999_999L)))
                .isEqualTo(AsyncDelegationReceipt.CONFLICT);

        Map<String, Object> member = shadowMember("parent-facts", 0);
        assertThat(member).containsEntry("state", "COMPLETED")
                .containsEntry("bodyState", "TERMINAL_FACT")
                .containsEntry("result", "partial answer")
                .doesNotContainKeys("queryKey", "queryIntent", "queryRequestId", "queryDiagnostics");
        assertThat(shadowSnapshot("parent-facts")).containsEntry("resultReady", true);
        assertThat(continuations).isEmpty();
        String batchId = String.valueOf(shadowSnapshot("parent-facts").get("batchId"));
        assertThat(batchId).isNotBlank();
    }

    @Test
    @SuppressWarnings("unchecked")
    void factsOnlyCompletedTerminalWithoutTaskDeliversEmptyResultDirectly() {
        stubPendingOutcomes();
        coordinator.execute(batch("call-a"), request("parent-facts-empty"), mock(QueryStreamObserver.class)).join();
        String correlationId = String.valueOf(shadowMember("parent-facts-empty", 0).get("correlationId"));
        AsyncTerminalTask factsOnly = AsyncTerminalTask.factsOnly(correlationId,
                TaskState.TASK_STATE_COMPLETED, "remote-a", 9_999_999L);

        assertThat(coordinator.onTerminalTask(factsOnly)).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onTerminalTask(factsOnly)).isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
        assertThat(coordinator.onTerminalTask(AsyncTerminalTask.factsOnly(correlationId,
                TaskState.TASK_STATE_FAILED, "remote-a", 9_999_999L))).isEqualTo(AsyncDelegationReceipt.CONFLICT);

        Map<String, Object> member = shadowMember("parent-facts-empty", 0);
        assertThat(member).containsEntry("state", "COMPLETED")
                .containsEntry("bodyState", "TERMINAL_FACT")
                .containsEntry("result", "");
        assertThat(shadowSnapshot("parent-facts-empty")).containsEntry("resultReady", true);
        assertThat(continuations).isEmpty();
        String batchId = String.valueOf(shadowSnapshot("parent-facts-empty").get("batchId"));
        assertThat(batchId).isNotBlank();
    }

    @Test
    @SuppressWarnings("unchecked")
    void completeTerminalAfterFactsOnlyUpgradesBody() {
        stubPendingOutcomes();
        coordinator.execute(batch("call-a"), request("parent-upgrade"), mock(QueryStreamObserver.class)).join();
        String correlationId = String.valueOf(shadowMember("parent-upgrade", 0).get("correlationId"));
        AsyncTerminalTask factsOnly = AsyncTerminalTask.factsOnly(correlationId,
                TaskState.TASK_STATE_COMPLETED, "remote-a", 9_999_999L);

        assertThat(coordinator.onTerminalTask(factsOnly)).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(shadowMember("parent-upgrade", 0))
                .containsEntry("bodyState", "TERMINAL_FACT")
                .containsEntry("result", "");

        AsyncTerminalTask complete = AsyncTerminalTask.complete(correlationId,
                completedTask("remote-a", "full answer"));
        assertThat(coordinator.onTerminalTask(complete)).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(shadowMember("parent-upgrade", 0))
                .containsEntry("bodyState", "COMPLETE")
                .containsEntry("result", "full answer");
        assertThat(coordinator.onTerminalTask(complete)).isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
    }

    @Test
    @SuppressWarnings("unchecked")
    void factsOnlyFailedTerminalProjectsFailureDirectly() {
        stubPendingOutcomes();
        coordinator.execute(batch("call-a"), request("parent-facts-failed"), mock(QueryStreamObserver.class)).join();
        String correlationId = String.valueOf(shadowMember("parent-facts-failed", 0).get("correlationId"));
        AsyncTerminalTask factsOnly = AsyncTerminalTask.factsOnly(correlationId,
                TaskState.TASK_STATE_FAILED, "remote-a", 9_999_999L);

        assertThat(coordinator.onTerminalTask(factsOnly)).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onTerminalTask(factsOnly)).isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);

        Map<String, Object> member = shadowMember("parent-facts-failed", 0);
        assertThat(member).containsEntry("state", "FAILED")
                .containsEntry("bodyState", "TERMINAL_FACT")
                .containsEntry("resultCategory", "REMOTE_BUSINESS_FAILURE");
        assertThat(shadowSnapshot("parent-facts-failed")).containsEntry("resultReady", true);
        assertThat(continuations).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void inputRequiredProjectionRechecksWhileParentWorking() {
        stubPendingOutcomes();
        coordinator.execute(batch("call-a"), request("parent-input"), mock(QueryStreamObserver.class)).join();
        String correlationId = String.valueOf(shadowMember("parent-input", 0).get("correlationId"));
        saveParent("parent-input", TaskState.TASK_STATE_WORKING, null);

        assertThat(coordinator.onInputRequired(new AsyncInputRequired(correlationId,
                inputTask("remote-a", "need details")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onInputRequired(new AsyncInputRequired(correlationId,
                inputTask("remote-a", "need details")))).isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
        assertThat(shadowMember("parent-input", 0))
                .containsEntry("state", "INPUT_REQUIRED")
                .containsEntry("inputProjectionPending", true);
        assertThat(store.get("parent-input").status().state()).isEqualTo(TaskState.TASK_STATE_WORKING);

        Map<String, Object> snapshot = shadowSnapshot("parent-input");
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        saveParentWaiting("parent-input", batchId);
        assertThat(coordinator.markWaitingPersisted("parent-input", batchId, roundToken)).isTrue();
        assertThat(coordinator.tryAdvance("parent-input", batchId, roundToken)).isTrue();
        assertThat(shadowMember("parent-input", 0)).doesNotContainKey("inputProjectionPending");
        Task parent = store.get("parent-input");
        assertThat(parent.status().state()).isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
        assertThat(parent.status().message().parts().get(0)).isInstanceOfSatisfying(TextPart.class,
                part -> assertThat(part.text()).isEqualTo("need details"));
        assertThat(parent.status().message().metadata())
                .containsEntry("runtime.deferredInputScope", Map.of("tenant", "", "space", "default", "user",
                        "anonymous", "agent", "local", "conversation", "conversation-1"))
                .containsEntry("runtime.deferredInputIds", List.of());
        Map<String, Object> interrupt = (Map<String, Object>) parent.status().message().metadata().get("_interrupt");
        assertThat(interrupt).containsEntry("state", "input_required")
                .containsEntry("batchId", batchId);
        List<?> items = (List<?>) interrupt.get("items");
        assertThat(items).hasSize(1);
        assertThat((Map<String, Object>) items.get(0))
                .containsEntry("toolCallId", "call-a")
                .containsEntry("correlationId", correlationId);
        assertThat(continuations).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void storageUnavailableReturnsRetryableWithoutCommit() {
        TaskStore flaky = mock(TaskStore.class, delegatesTo(new InMemoryTaskStore()));
        coordinator = new RemoteInvocationBatchCoordinator(flaky, client, "test-agent", 3, 10, 30,
                continuations::add, null, null);
        coordinator.enableAsyncDelegation(true);
        stubPendingOutcomes();
        coordinator.execute(batch("call-a"), request("parent-flaky"), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(flaky, "parent-flaky");
        String correlationId = String.valueOf(shadowMember(flaky, "parent-flaky", 0).get("correlationId"));
        doThrow(new IllegalStateException("store down")).when(flaky).save(any(), anyBoolean());

        AsyncTerminalTask terminal = AsyncTerminalTask.complete(correlationId,
                completedTask("remote-a", "answer"));
        assertThat(coordinator.onTerminalTask(terminal)).isEqualTo(AsyncDelegationReceipt.RETRYABLE);
        Map<String, Object> unchanged = shadowSnapshot(flaky, "parent-flaky");
        List<Map<String, Object>> members = (List<Map<String, Object>>) unchanged.get("members");
        assertThat(members.get(0)).containsEntry("state", "DELEGATION_PENDING");
        assertThat(snapshot.get("batchId")).isEqualTo(unchanged.get("batchId"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectedOrFailedFactProjectsFailureAndConflictOnOtherFact() {
        stubPendingOutcomes();
        coordinator.execute(batch("call-a"), request("parent-failure"), mock(QueryStreamObserver.class)).join();
        String correlationId = String.valueOf(shadowMember("parent-failure", 0).get("correlationId"));
        AsyncFailure failure = new AsyncFailure(correlationId, FailureCategory.REJECTED, "authorization denied",
                "remote-a", "AUTH_DENIED");
        assertThat(coordinator.onRejectedOrFailed(failure)).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onRejectedOrFailed(failure)).isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
        assertThat(coordinator.onRejectedOrFailed(new AsyncFailure(correlationId, FailureCategory.FAILED,
                "different reason"))).isEqualTo(AsyncDelegationReceipt.CONFLICT);
        Map<String, Object> member = shadowMember("parent-failure", 0);
        assertThat(member).containsEntry("state", "FAILED")
                .containsEntry("resultCategory", "AUTH_DENIED")
                .containsEntry("bodyState", "TERMINAL_FACT");
        assertThat(shadowSnapshot("parent-failure")).containsEntry("resultReady", true);
    }

    @Test
    @SuppressWarnings("unchecked")
    void targetedResumePendingOutcomeDoesNotReplaceBoundRemoteTaskId() {
        when(client.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            if ("answer".equals(call.message())) {
                return CompletableFuture.completedFuture(new RemoteCallOutcome("remote-b",
                        TaskState.TASK_STATE_SUBMITTED, "DELEGATION_PENDING", null, null, null, Map.of()));
            }
            return CompletableFuture.completedFuture(pendingOutcome(call));
        });
        coordinator.execute(batch("call-a"), request("parent-resume-bound"), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot("parent-resume-bound");
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember("parent-resume-bound", 0).get("correlationId"));
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onInputRequired(new AsyncInputRequired(correlationId,
                inputTask("remote-a", "need details")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);

        ServeRequest resumeRequest = request("parent-resume-bound", Map.of(
                "runtime.remoteToolInputs", Map.of("call-a", "answer"),
                "runtime.remoteBatchId", batchId,
                "runtime.a2a.preClaimed", batchId,
                "runtime.a2a.executionRoundId", roundToken));
        coordinator.resume(resumeRequest, mock(QueryStreamObserver.class)).orElseThrow().join();

        assertThat(shadowMember("parent-resume-bound", 0))
                .containsEntry("remoteTaskId", "remote-a")
                .containsEntry("state", "DELEGATION_PENDING");
    }

    @Test
    @SuppressWarnings("unchecked")
    void completeResumeDeletesShadowAndReleasesPreClaim() {
        stubPendingOutcomes();
        coordinator.execute(batch("call-a"), request("parent-resume"), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot("parent-resume");
        String batchId = String.valueOf(snapshot.get("batchId"));
        String correlationId = String.valueOf(shadowMember("parent-resume", 0).get("correlationId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        saveParentWaiting("parent-resume", batchId);
        coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a"));
        coordinator.onTerminalTask(AsyncTerminalTask.complete(correlationId, completedTask("remote-a", "done")));
        coordinator.markWaitingPersisted("parent-resume", batchId, roundToken);
        coordinator.markRoundExited("parent-resume", batchId, roundToken);
        assertThat(continuations).hasSize(1);

        ServeRequest resumeRequest = request("parent-resume", Map.of(
                "runtime.remoteToolResults", Map.of("call-a", "done"),
                "runtime.remoteBatchId", batchId,
                "runtime.a2a.preClaimed", batchId,
                "runtime.a2a.executionRoundId", roundToken));

        coordinator.completeResume(resumeRequest);

        assertThat(store.get(SHADOW_PREFIX + "parent-resume")).isNull();
        assertThat(coordinator.isPreClaimedResume(resumeRequest, batchId)).isFalse();
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.UNKNOWN_CORRELATION);
    }

    @Test
    @SuppressWarnings("unchecked")
    void asyncSettlementPreservesPersistedTerminalFactOverLocalPending() {
        Map<String, CompletableFuture<RemoteCallOutcome>> futures = new LinkedHashMap<>();
        when(client.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            CompletableFuture<RemoteCallOutcome> future = new CompletableFuture<>();
            futures.put(call.message(), future);
            return future;
        });
        CompletableFuture<RemoteInvocationBatchCoordinator.BatchResolution> batchFuture = coordinator
                .execute(batch("call-a", "call-b"), request("parent-race"), mock(QueryStreamObserver.class));
        String correlationA = String.valueOf(shadowMember("parent-race", 0).get("correlationId"));
        String correlationB = String.valueOf(shadowMember("parent-race", 1).get("correlationId"));

        futures.get("message-call-b").complete(pendingOutcome(correlationB));
        assertThat(coordinator.onTerminalTask(AsyncTerminalTask.factsOnly(correlationA,
                completedTask("remote-a", "saved result"), 9_999_999L)))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        futures.get("message-call-a").complete(pendingOutcome(correlationA));

        RemoteInvocationBatchCoordinator.BatchResolution settled = batchFuture.join();
        assertThat(settled.isReadyToResume()).isFalse();
        assertThat(shadowMember("parent-race", 0)).containsEntry("state", "COMPLETED")
                .containsEntry("bodyState", "TERMINAL_FACT")
                .containsEntry("result", "saved result");
        assertThat(shadowSnapshot("parent-race")).containsEntry("state", "WAITING_REMOTE");

        Map<String, Object> initial = shadowSnapshot("parent-race");
        String batchId = String.valueOf(initial.get("batchId"));
        String roundToken = String.valueOf(initial.get("executionRoundId"));
        saveParentWaiting("parent-race", batchId);
        assertThat(coordinator.markWaitingPersisted("parent-race", batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited("parent-race", batchId, roundToken)).isTrue();
        assertThat(coordinator.onTerminalTask(AsyncTerminalTask.complete(correlationB,
                completedTask("remote-b", "b result")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);

        assertThat(continuations).hasSize(1);
        assertThat(shadowMember("parent-race", 0)).containsEntry("state", "COMPLETED")
                .containsEntry("result", "saved result");
        assertThat(shadowMember("parent-race", 1)).containsEntry("state", "COMPLETED")
                .containsEntry("result", "b result");
    }

    @Test
    @SuppressWarnings("unchecked")
    void singleMemberSettlementPreservesFactWhenRemoteTaskIdBlank() {
        Map<String, CompletableFuture<RemoteCallOutcome>> futures = new LinkedHashMap<>();
        when(client.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            CompletableFuture<RemoteCallOutcome> future = new CompletableFuture<>();
            futures.put(call.message(), future);
            return future;
        });
        CompletableFuture<RemoteInvocationBatchCoordinator.BatchResolution> batchFuture = coordinator
                .execute(batch("call-a"), request("parent-single-race"), mock(QueryStreamObserver.class));
        String correlation = String.valueOf(shadowMember("parent-single-race", 0).get("correlationId"));
        assertThat(coordinator.onTerminalTask(AsyncTerminalTask.factsOnly(correlation,
                completedTask("remote-a", "single result"), 9_999_999L)))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);

        futures.get("message-call-a").complete(pendingOutcome(correlation));

        RemoteInvocationBatchCoordinator.BatchResolution settled = batchFuture.join();
        assertThat(settled.isReadyToResume()).isFalse();
        assertThat(settled.interrupt()).containsEntry("state", "waiting_remote");
        assertThat(shadowMember("parent-single-race", 0)).containsEntry("state", "COMPLETED")
                .containsEntry("remoteTaskId", "remote-a")
                .containsEntry("bodyState", "TERMINAL_FACT")
                .containsEntry("result", "single result");
    }

    @Test
    @SuppressWarnings("unchecked")
    void expiredAcceptedDeadlineMarksTimedOutAndResumesParentOnce() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        coordinator.configureAsyncDeadlines(60_000L, clock::get);
        stubPendingOutcomes();
        String parentTaskId = "parent-deadline-accepted";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        long expectedDeadline = deadlineOf(parentTaskId);
        assertThat(expectedDeadline).isEqualTo(clock.get() + 60_000L);
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(continuations).isEmpty();

        clock.set(expectedDeadline);
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, expectedDeadline)).isZero();

        assertThat(continuations).hasSize(1);
        Map<String, Object> member = shadowMember(parentTaskId, 0);
        assertThat(member).containsEntry("state", "TIMED_OUT")
                .containsEntry("resultCategory", "DEADLINE_EXPIRED")
                .containsEntry("remoteTaskId", "remote-a");
        assertThat(terminalFactOf(parentTaskId)).containsEntry("reasonCode", "DEADLINE_EXPIRED")
                .containsEntry("lastKnownStage", "ACCEPTED");
        assertThat(shadowSnapshot(parentTaskId)).containsEntry("resultReady", true)
                .containsEntry("state", "RESUMING");
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, expectedDeadline)).isEqualTo(-1L);
        assertThat(continuations).hasSize(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void expiredUnacceptedDeadlineMarksAcceptanceUnconfirmed() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        coordinator.configureAsyncDeadlines(60_000L, clock::get);
        stubPendingOutcomes();
        String parentTaskId = "parent-deadline-unaccepted";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        long expectedDeadline = deadlineOf(parentTaskId);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "DELEGATION_PENDING")
                .doesNotContainKey("remoteTaskId");
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();

        clock.set(expectedDeadline);
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, expectedDeadline)).isZero();

        assertThat(continuations).hasSize(1);
        Map<String, Object> member = shadowMember(parentTaskId, 0);
        assertThat(member).containsEntry("state", "TIMED_OUT")
                .containsEntry("resultCategory", "ACCEPTANCE_UNCONFIRMED");
        assertThat(terminalFactOf(parentTaskId)).containsEntry("reasonCode", "ACCEPTANCE_UNCONFIRMED")
                .containsEntry("lastKnownStage", "UNCONFIRMED");
        assertThat(shadowSnapshot(parentTaskId)).containsEntry("resultReady", true)
                .containsEntry("state", "RESUMING");
    }

    @Test
    @SuppressWarnings("unchecked")
    void lateFactsAfterDeadlineDoNotModifyShadowOrResumeTwice() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        coordinator.configureAsyncDeadlines(60_000L, clock::get);
        stubPendingOutcomes();
        String parentTaskId = "parent-deadline-late";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        long expectedDeadline = deadlineOf(parentTaskId);
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        clock.set(expectedDeadline);
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, expectedDeadline)).isZero();
        assertThat(continuations).hasSize(1);
        Map<String, Object> beforeLateFacts = shadowSnapshot(parentTaskId);

        assertThat(coordinator.onTerminalTask(AsyncTerminalTask.complete(correlationId,
                completedTask("remote-a", "late result")))).isEqualTo(AsyncDelegationReceipt.CONFLICT);
        assertThat(coordinator.onRejectedOrFailed(new AsyncFailure(correlationId, FailureCategory.FAILED,
                "late failure", "remote-a", null)))
                .isEqualTo(AsyncDelegationReceipt.CONFLICT);

        assertThat(shadowSnapshot(parentTaskId)).isEqualTo(beforeLateFacts);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "TIMED_OUT")
                .containsEntry("resultCategory", "DEADLINE_EXPIRED");
        assertThat(terminalFactOf(parentTaskId)).containsEntry("reasonCode", "DEADLINE_EXPIRED");
        assertThat(continuations).hasSize(1);
    }

    @Test
    void deadlineExpirationBeforeRoundExitAdvancesOnlyAfterRoundExits() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        coordinator.configureAsyncDeadlines(60_000L, clock::get);
        stubPendingOutcomes();
        String parentTaskId = "parent-deadline-round";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        long expectedDeadline = deadlineOf(parentTaskId);
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();

        clock.set(expectedDeadline);
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, expectedDeadline)).isZero();

        assertThat(continuations).isEmpty();
        assertThat(shadowSnapshot(parentTaskId)).containsEntry("resultReady", true)
                .containsEntry("state", "WAITING_REMOTE");
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "TIMED_OUT");

        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(continuations).hasSize(1);
        assertThat(shadowSnapshot(parentTaskId)).containsEntry("state", "RESUMING");
    }

    @Test
    void scheduledDeadlineExpiresWithoutManualTrigger() throws InterruptedException {
        coordinator.configureAsyncDeadlines(200L, null);
        stubPendingOutcomes();
        String parentTaskId = "parent-deadline-scheduled";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();

        awaitContinuations(1);

        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "TIMED_OUT")
                .containsEntry("resultCategory", "ACCEPTANCE_UNCONFIRMED");
        assertThat(continuations).hasSize(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void targetedResumeRefreshesMemberDeadline() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        coordinator.configureAsyncDeadlines(60_000L, clock::get);
        List<RemoteCall> calls = capturePendingCalls();
        String parentTaskId = "parent-deadline-resume";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String oldCorrelation = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        assertThat(calls).hasSize(1);
        assertThat(calls.get(0).metadata())
                .containsEntry("runtime.a2a.correlationId", oldCorrelation)
                .doesNotContainKey("runtime.a2a.previousCorrelationId");
        assertThat(coordinator.onAccepted(new AsyncAccepted(oldCorrelation, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onInputRequired(new AsyncInputRequired(oldCorrelation,
                inputTask("remote-a", "need details")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(continuations).isEmpty();

        clock.addAndGet(10_000L);
        resumeTargetedMember(parentTaskId, batchId, roundToken);
        long expectedDeadline = clock.get() + 60_000L;
        assertResumedDeadlineRefreshed(parentTaskId, expectedDeadline, calls, oldCorrelation);

        clock.set(expectedDeadline);
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, expectedDeadline)).isZero();
        assertThat(continuations).hasSize(1);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "TIMED_OUT")
                .containsEntry("resultCategory", "ACCEPTANCE_UNCONFIRMED")
                .containsEntry("remoteTaskId", "remote-a");
        assertThat(terminalFactOf(parentTaskId)).containsEntry("reasonCode", "ACCEPTANCE_UNCONFIRMED")
                .containsEntry("lastKnownStage", "UNCONFIRMED");
        assertThat(shadowSnapshot(parentTaskId)).containsEntry("resultReady", true)
                .containsEntry("state", "RESUMING");
    }

    private List<RemoteCall> capturePendingCalls() {
        List<RemoteCall> calls = Collections.synchronizedList(new ArrayList<>());
        when(client.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            calls.add(call);
            return CompletableFuture.completedFuture(pendingOutcome(call));
        });
        return calls;
    }

    private void resumeTargetedMember(String parentTaskId, String batchId, String roundToken) {
        ServeRequest resumeRequest = request(parentTaskId, Map.of(
                "runtime.remoteToolInputs", Map.of("call-a", "answer"),
                "runtime.remoteBatchId", batchId,
                "runtime.a2a.executionRoundId", roundToken));
        coordinator.resume(resumeRequest, mock(QueryStreamObserver.class)).orElseThrow().join();
    }

    private void assertResumedDeadlineRefreshed(String parentTaskId, long expectedDeadline, List<RemoteCall> calls,
            String oldCorrelation) {
        Map<String, Object> member = shadowMember(parentTaskId, 0);
        assertThat(member).containsEntry("state", "DELEGATION_PENDING")
                .containsEntry("remoteTaskId", "remote-a")
                .containsEntry("deadlineMillisEpoch", expectedDeadline)
                .containsEntry("currentInvocationAccepted", false)
                .containsEntry("previousCorrelationId", oldCorrelation);
        String newCorrelation = String.valueOf(member.get("correlationId"));
        assertThat(newCorrelation).isNotBlank().isNotEqualTo(oldCorrelation);
        assertThat(calls).hasSize(2);
        assertThat(calls.get(1).metadata())
                .containsEntry("runtime.a2a.correlationId", newCorrelation)
                .containsEntry("runtime.a2a.previousCorrelationId", oldCorrelation);
    }

    @Test
    @SuppressWarnings("unchecked")
    void targetedResumeAcceptedNewCorrelationMarksDeadlineExpiredAccepted() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        coordinator.configureAsyncDeadlines(60_000L, clock::get);
        stubPendingOutcomes();
        String parentTaskId = "parent-deadline-resume-accepted";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String oldCorrelation = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        assertThat(coordinator.onAccepted(new AsyncAccepted(oldCorrelation, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onInputRequired(new AsyncInputRequired(oldCorrelation,
                inputTask("remote-a", "need details")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();

        clock.addAndGet(10_000L);
        ServeRequest resumeRequest = request(parentTaskId, Map.of(
                "runtime.remoteToolInputs", Map.of("call-a", "answer"),
                "runtime.remoteBatchId", batchId,
                "runtime.a2a.executionRoundId", roundToken));
        coordinator.resume(resumeRequest, mock(QueryStreamObserver.class)).orElseThrow().join();
        String newCorrelation = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        assertThat(newCorrelation).isNotBlank().isNotEqualTo(oldCorrelation);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("remoteTaskId", "remote-a")
                .containsEntry("currentInvocationAccepted", false);

        assertThat(coordinator.onAccepted(new AsyncAccepted(newCorrelation, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onAccepted(new AsyncAccepted(newCorrelation, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("currentInvocationAccepted", true);

        long expectedDeadline = clock.get() + 60_000L;
        clock.set(expectedDeadline);
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, expectedDeadline)).isZero();

        assertThat(continuations).hasSize(1);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "TIMED_OUT")
                .containsEntry("resultCategory", "DEADLINE_EXPIRED")
                .containsEntry("remoteTaskId", "remote-a");
        assertThat(terminalFactOf(parentTaskId)).containsEntry("reasonCode", "DEADLINE_EXPIRED")
                .containsEntry("lastKnownStage", "ACCEPTED");
    }

    @Test
    @SuppressWarnings("unchecked")
    void deadlineExpiryRetriesAfterShadowSaveFailureAndFinishes() throws InterruptedException {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        TaskStore flaky = mock(TaskStore.class, delegatesTo(store));
        coordinator = new RemoteInvocationBatchCoordinator(flaky, client, "test-agent", 3, 10, 30,
                continuations::add, null, null);
        coordinator.enableAsyncDelegation(true);
        coordinator.configureAsyncDeadlines(60_000L, clock::get);
        stubPendingOutcomes();
        String parentTaskId = "parent-deadline-retry";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(continuations).isEmpty();

        AtomicBoolean failOnce = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (failOnce.compareAndSet(true, false)) {
                throw new IllegalStateException("store down");
            }
            store.save(invocation.getArgument(0), invocation.getArgument(1));
            return null;
        }).when(flaky).save(any(), anyBoolean());

        long expectedDeadline = deadlineOf(parentTaskId);
        clock.set(expectedDeadline);
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, expectedDeadline)).isEqualTo(-1L);
        assertThat(continuations).isEmpty();
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "DELEGATION_PENDING");

        awaitContinuations(1);

        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "TIMED_OUT")
                .containsEntry("resultCategory", "ACCEPTANCE_UNCONFIRMED");
        assertThat(terminalFactOf(parentTaskId)).containsEntry("reasonCode", "ACCEPTANCE_UNCONFIRMED")
                .containsEntry("lastKnownStage", "UNCONFIRMED");
        assertThat(shadowSnapshot(parentTaskId)).containsEntry("resultReady", true)
                .containsEntry("state", "RESUMING");
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, expectedDeadline)).isEqualTo(-1L);
        Thread.sleep(250L);
        assertThat(continuations).hasSize(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void deadlineExpiryRetriesAfterPersistedWriteFailureAndAdvancesOnce() throws InterruptedException {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        TaskStore flaky = mock(TaskStore.class, delegatesTo(store));
        coordinator = new RemoteInvocationBatchCoordinator(flaky, client, "test-agent", 3, 10, 30,
                continuations::add, null, null);
        coordinator.enableAsyncDelegation(true);
        coordinator.configureAsyncDeadlines(60_000L, clock::get);
        stubPendingOutcomes();
        String parentTaskId = "parent-deadline-persisted-retry";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(continuations).isEmpty();

        AtomicBoolean throwAfterWrite = new AtomicBoolean(true);
        doAnswer(invocation -> {
            store.save(invocation.getArgument(0), invocation.getArgument(1));
            if (throwAfterWrite.compareAndSet(true, false)) {
                throw new IllegalStateException("store ack lost");
            }
            return null;
        }).when(flaky).save(any(), anyBoolean());

        long expectedDeadline = deadlineOf(parentTaskId);
        clock.set(expectedDeadline);
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, expectedDeadline)).isEqualTo(-1L);
        assertThat(continuations).isEmpty();
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "TIMED_OUT");

        awaitContinuations(1);

        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "TIMED_OUT")
                .containsEntry("resultCategory", "ACCEPTANCE_UNCONFIRMED");
        assertThat(shadowSnapshot(parentTaskId)).containsEntry("resultReady", true)
                .containsEntry("state", "RESUMING");
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, expectedDeadline)).isEqualTo(-1L);
        Thread.sleep(250L);
        assertThat(continuations).hasSize(1);
    }

    private void awaitContinuations(int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (continuations.size() < expected && System.nanoTime() < deadline) {
            Thread.sleep(10L);
        }
        assertThat(continuations).hasSize(expected);
    }

    @Test
    void completeDirectDeliveryIsNoOpForSyncAndResumeTrueBatches() {
        InMemoryTaskStore syncStore = new InMemoryTaskStore();
        RemoteAgentCaller syncClient = mock(RemoteAgentCaller.class);
        when(syncClient.callOutcome(any(), any())).thenReturn(CompletableFuture.completedFuture(
                new RemoteCallOutcome("remote-a", TaskState.TASK_STATE_INPUT_REQUIRED, "INPUT_REQUIRED", null,
                        "need input")));
        RemoteInvocationBatchCoordinator syncCoordinator = new RemoteInvocationBatchCoordinator(syncStore, syncClient,
                "test-agent", 3, 10, 30, continuations::add, null, null);
        RemoteInvocationBatchCoordinator.BatchResolution syncResolution = syncCoordinator.execute(batch("call-a"),
                request("parent-sync-direct"), mock(QueryStreamObserver.class)).join();
        assertThat(syncStore.get(SHADOW_PREFIX + "parent-sync-direct")).isNotNull();

        syncCoordinator.completeDirectDelivery(request("parent-sync-direct"), syncResolution.batchId());

        assertThat(syncStore.get(SHADOW_PREFIX + "parent-sync-direct")).isNotNull();

        stubPendingOutcomes();
        RemoteInvocationBatchCoordinator.BatchResolution asyncResolution = coordinator.execute(batch("call-a"),
                request("parent-async-direct-true"), mock(QueryStreamObserver.class)).join();
        assertThat(store.get(SHADOW_PREFIX + "parent-async-direct-true")).isNotNull();

        coordinator.completeDirectDelivery(request("parent-async-direct-true"), asyncResolution.batchId());

        assertThat(store.get(SHADOW_PREFIX + "parent-async-direct-true")).isNotNull();
        assertThat(shadowSnapshot("parent-async-direct-true")).containsEntry("state", "WAITING_REMOTE");
    }

    @Test
    @SuppressWarnings("unchecked")
    void legacyBusPendingSnapshotResumesThroughRealResumePath() {
        InMemoryTaskStore legacyStore = new InMemoryTaskStore();
        coordinator = new RemoteInvocationBatchCoordinator(legacyStore, client, "test-agent", 3, 10, 30,
                continuations::add, null, null);
        coordinator.enableAsyncDelegation(true);
        stubPendingOutcomes();
        String parentTaskId = "parent-legacy-resume";
        String batchId = "batch-legacy-resume";
        Map<String, Object> pendingMember = legacyMember(0, "call-a", "BUS_PENDING", "remote-a", "corr-a");
        Map<String, Object> inputMember = legacyMember(1, "call-b", "INPUT_REQUIRED", "remote-b", "corr-b");
        inputMember.put("inputPrompt", "need answer");
        Map<String, Object> legacySnapshot = new LinkedHashMap<>();
        legacySnapshot.put("batchId", batchId);
        legacySnapshot.put("parentTaskId", parentTaskId);
        legacySnapshot.put("resume", true);
        legacySnapshot.put("state", "WAITING_INPUT");
        legacySnapshot.put("members", List.of(pendingMember, inputMember));
        Map<String, Object> requestSnapshot = new LinkedHashMap<>();
        requestSnapshot.put("conversationId", "conversation-1");
        requestSnapshot.put("stream", true);
        requestSnapshot.put("messages", List.of());
        requestSnapshot.put("metadata", Map.of());
        legacySnapshot.put("request", requestSnapshot);
        Task shadow = Task.builder().id(SHADOW_PREFIX + parentTaskId).contextId("conversation-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED))
                .metadata(Map.of("_remote_batch", legacySnapshot)).build();
        legacyStore.save(shadow, true);

        ServeRequest resumeRequest = request(parentTaskId, Map.of(
                "runtime.remoteToolInputs", Map.of("call-b", "answer-b"),
                "runtime.remoteBatchId", batchId));
        RemoteInvocationBatchCoordinator.BatchResolution resolution = coordinator
                .resume(resumeRequest, mock(QueryStreamObserver.class)).orElseThrow().join();

        assertThat(resolution.isReadyToResume()).isFalse();
        assertThat(resolution.interrupt()).containsEntry("state", "waiting_remote");
        verify(client).callOutcome(any(), any());
        Map<String, Object> snapshot = shadowSnapshot(legacyStore, parentTaskId);
        List<Map<String, Object>> members = (List<Map<String, Object>>) snapshot.get("members");
        assertThat(members.get(0)).containsEntry("state", "DELEGATION_PENDING");
        assertThat(members.get(1)).containsEntry("state", "DELEGATION_PENDING");
    }

    @Test
    @SuppressWarnings("unchecked")
    void genericFailureFieldsDriveStateMachineAndIdempotency() {
        stubPendingOutcomes();
        coordinator.execute(batch("call-a"), request("parent-failure-a"), mock(QueryStreamObserver.class)).join();
        coordinator.execute(batch("call-a"), request("parent-failure-b"), mock(QueryStreamObserver.class)).join();
        String correlationA = String.valueOf(shadowMember("parent-failure-a", 0).get("correlationId"));
        String correlationB = String.valueOf(shadowMember("parent-failure-b", 0).get("correlationId"));
        AsyncFailure failureA = new AsyncFailure(correlationA, FailureCategory.REJECTED, "denied", "remote-a",
                "AUTH_DENIED");
        AsyncFailure failureB = new AsyncFailure(correlationB, FailureCategory.REJECTED, "denied", "remote-a",
                "AUTH_DENIED");

        assertThat(coordinator.onRejectedOrFailed(failureA)).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onRejectedOrFailed(failureB)).isEqualTo(AsyncDelegationReceipt.PERSISTED);

        Map<String, Object> memberA = shadowMember("parent-failure-a", 0);
        Map<String, Object> memberB = shadowMember("parent-failure-b", 0);
        assertThat(memberA).containsEntry("state", "FAILED").containsEntry("resultCategory", "AUTH_DENIED");
        assertThat(memberB).containsEntry("state", "FAILED").containsEntry("resultCategory", "AUTH_DENIED");
        assertThat(memberA.get("result")).isEqualTo(memberB.get("result"));
        assertThat(terminalFactOf("parent-failure-a")).containsEntry("factType", "FAILURE")
                .containsEntry("category", "REJECTED")
                .containsEntry("reason", "denied")
                .containsEntry("remoteTaskId", "remote-a")
                .containsEntry("code", "AUTH_DENIED")
                .doesNotContainKeys("details", "displayMessage", "deniedTargets", "decisionId", "denialDetails",
                        "tokenExpiresAt");
        assertThat(terminalFactOf("parent-failure-b")).containsEntry("code", "AUTH_DENIED")
                .doesNotContainKeys("details", "displayMessage", "deniedTargets", "decisionId", "denialDetails",
                        "tokenExpiresAt");

        AsyncFailure replayA = new AsyncFailure(correlationA, FailureCategory.REJECTED, "denied", "remote-a",
                "AUTH_DENIED");
        assertThat(coordinator.onRejectedOrFailed(replayA)).isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
        assertThat(coordinator.onRejectedOrFailed(new AsyncFailure(correlationA, FailureCategory.REJECTED,
                "different", "remote-a", "AUTH_DENIED"))).isEqualTo(AsyncDelegationReceipt.CONFLICT);
    }

    @Test
    @SuppressWarnings("unchecked")
    void prepareAdvanceEarlyReturnPublishesInputRequiredOnce() {
        List<Message> published = Collections.synchronizedList(new ArrayList<>());
        List<ServeRequest> advanced = Collections.synchronizedList(new ArrayList<>());
        coordinator = new RemoteInvocationBatchCoordinator(store, client, "test-agent", 3, 10, 30,
                advanced::add, null, null, (task, message) -> published.add(message));
        coordinator.enableAsyncDelegation(true);
        stubPendingOutcomes();
        String parentTaskId = "parent-advance-publish";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        saveParent(parentTaskId, TaskState.TASK_STATE_WORKING, null);
        assertThat(coordinator.onInputRequired(new AsyncInputRequired(correlationId,
                inputTask("remote-a", "need details")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(published).isEmpty();
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();

        assertThat(published).hasSize(1);
        assertThat(advanced).isEmpty();
        assertThat(published.get(0).metadata()).containsEntry("batchId", batchId);
        Map<String, Object> interrupt = (Map<String, Object>) published.get(0).metadata().get("_interrupt");
        assertThat(interrupt).containsEntry("state", "input_required").containsEntry("batchId", batchId);
        Task parent = store.get(parentTaskId);
        assertThat(parent.status().state()).isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
        assertThat(parent.status().message().parts().get(0)).isInstanceOfSatisfying(TextPart.class,
                part -> assertThat(part.text()).isEqualTo("need details"));

        coordinator.tryAdvance(parentTaskId, batchId, roundToken);

        assertThat(published).hasSize(1);
        assertThat(advanced).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void emptyPendingProjectionClearsFlagWithoutPublishing() {
        List<Message> published = Collections.synchronizedList(new ArrayList<>());
        coordinator = new RemoteInvocationBatchCoordinator(store, client, "test-agent", 3, 10, 30,
                request -> { }, null, null, (task, message) -> published.add(message));
        coordinator.enableAsyncDelegation(true);
        stubPendingOutcomes();
        String parentTaskId = "parent-empty-pending";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        coordinator.onInputRequired(new AsyncInputRequired(correlationId, inputTask("remote-a", "need details")));

        Task shadow = store.get(SHADOW_PREFIX + parentTaskId);
        Map<String, Object> rawBatch = new LinkedHashMap<>(
                (Map<String, Object>) shadow.metadata().get("_remote_batch"));
        List<Map<String, Object>> members = new ArrayList<>();
        for (Map<String, Object> member : (List<Map<String, Object>>) rawBatch.get("members")) {
            Map<String, Object> copy = new LinkedHashMap<>(member);
            copy.remove("inputProjectionPending");
            members.add(copy);
        }
        rawBatch.put("members", members);
        rawBatch.put("inputProjectionPending", true);
        store.save(Task.builder().id(shadow.id()).contextId(shadow.contextId()).status(shadow.status())
                .metadata(Map.of("_remote_batch", rawBatch)).build(), true);
        String batchId = String.valueOf(shadowSnapshot(parentTaskId).get("batchId"));
        saveParentWaiting(parentTaskId, batchId);

        assertThat(coordinator.onInputRequired(new AsyncInputRequired(correlationId,
                inputTask("remote-a", "need details")))).isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);

        assertThat(published).isEmpty();
        assertThat(shadowSnapshot(parentTaskId)).doesNotContainKey("inputProjectionPending");
        Task parent = store.get(parentTaskId);
        assertThat(parent.status().message().parts().get(0)).isInstanceOfSatisfying(TextPart.class,
                part -> assertThat(part.text()).isEqualTo("waiting"));
    }

    @Test
    void duplicateInputFactsPublishInputRequiredOnce() {
        List<Message> published = Collections.synchronizedList(new ArrayList<>());
        coordinator = new RemoteInvocationBatchCoordinator(store, client, "test-agent", 3, 10, 30,
                request -> { }, null, null, (task, message) -> published.add(message));
        coordinator.enableAsyncDelegation(true);
        stubPendingOutcomes();
        String parentTaskId = "parent-duplicate-input";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        saveParentWaiting(parentTaskId, batchId);

        AsyncInputRequired input = new AsyncInputRequired(correlationId, inputTask("remote-a", "need details"));
        assertThat(coordinator.onInputRequired(input)).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onInputRequired(input)).isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);

        assertThat(published).hasSize(1);
    }

    @Test
    void projectPendingInputBlocksAdvanceUntilPublicationCompletes() throws Exception {
        CountDownLatch publishStarted = new CountDownLatch(1);
        CountDownLatch releasePublish = new CountDownLatch(1);
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        coordinator = new RemoteInvocationBatchCoordinator(store, client, "test-agent", 3, 10, 30,
                request -> order.add("CONTINUATION"), null, null, (task, message) -> {
                    order.add("PUBLISH_START");
                    publishStarted.countDown();
                    awaitLatch(releasePublish);
                    order.add("PUBLISH_DONE");
                });
        coordinator.enableAsyncDelegation(true);
        stubPendingOutcomes();
        String parentTaskId = "parent-publication-race";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(order).isEmpty();

        ThreadPoolExecutor workers = newWorkerPool();
        try {
            Future<?> inputFuture = workers.submit(() -> coordinator.onInputRequired(new AsyncInputRequired(
                    correlationId, inputTask("remote-a", "need details"))));
            assertThat(publishStarted.await(5, TimeUnit.SECONDS)).isTrue();
            Future<?> terminalFuture = workers.submit(() -> coordinator.onTerminalTask(AsyncTerminalTask.complete(
                    correlationId, completedTask("remote-a", "answer"))));
            Thread.sleep(200L);
            assertThat(order).contains("PUBLISH_START").doesNotContain("PUBLISH_DONE", "CONTINUATION");
            assertThat(inputFuture.isDone()).isFalse();
            assertThat(terminalFuture.isDone()).isFalse();
            releasePublish.countDown();
            inputFuture.get(5, TimeUnit.SECONDS);
            terminalFuture.get(5, TimeUnit.SECONDS);
            assertThat(order).containsExactly("PUBLISH_START", "PUBLISH_DONE", "CONTINUATION");
            assertThat(order.stream().filter("PUBLISH_START"::equals).count()).isEqualTo(1);
        } finally {
            releasePublish.countDown();
            shutdownWorkers(workers);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void consecutiveInputProjectionsPublishInFifoOrder() throws Exception {
        CountDownLatch firstPublishStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        List<Message> published = Collections.synchronizedList(new ArrayList<>());
        List<List<String>> publishedItems = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger calls = new AtomicInteger();
        coordinator = fifoBlockingCoordinator(firstPublishStarted, releaseFirst, published, publishedItems, calls);
        coordinator.enableAsyncDelegation(true);
        stubPendingOutcomes();
        String parentTaskId = "parent-input-fifo";
        coordinator.execute(batch("call-a", "call-b"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String correlationA = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        String correlationB = String.valueOf(shadowMember(parentTaskId, 1).get("correlationId"));
        saveParentWaiting(parentTaskId, batchId);
        ThreadPoolExecutor workers = newWorkerPool();
        try {
            Future<?> memberAFuture = workers.submit(() -> coordinator.onInputRequired(new AsyncInputRequired(
                    correlationA, inputTask("remote-a", "need a"))));
            assertThat(firstPublishStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertFifoBlockedState(calls, published, publishedItems);
            Future<?> memberBFuture = workers.submit(() -> coordinator.onInputRequired(new AsyncInputRequired(
                    correlationB, inputTask("remote-b", "need b"))));
            awaitParentInterruptItemCount(parentTaskId, 2);
            Thread.sleep(150L);
            assertFifoBlockedState(calls, published, publishedItems);
            releaseFirst.countDown();
            memberAFuture.get(5, TimeUnit.SECONDS);
            memberBFuture.get(5, TimeUnit.SECONDS);
            assertFifoProjectionResult(parentTaskId, calls, published, publishedItems);
        } finally {
            releaseFirst.countDown();
            shutdownWorkers(workers);
        }
    }

    private RemoteInvocationBatchCoordinator fifoBlockingCoordinator(CountDownLatch firstPublishStarted,
            CountDownLatch releaseFirst, List<Message> published, List<List<String>> publishedItems,
            AtomicInteger calls) {
        return new RemoteInvocationBatchCoordinator(store, client, "test-agent", 3, 10, 30, request -> { }, null,
                null, (task, message) -> {
                    int call = calls.incrementAndGet();
                    published.add(message);
                    publishedItems.add(interruptItemIds(message));
                    if (call == 1) {
                        firstPublishStarted.countDown();
                        awaitLatch(releaseFirst);
                    }
                    Task current = store.get(task.id());
                    store.save(Task.builder().id(current.id()).contextId(current.contextId())
                            .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED, message, null))
                            .metadata(current.metadata()).artifacts(current.artifacts()).history(current.history())
                            .build(), true);
                });
    }

    private static void assertFifoBlockedState(AtomicInteger calls, List<Message> published,
            List<List<String>> publishedItems) {
        assertThat(calls.get()).isEqualTo(1);
        assertThat(published).hasSize(1);
        assertThat(publishedItems).containsExactly(List.of("call-a"));
    }

    @SuppressWarnings("unchecked")
    private void assertFifoProjectionResult(String parentTaskId, AtomicInteger calls, List<Message> published,
            List<List<String>> publishedItems) {
        assertThat(calls.get()).isEqualTo(2);
        assertThat(published).hasSize(2);
        assertThat(publishedItems).containsExactly(List.of("call-a"), List.of("call-a", "call-b"));
        Task parent = store.get(parentTaskId);
        assertThat(parent.status().state()).isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
        Map<String, Object> interrupt = (Map<String, Object>) parent.status().message().metadata().get("_interrupt");
        assertThat(interrupt).containsEntry("message", "Multiple remote agents require input");
        assertThat(interruptItemIds(parent.status().message())).containsExactly("call-a", "call-b");
        List<Map<String, Object>> items = (List<Map<String, Object>>) interrupt.get("items");
        assertThat(items.get(0)).containsEntry("toolCallId", "call-a").containsEntry("message", "need a");
        assertThat(items.get(1)).containsEntry("toolCallId", "call-b").containsEntry("message", "need b");
    }

    @Test
    void removePendingInputNotificationOnlyCancelsMatchingBatch() throws Exception {
        CountDownLatch firstPublishStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        List<Message> published = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger calls = new AtomicInteger();
        coordinator = new RemoteInvocationBatchCoordinator(store, client, "test-agent", 3, 10, 30,
                request -> { }, null, null, (task, message) -> {
                    published.add(message);
                    if (calls.incrementAndGet() == 1) {
                        firstPublishStarted.countDown();
                        awaitLatch(releaseFirst);
                    }
                });
        coordinator.enableAsyncDelegation(true);
        stubPendingOutcomes();
        String parentTaskId = "parent-input-batch-cleanup";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> firstSnapshot = shadowSnapshot(parentTaskId);
        String firstBatchId = String.valueOf(firstSnapshot.get("batchId"));
        String firstCorrelation = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        saveParentWaiting(parentTaskId, firstBatchId);
        ThreadPoolExecutor workers = newWorkerPool();
        try {
            List<Future<?>> futures = new ArrayList<>();
            futures.add(workers.submit(() -> coordinator.onInputRequired(new AsyncInputRequired(
                    firstCorrelation, inputTask("remote-a", "need a")))));
            assertThat(firstPublishStarted.await(5, TimeUnit.SECONDS)).isTrue();
            // Remove the first shadow so a second batch for the same parent can register behind the blocked one.
            store.delete(SHADOW_PREFIX + parentTaskId);
            String secondBatchId = registerSecondBatch(parentTaskId);
            assertThat(secondBatchId).isNotEqualTo(firstBatchId);
            String secondCorrelation = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
            saveParentWaiting(parentTaskId, secondBatchId);
            futures.add(workers.submit(() -> coordinator.onInputRequired(new AsyncInputRequired(
                    secondCorrelation, inputTask("remote-a", "need b")))));
            awaitSecondBatchProjected(parentTaskId);
            assertThat(calls.get()).isEqualTo(1);
            coordinator.removePendingInputNotification(parentTaskId, secondBatchId);
            releaseFirst.countDown();
            for (Future<?> future : futures) {
                future.get(5, TimeUnit.SECONDS);
            }
            assertThat(calls.get()).isEqualTo(1);
            assertThat(published).hasSize(1);
        } finally {
            releaseFirst.countDown();
            shutdownWorkers(workers);
        }
    }

    private String registerSecondBatch(String parentTaskId) {
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        return String.valueOf(shadowSnapshot(parentTaskId).get("batchId"));
    }

    private static ThreadPoolExecutor newWorkerPool() {
        return new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(),
                Executors.defaultThreadFactory());
    }

    private static void shutdownWorkers(ThreadPoolExecutor workers) throws InterruptedException {
        workers.shutdownNow();
        assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            throw new IllegalStateException("interrupted while waiting for test latch", ex);
        }
    }

    private void awaitSecondBatchProjected(String parentTaskId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (isSecondBatchProjected(store.get(SHADOW_PREFIX + parentTaskId))) {
                return;
            }
            Thread.sleep(10L);
        }
        throw new AssertionError("Timed out waiting for second batch projection");
    }

    private static boolean isSecondBatchProjected(Task shadow) {
        if (shadow == null || shadow.metadata() == null) {
            return false;
        }
        if (!(shadow.metadata().get("_remote_batch") instanceof Map<?, ?> snapshot)) {
            return false;
        }
        if (snapshot.get("inputProjectionPending") != null) {
            return false;
        }
        if (!(snapshot.get("members") instanceof List<?> members) || members.isEmpty()) {
            return false;
        }
        if (!(members.get(0) instanceof Map<?, ?> member)) {
            return false;
        }
        return "INPUT_REQUIRED".equals(String.valueOf(member.get("state")))
                && member.get("inputProjectionPending") == null;
    }

    private void awaitParentInterruptItemCount(String parentTaskId, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (hasInterruptItemCount(store.get(parentTaskId), expected)) {
                return;
            }
            Thread.sleep(10L);
        }
        throw new AssertionError("Timed out waiting for " + expected + " interrupt items");
    }

    private static boolean hasInterruptItemCount(Task parent, int expected) {
        if (parent == null || parent.status() == null || parent.status().message() == null) {
            return false;
        }
        Map<String, Object> metadata = parent.status().message().metadata();
        if (metadata == null || !(metadata.get("_interrupt") instanceof Map<?, ?> interrupt)) {
            return false;
        }
        Object rawItems = interrupt.get("items");
        return rawItems instanceof List<?> items && items.size() >= expected;
    }

    @SuppressWarnings("unchecked")
    private static List<String> interruptItemIds(Message message) {
        Map<String, Object> interrupt = (Map<String, Object>) message.metadata().get("_interrupt");
        List<Map<String, Object>> items = (List<Map<String, Object>>) interrupt.get("items");
        return items.stream().map(item -> String.valueOf(item.get("toolCallId"))).toList();
    }

    private static Map<String, Object> legacyMember(int index, String toolCallId, String state, String remoteTaskId,
            String correlationId) {
        Map<String, Object> member = new LinkedHashMap<>();
        member.put("index", index);
        member.put("toolCallId", toolCallId);
        member.put("toolName", "tool-" + toolCallId);
        member.put("agentName", "agent-" + toolCallId);
        member.put("state", state);
        member.put("remoteTaskId", remoteTaskId);
        member.put("correlationId", correlationId);
        return member;
    }

    @Test
    void perParentGateSerializesSameParentAndAllowsDifferentParent() throws Exception {
        AsyncParentGate gate = coordinator.parentGate();
        CountDownLatch firstAcquired = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        ThreadPoolExecutor workers = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), Executors.defaultThreadFactory());
        try {
            workers.execute(() -> holdParentGate(gate, firstAcquired, releaseFirst));
            assertThat(firstAcquired.await(5, TimeUnit.SECONDS)).isTrue();
            AtomicBoolean secondAcquired = new AtomicBoolean(false);
            CountDownLatch secondDone = new CountDownLatch(1);
            workers.execute(() -> acquireParentGate(gate, secondAcquired, secondDone));
            assertThat(secondDone.await(150, TimeUnit.MILLISECONDS)).isFalse();
            assertThat(secondAcquired.get()).isFalse();

            try (AsyncParentGate.Permit other = gate.acquire("parent-2")) {
                assertThat(other).isNotNull();
            }
            releaseFirst.countDown();
            assertThat(secondDone.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(secondAcquired.get()).isTrue();
        } finally {
            releaseFirst.countDown();
            workers.shutdownNow();
        }
    }

    private static void holdParentGate(AsyncParentGate gate, CountDownLatch acquired, CountDownLatch release) {
        try (AsyncParentGate.Permit ignored = gate.acquire("parent-1")) {
            acquired.countDown();
            release.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            throw new IllegalStateException("interrupted while holding parent gate", ex);
        }
    }

    private static void acquireParentGate(AsyncParentGate gate, AtomicBoolean acquired, CountDownLatch done) {
        try (AsyncParentGate.Permit ignored = gate.acquire("parent-1")) {
            acquired.set(true);
        } finally {
            done.countDown();
        }
    }

    private void stubPendingOutcomes() {
        when(client.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            return CompletableFuture.completedFuture(pendingOutcome(call));
        });
    }

    private static RemoteCallOutcome pendingOutcome(RemoteCall call) {
        return pendingOutcome(String.valueOf(call.metadata().get("runtime.a2a.correlationId")));
    }

    private static RemoteCallOutcome pendingOutcome(String correlationId) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("runtime.deadlineMillisEpoch", System.currentTimeMillis() + 60_000L);
        metadata.put("runtime.a2a.correlationId", correlationId);
        return new RemoteCallOutcome(null, TaskState.TASK_STATE_SUBMITTED,
                "DELEGATION_PENDING", null, null, null, metadata);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> shadowSnapshot(String parentTaskId) {
        return shadowSnapshot(store, parentTaskId);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> shadowSnapshot(TaskStore taskStore, String parentTaskId) {
        Task shadow = taskStore.get(SHADOW_PREFIX + parentTaskId);
        assertThat(shadow).isNotNull();
        return (Map<String, Object>) shadow.metadata().get("_remote_batch");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> shadowMember(String parentTaskId, int index) {
        return shadowMember(store, parentTaskId, index);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> shadowMember(TaskStore taskStore, String parentTaskId, int index) {
        List<Map<String, Object>> members = (List<Map<String, Object>>) shadowSnapshot(taskStore, parentTaskId)
                .get("members");
        return members.get(index);
    }

    private void saveParentWaiting(String parentTaskId, String batchId) {
        Map<String, Object> interrupt = new LinkedHashMap<>();
        interrupt.put("batchId", batchId);
        interrupt.put("type", "__interaction__");
        saveParent(parentTaskId, TaskState.TASK_STATE_INPUT_REQUIRED, interrupt);
    }

    private void saveParent(String parentTaskId, TaskState state, Map<String, Object> interrupt) {
        Message.Builder builder = Message.builder().role(Message.Role.ROLE_AGENT)
                .parts(new TextPart("waiting"));
        if (interrupt != null) {
            builder.metadata(Map.of("_interrupt", interrupt));
        }
        Task task = Task.builder().id(parentTaskId).contextId("conversation-1")
                .status(new TaskStatus(state, builder.build(), null)).build();
        store.save(task, true);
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
            items.add(Map.of("index", index, "toolCallId", id, "toolName", "tool-" + id,
                    "message", "message-" + id,
                    "context", Map.of("_interrupt_kind", "a2a_delegate", "agentName", "agent-" + id)));
        }
        return Map.of("items", items);
    }

    private static Task completedTask(String taskId, String result) {
        Artifact terminal = Artifact.builder().artifactId("terminal-" + taskId)
                .parts(new TextPart(result)).build();
        return Task.builder().id(taskId).contextId("context-" + taskId)
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED))
                .artifacts(List.of(terminal)).build();
    }

    private static Task inputTask(String taskId, String prompt) {
        Message message = Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart(prompt)).build();
        return Task.builder().id(taskId).contextId("context-" + taskId)
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED, message, null)).build();
    }

    private long deadlineOf(String parentTaskId) {
        Object raw = shadowMember(parentTaskId, 0).get("deadlineMillisEpoch");
        if (raw instanceof Number number) {
            return number.longValue();
        }
        throw new AssertionError("missing deadlineMillisEpoch for " + parentTaskId);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> terminalFactOf(String parentTaskId) {
        Object raw = shadowMember(parentTaskId, 0).get("terminalFact");
        if (raw instanceof Map<?, ?> fact) {
            return (Map<String, Object>) fact;
        }
        throw new AssertionError("missing terminalFact for " + parentTaskId);
    }
}
