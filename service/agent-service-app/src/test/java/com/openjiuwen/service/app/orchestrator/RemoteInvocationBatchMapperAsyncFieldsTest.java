/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.service.app.controller.a2a.client.RemoteTaskResultHook;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncAccepted;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncFailure;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncInputRequired;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncTerminalTask;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.BodyState;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.FailureCategory;
import com.openjiuwen.service.app.orchestrator.RemoteInvocationBatch.Member;
import com.openjiuwen.service.app.orchestrator.RemoteInvocationBatch.MemberState;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests for async internal fields and mapping skeleton on the remote invocation batch model.
 *
 * @since 0.1.0
 */
class RemoteInvocationBatchMapperAsyncFieldsTest {
    private final RemoteInvocationBatchMapper mapper = new RemoteInvocationBatchMapper(null);

    @Test
    void memberStateAndShadowStateExposeInternalWaitingStatesOnly() {
        assertThat(MemberState.valueOf("DELEGATION_PENDING")).isEqualTo(MemberState.DELEGATION_PENDING);
        assertThat(java.util.Arrays.stream(TaskState.values()).map(Enum::name))
                .noneMatch(name -> name.contains("DELEGATION_PENDING") || name.contains("BODY_PENDING")
                        || name.contains("WAITING_REMOTE") || name.contains("TERMINAL_FACT"));

        Member pending = member("call-a");
        pending.state = MemberState.DELEGATION_PENDING;
        assertThat(mapper.shadowState(batch(List.of(pending), true)))
                .isEqualTo(RemoteInvocationBatch.SHADOW_STATE_WAITING_REMOTE);

        Member factsOnlyCompleted = member("call-b");
        factsOnlyCompleted.state = MemberState.COMPLETED;
        factsOnlyCompleted.bodyState = RemoteInvocationBatch.BodyState.TERMINAL_FACT;
        factsOnlyCompleted.result = "";
        RemoteInvocationBatch factsBatch = batch(List.of(factsOnlyCompleted), true);
        assertThat(mapper.shadowState(factsBatch)).isEqualTo("READY_TO_RESUME");
        assertThat(mapper.resolution(factsBatch).isReadyToResume()).isTrue();

        Member input = member("call-c");
        input.state = MemberState.INPUT_REQUIRED;
        input.inputPrompt = "need input";
        assertThat(mapper.shadowState(batch(List.of(input, pending), true))).isEqualTo("WAITING_INPUT");

        Member completed = member("call-d");
        completed.state = MemberState.COMPLETED;
        completed.result = "answer";
        RemoteInvocationBatch resuming = batch(List.of(completed), true);
        resuming.isResuming = true;
        assertThat(mapper.shadowState(resuming)).isEqualTo(RemoteInvocationBatch.SHADOW_STATE_RESUMING);

        RemoteInvocationBatch ready = batch(List.of(completed), true);
        assertThat(mapper.shadowState(ready)).isEqualTo("READY_TO_RESUME");
    }

    @Test
    @SuppressWarnings("unchecked")
    void snapshotAndRestoreRoundTripAsyncBatchAndMemberFields() {
        Member member = member("call-a");
        populateRoundTripMember(member);
        Member paused = new Member(1, "call-b", "tool-call-b", "agent-call-b", "message-call-b");
        populateRoundTripPausedMember(paused);
        RemoteInvocationBatch batch = batch(List.of(member, paused), true);
        configureRoundTripBatch(batch);

        Map<String, Object> snapshot = mapper.snapshot(batch, RemoteInvocationBatch.SHADOW_STATE_WAITING_REMOTE);

        assertRoundTripSnapshot(snapshot);
        RemoteInvocationBatch restored = mapper.restore(snapshot, request(), "parent-1", observer());
        assertRoundTripRestored(restored);
    }

    private static void populateRoundTripMember(Member member) {
        member.state = MemberState.DELEGATION_PENDING;
        member.remoteTaskId = "remote-a";
        member.correlationId = "corr-a";
        member.previousCorrelationId = "corr-previous";
        member.isCurrentInvocationAccepted = true;
        member.invocationId = "inv-a";
        member.childInvocationId = "child-inv-a";
        member.deadlineMillisEpoch = 987654321L;
        member.waitPhase = RemoteInvocationBatch.WaitPhase.WAITING_RESULT;
        member.isExecutionNoticeReceived = true;
        member.isSubmissionAccepted = true;
        member.bodyState = RemoteInvocationBatch.BodyState.TERMINAL_FACT;
        member.terminalFact = new LinkedHashMap<>(Map.of("bodyState", "FACTS_ONLY", "terminalState",
                "TASK_STATE_COMPLETED", "remoteTaskId", "remote-a"));
        member.isInputProjectionPending = true;
    }

    private static void populateRoundTripPausedMember(Member paused) {
        paused.state = MemberState.INPUT_REQUIRED;
        paused.remoteTaskId = "remote-b";
        paused.correlationId = "corr-b";
        paused.waitPhase = RemoteInvocationBatch.WaitPhase.PAUSED_INPUT_REQUIRED;
        paused.resultRemainingMillis = 42_000L;
        paused.isExecutionNoticeReceived = true;
        paused.isSubmissionAccepted = true;
        paused.inputRequiredState = "TASK_STATE_INPUT_REQUIRED";
        paused.inputPrompt = "need input";
    }

    private static void configureRoundTripBatch(RemoteInvocationBatch batch) {
        batch.isAsyncDelegation = true;
        batch.executionRoundId = "round-7";
        batch.isResultReady = true;
        batch.isRoundExited = true;
        batch.isInputProjectionPending = true;
        batch.isWaitingPersisted = true;
        batch.isResuming = true;
    }

    @SuppressWarnings("unchecked")
    private static void assertRoundTripSnapshot(Map<String, Object> snapshot) {
        assertThat(snapshot).containsEntry("executionRoundId", "round-7").containsEntry("resultReady", true)
                .containsEntry("roundExited", true).containsEntry("inputProjectionPending", true)
                .containsEntry("waitingPersisted", true).containsEntry("resuming", true);
        List<Map<String, Object>> snapshotMembers = (List<Map<String, Object>>) snapshot.get("members");
        assertThat(snapshotMembers.get(0)).containsEntry("waitPhase", "WAITING_RESULT")
                .containsEntry("executionNoticeReceived", true)
                .containsEntry("submissionAccepted", true)
                .doesNotContainKey("resultRemainingMillis");
        assertThat(snapshotMembers.get(1)).containsEntry("waitPhase", "PAUSED_INPUT_REQUIRED")
                .containsEntry("resultRemainingMillis", 42_000L)
                .containsEntry("executionNoticeReceived", true)
                .containsEntry("submissionAccepted", true)
                .containsEntry("inputRequiredState", "TASK_STATE_INPUT_REQUIRED")
                .doesNotContainKey("deadlineMillisEpoch");
    }

    private static void assertRoundTripRestored(RemoteInvocationBatch restored) {
        assertThat(restored.executionRoundId).isEqualTo("round-7");
        assertThat(restored.isResultReady).isTrue();
        assertThat(restored.isRoundExited).isTrue();
        assertThat(restored.isInputProjectionPending).isTrue();
        assertThat(restored.isWaitingPersisted).isTrue();
        assertThat(restored.isResuming).isTrue();

        Member restoredMember = restored.members.get(0);
        assertThat(restoredMember.state).isEqualTo(MemberState.DELEGATION_PENDING);
        assertThat(restoredMember.remoteTaskId).isEqualTo("remote-a");
        assertThat(restoredMember.correlationId).isEqualTo("corr-a");
        assertThat(restoredMember.previousCorrelationId).isEqualTo("corr-previous");
        assertThat(restoredMember.isCurrentInvocationAccepted).isTrue();
        assertThat(restoredMember.invocationId).isEqualTo("inv-a");
        assertThat(restoredMember.childInvocationId).isEqualTo("child-inv-a");
        assertThat(restoredMember.deadlineMillisEpoch).isEqualTo(987654321L);
        assertThat(restoredMember.waitPhase).isEqualTo(RemoteInvocationBatch.WaitPhase.WAITING_RESULT);
        assertThat(restoredMember.isExecutionNoticeReceived).isTrue();
        assertThat(restoredMember.isSubmissionAccepted).isTrue();
        assertThat(restoredMember.bodyState).isEqualTo(RemoteInvocationBatch.BodyState.TERMINAL_FACT);
        assertThat(restoredMember.terminalFact).containsEntry("bodyState", "FACTS_ONLY")
                .containsEntry("terminalState", "TASK_STATE_COMPLETED");
        assertThat(restoredMember.isInputProjectionPending).isTrue();

        Member restoredPaused = restored.members.get(1);
        assertThat(restoredPaused.state).isEqualTo(MemberState.INPUT_REQUIRED);
        assertThat(restoredPaused.waitPhase).isEqualTo(RemoteInvocationBatch.WaitPhase.PAUSED_INPUT_REQUIRED);
        assertThat(restoredPaused.resultRemainingMillis).isEqualTo(42_000L);
        assertThat(restoredPaused.deadlineMillisEpoch).isZero();
        assertThat(restoredPaused.isExecutionNoticeReceived).isTrue();
        assertThat(restoredPaused.isSubmissionAccepted).isTrue();
        assertThat(restoredPaused.inputRequiredState).isEqualTo("TASK_STATE_INPUT_REQUIRED");
    }

    @Test
    @SuppressWarnings("unchecked")
    void asyncSnapshotPersistsAcceptedFlagAndLegacyDefault() {
        Member rotated = member("call-a");
        rotated.state = MemberState.DELEGATION_PENDING;
        rotated.remoteTaskId = "remote-a";
        rotated.correlationId = "corr-new";
        rotated.previousCorrelationId = "corr-old";
        rotated.isCurrentInvocationAccepted = false;
        RemoteInvocationBatch batch = batch(List.of(rotated), true);
        batch.isAsyncDelegation = true;

        Map<String, Object> snapshot = mapper.snapshot(batch, RemoteInvocationBatch.SHADOW_STATE_WAITING_REMOTE);
        Map<String, Object> memberSnapshot = ((List<Map<String, Object>>) snapshot.get("members")).get(0);
        assertThat(memberSnapshot).containsEntry("currentInvocationAccepted", false)
                .containsEntry("previousCorrelationId", "corr-old");
        RemoteInvocationBatch restored = mapper.restore(snapshot, request(), "parent-1", observer());
        assertThat(restored.members.get(0).isCurrentInvocationAccepted).isFalse();
        assertThat(restored.members.get(0).previousCorrelationId).isEqualTo("corr-old");

        Map<String, Object> legacyBusPending = new LinkedHashMap<>();
        legacyBusPending.put("index", 0);
        legacyBusPending.put("toolCallId", "call-b");
        legacyBusPending.put("toolName", "tool-call-b");
        legacyBusPending.put("agentName", "agent-call-b");
        legacyBusPending.put("state", "BUS_PENDING");
        legacyBusPending.put("remoteTaskId", "remote-b");
        legacyBusPending.put("resultCategory", "BUS_PENDING");
        Map<String, Object> legacyQueued = new LinkedHashMap<>(legacyBusPending);
        legacyQueued.put("toolCallId", "call-c");
        legacyQueued.put("state", "QUEUED");
        Map<String, Object> legacySnapshot = new LinkedHashMap<>();
        legacySnapshot.put("batchId", "batch-1");
        legacySnapshot.put("asyncDelegation", true);
        legacySnapshot.put("members", List.of(legacyBusPending, legacyQueued));

        RemoteInvocationBatch legacyRestored = mapper.restore(legacySnapshot, request(), "parent-1", observer());
        assertThat(legacyRestored.members.get(0).isCurrentInvocationAccepted).isTrue();
        assertThat(legacyRestored.members.get(0).isExecutionNoticeReceived).isTrue();
        assertThat(legacyRestored.members.get(1).isCurrentInvocationAccepted).isFalse();
        assertThat(legacyRestored.members.get(0).state).isEqualTo(MemberState.DELEGATION_PENDING);
        assertThat(legacyRestored.members.get(0).resultCategory)
                .isEqualTo(RemoteInvocationBatchMapper.RESULT_CATEGORY_DELEGATION_PENDING);

        Map<String, Object> resaved = mapper.snapshot(legacyRestored, "WAITING_REMOTE");
        Map<String, Object> resavedMember = ((List<Map<String, Object>>) resaved.get("members")).get(0);
        assertThat(resavedMember).containsEntry("state", "DELEGATION_PENDING")
                .containsEntry("resultCategory", "DELEGATION_PENDING");
    }

    @Test
    void bindingOnlyRestoreDoesNotInferExecutionNotice() {
        Member member = member("call-a");
        member.state = MemberState.DELEGATION_PENDING;
        member.correlationId = "corr-a";
        member.remoteTaskId = "remote-a";
        member.isCurrentInvocationAccepted = true;
        member.isSubmissionAccepted = true;
        member.waitPhase = RemoteInvocationBatch.WaitPhase.WAITING_EXECUTION_NOTICE;
        RemoteInvocationBatch batch = batch(List.of(member), true);
        batch.isAsyncDelegation = true;

        Map<String, Object> snapshot = mapper.snapshot(batch, RemoteInvocationBatch.SHADOW_STATE_WAITING_REMOTE);
        RemoteInvocationBatch restored = mapper.restore(snapshot, request(), "parent-1", observer());

        assertThat(restored.members.get(0).isCurrentInvocationAccepted).isTrue();
        assertThat(restored.members.get(0).isSubmissionAccepted).isTrue();
        assertThat(restored.members.get(0).isExecutionNoticeReceived).isFalse();
        assertThat(restored.members.get(0).waitPhase)
                .isEqualTo(RemoteInvocationBatch.WaitPhase.WAITING_EXECUTION_NOTICE);
    }

    @Test
    @SuppressWarnings("unchecked")
    void legacyBusPendingSnapshotRestoresAndResavesNewValues() {
        Map<String, Object> legacyMember = new LinkedHashMap<>();
        legacyMember.put("index", 0);
        legacyMember.put("toolCallId", "call-legacy");
        legacyMember.put("toolName", "tool-call-legacy");
        legacyMember.put("agentName", "agent-call-legacy");
        legacyMember.put("state", "BUS_PENDING");
        legacyMember.put("remoteTaskId", "remote-legacy");
        legacyMember.put("correlationId", "corr-legacy");
        legacyMember.put("resultCategory", "BUS_PENDING");
        Map<String, Object> legacySnapshot = new LinkedHashMap<>();
        legacySnapshot.put("batchId", "batch-legacy");
        legacySnapshot.put("state", "WAITING_INPUT");
        legacySnapshot.put("members", List.of(legacyMember));

        RemoteInvocationBatch restored = mapper.restore(legacySnapshot, request(), "parent-1", observer());
        assertThat(restored.isAsyncDelegation).isTrue();
        assertThat(restored.members.get(0).state).isEqualTo(MemberState.DELEGATION_PENDING);
        assertThat(restored.members.get(0).resultCategory).isEqualTo("DELEGATION_PENDING");
        Map<String, Object> resaved = mapper.snapshot(restored, "WAITING_REMOTE");
        Map<String, Object> resavedMember = ((List<Map<String, Object>>) resaved.get("members")).get(0);
        assertThat(resavedMember).containsEntry("state", "DELEGATION_PENDING")
                .containsEntry("resultCategory", "DELEGATION_PENDING");
    }

    @Test
    void defaultSnapshotStaysCompactForLegacyMembers() {
        Member completed = member("call-a");
        completed.state = MemberState.COMPLETED;
        completed.remoteTaskId = "remote-a";
        completed.resultCategory = "COMPLETED";
        completed.result = "answer";

        Map<String, Object> snapshot = mapper.snapshot(batch(List.of(completed), true), "READY_TO_RESUME");

        assertThat(snapshot).doesNotContainKeys("executionRoundId", "resultReady", "roundExited",
                "inputProjectionPending", "waitingPersisted", "resuming", "asyncDelegation");
        @SuppressWarnings("unchecked")
        Map<String, Object> memberSnapshot = ((List<Map<String, Object>>) snapshot.get("members")).get(0);
        assertThat(memberSnapshot).containsOnlyKeys("index", "toolCallId", "toolName", "agentName", "state",
                "remoteTaskId", "resultCategory", "result");
    }

    @Test
    void pendingOutcomeMapsToBusPendingAndPreservesRuntimeBoundIdentity() {
        Member member = member("call-a");
        member.remoteTaskId = "remote-bound";
        member.correlationId = "corr-runtime";
        member.invocationId = "inv-runtime";
        member.childInvocationId = "child-inv-runtime";
        member.deadlineMillisEpoch = 5555L;
        Map<String, Object> internalMetadata = new LinkedHashMap<>();
        internalMetadata.put("runtime.deadlineMillisEpoch", 9999L);
        internalMetadata.put("runtime.a2a.correlationId", "corr-spoofed");
        internalMetadata.put("runtime.a2a.invocationId", "inv-spoofed");
        internalMetadata.put("runtime.a2a.childInvocationId", "child-spoofed");
        internalMetadata.put("runtime.a2a.queryKey", "ignored-query-key");
        internalMetadata.put("runtime.a2a.queryIntent", "GET_TASK_BODY");
        internalMetadata.put("businessKey", "must-not-export");

        mapper.applyOutcome(member, new RemoteCallOutcome("remote-different", TaskState.TASK_STATE_SUBMITTED,
                RemoteInvocationBatchMapper.RESULT_CATEGORY_DELEGATION_PENDING, null, null, null, internalMetadata),
                null, true);

        assertThat(member.state).isEqualTo(MemberState.DELEGATION_PENDING);
        assertThat(member.remoteTaskId).isEqualTo("remote-bound");
        assertThat(member.responseMetadata).isEmpty();
        assertThat(member.result).isNull();
        assertThat(member.completedAt).isNull();
        assertThat(member.deadlineMillisEpoch).isEqualTo(5555L);
        assertThat(member.correlationId).isEqualTo("corr-runtime");
        assertThat(member.invocationId).isEqualTo("inv-runtime");
        assertThat(member.childInvocationId).isEqualTo("child-inv-runtime");

        RemoteInvocationBatchCoordinator.BatchResolution resolution = mapper.resolution(batch(List.of(member), true));
        assertThat(resolution.isReadyToResume()).isFalse();
        assertThat(resolution.results()).isEmpty();
        assertThat(resolution.responseMetadata()).isEmpty();
        assertThat(resolution.interrupt()).containsEntry("state", "waiting_remote")
                .containsEntry("batchId", "batch-1");

        Map<String, Object> snapshot = mapper.snapshot(batch(List.of(member), true), "WAITING_REMOTE");
        @SuppressWarnings("unchecked")
        Map<String, Object> memberSnapshot = ((List<Map<String, Object>>) snapshot.get("members")).get(0);
        assertThat(memberSnapshot).containsEntry("state", "DELEGATION_PENDING")
                .containsEntry("deadlineMillisEpoch", 5555L)
                .containsEntry("correlationId", "corr-runtime").doesNotContainKey("responseMetadata")
                .doesNotContainKey("result");

        RemoteInvocationBatch restored = mapper.restore(snapshot, request(), "parent-1", observer());
        assertThat(restored.members.get(0).state).isEqualTo(MemberState.DELEGATION_PENDING);
        assertThat(restored.members.get(0).responseMetadata).isEmpty();
    }

    @Test
    void pendingOutcomeRequiresAsyncBatchAndCanonicalSubmittedCategory() {
        Map<String, Object> metadata = Map.of("runtime.a2a.correlationId", "spoofed");
        Member syncMember = member("call-a");
        syncMember.correlationId = "corr-sync";
        mapper.applyOutcome(syncMember, new RemoteCallOutcome(null, TaskState.TASK_STATE_SUBMITTED,
                RemoteInvocationBatchMapper.RESULT_CATEGORY_DELEGATION_PENDING, null, null, null, metadata), null);

        assertThat(syncMember.state).isEqualTo(MemberState.FAILED);
        assertThat(syncMember.correlationId).isEqualTo("corr-sync");
        assertThat(syncMember.errorMessage).isEqualTo("Remote task did not complete");

        Member workingMember = member("call-b");
        mapper.applyOutcome(workingMember, new RemoteCallOutcome(null, TaskState.TASK_STATE_WORKING,
                RemoteInvocationBatchMapper.RESULT_CATEGORY_DELEGATION_PENDING, null, null, null, metadata), null,
                true);
        assertThat(workingMember.state).isEqualTo(MemberState.FAILED);

        Member asyncMember = member("call-c");
        asyncMember.correlationId = "corr-async";
        mapper.applyOutcome(asyncMember, new RemoteCallOutcome(null, TaskState.TASK_STATE_SUBMITTED,
                RemoteInvocationBatchMapper.RESULT_CATEGORY_DELEGATION_PENDING, null, null, null, metadata), null,
                true);
        assertThat(asyncMember.state).isEqualTo(MemberState.DELEGATION_PENDING);
        assertThat(asyncMember.correlationId).isEqualTo("corr-async");
    }

    @Test
    void nonPendingWorkingOutcomeKeepsLegacyFailureMapping() {
        Member member = member("call-a");
        mapper.applyOutcome(member, new RemoteCallOutcome("remote-a", TaskState.TASK_STATE_WORKING, "STOPPED",
                null, null, null, Map.of("leadOut", "x")), null);

        assertThat(member.state).isEqualTo(MemberState.FAILED);
        assertThat(member.responseMetadata).isEmpty();
    }

    @Test
    void completedOutcomeStripsInternalRuntimeKeysFromResponseMetadata() {
        Member member = member("call-a");
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("leadOut", "next-a");
        metadata.put("runtime.deadlineMillisEpoch", 123L);
        metadata.put("runtime.a2a.reasonCode", "DEADLINE_EXPIRED");
        metadata.put("runtime.a2a.batchOutcome", Map.of("outcome", "COMPLETED"));
        metadata.put("runtime.a2a.extra", "x");
        metadata.put("x-authorization", "secret");
        metadata.put("x-origin-authorization", "secret-2");

        mapper.applyOutcome(member, new RemoteCallOutcome("remote-a", TaskState.TASK_STATE_COMPLETED, "COMPLETED",
                "answer", null, null, metadata), null);

        assertThat(member.state).isEqualTo(MemberState.COMPLETED);
        assertThat(member.responseMetadata).containsExactlyInAnyOrderEntriesOf(Map.of("leadOut", "next-a",
                "x-authorization", "secret", "x-origin-authorization", "secret-2"));
        RemoteInvocationBatchCoordinator.BatchResolution resolution = mapper.resolution(batch(List.of(member), true));
        assertThat(resolution.responseMetadata()).containsExactlyEntriesOf(Map.of("call-a",
                Map.of("leadOut", "next-a", "x-authorization", "secret", "x-origin-authorization", "secret-2")));
    }

    @Test
    void requestAndMemberMetadataFilterInternalRuntimeKeys() {
        Map<String, Object> requestMetadata = requestMetadataWithInternalKeys();
        assertThat(RemoteInvocationBatchMapper.cleanRequestMetadata(requestMetadata))
                .containsExactlyInAnyOrderEntriesOf(Map.of("traceId", "trace-1", "businessKey", "value",
                        "x-authorization", "Bearer forged", "X-Origin-Authorization", "Bearer forged-2"));

        Map<String, Object> context = new LinkedHashMap<>();
        context.put("_interrupt_kind", "a2a_delegate");
        context.put("agentName", "agent-a");
        context.put("resume", true);
        context.put("parts", List.of());
        context.put("business.follow_up", "ok");
        context.put("runtime.a2a.forged", "forged");
        context.put("runtime.deadlineMillisEpoch", 1L);
        context.put("x-authorization", "Bearer forged");
        context.put("x-origin-authorization", "Bearer forged-2");
        Map<String, Object> item = Map.of("index", 0, "toolCallId", "call-a", "toolName", "tool-a", "message", "hi",
                "context", context);
        RemoteInvocationBatch parsed = mapper.parse(Map.of("items", List.of(item)), request(), "parent-1",
                observer());
        Member member = parsed.members.get(0);
        assertThat(member.requestMetadata).containsExactlyInAnyOrderEntriesOf(Map.of("business.follow_up", "ok",
                "x-authorization", "Bearer forged", "x-origin-authorization", "Bearer forged-2"));
        assertThatThrownBy(() -> member.requestMetadata.put("x", "y"))
                .isInstanceOf(UnsupportedOperationException.class);

        Map<String, Object> rawMemberMetadata = new LinkedHashMap<>();
        rawMemberMetadata.put("business", "kept");
        rawMemberMetadata.put("runtime.a2a.forged", "forged");
        rawMemberMetadata.put("x-authorization", "Bearer forged");
        Map<String, Object> rawSnapshot = new LinkedHashMap<>();
        rawSnapshot.put("batchId", "batch-1");
        rawSnapshot.put("members", List.of(Map.of("index", 0, "toolCallId", "call-a", "toolName", "tool-a",
                "agentName", "agent-a", "state", "COMPLETED", "requestMetadata", rawMemberMetadata)));
        RemoteInvocationBatch restored = mapper.restore(rawSnapshot, request(), "parent-1", observer());
        assertThat(restored.members.get(0).requestMetadata).containsExactlyInAnyOrderEntriesOf(Map.of("business",
                "kept", "x-authorization", "Bearer forged"));
    }

    @Test
    void callbackPushMetadataSurvivesCleaningSnapshotAndMemberParse() {
        Map<String, Object> callbackMetadata = new LinkedHashMap<>();
        callbackMetadata.put("runtime.a2a.callbackUrl", "https://runtime.example/callback");
        callbackMetadata.put("runtime.a2a.callbackToken", "token-1");
        callbackMetadata.put("runtime.a2a.callbackId", "push-1");
        callbackMetadata.put("runtime.a2a.forged", "forged");
        ServeRequest request = request();
        request.setMetadata(callbackMetadata);
        RemoteInvocationBatch batch = new RemoteInvocationBatch("batch-1", "parent-1", request, observer(),
                List.of(member("call-a")), true);

        Map<String, Object> snapshot = mapper.snapshot(batch, "READY_TO_RESUME");
        Map<String, Object> snapshotRequest = castMap(snapshot.get("request"));
        assertThat(castMap(snapshotRequest.get("metadata"))).containsOnlyKeys("runtime.a2a.callbackUrl",
                "runtime.a2a.callbackToken", "runtime.a2a.callbackId");
        ServeRequest continuation = mapper.continuationRequest(snapshot, new ServeRequest());
        assertThat(continuation.getMetadata()).containsOnlyKeys("runtime.a2a.callbackUrl",
                "runtime.a2a.callbackToken", "runtime.a2a.callbackId");

        Map<String, Object> context = new LinkedHashMap<>(callbackMetadata);
        context.put("_interrupt_kind", "a2a_delegate");
        context.put("agentName", "agent-a");
        context.put("resume", true);
        context.put("parts", List.of());
        RemoteInvocationBatch parsed = mapper.parse(Map.of("items", List.of(Map.of("index", 0, "toolCallId",
                "call-a", "toolName", "tool-a", "message", "hi", "context", context))), request(), "parent-1",
                observer());
        assertThat(parsed.members.get(0).requestMetadata).containsOnlyKeys("runtime.a2a.callbackUrl",
                "runtime.a2a.callbackToken", "runtime.a2a.callbackId");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object value) {
        return (Map<String, Object>) value;
    }

    @Test
    void snapshotAndContinuationFilterRequestAndMessageMetadata() {
        ServeRequest request = request();
        Map<String, Object> messageMetadata = new LinkedHashMap<>();
        messageMetadata.put("traceId", "trace-1");
        messageMetadata.put("business", "kept");
        messageMetadata.put("runtime.a2a.forged", "forged");
        messageMetadata.put("x-authorization", "Bearer forged");
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", "delegate");
        message.put("metadata", messageMetadata);
        request.setMessages(List.of(message));
        request.setMetadata(requestMetadataWithInternalKeys());
        Member member = member("call-a");
        RemoteInvocationBatch batch = new RemoteInvocationBatch("batch-1", "parent-1", request, observer(),
                List.of(member), true);
        Map<String, Object> snapshot = mapper.snapshot(batch, "READY_TO_RESUME");
        @SuppressWarnings("unchecked")
        Map<String, Object> snapshotRequest = (Map<String, Object>) snapshot.get("request");
        assertThat((Map<String, Object>) snapshotRequest.get("metadata"))
                .containsExactlyInAnyOrderEntriesOf(Map.of("traceId", "trace-1", "businessKey", "value",
                        "x-authorization", "Bearer forged", "X-Origin-Authorization", "Bearer forged-2"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> snapshotMessages = (List<Map<String, Object>>) snapshotRequest.get("messages");
        assertThat((Map<String, Object>) snapshotMessages.get(0).get("metadata"))
                .containsExactlyInAnyOrderEntriesOf(Map.of("traceId", "trace-1", "business", "kept",
                        "x-authorization", "Bearer forged"));

        ServeRequest continuation = mapper.continuationRequest(snapshot, new ServeRequest());
        assertThat(continuation.getMetadata())
                .containsExactlyInAnyOrderEntriesOf(Map.of("traceId", "trace-1", "businessKey", "value",
                        "x-authorization", "Bearer forged", "X-Origin-Authorization", "Bearer forged-2"));
        assertThat(continuation.getMessages()).hasSize(1);
        assertThat((Map<String, Object>) continuation.getMessages().get(0).get("metadata"))
                .containsExactlyInAnyOrderEntriesOf(Map.of("traceId", "trace-1", "business", "kept",
                        "x-authorization", "Bearer forged"));
    }

    @Test
    void asyncSnapshotAndContinuationStripCredentials() {
        RemoteInvocationBatch asyncBatch = credentialedBatch(true);
        Map<String, Object> asyncSnapshot = mapper.snapshot(asyncBatch, "WAITING_REMOTE");
        assertAsyncSnapshotStripsCredentials(asyncSnapshot);
        ServeRequest continuation = mapper.continuationRequest(asyncSnapshot, new ServeRequest());
        assertContinuationStripsCredentials(continuation);
        RemoteInvocationBatch syncBatch = credentialedBatch(false);
        Map<String, Object> syncSnapshot = mapper.snapshot(syncBatch, "READY_TO_RESUME");
        assertSyncSnapshotKeepsCredentials(syncSnapshot);
    }

    @Test
    @SuppressWarnings("unchecked")
    void restoredAsyncBatchResnapshotStripsCredentials() {
        RemoteInvocationBatch asyncBatch = credentialedBatch(true);
        Map<String, Object> asyncSnapshot = mapper.snapshot(asyncBatch, "WAITING_REMOTE");
        ServeRequest activeRequest = request();
        activeRequest.setMetadata(Map.of("x-authorization", "Bearer new-current", "businessKey", "current"));
        RemoteInvocationBatch restored = mapper.restore(asyncSnapshot, activeRequest, "parent-1", observer());
        assertThat(restored.request.getMetadata()).containsEntry("x-authorization", "Bearer new-current");
        assertThat(restored.parentParamsMetadata).containsEntry("businessKey", "value")
                .doesNotContainKeys("x-authorization", "x-origin-authorization", "x-trace-id",
                        "x-source-service-id", "runtime.a2a.callbackToken");
        Map<String, Object> resnapshot = mapper.snapshot(restored, "WAITING_REMOTE");
        Map<String, Object> resnapshotRequest = castMap(resnapshot.get("request"));
        assertThat(castMap(resnapshotRequest.get("metadata"))).containsEntry("businessKey", "value")
                .doesNotContainKeys("x-authorization", "x-origin-authorization", "x-trace-id",
                        "x-source-service-id", "runtime.a2a.callbackToken");
    }

    private RemoteInvocationBatch credentialedBatch(boolean isAsync) {
        Map<String, Object> credentials = new LinkedHashMap<>();
        credentials.put("x-authorization", "Bearer secret");
        credentials.put("x-origin-authorization", "Bearer origin");
        credentials.put("x-trace-id", "trace-1");
        credentials.put("x-source-service-id", "src-svc");
        Map<String, Object> requestMetadata = new LinkedHashMap<>(credentials);
        requestMetadata.put("businessKey", "value");
        Map<String, Object> messageMetadata = new LinkedHashMap<>(credentials);
        messageMetadata.put("business", "kept");
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", "delegate");
        message.put("metadata", messageMetadata);
        ServeRequest request = request();
        request.setMessages(List.of(message));
        request.setMetadata(requestMetadata);
        Map<String, Object> memberHeaders = new LinkedHashMap<>();
        memberHeaders.put("x-authorization", "Bearer member-header");
        memberHeaders.put("x-csrf-token", "member-csrf");
        memberHeaders.put("member-business", "keep");
        Map<String, Object> memberRequestMetadata = new LinkedHashMap<>(credentials);
        memberRequestMetadata.put("headers", memberHeaders);
        Member member = new Member(0, "call-a", "tool-a", "agent-a", "hi", memberRequestMetadata);
        RemoteInvocationBatch batch = new RemoteInvocationBatch(isAsync ? "batch-async" : "batch-sync", "parent-1",
                request, observer(), List.of(member), true);
        batch.isAsyncDelegation = isAsync;
        return batch;
    }

    @SuppressWarnings("unchecked")
    private static void assertSyncSnapshotKeepsCredentials(Map<String, Object> snapshot) {
        Map<String, Object> syncRequest = castMap(snapshot.get("request"));
        assertThat(castMap(syncRequest.get("metadata"))).containsKeys("x-authorization", "x-origin-authorization",
                "x-trace-id", "x-source-service-id").containsEntry("businessKey", "value");
        assertThat(castMap(((List<Map<String, Object>>) syncRequest.get("messages")).get(0).get("metadata")))
                .containsKeys("x-authorization", "x-origin-authorization", "x-trace-id", "x-source-service-id");
        Map<String, Object> syncMember = castMap(((List<Map<String, Object>>) snapshot.get("members")).get(0));
        assertThat(castMap(castMap(syncMember.get("requestMetadata")).get("headers")))
                .containsEntry("x-authorization", "Bearer member-header")
                .containsEntry("member-business", "keep");
    }

    @SuppressWarnings("unchecked")
    private static void assertAsyncSnapshotStripsCredentials(Map<String, Object> snapshot) {
        Map<String, Object> asyncRequest = castMap(snapshot.get("request"));
        assertThat(castMap(asyncRequest.get("metadata"))).containsEntry("businessKey", "value")
                .doesNotContainKeys("x-authorization", "x-origin-authorization", "x-trace-id",
                        "x-source-service-id", "runtime.a2a.callbackToken");
        assertThat(castMap(((List<Map<String, Object>>) asyncRequest.get("messages")).get(0).get("metadata")))
                .containsEntry("business", "kept")
                .doesNotContainKeys("x-authorization", "x-origin-authorization", "x-trace-id",
                        "x-source-service-id");
        Map<String, Object> asyncMember = castMap(((List<Map<String, Object>>) snapshot.get("members")).get(0));
        Map<String, Object> asyncMemberMetadata = castMap(asyncMember.get("requestMetadata"));
        assertThat(asyncMemberMetadata).doesNotContainKeys("x-authorization", "x-origin-authorization", "x-trace-id",
                "x-source-service-id");
        assertThat(castMap(asyncMemberMetadata.get("headers"))).containsEntry("member-business", "keep")
                .doesNotContainKeys("x-authorization", "x-csrf-token");
    }

    private static void assertContinuationStripsCredentials(ServeRequest continuation) {
        assertThat(continuation.getMetadata()).containsEntry("businessKey", "value")
                .doesNotContainKeys("x-authorization", "x-origin-authorization", "x-trace-id",
                        "x-source-service-id", "runtime.a2a.callbackToken");
        assertThat(castMap(continuation.getMessages().get(0).get("metadata"))).containsEntry("business", "kept")
                .doesNotContainKeys("x-authorization", "x-origin-authorization", "x-trace-id",
                        "x-source-service-id");
    }

    @Test
    @SuppressWarnings("unchecked")
    void asyncSnapshotStripsPartAndCallbackCredentials() {
        RemoteInvocationBatch asyncBatch = partCredentialedBatch();
        Map<String, Object> asyncSnapshot = mapper.snapshot(asyncBatch, "WAITING_REMOTE");
        Map<String, Object> snapshotRequest = castMap(asyncSnapshot.get("request"));
        Map<String, Object> snapshotRequestMetadata = castMap(snapshotRequest.get("metadata"));
        assertThat(snapshotRequestMetadata).containsEntry("businessKey", "value")
                .containsKeys("runtime.a2a.callbackUrl", "runtime.a2a.callbackId")
                .doesNotContainKey("runtime.a2a.callbackToken");
        assertThat(castMap(snapshotRequestMetadata.get("headers"))).containsEntry("x-business", "keep")
                .doesNotContainKeys("x-authorization", "cookie", "x-csrf-token", "token", "userid");
        ServeRequest continuation = mapper.continuationRequest(asyncSnapshot, new ServeRequest());
        assertThat(castMap(continuation.getMetadata().get("headers"))).containsEntry("x-business", "keep")
                .doesNotContainKeys("x-authorization", "cookie", "x-csrf-token", "token", "userid");
        Map<String, Object> snapshotMessage = ((List<Map<String, Object>>) snapshotRequest.get("messages")).get(0);
        Map<String, Object> snapshotMessagePart = ((List<Map<String, Object>>) snapshotMessage.get("parts")).get(0);
        assertThat(castMap(snapshotMessagePart.get("metadata"))).containsEntry("ui", "field")
                .doesNotContainKeys("authorization", "cookie", "runtime.a2a.callbackToken");
        Map<String, Object> snapshotMember = ((List<Map<String, Object>>) asyncSnapshot.get("members")).get(0);
        Map<String, Object> snapshotMemberPart = ((List<Map<String, Object>>) snapshotMember.get("parts")).get(0);
        assertThat(castMap(snapshotMemberPart.get("metadata"))).containsEntry("ui", "field")
                .doesNotContainKeys("authorization", "cookie", "runtime.a2a.callbackToken");
    }

    @Test
    @SuppressWarnings("unchecked")
    void legacyAsyncSnapshotRestoreStripsPartCredentials() {
        RemoteInvocationBatch asyncBatch = partCredentialedBatch();
        Map<String, Object> asyncSnapshot = mapper.snapshot(asyncBatch, "WAITING_REMOTE");
        Map<String, Object> legacySnapshot = legacyPartSnapshot(asyncSnapshot);

        ServeRequest legacyContinuation = mapper.continuationRequest(legacySnapshot, new ServeRequest());
        assertThat(legacyContinuation.getMetadata()).containsEntry("businessKey", "value")
                .doesNotContainKey("runtime.a2a.callbackToken");
        assertThat(castMap(legacyContinuation.getMetadata().get("headers"))).containsEntry("x-business",
                "legacy-keep").doesNotContainKeys("x-authorization", "x-csrf-token", "token", "userid");

        RemoteInvocationBatch restored = mapper.restore(legacySnapshot, request(), "parent-1", observer());
        assertThat(restored.parentParamsMetadata).containsEntry("businessKey", "value")
                .doesNotContainKey("runtime.a2a.callbackToken");
        assertThat(castMap(restored.parentParamsMetadata.get("headers"))).containsEntry("x-business", "legacy-keep")
                .doesNotContainKeys("x-authorization", "x-csrf-token", "token", "userid");
        Member restoredMember = restored.members.get(0);
        assertThat(restoredMember.requestMetadata).doesNotContainKeys("x-authorization", "x-csrf-token");
        assertThat(castMap(restoredMember.requestMetadata.get("headers"))).containsEntry("member-business",
                "legacy-member-keep").doesNotContainKeys("x-authorization", "x-csrf-token");
        assertThat(restoredMember.responseMetadata).containsEntry("leadOut", "next-a")
                .doesNotContainKey("x-authorization");
        Map<String, Object> restoredPart = restoredMember.parts.get(0);
        assertThat(castMap(restoredPart.get("metadata"))).containsEntry("ui", "legacy-ui")
                .doesNotContainKeys("authorization", "runtime.a2a.callbackToken");
    }

    private RemoteInvocationBatch partCredentialedBatch() {
        Map<String, Object> partCredentials = new LinkedHashMap<>();
        partCredentials.put("authorization", "Bearer part-secret");
        partCredentials.put("cookie", "session=part-cookie");
        partCredentials.put("runtime.a2a.callbackToken", "callback-secret");
        partCredentials.put("ui", "field");
        Map<String, Object> messagePart = new LinkedHashMap<>();
        messagePart.put("kind", "text");
        messagePart.put("text", "hello");
        messagePart.put("metadata", partCredentials);
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", "delegate");
        message.put("parts", List.of(messagePart));
        Map<String, Object> requestHeaders = new LinkedHashMap<>();
        requestHeaders.put("x-authorization", "Bearer header-secret");
        requestHeaders.put("cookie", "session=header-cookie");
        requestHeaders.put("x-csrf-token", "header-csrf");
        requestHeaders.put("token", "header-token");
        requestHeaders.put("userid", "header-user");
        requestHeaders.put("x-business", "keep");
        Map<String, Object> requestMetadata = new LinkedHashMap<>();
        requestMetadata.put("runtime.a2a.callbackUrl", "https://callback.example/hook");
        requestMetadata.put("runtime.a2a.callbackId", "callback-1");
        requestMetadata.put("runtime.a2a.callbackToken", "callback-secret");
        requestMetadata.put("headers", requestHeaders);
        requestMetadata.put("businessKey", "value");
        ServeRequest request = request();
        request.setMetadata(requestMetadata);
        request.setMessages(List.of(message));
        Member member = new Member(0, "call-a", "tool-a", "agent-a", "hi");
        member.parts = List.of(new LinkedHashMap<>(messagePart));
        RemoteInvocationBatch batch = new RemoteInvocationBatch("batch-async-parts", "parent-1", request,
                observer(), List.of(member), true);
        batch.isAsyncDelegation = true;
        return batch;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> legacyPartSnapshot(Map<String, Object> asyncSnapshot) {
        Map<String, Object> snapshotRequest = castMap(asyncSnapshot.get("request"));
        Map<String, Object> legacyRequestMetadata = new LinkedHashMap<>(castMap(snapshotRequest.get("metadata")));
        legacyRequestMetadata.put("runtime.a2a.callbackToken", "legacy-callback-secret");
        Map<String, Object> legacyHeaders = new LinkedHashMap<>();
        legacyHeaders.put("x-authorization", "Bearer legacy-header-secret");
        legacyHeaders.put("x-csrf-token", "legacy-csrf");
        legacyHeaders.put("token", "legacy-token");
        legacyHeaders.put("userid", "legacy-user");
        legacyHeaders.put("x-business", "legacy-keep");
        legacyRequestMetadata.put("headers", legacyHeaders);
        Map<String, Object> legacyRequest = new LinkedHashMap<>(snapshotRequest);
        legacyRequest.put("metadata", legacyRequestMetadata);
        Map<String, Object> snapshotMember = ((List<Map<String, Object>>) asyncSnapshot.get("members")).get(0);
        Map<String, Object> legacyMember = new LinkedHashMap<>(snapshotMember);
        Map<String, Object> legacyMemberMetadata = new LinkedHashMap<>();
        legacyMemberMetadata.put("x-authorization", "Bearer legacy-member");
        Map<String, Object> legacyMemberHeaders = new LinkedHashMap<>();
        legacyMemberHeaders.put("x-authorization", "Bearer legacy-member-header");
        legacyMemberHeaders.put("x-csrf-token", "legacy-member-csrf");
        legacyMemberHeaders.put("member-business", "legacy-member-keep");
        legacyMemberMetadata.put("headers", legacyMemberHeaders);
        legacyMember.put("requestMetadata", legacyMemberMetadata);
        Map<String, Object> snapshotMemberPart = ((List<Map<String, Object>>) snapshotMember.get("parts")).get(0);
        Map<String, Object> legacyMemberPart = new LinkedHashMap<>(snapshotMemberPart);
        Map<String, Object> legacyPartMetadata = new LinkedHashMap<>();
        legacyPartMetadata.put("authorization", "Bearer legacy-part");
        legacyPartMetadata.put("ui", "legacy-ui");
        legacyMemberPart.put("metadata", legacyPartMetadata);
        legacyMember.put("parts", List.of(legacyMemberPart));
        legacyMember.put("state", "COMPLETED");
        Map<String, Object> legacyResponseMetadata = new LinkedHashMap<>();
        legacyResponseMetadata.put("leadOut", "next-a");
        legacyResponseMetadata.put("x-authorization", "Bearer legacy-response");
        legacyMember.put("responseMetadata", legacyResponseMetadata);
        Map<String, Object> legacySnapshot = new LinkedHashMap<>(asyncSnapshot);
        legacySnapshot.put("request", legacyRequest);
        legacySnapshot.put("members", List.of(legacyMember));
        return legacySnapshot;
    }

    @Test
    void factsOnlyTerminalWithoutBodyIsRejected() {
        Member member = member("call-a");
        member.state = MemberState.DELEGATION_PENDING;
        member.correlationId = "corr-a";
        AsyncTerminalTask terminal = AsyncTerminalTask.factsOnly("corr-a", TaskState.TASK_STATE_COMPLETED,
                "remote-a", 9999L);

        assertThatThrownBy(() -> mapper.applyTerminalFacts(member, terminal))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("terminal fact requires a complete terminal task");

        assertThat(member.state).isEqualTo(MemberState.DELEGATION_PENDING);
        assertThat(member.bodyState).isEqualTo(RemoteInvocationBatch.BodyState.NONE);
        assertThat(member.remoteTaskId).isEmpty();
        assertThat(member.deadlineMillisEpoch).isZero();
        assertThat(member.result).isNull();
        assertThat(member.terminalFact).isEmpty();
        RemoteInvocationBatch batch = batch(List.of(member), true);
        assertThat(mapper.shadowState(batch)).isEqualTo("WAITING_REMOTE");
        assertThat(mapper.resolution(batch).isReadyToResume()).isFalse();
    }

    @Test
    void completeTerminalTaskUsesResultContentWhileFactsOnlyRejected() {
        Member artifactMember = member("call-a");
        artifactMember.state = MemberState.DELEGATION_PENDING;
        artifactMember.correlationId = "corr-a";
        Task artifactTask = Task.builder().id("remote-a").contextId("context-1")
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED,
                        Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("status answer"))
                                .build(), null))
                .artifacts(List.of(Artifact.builder().artifactId("terminal")
                        .parts(new TextPart("artifact answer")).build()))
                .build();
        assertThatThrownBy(() -> mapper.applyTerminalFacts(artifactMember,
                AsyncTerminalTask.factsOnly("corr-a", artifactTask, 9999L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("terminal fact requires a complete terminal task");
        assertThat(artifactMember.state).isEqualTo(MemberState.DELEGATION_PENDING);
        assertThat(artifactMember.bodyState).isEqualTo(RemoteInvocationBatch.BodyState.NONE);

        mapper.applyTerminalFacts(artifactMember, AsyncTerminalTask.complete("corr-a", artifactTask));
        assertThat(artifactMember.state).isEqualTo(MemberState.COMPLETED);
        assertThat(artifactMember.bodyState).isEqualTo(RemoteInvocationBatch.BodyState.COMPLETE);
        assertThat(artifactMember.result).isEqualTo("artifact answer");
        assertThat(artifactMember.responseMetadata).isEmpty();
        assertThat(artifactMember.deadlineMillisEpoch).isZero();
        assertThat(artifactMember.waitPhase).isEqualTo(RemoteInvocationBatch.WaitPhase.NONE);

        Member statusMember = member("call-b");
        statusMember.state = MemberState.DELEGATION_PENDING;
        statusMember.correlationId = "corr-b";
        Task statusTask = Task.builder().id("remote-b").contextId("context-1")
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED,
                        Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("status only"))
                                .build(), null))
                .build();
        mapper.applyTerminalFacts(statusMember, AsyncTerminalTask.complete("corr-b", statusTask));
        assertThat(statusMember.state).isEqualTo(MemberState.COMPLETED);
        assertThat(statusMember.bodyState).isEqualTo(RemoteInvocationBatch.BodyState.COMPLETE);
        assertThat(statusMember.result).isEqualTo("status only");
        assertThat(mapper.resolution(batch(List.of(statusMember), true)).isReadyToResume()).isTrue();
    }

    @Test
    void factsOnlyFailedRejectedAndCompleteFailedProjectsFailure() {
        Member member = member("call-a");
        member.state = MemberState.DELEGATION_PENDING;
        member.correlationId = "corr-a";
        AsyncTerminalTask factsOnly = AsyncTerminalTask.factsOnly("corr-a", TaskState.TASK_STATE_FAILED,
                "remote-a", 9999L);
        assertThatThrownBy(() -> mapper.applyTerminalFacts(member, factsOnly))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("terminal fact requires a complete terminal task");
        assertThat(member.state).isEqualTo(MemberState.DELEGATION_PENDING);

        Task failed = Task.builder().id("remote-a").contextId("context-1")
                .status(new TaskStatus(TaskState.TASK_STATE_FAILED,
                        Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("remote failed")).build(),
                        null))
                .build();
        AsyncTerminalTask complete = AsyncTerminalTask.complete("corr-a", failed);
        mapper.applyTerminalFacts(member, complete);

        assertThat(member.state).isEqualTo(MemberState.FAILED);
        assertThat(member.bodyState).isEqualTo(RemoteInvocationBatch.BodyState.COMPLETE);
        assertThat(member.resultCategory).isEqualTo("REMOTE_BUSINESS_FAILURE");
        assertThat(member.errorMessage).isEqualTo("remote failed");
        assertThat(member.responseMetadata).isEmpty();
        assertThat(member.deadlineMillisEpoch).isZero();
        assertThat(mapper.sameTerminalTask(member, complete)).isTrue();
        RemoteInvocationBatchCoordinator.BatchResolution resolution = mapper
                .resolution(batch(List.of(member), true));
        assertThat(resolution.isReadyToResume()).isTrue();
        assertThat(resolution.results().get("call-a")).isEqualTo(Map.of("ok", false, "code",
                "REMOTE_BUSINESS_FAILURE", "message", "remote failed", "remoteAgentId", "agent-call-a"));
    }

    @Test
    void completeTerminalTaskMapsCompletedResultAndBodyState() {
        Member member = member("call-a");
        member.state = MemberState.DELEGATION_PENDING;
        member.correlationId = "corr-a";
        Task task = Task.builder().id("remote-a").contextId("context-1").status(new TaskStatus(
                TaskState.TASK_STATE_COMPLETED,
                Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("final answer")).build(),
                null)).build();
        AsyncTerminalTask terminal = AsyncTerminalTask.complete("corr-a", task);

        mapper.applyTerminalFacts(member, terminal);

        assertThat(member.state).isEqualTo(MemberState.COMPLETED);
        assertThat(member.bodyState).isEqualTo(RemoteInvocationBatch.BodyState.COMPLETE);
        assertThat(member.remoteTaskId).isEqualTo("remote-a");
        assertThat(member.result).isEqualTo("final answer");
        assertThat(member.responseMetadata).isEmpty();
        assertThat(member.terminalFact).containsEntry("bodyState", "COMPLETE")
                .containsEntry("terminalState", "TASK_STATE_COMPLETED");
        RemoteInvocationBatchCoordinator.BatchResolution resolution = mapper
                .resolution(batch(List.of(member), true));
        assertThat(resolution.isReadyToResume()).isTrue();
        assertThat(resolution.results()).containsEntry("call-a", "final answer");
        assertThat(resolution.responseMetadata()).isEmpty();
    }

    @Test
    void resultHookFailureFallsBackOnTerminalAndInputRequiredFacts() {
        RemoteTaskResultHook rejecting = task -> {
            throw new IllegalStateException("hook rejected");
        };
        RemoteInvocationBatchMapper failingMapper = new RemoteInvocationBatchMapper(rejecting);

        Member terminalMember = member("call-a");
        terminalMember.state = MemberState.DELEGATION_PENDING;
        terminalMember.correlationId = "corr-a";
        Task completed = Task.builder().id("remote-a").contextId("context-1")
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED,
                        Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("final answer")).build(),
                        null))
                .build();
        AsyncTerminalTask terminal = AsyncTerminalTask.complete("corr-a", completed);
        failingMapper.applyTerminalFacts(terminalMember, terminal);
        assertThat(terminalMember.state).isEqualTo(MemberState.FAILED);
        assertThat(terminalMember.resultCategory).isEqualTo("REMOTE_RESULT_HOOK_ERROR");
        assertThat(terminalMember.errorMessage).contains("Remote task result extraction failed");
        assertThat(terminalMember.bodyState).isEqualTo(RemoteInvocationBatch.BodyState.COMPLETE);
        assertThat(failingMapper.sameTerminalTask(terminalMember, terminal)).isFalse();

        Member inputMember = member("call-b");
        inputMember.state = MemberState.DELEGATION_PENDING;
        inputMember.correlationId = "corr-b";
        Task inputTask = Task.builder().id("remote-b").contextId("context-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED,
                        Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("need input")).build(),
                        null))
                .build();
        failingMapper.applyInputRequired(inputMember, new AsyncInputRequired("corr-b", inputTask));
        assertThat(inputMember.state).isEqualTo(MemberState.INPUT_REQUIRED);
        assertThat(inputMember.inputPrompt).isEqualTo("need input");
        assertThat(inputMember.isInputProjectionPending).isTrue();
        assertThat(inputMember.bodyState).isEqualTo(RemoteInvocationBatch.BodyState.NONE);
    }

    @Test
    void terminalFactMismatchedCorrelationIsRejected() {
        Member member = member("call-a");
        member.correlationId = "corr-a";
        assertThatThrownBy(() -> mapper.applyTerminalFacts(member,
                AsyncTerminalTask.complete("corr-other", task("remote-a", TaskState.TASK_STATE_COMPLETED))))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("REMOTE_BATCH_CORRELATION_MISMATCH");
    }

    @Test
    void acceptedBindingIsShadowSafeAndIdempotentForSameRemoteTask() {
        Member queued = member("call-a");
        mapper.applyAccepted(queued, new AsyncAccepted("corr-a", "remote-a"));
        assertThat(queued.state).isEqualTo(MemberState.DELEGATION_PENDING);
        assertThat(queued.correlationId).isEqualTo("corr-a");
        assertThat(queued.remoteTaskId).isEqualTo("remote-a");

        mapper.applyAccepted(queued, new AsyncAccepted("corr-a", "remote-a"));
        assertThat(queued.state).isEqualTo(MemberState.DELEGATION_PENDING);
        assertThat(queued.remoteTaskId).isEqualTo("remote-a");

        assertThatThrownBy(() -> mapper.applyAccepted(queued, new AsyncAccepted("corr-a", "remote-other")))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("REMOTE_BATCH_REMOTE_TASK_MISMATCH");
        assertThatThrownBy(() -> mapper.applyAccepted(queued, new AsyncAccepted("corr-other", "remote-a")))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("REMOTE_BATCH_CORRELATION_MISMATCH");

        Member running = member("call-b");
        running.state = MemberState.RUNNING;
        mapper.applyAccepted(running, new AsyncAccepted("corr-b", "remote-b"));
        assertThat(running.state).isEqualTo(MemberState.DELEGATION_PENDING);
    }

    @Test
    void waitingInterruptsCarryBatchIdAndCurrentMemberCorrelationId() {
        Member input = member("call-a");
        input.state = MemberState.INPUT_REQUIRED;
        input.inputPrompt = "need input";
        input.correlationId = "corr-input";
        RemoteInvocationBatchCoordinator.BatchResolution interrupted = mapper
                .resolution(batch(List.of(input), true));
        assertThat(interrupted.interrupt()).containsEntry("batchId", "batch-1")
                .containsEntry("state", "input_required");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) interrupted.interrupt().get("items");
        assertThat(items).containsExactly(Map.of("toolCallId", "call-a", "toolName", "tool-call-a",
                "correlationId", "corr-input", "message", "need input"));

        Member pending = member("call-b");
        pending.state = MemberState.DELEGATION_PENDING;
        pending.correlationId = "corr-pending";
        RemoteInvocationBatchCoordinator.BatchResolution waiting = mapper
                .resolution(batch(List.of(pending), true));
        assertThat(waiting.isReadyToResume()).isFalse();
        assertThat(waiting.responseMetadata()).isEmpty();
        assertThat(waiting.interrupt()).containsEntry("batchId", "batch-1").containsEntry("state",
                "waiting_remote");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> waitingItems = (List<Map<String, Object>>) waiting.interrupt().get("items");
        assertThat(waitingItems).containsExactly(Map.of("toolCallId", "call-b", "toolName", "tool-call-b",
                "correlationId", "corr-pending", "message", "Remote agent is still running"));
    }

    @Test
    void failureFactDefaultsAreNotLeakedIntoMapperCarrier() {
        AsyncFailure failure = new AsyncFailure("corr-a", FailureCategory.REJECTED, "denied");
        assertThat(failure.remoteTaskId()).isNull();
        assertThat(failure.code()).isNull();
        assertThat(BodyState.FACTS_ONLY.name()).isEqualTo("FACTS_ONLY");
    }

    @Test
    @SuppressWarnings("unchecked")
    void failureFactCarriesGenericFieldsOnly() {
        Member member = member("call-a");
        member.correlationId = "corr-a";
        mapper.applyFailure(member, new AsyncFailure("corr-a", FailureCategory.REJECTED, "authorization denied",
                "remote-a", "AUTH_DENIED"));

        assertThat(member.state).isEqualTo(MemberState.FAILED);
        assertThat(member.resultCategory).isEqualTo("REMOTE_REJECTED");
        assertThat(member.errorMessage).isEqualTo("authorization denied");
        assertThat(member.terminalFact).containsEntry("factType", "FAILURE")
                .containsEntry("category", "REJECTED")
                .containsEntry("reason", "authorization denied")
                .containsEntry("remoteTaskId", "remote-a")
                .containsEntry("code", "AUTH_DENIED")
                .doesNotContainKeys("details", "displayMessage", "deniedTargets", "decisionId", "denialDetails",
                        "tokenExpiresAt");

        RemoteInvocationBatch batch = batch(List.of(member), true);
        RemoteInvocationBatch restored = mapper.restore(mapper.snapshot(batch, "READY_TO_RESUME"), request(),
                "parent-1", observer());
        assertThat(restored.members.get(0).terminalFact).containsEntry("reason", "authorization denied")
                .containsEntry("code", "AUTH_DENIED")
                .doesNotContainKeys("details", "displayMessage", "deniedTargets", "decisionId", "denialDetails",
                        "tokenExpiresAt");

        Member minimal = member("call-b");
        minimal.correlationId = "corr-b";
        mapper.applyFailure(minimal, new AsyncFailure("corr-b", FailureCategory.FAILED, "failed"));
        assertThat(minimal.terminalFact).doesNotContainKey("details").doesNotContainKey("displayMessage")
                .containsEntry("reason", "failed");
    }

    @Test
    void legacyTerminalFactNamedKeysArePreservedOpaquelyOnRestore() {
        Map<String, Object> legacyFact = new LinkedHashMap<>();
        legacyFact.put("factType", "FAILURE");
        legacyFact.put("category", "REJECTED");
        legacyFact.put("reason", "authorization denied");
        legacyFact.put("deniedTargets", List.of("agent-a"));
        legacyFact.put("decisionId", "dec-1");
        legacyFact.put("displayMessage", "Authorization denied");
        Map<String, Object> rawMember = new LinkedHashMap<>();
        rawMember.put("index", 0);
        rawMember.put("toolCallId", "call-a");
        rawMember.put("toolName", "tool-a");
        rawMember.put("agentName", "agent-a");
        rawMember.put("state", "FAILED");
        rawMember.put("remoteTaskId", "remote-a");
        rawMember.put("resultCategory", "AUTH_DENIED");
        rawMember.put("terminalFact", legacyFact);
        Map<String, Object> rawSnapshot = new LinkedHashMap<>();
        rawSnapshot.put("batchId", "batch-1");
        rawSnapshot.put("members", List.of(rawMember));

        RemoteInvocationBatch restored = mapper.restore(rawSnapshot, request(), "parent-1", observer());
        assertThat(restored.members.get(0).terminalFact).containsEntry("deniedTargets", List.of("agent-a"))
                .containsEntry("decisionId", "dec-1")
                .containsEntry("displayMessage", "Authorization denied");
        Map<String, Object> resaved = mapper.snapshot(restored, "READY_TO_RESUME");
        @SuppressWarnings("unchecked")
        Map<String, Object> resavedMember = ((List<Map<String, Object>>) resaved.get("members")).get(0);
        assertThat((Map<String, Object>) resavedMember.get("terminalFact"))
                .containsEntry("deniedTargets", List.of("agent-a"))
                .containsEntry("displayMessage", "Authorization denied");
    }

    private static Map<String, Object> requestMetadataWithInternalKeys() {
        Map<String, Object> requestMetadata = new LinkedHashMap<>();
        requestMetadata.put("traceId", "trace-1");
        requestMetadata.put("businessKey", "value");
        requestMetadata.put("runtime.parentTaskId", "forged-parent");
        requestMetadata.put("runtime.deadlineMillisEpoch", 1L);
        requestMetadata.put("runtime.a2a.forged", "forged");
        requestMetadata.put("runtime.a2a.reasonCode", "FORGED");
        requestMetadata.put("runtime.a2a.batchOutcome", Map.of("outcome", "FORGED"));
        requestMetadata.put("x-authorization", "Bearer forged");
        requestMetadata.put("X-Origin-Authorization", "Bearer forged-2");
        requestMetadata.put("_interrupt", Map.of("type", "__interaction__"));
        return requestMetadata;
    }

    private static Member member(String toolCallId) {
        return new Member(0, toolCallId, "tool-" + toolCallId, "agent-" + toolCallId, "message-" + toolCallId);
    }

    private static RemoteInvocationBatch batch(List<Member> members, boolean shouldResume) {
        return new RemoteInvocationBatch("batch-1", "parent-1", request(), observer(), members, shouldResume);
    }

    private static ServeRequest request() {
        ServeRequest request = new ServeRequest();
        request.setConversationId("conversation-1");
        request.setMetadata(new LinkedHashMap<>());
        return request;
    }

    private static SerialQueryStreamObserver observer() {
        return new SerialQueryStreamObserver(mock(QueryStreamObserver.class));
    }

    private static Task task(String id, TaskState state) {
        return Task.builder().id(id).contextId("context-1").status(new TaskStatus(state)).build();
    }
}
