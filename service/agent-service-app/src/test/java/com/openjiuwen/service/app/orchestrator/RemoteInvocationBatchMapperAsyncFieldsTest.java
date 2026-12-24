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
    void snapshotAndRestoreRoundTripAsyncBatchAndMemberFields() {
        Member member = member("call-a");
        member.state = MemberState.DELEGATION_PENDING;
        member.remoteTaskId = "remote-a";
        member.correlationId = "corr-a";
        member.previousCorrelationId = "corr-previous";
        member.isCurrentInvocationAccepted = true;
        member.invocationId = "inv-a";
        member.childInvocationId = "child-inv-a";
        member.deadlineMillisEpoch = 987654321L;
        member.bodyState = RemoteInvocationBatch.BodyState.TERMINAL_FACT;
        member.terminalFact = new LinkedHashMap<>(Map.of("bodyState", "FACTS_ONLY", "terminalState",
                "TASK_STATE_COMPLETED", "remoteTaskId", "remote-a"));
        member.isInputProjectionPending = true;

        RemoteInvocationBatch batch = batch(List.of(member), true);
        batch.isAsyncDelegation = true;
        batch.executionRoundId = "round-7";
        batch.isResultReady = true;
        batch.isRoundExited = true;
        batch.isInputProjectionPending = true;
        batch.isWaitingPersisted = true;
        batch.isResuming = true;

        Map<String, Object> snapshot = mapper.snapshot(batch, RemoteInvocationBatch.SHADOW_STATE_WAITING_REMOTE);

        assertThat(snapshot).containsEntry("executionRoundId", "round-7").containsEntry("resultReady", true)
                .containsEntry("roundExited", true).containsEntry("inputProjectionPending", true)
                .containsEntry("waitingPersisted", true).containsEntry("resuming", true);

        RemoteInvocationBatch restored = mapper.restore(snapshot, request(), "parent-1", observer());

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
        assertThat(restoredMember.bodyState).isEqualTo(RemoteInvocationBatch.BodyState.TERMINAL_FACT);
        assertThat(restoredMember.terminalFact).containsEntry("bodyState", "FACTS_ONLY")
                .containsEntry("terminalState", "TASK_STATE_COMPLETED");
        assertThat(restoredMember.isInputProjectionPending).isTrue();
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
    void completedOutcomeStripsInternalKeysFromResponseMetadata() {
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
        assertThat(member.responseMetadata).containsExactlyEntriesOf(Map.of("leadOut", "next-a"));
        RemoteInvocationBatchCoordinator.BatchResolution resolution = mapper.resolution(batch(List.of(member), true));
        assertThat(resolution.responseMetadata()).containsExactlyEntriesOf(Map.of("call-a",
                Map.of("leadOut", "next-a")));
    }

    @Test
    void requestAndMemberMetadataFilterInternalAndCredentialKeys() {
        Map<String, Object> requestMetadata = requestMetadataWithInternalKeys();
        assertThat(RemoteInvocationBatchMapper.cleanRequestMetadata(requestMetadata))
                .containsExactlyInAnyOrderEntriesOf(Map.of("traceId", "trace-1", "businessKey", "value"));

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
        assertThat(member.requestMetadata).containsExactlyEntriesOf(Map.of("business.follow_up", "ok"));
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
        assertThat(restored.members.get(0).requestMetadata).containsExactlyEntriesOf(Map.of("business", "kept"));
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
                .containsExactlyInAnyOrderEntriesOf(Map.of("traceId", "trace-1", "businessKey", "value"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> snapshotMessages = (List<Map<String, Object>>) snapshotRequest.get("messages");
        assertThat((Map<String, Object>) snapshotMessages.get(0).get("metadata"))
                .containsExactlyInAnyOrderEntriesOf(Map.of("traceId", "trace-1", "business", "kept"));

        ServeRequest continuation = mapper.continuationRequest(snapshot, new ServeRequest());
        assertThat(continuation.getMetadata())
                .containsExactlyInAnyOrderEntriesOf(Map.of("traceId", "trace-1", "businessKey", "value"));
        assertThat(continuation.getMessages()).hasSize(1);
        assertThat((Map<String, Object>) continuation.getMessages().get(0).get("metadata"))
                .containsExactlyInAnyOrderEntriesOf(Map.of("traceId", "trace-1", "business", "kept"));
    }

    @Test
    void factsOnlyCompletedTerminalWithoutBodyDeliversEmptyResult() {
        Member member = member("call-a");
        member.state = MemberState.DELEGATION_PENDING;
        member.correlationId = "corr-a";
        AsyncTerminalTask terminal = AsyncTerminalTask.factsOnly("corr-a", TaskState.TASK_STATE_COMPLETED,
                "remote-a", 9999L);

        mapper.applyTerminalFacts(member, terminal);

        assertThat(member.state).isEqualTo(MemberState.COMPLETED);
        assertThat(member.bodyState).isEqualTo(RemoteInvocationBatch.BodyState.TERMINAL_FACT);
        assertThat(member.remoteTaskId).isEqualTo("remote-a");
        assertThat(member.deadlineMillisEpoch).isEqualTo(9999L);
        assertThat(member.result).isEqualTo("");
        assertThat(member.responseMetadata).isEmpty();
        assertThat(member.terminalFact).containsEntry("bodyState", "FACTS_ONLY")
                .containsEntry("terminalState", "TASK_STATE_COMPLETED")
                .containsEntry("remoteTaskId", "remote-a").containsEntry("deadlineMillisEpoch", 9999L)
                .doesNotContainKeys("queryKey", "queryIntent");

        RemoteInvocationBatch batch = batch(List.of(member), true);
        assertThat(mapper.shadowState(batch)).isEqualTo("READY_TO_RESUME");
        RemoteInvocationBatchCoordinator.BatchResolution resolution = mapper.resolution(batch);
        assertThat(resolution.isReadyToResume()).isTrue();
        assertThat(resolution.results()).containsEntry("call-a", "");
        assertThat(resolution.responseMetadata()).isEmpty();

        RemoteInvocationBatch restored = mapper.restore(mapper.snapshot(batch, "READY_TO_RESUME"), request(),
                "parent-1", observer());
        assertThat(restored.members.get(0).bodyState)
                .isEqualTo(RemoteInvocationBatch.BodyState.TERMINAL_FACT);
        assertThat(restored.members.get(0).terminalFact).containsEntry("bodyState", "FACTS_ONLY")
                .doesNotContainKeys("queryKey", "queryIntent");
    }

    @Test
    void factsOnlyCompletedTerminalTaskWithBodyUsesAvailableResultContent() {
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
        mapper.applyTerminalFacts(artifactMember, AsyncTerminalTask.factsOnly("corr-a", artifactTask, 9999L));
        assertThat(artifactMember.state).isEqualTo(MemberState.COMPLETED);
        assertThat(artifactMember.bodyState).isEqualTo(RemoteInvocationBatch.BodyState.TERMINAL_FACT);
        assertThat(artifactMember.result).isEqualTo("artifact answer");
        assertThat(artifactMember.responseMetadata).isEmpty();

        Member statusMember = member("call-b");
        statusMember.state = MemberState.DELEGATION_PENDING;
        statusMember.correlationId = "corr-b";
        Task statusTask = Task.builder().id("remote-b").contextId("context-1")
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED,
                        Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("status only"))
                                .build(), null))
                .build();
        mapper.applyTerminalFacts(statusMember, AsyncTerminalTask.factsOnly("corr-b", statusTask, 0L));
        assertThat(statusMember.state).isEqualTo(MemberState.COMPLETED);
        assertThat(statusMember.bodyState).isEqualTo(RemoteInvocationBatch.BodyState.TERMINAL_FACT);
        assertThat(statusMember.result).isEqualTo("status only");
        assertThat(mapper.resolution(batch(List.of(statusMember), true)).isReadyToResume()).isTrue();
    }

    @Test
    void factsOnlyFailedTerminalTaskProjectsFailureDirectly() {
        Member member = member("call-a");
        member.state = MemberState.DELEGATION_PENDING;
        member.correlationId = "corr-a";
        AsyncTerminalTask terminal = AsyncTerminalTask.factsOnly("corr-a", TaskState.TASK_STATE_FAILED,
                "remote-a", 9999L);

        mapper.applyTerminalFacts(member, terminal);

        assertThat(member.state).isEqualTo(MemberState.FAILED);
        assertThat(member.bodyState).isEqualTo(RemoteInvocationBatch.BodyState.TERMINAL_FACT);
        assertThat(member.resultCategory).isEqualTo("REMOTE_BUSINESS_FAILURE");
        assertThat(member.responseMetadata).isEmpty();
        assertThat(member.errorMessage).contains("TASK_STATE_FAILED");
        RemoteInvocationBatchCoordinator.BatchResolution resolution = mapper
                .resolution(batch(List.of(member), true));
        assertThat(resolution.isReadyToResume()).isTrue();
        assertThat(resolution.results().get("call-a")).isEqualTo(Map.of("ok", false, "code",
                "REMOTE_BUSINESS_FAILURE", "message", "Remote task ended with state TASK_STATE_FAILED",
                "remoteAgentId", "agent-call-a"));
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
        assertThat(member.resultCategory).isEqualTo("AUTH_DENIED");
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
