/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.concurrency.PollTicket;
import com.openjiuwen.service.app.concurrency.TaskAdmissionHandoff;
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
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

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
    @SuppressWarnings("unchecked")
    void asyncFirstRoundShadowStripsCredentials() {
        List<RemoteCall> calls = Collections.synchronizedList(new ArrayList<>());
        when(client.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            calls.add(call);
            return CompletableFuture.completedFuture(pendingOutcome(call));
        });
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("x-authorization", "Bearer secret");
        extra.put("x-origin-authorization", "Bearer origin");
        extra.put("x-trace-id", "trace-1");
        extra.put("x-source-service-id", "src-svc");
        extra.put("businessKey", "value");

        coordinator.execute(batch("call-a"), request("parent-credential", extra),
                mock(QueryStreamObserver.class)).join();

        assertThat(calls).hasSize(1);
        assertThat(calls.get(0).metadata()).containsKeys("x-authorization", "x-origin-authorization",
                "x-trace-id", "x-source-service-id").containsEntry("businessKey", "value");
        Map<String, Object> snapshot = shadowSnapshot("parent-credential");
        Map<String, Object> snapshotRequest = (Map<String, Object>) snapshot.get("request");
        assertThat((Map<String, Object>) snapshotRequest.get("metadata")).containsEntry("businessKey", "value")
                .doesNotContainKeys("x-authorization", "x-origin-authorization", "x-trace-id",
                        "x-source-service-id");
    }

    @Test
    @SuppressWarnings("unchecked")
    void resumedAsyncOutboundPrefersCurrentIdentity() {
        List<RemoteCall> calls = Collections.synchronizedList(new ArrayList<>());
        when(client.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            calls.add(call);
            return CompletableFuture.completedFuture(pendingOutcome(call));
        });
        String parentTaskId = "parent-legacy-member-credentials";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onInputRequired(new AsyncInputRequired(correlationId,
                inputTask("remote-a", "need details")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        replaceShadowMembersWithLegacyCredentials(parentTaskId);
        calls.clear();

        Map<String, Object> currentHeaders = new LinkedHashMap<>();
        currentHeaders.put("x-authorization", "Bearer current-header");
        currentHeaders.put("x-csrf-token", "current-csrf");
        currentHeaders.put("request-business", "keep-request");
        currentHeaders.put("x-language", "current");
        Map<String, Object> resumeSnapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(resumeSnapshot.get("batchId"));
        String roundToken = String.valueOf(resumeSnapshot.get("executionRoundId"));
        ServeRequest resumeRequest = request(parentTaskId, Map.of(
                "runtime.remoteToolInputs", Map.of("call-a", "answer"),
                "runtime.remoteBatchId", batchId,
                "runtime.a2a.preClaimed", batchId,
                "runtime.a2a.executionRoundId", roundToken,
                "x-authorization", "Bearer current-request",
                "x-trace-id", "current-trace",
                "headers", currentHeaders));
        coordinator.resume(resumeRequest, mock(QueryStreamObserver.class)).orElseThrow().join();

        assertThat(calls).hasSize(1);
        assertResumedOutboundHeaders(calls.get(0).metadata());
    }

    @SuppressWarnings("unchecked")
    private void replaceShadowMembersWithLegacyCredentials(String parentTaskId) {
        Task shadow = store.get(SHADOW_PREFIX + parentTaskId);
        Map<String, Object> rawBatch = new LinkedHashMap<>((Map<String, Object>) shadow.metadata()
                .get("_remote_batch"));
        List<Map<String, Object>> members = new ArrayList<>();
        for (Map<String, Object> value : (List<Map<String, Object>>) rawBatch.get("members")) {
            Map<String, Object> copy = new LinkedHashMap<>(value);
            members.add(copy);
            Map<String, Object> legacyMetadata = new LinkedHashMap<>();
            legacyMetadata.put("x-authorization", "Bearer old-legacy");
            legacyMetadata.put("x-trace-id", "old-trace");
            legacyMetadata.put("businessKey", "legacy-business");
            Map<String, Object> legacyHeaders = new LinkedHashMap<>();
            legacyHeaders.put("x-authorization", "Bearer old-legacy-header");
            legacyHeaders.put("x-csrf-token", "old-csrf");
            legacyHeaders.put("member-business", "keep-member");
            legacyHeaders.put("X-Language", "old-upper");
            legacyHeaders.put("x-language", "old-lower");
            legacyMetadata.put("headers", legacyHeaders);
            copy.put("requestMetadata", legacyMetadata);
        }
        rawBatch.put("members", members);
        store.save(Task.builder().id(shadow.id()).contextId(shadow.contextId()).status(shadow.status())
                .metadata(Map.of("_remote_batch", rawBatch)).build(), true);
    }

    @SuppressWarnings("unchecked")
    private static void assertResumedOutboundHeaders(Map<String, Object> outboundMetadata) {
        assertThat(outboundMetadata)
                .containsEntry("x-authorization", "Bearer current-request")
                .containsEntry("x-trace-id", "current-trace")
                .containsEntry("businessKey", "legacy-business");
        Map<String, Object> outboundHeaders = (Map<String, Object>) outboundMetadata.get("headers");
        assertThat(outboundHeaders)
                .containsEntry("x-authorization", "Bearer current-header")
                .containsEntry("x-csrf-token", "current-csrf")
                .containsEntry("request-business", "keep-request")
                .containsEntry("member-business", "keep-member")
                .containsEntry("x-language", "current")
                .doesNotContainValue("old-upper").doesNotContainValue("old-lower");
        assertThat(outboundHeaders.keySet().stream().filter(key -> key.equalsIgnoreCase("x-language")).count())
                .isEqualTo(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void resumedAsyncOutboundIgnoresLegacyNonMapHeaders() {
        List<RemoteCall> calls = Collections.synchronizedList(new ArrayList<>());
        when(client.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            calls.add(call);
            return CompletableFuture.completedFuture(pendingOutcome(call));
        });
        String parentTaskId = "parent-legacy-string-headers";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onInputRequired(new AsyncInputRequired(correlationId,
                inputTask("remote-a", "need details")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        replaceShadowMembersWithStringHeaders(parentTaskId);
        calls.clear();

        Map<String, Object> currentHeaders = new LinkedHashMap<>();
        currentHeaders.put("x-authorization", "Bearer current-header");
        currentHeaders.put("request-business", "keep-request");
        Map<String, Object> resumeSnapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(resumeSnapshot.get("batchId"));
        String roundToken = String.valueOf(resumeSnapshot.get("executionRoundId"));
        ServeRequest resumeRequest = request(parentTaskId, Map.of(
                "runtime.remoteToolInputs", Map.of("call-a", "answer"),
                "runtime.remoteBatchId", batchId,
                "runtime.a2a.preClaimed", batchId,
                "runtime.a2a.executionRoundId", roundToken,
                "headers", currentHeaders));
        coordinator.resume(resumeRequest, mock(QueryStreamObserver.class)).orElseThrow().join();

        assertThat(calls).hasSize(1);
        Map<String, Object> outboundHeaders = (Map<String, Object>) calls.get(0).metadata().get("headers");
        assertThat(outboundHeaders).containsEntry("x-authorization", "Bearer current-header")
                .containsEntry("request-business", "keep-request");
    }

    @SuppressWarnings("unchecked")
    private void replaceShadowMembersWithStringHeaders(String parentTaskId) {
        Task shadow = store.get(SHADOW_PREFIX + parentTaskId);
        Map<String, Object> rawBatch = new LinkedHashMap<>((Map<String, Object>) shadow.metadata()
                .get("_remote_batch"));
        List<Map<String, Object>> members = new ArrayList<>();
        for (Map<String, Object> value : (List<Map<String, Object>>) rawBatch.get("members")) {
            Map<String, Object> copy = new LinkedHashMap<>(value);
            members.add(copy);
            copy.put("requestMetadata", Map.of("headers", "legacy-string-headers"));
        }
        rawBatch.put("members", members);
        store.save(Task.builder().id(shadow.id()).contextId(shadow.contextId()).status(shadow.status())
                .metadata(Map.of("_remote_batch", rawBatch)).build(), true);
    }

    @Test
    @SuppressWarnings("unchecked")
    void asyncFirstRoundMemberHeadersKeepLegacyReplacementSemantics() {
        List<RemoteCall> calls = Collections.synchronizedList(new ArrayList<>());
        when(client.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            calls.add(call);
            return CompletableFuture.completedFuture(pendingOutcome(call));
        });
        Map<String, Object> memberHeaders = new LinkedHashMap<>();
        memberHeaders.put("member-business", "member");
        memberHeaders.put("shared", "member");
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("_interrupt_kind", "a2a_delegate");
        context.put("agentName", "agent-a");
        context.put("headers", memberHeaders);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("index", 0);
        item.put("toolCallId", "call-a");
        item.put("toolName", "tool-a");
        item.put("message", "hi");
        item.put("context", context);
        Map<String, Object> parentHeaders = new LinkedHashMap<>();
        parentHeaders.put("parent-business", "parent");
        parentHeaders.put("shared", "parent");

        coordinator.execute(Map.of("items", List.of(item)),
                request("parent-first-send-headers", Map.of("headers", parentHeaders)),
                mock(QueryStreamObserver.class)).join();

        assertThat(calls).hasSize(1);
        Map<String, Object> outboundHeaders = (Map<String, Object>) calls.get(0).metadata().get("headers");
        assertThat(outboundHeaders).containsEntry("member-business", "member")
                .containsEntry("shared", "member").doesNotContainKey("parent-business");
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
                        "runtime.a2a.childInvocationId")
                .doesNotContainKeys("runtime.a2a.previousCorrelationId", "runtime.deadlineMillisEpoch");
        assertThat(shadowMember("parent-identity", 0))
                .containsEntry("waitPhase", "WAITING_EXECUTION_NOTICE")
                .containsEntry("submissionAccepted", true)
                .doesNotContainKeys("deadlineMillisEpoch", "resultRemainingMillis");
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
                .isEqualTo(AsyncDelegationReceipt.CONFLICT);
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
    void factsOnlyCompletedTerminalIsRejectedAsConflictAndDoesNotSettle() {
        stubPendingOutcomes();
        coordinator.execute(batch("call-a"), request("parent-facts"), mock(QueryStreamObserver.class)).join();
        String correlationId = String.valueOf(shadowMember("parent-facts", 0).get("correlationId"));
        AsyncTerminalTask factsOnlyWithTask = AsyncTerminalTask.factsOnly(correlationId,
                completedTask("remote-a", "partial answer"), 9_999_999L);
        AsyncTerminalTask factsOnlyWithoutTask = AsyncTerminalTask.factsOnly(correlationId,
                TaskState.TASK_STATE_COMPLETED, "remote-a", 9_999_999L);

        assertThat(coordinator.onTerminalTask(factsOnlyWithTask)).isEqualTo(AsyncDelegationReceipt.CONFLICT);
        assertThat(coordinator.onTerminalTask(factsOnlyWithoutTask)).isEqualTo(AsyncDelegationReceipt.CONFLICT);

        Map<String, Object> member = shadowMember("parent-facts", 0);
        assertThat(member).containsEntry("state", "DELEGATION_PENDING")
                .containsEntry("waitPhase", "WAITING_EXECUTION_NOTICE")
                .doesNotContainKeys("bodyState", "terminalFact", "result");
        assertThat(shadowSnapshot("parent-facts")).doesNotContainKey("resultReady");
        assertThat(continuations).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void completeTerminalSettlesMemberWhileFactsOnlyIsRejected() {
        stubPendingOutcomes();
        coordinator.execute(batch("call-a"), request("parent-upgrade"), mock(QueryStreamObserver.class)).join();
        String correlationId = String.valueOf(shadowMember("parent-upgrade", 0).get("correlationId"));
        AsyncTerminalTask factsOnly = AsyncTerminalTask.factsOnly(correlationId,
                TaskState.TASK_STATE_COMPLETED, "remote-a", 9_999_999L);

        assertThat(coordinator.onTerminalTask(factsOnly)).isEqualTo(AsyncDelegationReceipt.CONFLICT);
        assertThat(shadowMember("parent-upgrade", 0))
                .containsEntry("state", "DELEGATION_PENDING")
                .doesNotContainKeys("bodyState", "terminalFact");

        AsyncTerminalTask complete = AsyncTerminalTask.complete(correlationId,
                completedTask("remote-a", "full answer"), 9_999_999L);
        assertThat(coordinator.onTerminalTask(complete)).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(shadowMember("parent-upgrade", 0))
                .containsEntry("state", "COMPLETED")
                .containsEntry("bodyState", "COMPLETE")
                .containsEntry("result", "full answer")
                .doesNotContainKeys("waitPhase", "deadlineMillisEpoch", "resultRemainingMillis");
        assertThat(terminalFactOf("parent-upgrade")).doesNotContainKey("deadlineMillisEpoch");
        assertThat(shadowSnapshot("parent-upgrade")).containsEntry("resultReady", true);
        assertThat(coordinator.onTerminalTask(complete)).isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
        assertThat(coordinator.onTerminalTask(AsyncTerminalTask.complete(correlationId,
                completedTask("remote-a", "different answer")))).isEqualTo(AsyncDelegationReceipt.CONFLICT);
        assertThat(coordinator.onTerminalTask(factsOnly)).isEqualTo(AsyncDelegationReceipt.CONFLICT);
    }

    @Test
    @SuppressWarnings("unchecked")
    void factsOnlyFailedRejectedAndCompleteFailedProjectsFailure() {
        stubPendingOutcomes();
        coordinator.execute(batch("call-a"), request("parent-facts-failed"), mock(QueryStreamObserver.class)).join();
        String correlationId = String.valueOf(shadowMember("parent-facts-failed", 0).get("correlationId"));
        AsyncTerminalTask factsOnly = AsyncTerminalTask.factsOnly(correlationId,
                TaskState.TASK_STATE_FAILED, "remote-a", 9_999_999L);

        assertThat(coordinator.onTerminalTask(factsOnly)).isEqualTo(AsyncDelegationReceipt.CONFLICT);
        assertThat(shadowMember("parent-facts-failed", 0))
                .containsEntry("state", "DELEGATION_PENDING")
                .doesNotContainKeys("bodyState", "terminalFact");
        assertThat(shadowSnapshot("parent-facts-failed")).doesNotContainKey("resultReady");

        AsyncTerminalTask complete = AsyncTerminalTask.complete(correlationId, failedTask("remote-a", "remote failed"));
        assertThat(coordinator.onTerminalTask(complete)).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onTerminalTask(complete)).isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);

        Map<String, Object> member = shadowMember("parent-facts-failed", 0);
        assertThat(member).containsEntry("state", "FAILED")
                .containsEntry("bodyState", "COMPLETE")
                .containsEntry("resultCategory", "REMOTE_BUSINESS_FAILURE");
        assertMemberFailureMessage("parent-facts-failed", 0, "remote failed");
        assertThat(shadowSnapshot("parent-facts-failed")).containsEntry("resultReady", true);
        assertThat(continuations).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void inputRequiredProjectionRechecksWhileParentWorking() {
        coordinator = new RemoteInvocationBatchCoordinator(store, client, "test-agent", 3, 10, 30,
                continuations::add, null, null, (task, message) -> persistParentMessage(store, task, message));
        coordinator.enableAsyncDelegation(true);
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
                .containsEntry("resultCategory", "REMOTE_REJECTED")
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
                .isEqualTo(AsyncDelegationReceipt.CLOSED);
        assertThat(coordinator.onAccepted(new AsyncAccepted("never-seen-correlation", "remote-a")))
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
        assertThat(coordinator.onTerminalTask(AsyncTerminalTask.complete(correlationA,
                completedTask("remote-a", "saved result"))))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        futures.get("message-call-a").complete(pendingOutcome(correlationA));

        RemoteInvocationBatchCoordinator.BatchResolution settled = batchFuture.join();
        assertThat(settled.isReadyToResume()).isFalse();
        assertThat(shadowMember("parent-race", 0)).containsEntry("state", "COMPLETED")
                .containsEntry("bodyState", "COMPLETE")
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
        assertThat(coordinator.onTerminalTask(AsyncTerminalTask.complete(correlation,
                completedTask("remote-a", "single result"))))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);

        futures.get("message-call-a").complete(pendingOutcome(correlation));

        RemoteInvocationBatchCoordinator.BatchResolution settled = batchFuture.join();
        assertThat(settled.isReadyToResume()).isFalse();
        assertThat(settled.interrupt()).containsEntry("state", "waiting_remote");
        assertThat(shadowMember("parent-single-race", 0)).containsEntry("state", "COMPLETED")
                .containsEntry("remoteTaskId", "remote-a")
                .containsEntry("bodyState", "COMPLETE")
                .containsEntry("result", "single result");
    }

    @Test
    @SuppressWarnings("unchecked")
    void earlyCompletedMemberSurvivesSlowSiblingSubmissionFailure() {
        Map<String, CompletableFuture<RemoteCallOutcome>> futures = new LinkedHashMap<>();
        when(client.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            CompletableFuture<RemoteCallOutcome> future = new CompletableFuture<>();
            futures.put(call.message(), future);
            return future;
        });
        String parentTaskId = "parent-early-completed";
        CompletableFuture<RemoteInvocationBatchCoordinator.BatchResolution> batchFuture = coordinator
                .execute(batch("call-a", "call-b"), request(parentTaskId), mock(QueryStreamObserver.class));
        assertThat(batchFuture).isNotNull();
        String correlationA = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));

        futures.get("message-call-a").complete(pendingOutcome(correlationA));
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationA, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onTerminalTask(AsyncTerminalTask.complete(correlationA,
                completedTask("remote-a", "saved result")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(batchFuture.isDone()).isFalse();

        futures.get("message-call-b").complete(new RemoteCallOutcome(null, TaskState.TASK_STATE_FAILED,
                "REMOTE_UNAVAILABLE", "submit failed", null));
        RemoteInvocationBatchCoordinator.BatchResolution resolution = batchFuture.join();

        assertThat(store.get(SHADOW_PREFIX + parentTaskId)).isNotNull();
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "COMPLETED")
                .containsEntry("bodyState", "COMPLETE").containsEntry("result", "saved result");
        assertThat(shadowMember(parentTaskId, 1)).containsEntry("state", "FAILED")
                .containsEntry("resultCategory", "REMOTE_UNAVAILABLE");
        assertThat(resolution.isReadyToResume()).isFalse();
        assertThat(resolution.interrupt()).containsEntry("state", "waiting_remote");

        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(continuations).hasSize(1);
        assertThat(continuations.get(0).getMetadata())
                .containsEntry("runtime.remoteBatchId", batchId)
                .containsEntry("runtime.a2a.preClaimed", batchId)
                .containsEntry("runtime.a2a.executionRoundId", roundToken);
    }

    @Test
    @SuppressWarnings("unchecked")
    void persistedCompletedFactWinsTieWithLocalSubmissionFailure() {
        Map<String, CompletableFuture<RemoteCallOutcome>> futures = new LinkedHashMap<>();
        when(client.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            CompletableFuture<RemoteCallOutcome> future = new CompletableFuture<>();
            futures.put(call.message(), future);
            return future;
        });
        String parentTaskId = "parent-early-tie";
        CompletableFuture<RemoteInvocationBatchCoordinator.BatchResolution> batchFuture = coordinator
                .execute(batch("call-a", "call-b"), request(parentTaskId), mock(QueryStreamObserver.class));
        assertThat(batchFuture).isNotNull();
        String correlationA = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));

        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationA, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onTerminalTask(AsyncTerminalTask.complete(correlationA,
                completedTask("remote-a", "")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "COMPLETED")
                .containsEntry("result", "");

        RemoteCallOutcome submitFailed = new RemoteCallOutcome(null, TaskState.TASK_STATE_FAILED,
                "REMOTE_UNAVAILABLE", "submit failed", null);
        futures.get("message-call-a").complete(submitFailed);
        futures.get("message-call-b").complete(submitFailed);
        RemoteInvocationBatchCoordinator.BatchResolution resolution = batchFuture.join();

        assertThat(store.get(SHADOW_PREFIX + parentTaskId)).isNotNull();
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "COMPLETED")
                .containsEntry("bodyState", "COMPLETE").containsEntry("result", "");
        assertThat(shadowMember(parentTaskId, 1)).containsEntry("state", "FAILED");
        assertThat(resolution.shouldResume()).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void expiredAcceptedDeadlineMarksResultTimeoutAndResumesParentOnce() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        coordinator.configureAsyncDeadlines(60_000L, clock::get);
        stubPendingOutcomes();
        String parentTaskId = "parent-deadline-accepted";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        long expectedDeadline = deadlineOf(parentTaskId);
        assertThat(expectedDeadline).isEqualTo(clock.get() + 60_000L);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("waitPhase", "WAITING_EXECUTION_NOTICE")
                .containsEntry("deadlineMillisEpoch", expectedDeadline);
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("waitPhase", "WAITING_RESULT")
                .containsEntry("deadlineMillisEpoch", expectedDeadline)
                .containsEntry("executionNoticeReceived", true);
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(continuations).isEmpty();

        clock.set(expectedDeadline);
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, expectedDeadline)).isZero();

        assertThat(continuations).hasSize(1);
        Map<String, Object> member = shadowMember(parentTaskId, 0);
        assertThat(member).containsEntry("state", "FAILED")
                .containsEntry("resultCategory", "REMOTE_UNAVAILABLE")
                .containsEntry("remoteTaskId", "remote-a")
                .doesNotContainKeys("waitPhase", "deadlineMillisEpoch", "resultRemainingMillis");
        assertMemberFailureMessage(parentTaskId, 0, "Remote result timeout");
        assertThat(terminalFactOf(parentTaskId)).containsEntry("reasonCode", "RESULT_TIMEOUT")
                .containsEntry("lastKnownStage", "WAITING_RESULT");
        assertThat(shadowSnapshot(parentTaskId)).containsEntry("resultReady", true)
                .containsEntry("state", "RESUMING");
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, expectedDeadline)).isEqualTo(-1L);
        assertThat(continuations).hasSize(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void expiredUnacceptedDeadlineMarksExecutionNoticeTimeout() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        coordinator.configureAsyncDeadlines(60_000L, clock::get);
        stubPendingOutcomes();
        String parentTaskId = "parent-deadline-unaccepted";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        long expectedDeadline = deadlineOf(parentTaskId);
        assertThat(expectedDeadline).isEqualTo(clock.get() + 60_000L);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "DELEGATION_PENDING")
                .containsEntry("waitPhase", "WAITING_EXECUTION_NOTICE")
                .doesNotContainKey("remoteTaskId");
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();

        clock.set(expectedDeadline);
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, expectedDeadline)).isZero();

        assertThat(continuations).hasSize(1);
        Map<String, Object> member = shadowMember(parentTaskId, 0);
        assertThat(member).containsEntry("state", "FAILED")
                .containsEntry("resultCategory", "REMOTE_UNAVAILABLE");
        assertMemberFailureMessage(parentTaskId, 0, "Remote execution notice timeout");
        assertThat(terminalFactOf(parentTaskId)).containsEntry("reasonCode", "EXECUTION_NOTICE_TIMEOUT")
                .containsEntry("lastKnownStage", "WAITING_EXECUTION_NOTICE");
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
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "FAILED")
                .containsEntry("resultCategory", "REMOTE_UNAVAILABLE");
        assertThat(terminalFactOf(parentTaskId)).containsEntry("reasonCode", "RESULT_TIMEOUT");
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
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "FAILED")
                .containsEntry("resultCategory", "REMOTE_UNAVAILABLE");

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

        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "FAILED")
                .containsEntry("resultCategory", "REMOTE_UNAVAILABLE");
        assertMemberFailureMessage(parentTaskId, 0, "Remote execution notice timeout");
        assertThat(terminalFactOf(parentTaskId)).containsEntry("reasonCode", "EXECUTION_NOTICE_TIMEOUT")
                .containsEntry("lastKnownStage", "WAITING_EXECUTION_NOTICE");
        assertThat(continuations).hasSize(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void targetedResumeRestoresRemainingBudgetWithoutRestartingNotice() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        coordinator.configureAsyncDeadlines(60_000L, clock::get);
        List<RemoteCall> calls = capturePendingCalls();
        String parentTaskId = "parent-deadline-resume";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        String oldCorrelation = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        assertThat(calls).hasSize(1);
        assertThat(calls.get(0).metadata())
                .containsEntry("runtime.a2a.correlationId", oldCorrelation)
                .doesNotContainKey("runtime.a2a.previousCorrelationId");
        assertThat(coordinator.onAccepted(new AsyncAccepted(oldCorrelation, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        clock.addAndGet(10_000L);
        assertThat(coordinator.onInputRequired(new AsyncInputRequired(oldCorrelation,
                inputTask("remote-a", "need details")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "INPUT_REQUIRED")
                .containsEntry("waitPhase", "PAUSED_INPUT_REQUIRED")
                .containsEntry("resultRemainingMillis", 50_000L)
                .doesNotContainKey("deadlineMillisEpoch");
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(continuations).isEmpty();

        clock.addAndGet(10_000L);
        resumeTargetedMember(parentTaskId, batchId, roundToken);
        long expectedDeadline = clock.get() + 50_000L;
        assertResumedDeadlineRestored(parentTaskId, expectedDeadline, calls, oldCorrelation);

        clock.set(expectedDeadline);
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, expectedDeadline)).isZero();
        assertThat(continuations).hasSize(1);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "FAILED")
                .containsEntry("resultCategory", "REMOTE_UNAVAILABLE")
                .containsEntry("remoteTaskId", "remote-a");
        assertMemberFailureMessage(parentTaskId, 0, "Remote result timeout");
        assertThat(terminalFactOf(parentTaskId)).containsEntry("reasonCode", "RESULT_TIMEOUT")
                .containsEntry("lastKnownStage", "WAITING_RESULT");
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

    private void assertResumedDeadlineRestored(String parentTaskId, long expectedDeadline, List<RemoteCall> calls,
            String oldCorrelation) {
        Map<String, Object> member = shadowMember(parentTaskId, 0);
        assertThat(member).containsEntry("state", "DELEGATION_PENDING")
                .containsEntry("remoteTaskId", "remote-a")
                .containsEntry("waitPhase", "WAITING_RESULT")
                .containsEntry("deadlineMillisEpoch", expectedDeadline)
                .containsEntry("executionNoticeReceived", true)
                .containsEntry("submissionAccepted", true)
                .containsEntry("currentInvocationAccepted", false)
                .containsEntry("inputRequiredState", "TASK_STATE_INPUT_REQUIRED")
                .containsEntry("previousCorrelationId", oldCorrelation)
                .doesNotContainKey("resultRemainingMillis");
        String newCorrelation = String.valueOf(member.get("correlationId"));
        assertThat(newCorrelation).isNotBlank().isNotEqualTo(oldCorrelation);
        assertThat(calls).hasSize(2);
        assertThat(calls.get(1).metadata())
                .containsEntry("runtime.a2a.correlationId", newCorrelation)
                .containsEntry("runtime.a2a.previousCorrelationId", oldCorrelation);
    }

    @Test
    @SuppressWarnings("unchecked")
    void targetedResumeAcceptedIsIdempotentAndKeepsDeadline() {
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
        long expectedDeadline = clock.get() + 60_000L;
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("remoteTaskId", "remote-a")
                .containsEntry("currentInvocationAccepted", false)
                .containsEntry("waitPhase", "WAITING_RESULT")
                .containsEntry("deadlineMillisEpoch", expectedDeadline);

        assertThat(coordinator.onAccepted(new AsyncAccepted(newCorrelation, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
        assertThat(coordinator.onAccepted(new AsyncAccepted(newCorrelation, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("waitPhase", "WAITING_RESULT")
                .containsEntry("deadlineMillisEpoch", expectedDeadline);

        clock.set(expectedDeadline);
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, expectedDeadline)).isZero();

        assertThat(continuations).hasSize(1);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "FAILED")
                .containsEntry("resultCategory", "REMOTE_UNAVAILABLE")
                .containsEntry("remoteTaskId", "remote-a");
        assertThat(terminalFactOf(parentTaskId)).containsEntry("reasonCode", "RESULT_TIMEOUT")
                .containsEntry("lastKnownStage", "WAITING_RESULT");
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

        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "FAILED")
                .containsEntry("resultCategory", "REMOTE_UNAVAILABLE");
        assertMemberFailureMessage(parentTaskId, 0, "Remote execution notice timeout");
        assertThat(terminalFactOf(parentTaskId)).containsEntry("reasonCode", "EXECUTION_NOTICE_TIMEOUT")
                .containsEntry("lastKnownStage", "WAITING_EXECUTION_NOTICE");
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
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "FAILED")
                .containsEntry("resultCategory", "REMOTE_UNAVAILABLE");

        awaitContinuations(1);

        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "FAILED")
                .containsEntry("resultCategory", "REMOTE_UNAVAILABLE");
        assertMemberFailureMessage(parentTaskId, 0, "Remote execution notice timeout");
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
        assertThat(memberA).containsEntry("state", "FAILED").containsEntry("resultCategory", "REMOTE_REJECTED");
        assertThat(memberB).containsEntry("state", "FAILED").containsEntry("resultCategory", "REMOTE_REJECTED");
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
                advanced::add, null, null, (task, message) -> {
                    published.add(message);
                    return persistParentMessage(store, task, message);
                });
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
    void projectionSkipsDirectParentSaveAndRetriesPublication() {
        TaskStore spyStore = mock(TaskStore.class, delegatesTo(store));
        List<Message> published = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger attempts = new AtomicInteger();
        coordinator = new RemoteInvocationBatchCoordinator(spyStore, client, "test-agent", 3, 10, 30,
                request -> { }, null, null, (task, message) -> {
                    published.add(message);
                    return attempts.incrementAndGet() >= 2 && persistParentMessage(store, task, message);
                });
        coordinator.enableAsyncDelegation(true);
        stubPendingOutcomes();
        String parentTaskId = "parent-notifier-retry";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        saveParentWaiting(parentTaskId, batchId);
        clearInvocations(spyStore);

        assertThat(coordinator.onInputRequired(new AsyncInputRequired(correlationId,
                inputTask("remote-a", "need details")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);

        assertThat(published).hasSize(1);
        assertThat(attempts.get()).isEqualTo(1);
        verify(spyStore, never()).save(argThat(task -> task != null && parentTaskId.equals(task.id())),
                anyBoolean());
        Task parent = store.get(parentTaskId);
        assertThat(parent.status().message().parts().get(0)).isInstanceOfSatisfying(TextPart.class,
                part -> assertThat(part.text()).isEqualTo("waiting"));

        // A failed publication is not considered published; the coordinator schedules a retry without any
        // additional inbound fact so GetTask/subscription eventually observes the input-required prompt.
        awaitCondition(() -> attempts.get() == 2 && store.get(parentTaskId) != null
                && store.get(parentTaskId).status().state() == TaskState.TASK_STATE_INPUT_REQUIRED, 2_000L);
        assertThat(published).hasSize(2);
        Task publishedParent = store.get(parentTaskId);
        assertThat(publishedParent.status().message().parts().get(0)).isInstanceOfSatisfying(TextPart.class,
                part -> assertThat(part.text()).isEqualTo("need details"));

        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        coordinator.tryAdvance(parentTaskId, batchId, roundToken);
        assertThat(attempts.get()).isEqualTo(2);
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
                    return true;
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
        assertThat(correlationB).isNotBlank();
        saveParentWaiting(parentTaskId, batchId);
        ThreadPoolExecutor workers = newWorkerPool();
        try {
            Future<?> memberAFuture = workers.submit(() -> coordinator.onInputRequired(new AsyncInputRequired(
                    correlationA, inputTask("remote-a", "need a"))));
            assertThat(firstPublishStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertFifoBlockedState(calls, published, publishedItems);
            Future<?> memberBFuture = workers.submit(() -> coordinator.onInputRequired(new AsyncInputRequired(
                    correlationB, inputTask("remote-b", "need b"))));
            awaitProjectedMembers(parentTaskId, 2);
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
                    return true;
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
                    return true;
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

    private void awaitProjectedMembers(String parentTaskId, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (projectedMemberCount(store.get(SHADOW_PREFIX + parentTaskId)) >= expected) {
                return;
            }
            Thread.sleep(10L);
        }
        throw new AssertionError("Timed out waiting for " + expected + " projected members");
    }

    private static long projectedMemberCount(Task shadow) {
        if (shadow == null || shadow.metadata() == null
                || !(shadow.metadata().get("_remote_batch") instanceof Map<?, ?> snapshot)
                || !(snapshot.get("members") instanceof List<?> members)) {
            return 0L;
        }
        return members.stream()
                .filter(member -> member instanceof Map<?, ?> raw
                        && "INPUT_REQUIRED".equals(String.valueOf(raw.get("state")))
                        && raw.get("inputProjectionPending") == null)
                .count();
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

    @Test
    @SuppressWarnings("unchecked")
    void defaultTimeoutsDisabledKeepNoDeadlineAndNeverExpire() {
        stubPendingOutcomes();
        String defaultParent = "parent-default-no-timeout";
        coordinator.execute(batch("call-a"), request(defaultParent), mock(QueryStreamObserver.class)).join();
        String defaultCorrelation = String.valueOf(shadowMember(defaultParent, 0).get("correlationId"));
        assertThat(shadowMember(defaultParent, 0))
                .containsEntry("waitPhase", "WAITING_EXECUTION_NOTICE")
                .containsEntry("submissionAccepted", true)
                .doesNotContainKeys("deadlineMillisEpoch", "resultRemainingMillis", "executionNoticeReceived");
        assertThat(coordinator.onAccepted(new AsyncAccepted(defaultCorrelation, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(shadowMember(defaultParent, 0))
                .containsEntry("waitPhase", "WAITING_RESULT")
                .containsEntry("executionNoticeReceived", true)
                .doesNotContainKeys("deadlineMillisEpoch", "resultRemainingMillis");
        assertThat(continuations).isEmpty();

        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        coordinator.configureAsyncDeadlines(0L, clock::get);
        String clockParent = "parent-clock-no-timeout";
        coordinator.execute(batch("call-a"), request(clockParent), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(clockParent);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(clockParent, 0).get("correlationId"));
        assertThat(shadowMember(clockParent, 0)).doesNotContainKey("deadlineMillisEpoch");
        saveParentWaiting(clockParent, batchId);
        assertThat(coordinator.markWaitingPersisted(clockParent, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(clockParent, batchId, roundToken)).isTrue();

        clock.addAndGet(365L * 24 * 60 * 60 * 1000L);
        assertThat(coordinator.expireDeadlines(clockParent, batchId, clock.get())).isEqualTo(-1L);
        assertThat(shadowMember(clockParent, 0)).containsEntry("state", "DELEGATION_PENDING")
                .containsEntry("waitPhase", "WAITING_EXECUTION_NOTICE")
                .doesNotContainKey("deadlineMillisEpoch");
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.expireDeadlines(clockParent, batchId, clock.get())).isEqualTo(-1L);
        assertThat(shadowMember(clockParent, 0)).containsEntry("state", "DELEGATION_PENDING")
                .containsEntry("waitPhase", "WAITING_RESULT")
                .doesNotContainKey("deadlineMillisEpoch");
        assertThat(continuations).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void configuredT1AndT2TimeoutsExpireIndependentlyAndSettleAllMembers() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        coordinator.configureAsyncTimeouts(5_000L, 20_000L);
        coordinator.configureAsyncDeadlines(0L, clock::get);
        stubPendingOutcomes();
        String parentTaskId = "parent-t1-t2";
        coordinator.execute(batch("call-a", "call-b"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        String correlationB = String.valueOf(shadowMember(parentTaskId, 1).get("correlationId"));
        long t0 = clock.get();
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("waitPhase", "WAITING_EXECUTION_NOTICE")
                .containsEntry("deadlineMillisEpoch", t0 + 5_000L);
        assertThat(shadowMember(parentTaskId, 1)).containsEntry("waitPhase", "WAITING_EXECUTION_NOTICE")
                .containsEntry("deadlineMillisEpoch", t0 + 5_000L);
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationB, "remote-b")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(shadowMember(parentTaskId, 1)).containsEntry("waitPhase", "WAITING_RESULT")
                .containsEntry("deadlineMillisEpoch", t0 + 20_000L);
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(continuations).isEmpty();

        clock.set(t0 + 5_000L);
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, t0 + 5_000L)).isEqualTo(t0 + 20_000L);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "FAILED")
                .containsEntry("resultCategory", "REMOTE_UNAVAILABLE");
        assertMemberFailureMessage(parentTaskId, 0, "Remote execution notice timeout");
        assertThat(terminalFactOf(parentTaskId, 0)).containsEntry("reasonCode", "EXECUTION_NOTICE_TIMEOUT")
                .containsEntry("lastKnownStage", "WAITING_EXECUTION_NOTICE");
        assertThat(shadowMember(parentTaskId, 1)).containsEntry("state", "DELEGATION_PENDING")
                .containsEntry("waitPhase", "WAITING_RESULT");
        assertThat(shadowSnapshot(parentTaskId)).doesNotContainKey("resultReady");
        assertThat(continuations).isEmpty();

        clock.set(t0 + 20_000L);
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, t0 + 20_000L)).isZero();
        assertThat(shadowMember(parentTaskId, 1)).containsEntry("state", "FAILED")
                .containsEntry("resultCategory", "REMOTE_UNAVAILABLE");
        assertMemberFailureMessage(parentTaskId, 1, "Remote result timeout");
        assertThat(terminalFactOf(parentTaskId, 1)).containsEntry("reasonCode", "RESULT_TIMEOUT")
                .containsEntry("lastKnownStage", "WAITING_RESULT");
        assertThat(shadowSnapshot(parentTaskId)).containsEntry("resultReady", true)
                .containsEntry("state", "RESUMING");
        assertThat(continuations).hasSize(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void inputRequiredPausesResultTimeoutAndResumeRestoresRemainingBudget() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        coordinator.configureAsyncDeadlines(10_000L, clock::get);
        stubPendingOutcomes();
        String parentTaskId = "parent-pause-budget";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        long t0 = clock.get();
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("waitPhase", "WAITING_RESULT")
                .containsEntry("deadlineMillisEpoch", t0 + 10_000L);

        clock.set(t0 + 3_000L);
        assertThat(coordinator.onInputRequired(new AsyncInputRequired(correlationId,
                inputTask("remote-a", "need details")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "INPUT_REQUIRED")
                .containsEntry("waitPhase", "PAUSED_INPUT_REQUIRED")
                .containsEntry("resultRemainingMillis", 7_000L)
                .containsEntry("executionNoticeReceived", true)
                .containsEntry("submissionAccepted", true)
                .containsEntry("inputRequiredState", "TASK_STATE_INPUT_REQUIRED")
                .doesNotContainKey("deadlineMillisEpoch");
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(continuations).isEmpty();

        clock.set(t0 + 1_000_000L);
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, clock.get())).isEqualTo(-1L);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "INPUT_REQUIRED")
                .containsEntry("waitPhase", "PAUSED_INPUT_REQUIRED")
                .containsEntry("resultRemainingMillis", 7_000L);
        assertThat(continuations).isEmpty();

        assertResumeRestoresRemainingBudget(parentTaskId, batchId, roundToken, clock);
    }

    private void assertResumeRestoresRemainingBudget(String parentTaskId, String batchId, String roundToken,
            AtomicLong clock) {
        long resumeAt = clock.get();
        resumeTargetedMember(parentTaskId, batchId, roundToken);
        long expectedDeadline = resumeAt + 7_000L;
        Map<String, Object> resumed = shadowMember(parentTaskId, 0);
        assertThat(resumed).containsEntry("state", "DELEGATION_PENDING")
                .containsEntry("waitPhase", "WAITING_RESULT")
                .containsEntry("deadlineMillisEpoch", expectedDeadline)
                .containsEntry("executionNoticeReceived", true)
                .containsEntry("submissionAccepted", true)
                .doesNotContainKey("resultRemainingMillis");
        String newCorrelation = String.valueOf(resumed.get("correlationId"));
        assertThat(coordinator.onAccepted(new AsyncAccepted(newCorrelation, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("deadlineMillisEpoch", expectedDeadline)
                .containsEntry("waitPhase", "WAITING_RESULT");

        clock.set(expectedDeadline);
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, expectedDeadline)).isZero();
        assertThat(continuations).hasSize(1);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "FAILED")
                .containsEntry("resultCategory", "REMOTE_UNAVAILABLE");
        assertMemberFailureMessage(parentTaskId, 0, "Remote result timeout");
        assertThat(terminalFactOf(parentTaskId)).containsEntry("reasonCode", "RESULT_TIMEOUT")
                .containsEntry("lastKnownStage", "WAITING_RESULT");
        assertThat(shadowSnapshot(parentTaskId)).containsEntry("resultReady", true)
                .containsEntry("state", "RESUMING");
    }

    @Test
    @SuppressWarnings("unchecked")
    void inputRequiredBeforeNoticePausesWithFullBudget() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        coordinator.configureAsyncTimeouts(5_000L, 10_000L);
        coordinator.configureAsyncDeadlines(0L, clock::get);
        stubPendingOutcomes();
        String parentTaskId = "parent-pause-before-notice";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        long t0 = clock.get();
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("waitPhase", "WAITING_EXECUTION_NOTICE")
                .containsEntry("deadlineMillisEpoch", t0 + 5_000L);

        assertThat(coordinator.onInputRequired(new AsyncInputRequired(correlationId,
                inputTask("remote-a", "need details")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "INPUT_REQUIRED")
                .containsEntry("remoteTaskId", "remote-a")
                .containsEntry("waitPhase", "PAUSED_INPUT_REQUIRED")
                .containsEntry("resultRemainingMillis", 10_000L)
                .containsEntry("executionNoticeReceived", true)
                .containsEntry("submissionAccepted", true)
                .doesNotContainKey("deadlineMillisEpoch");
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();

        clock.set(t0 + 100_000L);
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, clock.get())).isEqualTo(-1L);
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "INPUT_REQUIRED")
                .containsEntry("waitPhase", "PAUSED_INPUT_REQUIRED")
                .containsEntry("resultRemainingMillis", 10_000L)
                .doesNotContainKey("deadlineMillisEpoch");
        assertThat(continuations).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void repeatedInputRequiredUpdatesPromptWithoutResettingBudget() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        coordinator.configureAsyncDeadlines(10_000L, clock::get);
        stubPendingOutcomes();
        String parentTaskId = "parent-input-repeats";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        long t0 = clock.get();
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        clock.set(t0 + 3_000L);
        assertThat(coordinator.onInputRequired(new AsyncInputRequired(correlationId,
                inputTask("remote-a", "question 1")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("inputPrompt", "question 1")
                .containsEntry("inputRequiredState", "TASK_STATE_INPUT_REQUIRED")
                .containsEntry("resultRemainingMillis", 7_000L);

        clock.set(t0 + 5_000L);
        assertThat(coordinator.onInputRequired(new AsyncInputRequired(correlationId,
                inputTask("remote-a", "question 2")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "INPUT_REQUIRED")
                .containsEntry("inputPrompt", "question 2")
                .containsEntry("waitPhase", "PAUSED_INPUT_REQUIRED")
                .containsEntry("resultRemainingMillis", 7_000L)
                .doesNotContainKey("deadlineMillisEpoch");

        Task authTask = authTask("remote-a", "question 2");
        assertThat(coordinator.onInputRequired(new AsyncInputRequired(correlationId, authTask)))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "INPUT_REQUIRED")
                .containsEntry("inputPrompt", "question 2")
                .containsEntry("inputRequiredState", "TASK_STATE_AUTH_REQUIRED")
                .containsEntry("waitPhase", "PAUSED_INPUT_REQUIRED")
                .containsEntry("resultRemainingMillis", 7_000L);

        assertThat(coordinator.onInputRequired(new AsyncInputRequired(correlationId, authTask)))
                .isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("resultRemainingMillis", 7_000L)
                .containsEntry("inputRequiredState", "TASK_STATE_AUTH_REQUIRED");
    }

    @Test
    @SuppressWarnings("unchecked")
    void bindingOnlyAcceptedBindsRemoteTaskWithoutAdvancingT1OrStartingT2() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        coordinator.configureAsyncDeadlines(10_000L, clock::get);
        stubPendingOutcomes();
        String parentTaskId = "parent-binding-only";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        long t0 = clock.get();
        assertThat(coordinator.onAccepted(AsyncAccepted.bindingOnly(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("remoteTaskId", "remote-a")
                .containsEntry("waitPhase", "WAITING_EXECUTION_NOTICE")
                .containsEntry("deadlineMillisEpoch", t0 + 10_000L)
                .containsEntry("currentInvocationAccepted", true)
                .containsEntry("submissionAccepted", true)
                .doesNotContainKey("executionNoticeReceived");
        assertThat(coordinator.onAccepted(AsyncAccepted.bindingOnly(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
        assertThat(coordinator.onAccepted(AsyncAccepted.bindingOnly(correlationId, "remote-b")))
                .isEqualTo(AsyncDelegationReceipt.CONFLICT);

        clock.set(t0 + 4_000L);
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("waitPhase", "WAITING_RESULT")
                .containsEntry("deadlineMillisEpoch", t0 + 14_000L)
                .containsEntry("executionNoticeReceived", true);
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("deadlineMillisEpoch", t0 + 14_000L)
                .containsEntry("waitPhase", "WAITING_RESULT");
    }

    @Test
    @SuppressWarnings("unchecked")
    void bindingOnlyDoesNotPreventExecutionNoticeTimeout() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        coordinator.configureAsyncTimeouts(5_000L, 20_000L);
        coordinator.configureAsyncDeadlines(0L, clock::get);
        stubPendingOutcomes();
        String parentTaskId = "parent-binding-only-timeout";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        long t0 = clock.get();
        assertThat(coordinator.onAccepted(AsyncAccepted.bindingOnly(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(continuations).isEmpty();

        clock.set(t0 + 5_000L);
        assertThat(coordinator.expireDeadlines(parentTaskId, batchId, t0 + 5_000L)).isZero();
        assertThat(continuations).hasSize(1);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "FAILED")
                .containsEntry("resultCategory", "REMOTE_UNAVAILABLE");
        assertMemberFailureMessage(parentTaskId, 0, "Remote execution notice timeout");
        assertThat(terminalFactOf(parentTaskId)).containsEntry("reasonCode", "EXECUTION_NOTICE_TIMEOUT")
                .containsEntry("lastKnownStage", "WAITING_EXECUTION_NOTICE");
    }

    @Test
    @SuppressWarnings("unchecked")
    void inputRequiredWithoutTimeoutsPausesAndResumesWithoutDeadline() {
        stubPendingOutcomes();
        String parentTaskId = "parent-pause-no-timeout";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        assertThat(coordinator.onInputRequired(new AsyncInputRequired(correlationId,
                inputTask("remote-a", "need details")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "INPUT_REQUIRED")
                .containsEntry("waitPhase", "PAUSED_INPUT_REQUIRED")
                .containsEntry("executionNoticeReceived", true)
                .doesNotContainKeys("deadlineMillisEpoch", "resultRemainingMillis");
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();

        resumeTargetedMember(parentTaskId, batchId, roundToken);
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "DELEGATION_PENDING")
                .containsEntry("waitPhase", "WAITING_RESULT")
                .containsEntry("executionNoticeReceived", true)
                .doesNotContainKeys("deadlineMillisEpoch", "resultRemainingMillis");
    }

    @Test
    void allSubmissionFailuresReturnReadyResolutionWithoutWaitingShadow() {
        List<RemoteCall> calls = Collections.synchronizedList(new ArrayList<>());
        when(client.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            calls.add(call);
            return CompletableFuture.completedFuture(new RemoteCallOutcome(null, TaskState.TASK_STATE_FAILED,
                    "REMOTE_UNAVAILABLE", "submit failed", null));
        });
        String parentTaskId = "parent-submit-failed";
        RemoteInvocationBatchCoordinator.BatchResolution resolution = coordinator
                .execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        String correlationId = String.valueOf(calls.get(0).metadata().get("runtime.a2a.correlationId"));
        assertThat(resolution.isReadyToResume()).isTrue();
        assertThat(resolution.interrupt()).isEmpty();
        assertThat(resolution.results()).containsEntry("call-a", Map.of("ok", false,
                "code", "REMOTE_UNAVAILABLE", "message", "submit failed", "remoteAgentId", "agent-call-a"));
        assertThat(store.get(SHADOW_PREFIX + parentTaskId)).isNull();
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.CLOSED);
        assertThat(coordinator.onTerminalTask(AsyncTerminalTask.complete(correlationId,
                completedTask("remote-a", "late")))).isEqualTo(AsyncDelegationReceipt.CLOSED);
        assertThat(coordinator.onAccepted(new AsyncAccepted("unknown-after-submit-failure", "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.UNKNOWN_CORRELATION);
    }

    @Test
    @SuppressWarnings("unchecked")
    void multiMemberSubmissionFailuresCloseAllCorrelationsAndSkipShadow() {
        List<RemoteCall> calls = Collections.synchronizedList(new ArrayList<>());
        when(client.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            calls.add(call);
            if ("agent-call-a".equals(call.agentName())) {
                return CompletableFuture.completedFuture(new RemoteCallOutcome(null, TaskState.TASK_STATE_FAILED,
                        "REMOTE_UNAVAILABLE", "submit failed", null));
            }
            return CompletableFuture.failedFuture(new IllegalStateException("connection refused"));
        });
        String parentTaskId = "parent-multi-submit-failed";
        RemoteInvocationBatchCoordinator.BatchResolution resolution = coordinator
                .execute(batch("call-a", "call-b"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        assertThat(resolution.isReadyToResume()).isTrue();
        assertThat(resolution.interrupt()).isEmpty();
        Map<String, Object> results = resolution.results();
        assertThat((Map<String, Object>) results.get("call-a")).containsEntry("code", "REMOTE_UNAVAILABLE")
                .containsEntry("message", "submit failed");
        assertThat((Map<String, Object>) results.get("call-b")).containsEntry("code", "REMOTE_UNAVAILABLE")
                .containsEntry("message", "connection refused");
        assertThat(store.get(SHADOW_PREFIX + parentTaskId)).isNull();
        assertThat(calls).hasSize(2);
        for (RemoteCall call : calls) {
            String correlationId = String.valueOf(call.metadata().get("runtime.a2a.correlationId"));
            assertThat(coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                    .isEqualTo(AsyncDelegationReceipt.CLOSED);
        }
        assertThat(coordinator.onAccepted(new AsyncAccepted("unknown-multi", "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.UNKNOWN_CORRELATION);
    }

    @Test
    @SuppressWarnings("unchecked")
    void mixedAcceptedAndFailedSubmissionsStillWaitAndSettle() {
        when(client.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            if ("agent-call-b".equals(call.agentName())) {
                return CompletableFuture.completedFuture(new RemoteCallOutcome(null, TaskState.TASK_STATE_FAILED,
                        "REMOTE_UNAVAILABLE", "submit failed", null));
            }
            return CompletableFuture.completedFuture(pendingOutcome(call));
        });
        String parentTaskId = "parent-mixed-submit";
        RemoteInvocationBatchCoordinator.BatchResolution resolution = coordinator
                .execute(batch("call-a", "call-b"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        assertThat(resolution.isReadyToResume()).isFalse();
        assertThat(resolution.interrupt()).containsEntry("state", "waiting_remote");
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "DELEGATION_PENDING")
                .containsEntry("waitPhase", "WAITING_EXECUTION_NOTICE");
        assertThat(shadowMember(parentTaskId, 1)).containsEntry("state", "FAILED")
                .containsEntry("resultCategory", "REMOTE_UNAVAILABLE")
                .doesNotContainKey("waitPhase");
        String correlationA = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        String correlationB = String.valueOf(shadowMember(parentTaskId, 1).get("correlationId"));
        assertThat(correlationB).isNotBlank();
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(continuations).isEmpty();

        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationA, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onTerminalTask(AsyncTerminalTask.complete(correlationA,
                completedTask("remote-a", "answer-a")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(continuations).hasSize(1);
        assertThat(continuations.get(0).getMetadata()).containsEntry("runtime.remoteBatchId", batchId);

        coordinator.completeResume(request(parentTaskId, Map.of(
                "runtime.remoteToolResults", Map.of("call-a", "answer-a"),
                "runtime.remoteBatchId", batchId)));
        assertThat(store.get(SHADOW_PREFIX + parentTaskId)).isNull();
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationA, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.CLOSED);
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationB, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.CLOSED);
    }

    @Test
    void closedListenerIsNotifiedOnceAndFailuresAreIsolated() {
        List<String> closedIds = Collections.synchronizedList(new ArrayList<>());
        coordinator.registerClosedListener(ignored -> {
            throw new IllegalStateException("listener failure");
        });
        coordinator.registerClosedListener(closedIds::add);
        stubPendingOutcomes();
        String parentTaskId = "parent-closed-listener";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        saveParentWaiting(parentTaskId, batchId);
        coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a"));
        coordinator.onTerminalTask(AsyncTerminalTask.complete(correlationId, completedTask("remote-a", "done")));
        coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken);
        coordinator.markRoundExited(parentTaskId, batchId, roundToken);
        assertThat(continuations).hasSize(1);
        assertThat(closedIds).isEmpty();

        coordinator.completeResume(request(parentTaskId, Map.of(
                "runtime.remoteToolResults", Map.of("call-a", "done"),
                "runtime.remoteBatchId", batchId)));
        assertThat(closedIds).containsExactly(correlationId);
        assertThat(coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.CLOSED);
        assertThat(coordinator.onAccepted(new AsyncAccepted("never-seen", "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.UNKNOWN_CORRELATION);
    }

    @Test
    @SuppressWarnings("unchecked")
    void closedListenerRunsOutsideShadowLockOnCompleteResume() {
        List<Boolean> holdsShadowLock = Collections.synchronizedList(new ArrayList<>());
        coordinator.registerClosedListener(ignored -> holdsShadowLock.add(holdsShadowLock(coordinator,
                "parent-closed-lock-outside")));
        stubPendingOutcomes();
        String parentTaskId = "parent-closed-lock-outside";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        saveParentWaiting(parentTaskId, batchId);
        coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a"));
        coordinator.onTerminalTask(AsyncTerminalTask.complete(correlationId, completedTask("remote-a", "done")));
        coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken);
        coordinator.markRoundExited(parentTaskId, batchId, roundToken);
        assertThat(continuations).hasSize(1);

        coordinator.completeResume(request(parentTaskId, Map.of(
                "runtime.remoteToolResults", Map.of("call-a", "done"),
                "runtime.remoteBatchId", batchId)));

        assertThat(holdsShadowLock).containsExactly(false);
    }

    @Test
    @SuppressWarnings("unchecked")
    void closedListenerRunsOutsideShadowLockOnTaskClose() {
        List<Boolean> holdsShadowLock = Collections.synchronizedList(new ArrayList<>());
        stubPendingOutcomes();
        String parentTaskId = "parent-closed-lock-task-close";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        coordinator.registerClosedListener(ignored -> holdsShadowLock.add(holdsShadowLock(coordinator,
                parentTaskId)));

        coordinator.closeAsyncBatchForTask(parentTaskId);

        assertThat(holdsShadowLock).isNotEmpty().containsOnly(false);
    }

    private static boolean holdsShadowLock(RemoteInvocationBatchCoordinator target, String parentTaskId) {
        List<Object> shadowLocks = (List<Object>) ReflectionTestUtils.getField(target, "shadowLocks");
        Object lock = shadowLocks.get(Math.floorMod((SHADOW_PREFIX + parentTaskId).hashCode(), shadowLocks.size()));
        return Thread.holdsLock(lock);
    }

    @Test
    @SuppressWarnings("unchecked")
    void closedAsyncBatchCancelsScheduledDeadline() throws InterruptedException {
        coordinator.configureAsyncDeadlines(200L, null);
        stubPendingOutcomes();
        String parentTaskId = "parent-deadline-closed";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        String deadlineKey = parentTaskId + "|" + batchId;
        Map<String, ?> deadlineFutures = mapField(coordinator, "deadlineFutures");
        assertThat(deadlineFutures).containsKey(deadlineKey);
        ScheduledFuture<?> deadlineFuture = (ScheduledFuture<?>) deadlineFutures.get(deadlineKey);

        coordinator.closeAsyncBatchForTask(parentTaskId);

        assertThat(deadlineFutures).doesNotContainKey(deadlineKey);
        assertThat(deadlineFuture.isCancelled()).isTrue();
        Thread.sleep(350L);
        assertThat(continuations).isEmpty();
        assertThat(shadowMember(parentTaskId, 0)).containsEntry("state", "DELEGATION_PENDING");
    }

    @Test
    void closeCancelsQueuedExpiryFuturesAndShutsDownScheduler() {
        RemoteAgentCaller localClient = mock(RemoteAgentCaller.class);
        when(localClient.callOutcome(any(), any())).thenReturn(new CompletableFuture<>());
        RemoteInvocationBatchCoordinator local = new RemoteInvocationBatchCoordinator(new InMemoryTaskStore(),
                localClient, "test-agent", 1, 10, 30, request -> { }, null, null);
        String parentTaskId = "parent-close-scheduler";
        CompletableFuture<RemoteInvocationBatchCoordinator.BatchResolution> result = local.execute(
                batch("call-a", "call-b"), request(parentTaskId), mock(QueryStreamObserver.class));
        assertThat(result).isNotNull();
        Map<Object, ScheduledFuture<?>> queuedFutures = mapField(local, "queuedExpiryFutures");
        assertThat(queuedFutures).hasSize(1);
        ScheduledFuture<?> queuedFuture = queuedFutures.values().iterator().next();
        Object rawScheduler = ReflectionTestUtils.getField(local, "scheduler");
        assertThat(rawScheduler).isInstanceOf(ScheduledExecutorService.class);
        if (!(rawScheduler instanceof ScheduledExecutorService scheduler)) {
            throw new AssertionError("coordinator scheduler missing");
        }
        assertThat(scheduler.isShutdown()).isFalse();

        local.close();
        local.close();

        assertThat(queuedFutures).isEmpty();
        assertThat(queuedFuture.isCancelled()).isTrue();
        assertThat(mapField(local, "deadlineFutures")).isEmpty();
        assertThat(scheduler.isShutdown()).isTrue();
        awaitCondition(scheduler::isTerminated, 2_000L);
        assertThat(scheduler.isTerminated()).isTrue();
        assertThat(result.isDone()).isFalse();
    }

    @Test
    void closeAsyncBatchForTaskCancelsQueuedExpiryFuture() {
        RemoteAgentCaller localClient = mock(RemoteAgentCaller.class);
        when(localClient.callOutcome(any(), any())).thenReturn(new CompletableFuture<>());
        RemoteInvocationBatchCoordinator local = new RemoteInvocationBatchCoordinator(new InMemoryTaskStore(),
                localClient, "test-agent", 1, 10, 1, request -> { }, null, null);
        String parentTaskId = "parent-queue-cancel";
        local.execute(batch("call-a", "call-b"), request(parentTaskId), mock(QueryStreamObserver.class));
        Map<Object, ScheduledFuture<?>> queuedFutures = mapField(local, "queuedExpiryFutures");
        assertThat(queuedFutures).hasSize(1);
        Object invocation = queuedFutures.keySet().iterator().next();
        ScheduledFuture<?> queuedFuture = queuedFutures.get(invocation);

        local.closeAsyncBatchForTask(parentTaskId);

        assertThat(queuedFutures).isEmpty();
        assertThat(queuedFuture.isCancelled()).isTrue();
        if (!(invocation instanceof RemoteInvocationCoordinatorState.PendingInvocation pending)) {
            throw new AssertionError("queued expiry key must be a pending invocation");
        }
        assertThat(pending.member().state).isEqualTo(RemoteInvocationBatch.MemberState.QUEUED);
        local.close();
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

    @SuppressWarnings("unchecked")
    private static <K, V> Map<K, V> mapField(Object target, String name) {
        return (Map<K, V>) ReflectionTestUtils.getField(target, name);
    }

    @Test
    @SuppressWarnings("unchecked")
    void acceptTerminalWithTicketDispatchesWithSameTicketAndDeferredReleasesClaim() {
        stubPendingOutcomes();
        coordinator.execute(batch("call-a"), request("parent-accept-ticket"), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot("parent-accept-ticket");
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember("parent-accept-ticket", 0).get("correlationId"));
        saveParentWaiting("parent-accept-ticket", batchId);
        assertThat(coordinator.markWaitingPersisted("parent-accept-ticket", batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited("parent-accept-ticket", batchId, roundToken)).isTrue();
        assertThat(continuations).isEmpty();

        AtomicReference<ServeRequest> dispatchedRequest = new AtomicReference<>();
        AtomicReference<PollTicket> dispatchedTicket = new AtomicReference<>();
        coordinator.ticketContinuation((request, ticket) -> {
            dispatchedRequest.set(request);
            dispatchedTicket.set(ticket);
        });
        PollTicket ticket = mock(PollTicket.class);

        AsyncDelegationReceipt receipt = coordinator.acceptTerminalTask(Optional.of(ticket),
                AsyncTerminalTask.complete(correlationId, completedTask("remote-a", "answer")));

        assertThat(receipt).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(dispatchedRequest.get()).isNotNull();
        assertThat(dispatchedTicket.get()).isSameAs(ticket);
        assertThat(shadowSnapshot("parent-accept-ticket")).containsEntry("state", "RESUMING");
        verify(ticket, never()).closeIfCurrent();

        coordinator.onRecoveryDeferred("parent-accept-ticket", batchId, roundToken, "claim-1", "CONVERSATION_BUSY");
        assertThat(shadowSnapshot("parent-accept-ticket")).containsEntry("state", "READY_TO_RESUME");
    }

    @Test
    @SuppressWarnings("unchecked")
    void acceptAcceptedWithTicketClosesTicketWhenBatchIsNotReady() {
        stubPendingOutcomes();
        coordinator.execute(batch("call-a"), request("parent-accept-accepted"), mock(QueryStreamObserver.class)).join();
        String correlationId = String.valueOf(shadowMember("parent-accept-accepted", 0).get("correlationId"));
        PollTicket ticket = mock(PollTicket.class);
        when(ticket.closeIfCurrent()).thenReturn(true);

        AsyncDelegationReceipt receipt = coordinator.acceptAccepted(Optional.of(ticket),
                new AsyncAccepted(correlationId, "remote-a"));

        assertThat(receipt).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        verify(ticket).closeIfCurrent();
        assertThat(continuations).isEmpty();
        assertThat(shadowMember("parent-accept-accepted", 0)).containsEntry("remoteTaskId", "remote-a");
    }

    @Test
    @SuppressWarnings("unchecked")
    void finiteQuotaWithoutTicketDoesNotDispatchAndPendingAdvanceAcquiresTicket() {
        stubPendingOutcomes();
        coordinator.execute(batch("call-a"), request("parent-pending-ticket"),
                mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot("parent-pending-ticket");
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember("parent-pending-ticket", 0).get("correlationId"));
        saveParentWaiting("parent-pending-ticket", batchId);
        assertThat(coordinator.markWaitingPersisted("parent-pending-ticket", batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited("parent-pending-ticket", batchId, roundToken)).isTrue();

        TaskAdmissionHandoff handoff = mock(TaskAdmissionHandoff.class);
        when(handoff.isEnabled(TaskAdmissionHandoff.Scope.RESPONSE)).thenReturn(true);
        when(handoff.tryAcquireForPoll(TaskAdmissionHandoff.Scope.RESPONSE)).thenReturn(Optional.empty());
        coordinator.admissionHandoff(handoff);
        AtomicReference<PollTicket> dispatchedTicket = new AtomicReference<>();
        coordinator.ticketContinuation((request, ticket) -> dispatchedTicket.set(ticket));

        assertThat(coordinator.acceptTerminalTask(Optional.empty(),
                AsyncTerminalTask.complete(correlationId, completedTask("remote-a", "answer"))))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(dispatchedTicket.get()).isNull();
        assertThat(shadowSnapshot("parent-pending-ticket")).containsEntry("state", "READY_TO_RESUME");
        assertThat(coordinator.tryAdvancePending()).isFalse();
        assertThat(shadowSnapshot("parent-pending-ticket")).containsEntry("state", "READY_TO_RESUME");

        PollTicket ticket = mock(PollTicket.class);
        when(handoff.tryAcquireForPoll(TaskAdmissionHandoff.Scope.RESPONSE)).thenReturn(Optional.of(ticket));
        assertThat(coordinator.tryAdvancePending()).isTrue();
        assertThat(dispatchedTicket.get()).isSameAs(ticket);
        assertThat(shadowSnapshot("parent-pending-ticket")).containsEntry("state", "RESUMING");
        verify(ticket, never()).closeIfCurrent();
    }

    @Test
    @SuppressWarnings("unchecked")
    void selfAcquiredTicketIsClosedWhenPrepareAdvanceFailsAfterAcquire() {
        TaskStore flaky = mock(TaskStore.class, delegatesTo(store));
        coordinator = new RemoteInvocationBatchCoordinator(flaky, client, "test-agent", 3, 10, 30,
                continuations::add, null, null);
        coordinator.enableAsyncDelegation(true);
        stubPendingOutcomes();
        String parentTaskId = "parent-ticket-leak";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        saveParentWaiting(parentTaskId, batchId);
        coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a"));
        coordinator.onTerminalTask(AsyncTerminalTask.complete(correlationId, completedTask("remote-a", "done")));
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        TaskAdmissionHandoff handoff = mock(TaskAdmissionHandoff.class);
        when(handoff.isEnabled(TaskAdmissionHandoff.Scope.RESPONSE)).thenReturn(true);
        when(handoff.tryAcquireForPoll(TaskAdmissionHandoff.Scope.RESPONSE)).thenReturn(Optional.empty());
        coordinator.admissionHandoff(handoff);
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(continuations).isEmpty();

        PollTicket firstTicket = mock(PollTicket.class);
        when(handoff.tryAcquireForPoll(TaskAdmissionHandoff.Scope.RESPONSE)).thenReturn(Optional.of(firstTicket));
        AtomicInteger shadowGets = new AtomicInteger();
        doAnswer(invocation -> {
            String id = invocation.getArgument(0);
            if (id.startsWith(SHADOW_PREFIX) && shadowGets.incrementAndGet() == 3) {
                throw new IllegalStateException("shadow read failed");
            }
            return store.get(id);
        }).when(flaky).get(anyString());

        assertThatThrownBy(() -> coordinator.tryAdvance(parentTaskId, batchId, roundToken))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("shadow read failed");
        verify(firstTicket).closeIfCurrent();
        assertThat(continuations).isEmpty();

        PollTicket secondTicket = mock(PollTicket.class);
        when(handoff.tryAcquireForPoll(TaskAdmissionHandoff.Scope.RESPONSE)).thenReturn(Optional.of(secondTicket));
        doAnswer(invocation -> store.get(invocation.getArgument(0))).when(flaky).get(anyString());
        assertThat(coordinator.tryAdvance(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(continuations).hasSize(1);
        verify(secondTicket, never()).closeIfCurrent();
    }

    @Test
    @SuppressWarnings("unchecked")
    void earlyInputRequiredProjectsWithoutQuotaTicketOnRoundExit() {
        List<Message> published = Collections.synchronizedList(new ArrayList<>());
        coordinator = new RemoteInvocationBatchCoordinator(store, client, "test-agent", 3, 10, 30,
                request -> { }, null, null, (task, message) -> {
                    published.add(message);
                    return persistParentMessage(store, task, message);
                });
        coordinator.enableAsyncDelegation(true);
        stubPendingOutcomes();
        String parentTaskId = "parent-early-input-quota";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        saveParent(parentTaskId, TaskState.TASK_STATE_WORKING, null);
        TaskAdmissionHandoff handoff = mock(TaskAdmissionHandoff.class);
        when(handoff.isEnabled(TaskAdmissionHandoff.Scope.RESPONSE)).thenReturn(true);
        when(handoff.tryAcquireForPoll(TaskAdmissionHandoff.Scope.RESPONSE)).thenReturn(Optional.empty());
        coordinator.admissionHandoff(handoff);

        assertThat(coordinator.acceptInputRequired(Optional.empty(),
                new AsyncInputRequired(correlationId, inputTask("remote-a", "need details"))))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(published).isEmpty();
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();

        assertThat(published).hasSize(1);
        assertThat(shadowMember(parentTaskId, 0)).doesNotContainKey("inputProjectionPending");
        verify(handoff, never()).tryAcquireForPoll(TaskAdmissionHandoff.Scope.RESPONSE);
        Task parent = store.get(parentTaskId);
        assertThat(parent.status().state()).isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
        assertThat(parent.status().message().parts().get(0)).isInstanceOfSatisfying(TextPart.class,
                part -> assertThat(part.text()).isEqualTo("need details"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void takeoverFailureAfterNewRoundTokenRestoresReadyToResume() {
        stubPendingOutcomes();
        String parentTaskId = "parent-takeover-rollback";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String oldToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        saveParentWaiting(parentTaskId, batchId);
        coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a"));
        coordinator.onTerminalTask(AsyncTerminalTask.complete(correlationId, completedTask("remote-a", "done")));
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, oldToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, oldToken)).isTrue();
        assertThat(continuations).hasSize(1);
        assertThat(coordinator.hasValidResumeClaim(parentTaskId, batchId)).isTrue();
        assertThat(shadowSnapshot(parentTaskId)).containsEntry("state", "RESUMING");

        String newToken = coordinator.beginExecutionRound(parentTaskId, batchId).orElseThrow();
        assertThat(newToken).isNotEqualTo(oldToken);
        coordinator.onRecoveryDeferred(parentTaskId, batchId, oldToken, "claim-1", "ADMISSION_TAKEOVER_FAILED");

        assertThat(coordinator.hasValidResumeClaim(parentTaskId, batchId)).isFalse();
        assertThat(shadowSnapshot(parentTaskId))
                .containsEntry("state", "READY_TO_RESUME")
                .containsEntry("resultReady", true)
                .containsEntry("roundExited", true);

        assertThat(coordinator.tryAdvance(parentTaskId, batchId, "")).isTrue();
        assertThat(continuations).hasSize(2);
        assertThat(shadowSnapshot(parentTaskId)).containsEntry("state", "RESUMING");
        assertThat(continuations.get(1).getMetadata()).containsEntry("runtime.a2a.executionRoundId", newToken);
    }

    @Test
    @SuppressWarnings("unchecked")
    void recoveryDeferredBackoffDoesNotSpinAndRetriesAfterEligibility() throws Exception {
        stubPendingOutcomes();
        String parentTaskId = "parent-deferred-backoff";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        saveParentWaiting(parentTaskId, batchId);
        coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a"));
        coordinator.onTerminalTask(AsyncTerminalTask.complete(correlationId, completedTask("remote-a", "done")));
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(continuations).hasSize(1);

        coordinator.onRecoveryDeferred(parentTaskId, batchId, roundToken, "claim-1", "CONVERSATION_BUSY");
        assertThat(coordinator.hasValidResumeClaim(parentTaskId, batchId)).isFalse();
        assertThat(coordinator.tryAdvancePending()).isFalse();
        assertThat(continuations).hasSize(1);

        Thread.sleep(150L);
        assertThat(coordinator.tryAdvancePending()).isTrue();
        assertThat(continuations).hasSize(2);
        assertThat(shadowSnapshot(parentTaskId)).containsEntry("state", "RESUMING");
    }

    @Test
    @SuppressWarnings("unchecked")
    void mainCorrelationCursorFindsReadyBatchWhenAcceleratedIndexMissing() {
        stubPendingOutcomes();
        String parentTaskId = "parent-main-cursor";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        saveParentWaiting(parentTaskId, batchId);
        coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a"));
        coordinator.onTerminalTask(AsyncTerminalTask.complete(correlationId, completedTask("remote-a", "done")));
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        TaskAdmissionHandoff handoff = mock(TaskAdmissionHandoff.class);
        when(handoff.isEnabled(TaskAdmissionHandoff.Scope.RESPONSE)).thenReturn(true);
        when(handoff.tryAcquireForPoll(TaskAdmissionHandoff.Scope.RESPONSE)).thenReturn(Optional.empty());
        coordinator.admissionHandoff(handoff);
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        Map<String, Object> pending = (Map<String, Object>) ReflectionTestUtils.getField(coordinator,
                "pendingAdvance");
        pending.clear();

        PollTicket ticket = mock(PollTicket.class);
        when(handoff.tryAcquireForPoll(TaskAdmissionHandoff.Scope.RESPONSE)).thenReturn(Optional.of(ticket));
        assertThat(coordinator.tryAdvancePending()).isTrue();
        assertThat(continuations).hasSize(1);
        verify(ticket, never()).closeIfCurrent();
    }

    @Test
    @SuppressWarnings("unchecked")
    void stalePendingTokenIsRefreshedAfterRecoveryDeferred() throws Exception {
        stubPendingOutcomes();
        String parentTaskId = "parent-stale-pending";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String oldToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        saveParentWaiting(parentTaskId, batchId);
        coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a"));
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, oldToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, oldToken)).isTrue();
        assertThat(continuations).isEmpty();

        PollTicket ticket = mock(PollTicket.class);
        assertThat(coordinator.acceptTerminalTask(Optional.of(ticket),
                AsyncTerminalTask.complete(correlationId, completedTask("remote-a", "done"))))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(continuations).hasSize(1);
        assertThat(coordinator.hasValidResumeClaim(parentTaskId, batchId)).isTrue();
        String newToken = coordinator.beginExecutionRound(parentTaskId, batchId).orElseThrow();
        assertThat(newToken).isNotEqualTo(oldToken);
        coordinator.onRecoveryDeferred(parentTaskId, batchId, oldToken, "claim-1", "ADMISSION_TAKEOVER_FAILED");

        assertThat(coordinator.hasValidResumeClaim(parentTaskId, batchId)).isFalse();
        assertThat(shadowSnapshot(parentTaskId)).containsEntry("state", "READY_TO_RESUME");
        Thread.sleep(150L);
        assertThat(coordinator.tryAdvancePending()).isTrue();
        assertThat(continuations).hasSize(2);
        assertThat(shadowSnapshot(parentTaskId)).containsEntry("state", "RESUMING");
        assertThat(continuations.get(1).getMetadata()).containsEntry("runtime.a2a.executionRoundId", newToken);
    }

    @Test
    @SuppressWarnings("unchecked")
    void acceptInputRequiredClosesTicketBeforeProjectionNotification() {
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        coordinator = new RemoteInvocationBatchCoordinator(store, client, "test-agent", 3, 10, 30,
                request -> { }, null, null, (task, message) -> {
                    order.add("notify");
                    return persistParentMessage(store, task, message);
                });
        coordinator.enableAsyncDelegation(true);
        stubPendingOutcomes();
        String parentTaskId = "parent-input-ticket-order";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        saveParentWaiting(parentTaskId, batchId);
        PollTicket ticket = mock(PollTicket.class);
        when(ticket.closeIfCurrent()).thenAnswer(invocation -> {
            order.add("close");
            return true;
        });

        assertThat(coordinator.acceptInputRequired(Optional.of(ticket),
                new AsyncInputRequired(correlationId, inputTask("remote-a", "need details"))))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(order).containsExactly("close", "notify");
        verify(ticket).closeIfCurrent();
    }

    @Test
    @SuppressWarnings("unchecked")
    void pendingInputNotificationFailureBlocksResumeUntilPublished() throws Exception {
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean failPublish = new AtomicBoolean(true);
        coordinator = new RemoteInvocationBatchCoordinator(store, client, "test-agent", 3, 10, 30,
                request -> order.add("dispatch"), null, null, (task, message) -> {
                    if (failPublish.get()) {
                        return false;
                    }
                    order.add("notify");
                    return persistParentMessage(store, task, message);
                });
        coordinator.enableAsyncDelegation(true);
        stubPendingOutcomes();
        String parentTaskId = "parent-notify-gate";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        saveParentWaiting(parentTaskId, batchId);
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.acceptInputRequired(Optional.empty(),
                new AsyncInputRequired(correlationId, inputTask("remote-a", "need details"))))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.acceptTerminalTask(Optional.empty(),
                AsyncTerminalTask.complete(correlationId, completedTask("remote-a", "done"))))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        TaskAdmissionHandoff handoff = mock(TaskAdmissionHandoff.class);
        when(handoff.isEnabled(TaskAdmissionHandoff.Scope.RESPONSE)).thenReturn(true);
        PollTicket ticket = mock(PollTicket.class);
        when(handoff.tryAcquireForPoll(TaskAdmissionHandoff.Scope.RESPONSE)).thenReturn(Optional.of(ticket));
        coordinator.admissionHandoff(handoff);

        assertThat(coordinator.tryAdvance(parentTaskId, batchId, roundToken)).isFalse();
        verify(handoff, never()).tryAcquireForPoll(TaskAdmissionHandoff.Scope.RESPONSE);
        assertThat(order).doesNotContain("dispatch");

        failPublish.set(false);
        Thread.sleep(250L);
        assertThat(coordinator.tryAdvancePending()).isTrue();
        assertThat(order).containsSubsequence("notify", "dispatch");
        assertThat(shadowSnapshot(parentTaskId)).containsEntry("state", "RESUMING");
    }

    @Test
    @SuppressWarnings("unchecked")
    void synchronousDeferInsideAcceptKeepsFreshPendingEntry() throws Exception {
        stubPendingOutcomes();
        String parentTaskId = "parent-sync-defer";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        saveParentWaiting(parentTaskId, batchId);
        coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a"));
        coordinator.onTerminalTask(AsyncTerminalTask.complete(correlationId, completedTask("remote-a", "done")));
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        TaskAdmissionHandoff handoff = mock(TaskAdmissionHandoff.class);
        when(handoff.isEnabled(TaskAdmissionHandoff.Scope.RESPONSE)).thenReturn(true);
        when(handoff.tryAcquireForPoll(TaskAdmissionHandoff.Scope.RESPONSE)).thenReturn(Optional.empty());
        coordinator.admissionHandoff(handoff);
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();

        AtomicInteger calls = new AtomicInteger();
        coordinator.ticketContinuation((request, ticket) -> {
            if (calls.incrementAndGet() == 1) {
                coordinator.onRecoveryDeferred(parentTaskId, batchId, roundToken, "claim-1", "CONVERSATION_BUSY");
            }
        });
        PollTicket ticket = mock(PollTicket.class);
        when(handoff.tryAcquireForPoll(TaskAdmissionHandoff.Scope.RESPONSE)).thenReturn(Optional.of(ticket));
        assertThat(coordinator.tryAdvancePending()).isTrue();
        assertThat(calls).hasValue(1);
        assertThat(coordinator.hasValidResumeClaim(parentTaskId, batchId)).isFalse();
        assertThat(shadowSnapshot(parentTaskId)).containsEntry("state", "READY_TO_RESUME");

        Thread.sleep(150L);
        assertThat(coordinator.tryAdvancePending()).isTrue();
        assertThat(calls).hasValue(2);
        assertThat(shadowSnapshot(parentTaskId)).containsEntry("state", "RESUMING");
    }

    @Test
    @SuppressWarnings("unchecked")
    void mainScanBackoffStateIsStoredOnCorrelationBinding() {
        stubPendingOutcomes();
        String parentTaskId = "parent-binding-backoff";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        saveParentWaiting(parentTaskId, batchId);
        coordinator.onAccepted(new AsyncAccepted(correlationId, "remote-a"));
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        Map<String, Object> pending = (Map<String, Object>) ReflectionTestUtils.getField(coordinator,
                "pendingAdvance");
        pending.clear();
        assertThat(coordinator.tryAdvancePending()).isFalse();

        Map<String, Object> index = (Map<String, Object>) ReflectionTestUtils.getField(coordinator,
                "correlationIndex");
        Object binding = index.get(correlationId);
        assertThat(binding).isNotNull();
        assertThat((Long) ReflectionTestUtils.getField(binding, "nextEligibleAt")).isGreaterThan(0L);
        assertThat(org.springframework.util.ReflectionUtils.findField(RemoteInvocationBatchCoordinator.class,
                "correlationBackoff")).isNull();

        PollTicket ticket = mock(PollTicket.class);
        assertThat(coordinator.acceptTerminalTask(Optional.of(ticket),
                AsyncTerminalTask.complete(correlationId, completedTask("remote-a", "done"))))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(continuations).hasSize(1);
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

    private static boolean persistParentMessage(TaskStore taskStore, Task task, Message message) {
        Task current = taskStore.get(task.id());
        if (current == null || current.status() == null) {
            return false;
        }
        taskStore.save(Task.builder().id(current.id()).contextId(current.contextId())
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED, message, null))
                .metadata(current.metadata()).artifacts(current.artifacts()).history(current.history()).build(), true);
        return true;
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

    private static Task failedTask(String taskId, String message) {
        Message statusMessage = Message.builder().role(Message.Role.ROLE_AGENT)
                .parts(new TextPart(message)).build();
        return Task.builder().id(taskId).contextId("context-" + taskId)
                .status(new TaskStatus(TaskState.TASK_STATE_FAILED, statusMessage, null)).build();
    }

    private static Task inputTask(String taskId, String prompt) {
        Message message = Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart(prompt)).build();
        return Task.builder().id(taskId).contextId("context-" + taskId)
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED, message, null)).build();
    }

    private static Task authTask(String taskId, String prompt) {
        Message message = Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart(prompt)).build();
        return Task.builder().id(taskId).contextId("context-" + taskId)
                .status(new TaskStatus(TaskState.TASK_STATE_AUTH_REQUIRED, message, null)).build();
    }

    private long deadlineOf(String parentTaskId) {
        Object raw = shadowMember(parentTaskId, 0).get("deadlineMillisEpoch");
        if (raw instanceof Number number) {
            return number.longValue();
        }
        throw new AssertionError("missing deadlineMillisEpoch for " + parentTaskId);
    }

    @SuppressWarnings("unchecked")
    private void assertMemberFailureMessage(String parentTaskId, int index, String expectedMessage) {
        Object result = shadowMember(parentTaskId, index).get("result");
        assertThat(result).isInstanceOf(Map.class);
        assertThat((Map<String, Object>) result).containsEntry("message", expectedMessage);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> terminalFactOf(String parentTaskId) {
        return terminalFactOf(parentTaskId, 0);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> terminalFactOf(String parentTaskId, int index) {
        Object raw = shadowMember(parentTaskId, index).get("terminalFact");
        if (raw instanceof Map<?, ?> fact) {
            return (Map<String, Object>) fact;
        }
        throw new AssertionError("missing terminalFact for " + parentTaskId);
    }
}
