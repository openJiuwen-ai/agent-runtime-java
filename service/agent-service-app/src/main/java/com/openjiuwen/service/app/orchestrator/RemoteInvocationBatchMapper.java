/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.orchestrator;

import com.openjiuwen.service.app.controller.a2a.A2aErrorMetadata;
import com.openjiuwen.service.app.controller.a2a.A2aPartContent;
import com.openjiuwen.service.app.controller.a2a.client.RemoteTaskResultHook;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.service.app.orchestrator.RemoteInvocationBatch.Member;
import com.openjiuwen.service.app.orchestrator.RemoteInvocationBatch.MemberState;
import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.part.A2aPartLimits;
import com.openjiuwen.service.spec.part.A2aPartRules;

import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;

/**
 * Owns protocol mapping at the remote-batch boundary.
 *
 * <p>It translates Core interrupts, persisted snapshots, and A2A task outcomes
 * to and from the coordinator's batch model. Runtime scheduling, persistence,
 * and remote I/O remain in {@link RemoteInvocationBatchCoordinator}.</p>
 *
 * @since 0.1.0
 */
final class RemoteInvocationBatchMapper {
    static final String RESULT_CATEGORY_DELEGATION_PENDING = RemoteCallOutcome.DELEGATION_PENDING_CATEGORY;

    static final String DEADLINE_METADATA_KEY = "runtime.deadlineMillisEpoch";

    static final String RUNTIME_A2A_PREFIX = "runtime.a2a.";

    static final String INTERRUPT_STATE_WAITING_REMOTE = "waiting_remote";

    static final String INTERRUPT_STATE_INPUT_REQUIRED = "input_required";

    private static final String LEGACY_RESULT_CATEGORY_BUS_PENDING = "BUS_PENDING";

    private static final String LEGACY_MEMBER_STATE_BUS_PENDING = "BUS_PENDING";

    private static final Set<String> RESERVED_RESUME_METADATA = Set.of(
            "model_name",
            "_interrupt",
            "runtime.parentTaskId",
            "runtime.remoteToolInputs",
            "runtime.remoteBatchId",
            "runtime.remoteToolResults",
            DEADLINE_METADATA_KEY);

    private static final Set<String> MEMBER_INTERRUPT_CONTROL_KEYS = Set.of("_interrupt_kind", "agentName", "resume",
            "parts");

    /** Credential / identity metadata keys that must not be persisted into async shadow snapshots. */
    private static final Set<String> ASYNC_SNAPSHOT_STRIPPED_CREDENTIAL_KEYS = Set.of("authorization",
            "x-authorization", "x-origin-authorization", "proxy-authorization", "x-api-key", "cookie",
            "set-cookie", "x-user-id", "x-tenant-id", "x-space-id", "x-trace-id", "x-source-service-id",
            "x-csrf-token");

    private static final Set<String> PRESERVED_CALLBACK_METADATA = Set.of("runtime.a2a.callbackUrl",
            "runtime.a2a.callbackToken", "runtime.a2a.callbackId");

    private final RemoteTaskResultHook taskResultHook;

    RemoteInvocationBatchMapper(RemoteTaskResultHook taskResultHook) {
        this.taskResultHook = taskResultHook;
    }

    RemoteInvocationBatch parse(Map<String, Object> interrupt, ServeRequest request, String parentTaskId,
            SerialQueryStreamObserver observer) {
        List<Map<String, Object>> items = interruptItems(interrupt);
        List<Member> members = new ArrayList<>();
        Set<String> toolCallIds = new LinkedHashSet<>();
        Boolean isBatchResume = null;
        for (int index = 0; index < items.size(); index++) {
            Map<String, Object> item = items.get(index);
            String toolCallId = stringValue(item.get("toolCallId"));
            if (toolCallId.isBlank()) {
                throw new IllegalArgumentException("CORE_INTERRUPT_CORRELATION_MISSING");
            }
            if (!toolCallIds.add(toolCallId)) {
                throw new IllegalArgumentException("CORE_INTERRUPT_CORRELATION_CONFLICT: " + toolCallId);
            }
            Map<String, Object> context = item.get("context") instanceof Map<?, ?> rawContext ? copyMap(rawContext)
                    : Map.of();
            if (!"a2a_delegate".equals(stringValue(context.get("_interrupt_kind")))) {
                throw new IllegalArgumentException("CORE_INTERRUPT_KIND_MIXED_UNSUPPORTED");
            }
            String agentName = stringValue(context.get("agentName"));
            if (agentName.isBlank()) {
                throw new IllegalArgumentException("CORE_INTERRUPT_REMOTE_AGENT_MISSING");
            }
            boolean isMemberResume = !(context.get("resume") instanceof Boolean isResumeFlag) || isResumeFlag;
            if (isBatchResume != null && isBatchResume != isMemberResume) {
                throw new IllegalArgumentException("CORE_INTERRUPT_RESUME_MIXED_UNSUPPORTED");
            }
            if (isBatchResume == null) {
                isBatchResume = isMemberResume;
            }
            int memberIndex = item.get("index") instanceof Number number ? number.intValue() : index;
            Member member = new Member(memberIndex, toolCallId, stringValue(item.get("toolName")), agentName,
                    stringValue(item.get("message")), contextMetadata(context));
            member.parts = parseMemberParts(context.get("parts"), member);
            members.add(member);
        }
        members.sort(Comparator.comparingInt(member -> member.index));
        return new RemoteInvocationBatch(UUID.randomUUID().toString(), parentTaskId, request, observer, members,
                isBatchResume == null || isBatchResume);
    }

    RemoteInvocationBatch restore(Map<?, ?> rawBatch, ServeRequest request, String parentTaskId,
            SerialQueryStreamObserver observer) {
        boolean isAsyncDelegation = booleanValue(rawBatch.get("asyncDelegation"))
                || RemoteInvocationBatchCoordinator.isAsyncSnapshot(rawBatch);
        List<Member> members = restoreMembers(rawBatch, isAsyncDelegation);
        members.sort(Comparator.comparingInt(member -> member.index));
        String batchId = stringValue(rawBatch.get("batchId"));
        boolean shouldResume = !(rawBatch.get("resume") instanceof Boolean isResumeFlag) || isResumeFlag;
        Map<String, Object> parentMetadata = rawBatch.get("request") instanceof Map<?, ?> rawRequest
                && rawRequest.get("metadata") instanceof Map<?, ?> metadata
                        ? cleanRequestMetadata(metadata, isAsyncDelegation)
                        : cleanRequestMetadata(request.getMetadata(), isAsyncDelegation);
        // Client requests select afresh; callback requests already carry the saved selection.
        // Preserve the current messages and tool inputs, while restoring the parent business metadata.
        RemoteInvocationBatch batch = new RemoteInvocationBatch(batchId, parentTaskId, request, parentMetadata,
                observer, members, shouldResume);
        batch.executionRoundId = stringValue(rawBatch.get("executionRoundId"));
        batch.isResultReady = booleanValue(rawBatch.get("resultReady"));
        batch.isRoundExited = booleanValue(rawBatch.get("roundExited"));
        batch.isInputProjectionPending = booleanValue(rawBatch.get("inputProjectionPending"));
        batch.isWaitingPersisted = booleanValue(rawBatch.get("waitingPersisted"));
        batch.isResuming = booleanValue(rawBatch.get("resuming"));
        batch.isAsyncDelegation = isAsyncDelegation;
        return batch;
    }

    private List<Member> restoreMembers(Map<?, ?> rawBatch, boolean isAsyncDelegation) {
        Object rawMembers = rawBatch.get("members");
        if (!(rawMembers instanceof List<?> values)) {
            throw new IllegalStateException("REMOTE_BATCH_SNAPSHOT_INVALID");
        }
        List<Member> members = new ArrayList<>();
        for (Object value : values) {
            if (!(value instanceof Map<?, ?> rawMember)) {
                throw new IllegalStateException("REMOTE_BATCH_MEMBER_INVALID");
            }
            members.add(restoreMember(rawMember, members.size(), isAsyncDelegation));
        }
        return members;
    }

    private Member restoreMember(Map<?, ?> rawMember, int defaultIndex, boolean isAsyncDelegation) {
        int index = rawMember.get("index") instanceof Number number ? number.intValue() : defaultIndex;
        Member member = new Member(index, stringValue(rawMember.get("toolCallId")),
                stringValue(rawMember.get("toolName")), stringValue(rawMember.get("agentName")), "",
                rawMember.get("requestMetadata") instanceof Map<?, ?> metadata
                        ? contextMetadata(copyMap(metadata), isAsyncDelegation) : Map.of());
        member.parts = normalizedParts(rawMember.get("parts"), isAsyncDelegation);
        member.state = memberStateValue(rawMember.get("state"));
        member.remoteTaskId = stringValue(rawMember.get("remoteTaskId"));
        member.correlationId = stringValue(rawMember.get("correlationId"));
        member.previousCorrelationId = stringValue(rawMember.get("previousCorrelationId"));
        // Legacy async snapshots predate the explicit flag: keep their remoteTaskId-based inference.
        // Sync snapshots must stay free of async-only fields.
        member.isCurrentInvocationAccepted = rawMember.containsKey("currentInvocationAccepted")
                ? booleanValue(rawMember.get("currentInvocationAccepted"))
                : isAsyncDelegation && hasText(member.remoteTaskId) && member.state != MemberState.QUEUED;
        member.invocationId = stringValue(rawMember.get("invocationId"));
        member.childInvocationId = stringValue(rawMember.get("childInvocationId"));
        member.deadlineMillisEpoch = longValue(rawMember.get("deadlineMillisEpoch"));
        member.waitPhase = waitPhaseValue(rawMember.get("waitPhase"));
        member.resultRemainingMillis = rawMember.containsKey("resultRemainingMillis")
                ? longValue(rawMember.get("resultRemainingMillis")) : -1L;
        member.isExecutionNoticeReceived = rawMember.containsKey("executionNoticeReceived")
                ? booleanValue(rawMember.get("executionNoticeReceived"))
                : isAsyncDelegation && !rawMember.containsKey("waitPhase") && member.isCurrentInvocationAccepted;
        member.isSubmissionAccepted = rawMember.containsKey("submissionAccepted")
                ? booleanValue(rawMember.get("submissionAccepted"))
                : isAsyncDelegation && (member.state == MemberState.DELEGATION_PENDING
                        || member.state == MemberState.INPUT_REQUIRED || member.isExecutionNoticeReceived
                        || hasText(member.remoteTaskId));
        member.inputRequiredState = stringValue(rawMember.get("inputRequiredState"));
        member.bodyState = bodyStateValue(rawMember.get("bodyState"));
        member.terminalFact = rawMember.get("terminalFact") instanceof Map<?, ?> fact ? copyMap(fact) : Map.of();
        member.isInputProjectionPending = booleanValue(rawMember.get("inputProjectionPending"));
        String resultCategory = normalizeResultCategory(stringValue(rawMember.get("resultCategory")));
        member.resultCategory = optionalNonBlank(resultCategory).orElse(null);
        member.result = rawMember.get("result");
        Object rawResponseMetadata = rawMember.get("responseMetadata");
        member.responseMetadata = completedState(member.state) && rawResponseMetadata instanceof Map<?, ?> metadata
                ? cleanResponseMetadata(metadata, isAsyncDelegation) : Map.of();
        restoreFailure(member);
        member.inputPrompt = optionalNonBlank(stringValue(rawMember.get("inputPrompt"))).orElse(null);
        return member;
    }

    void applyOutcome(Member member, RemoteCallOutcome outcome, Throwable error) {
        applyOutcome(member, outcome, error, false);
    }

    void applyOutcome(Member member, RemoteCallOutcome outcome, Throwable error, boolean isAsyncDelegation) {
        if (error == null && isAsyncDelegation && isPendingOutcome(outcome)) {
            applyPendingOutcome(member, outcome);
            return;
        }
        member.completedAt = Instant.now();
        if (error != null) {
            Throwable cause = unwrap(error);
            if (cause instanceof A2aPartContent.ResultHookException) {
                member.fail(MemberState.FAILED, "REMOTE_RESULT_HOOK_ERROR", safeMessage(cause));
            } else if (cause instanceof TimeoutException) {
                member.fail(MemberState.TIMED_OUT, "REMOTE_TIMEOUT", "Remote invocation timed out");
            } else if (cause instanceof RejectedExecutionException) {
                member.fail(MemberState.FAILED, "REMOTE_OVERLOADED", safeMessage(cause));
            } else if (isRateLimited(cause)) {
                member.fail(MemberState.FAILED, "REMOTE_RATE_LIMITED", safeMessage(cause));
            } else if (isProtocolFailure(cause)) {
                member.fail(MemberState.FAILED, "REMOTE_PROTOCOL_ERROR", safeMessage(cause));
            } else {
                member.fail(MemberState.FAILED, "REMOTE_UNAVAILABLE", safeMessage(cause));
            }
            return;
        }
        if (outcome == null) {
            member.fail(MemberState.FAILED, "REMOTE_PROTOCOL_ERROR", "Remote call returned no outcome");
            return;
        }
        if (outcome.remoteTaskId() != null && !outcome.remoteTaskId().isBlank()) {
            member.remoteTaskId = outcome.remoteTaskId();
        }
        member.resultCategory = outcome.resultCategory();
        if (outcome.remoteState() == TaskState.TASK_STATE_INPUT_REQUIRED
                || outcome.remoteState() == TaskState.TASK_STATE_AUTH_REQUIRED) {
            member.state = MemberState.INPUT_REQUIRED;
            member.responseMetadata = Map.of();
            member.inputPrompt = outcome.inputPrompt() == null ? "Remote agent requires input" : outcome.inputPrompt();
        } else if (outcome.remoteState() == TaskState.TASK_STATE_COMPLETED) {
            member.state = MemberState.COMPLETED;
            member.result = outcome.result() == null ? "" : outcome.result();
            member.responseMetadata = outcome.responseMetadata() == null
                    ? Map.of() : cleanResponseMetadata(outcome.responseMetadata());
            member.clearWaitState();
        } else {
            member.responseMetadata = Map.of();
            String message = outcome.result() == null || outcome.result().isBlank()
                    ? "Remote task did not complete"
                    : outcome.result();
            member.fail(MemberState.FAILED, outcome.resultCategory(), message);
            member.remoteFailure = outcome.remoteFailure();
        }
    }

    /**
     * Returns whether an outcome represents the generic delegation-pending wait
     * rather than a terminal result or failure. Only the canonical
     * {@code DELEGATION_PENDING} category is accepted; legacy {@code BUS_PENDING}
     * outcomes are no longer treated as pending.
     *
     * @param outcome remote call outcome
     * @return true for delegation pending outcomes
     */
    static boolean isPendingOutcome(RemoteCallOutcome outcome) {
        return outcome != null
                && outcome.remoteState() == TaskState.TASK_STATE_SUBMITTED
                && RESULT_CATEGORY_DELEGATION_PENDING.equals(outcome.resultCategory());
    }

    private static void applyPendingOutcome(Member member, RemoteCallOutcome outcome) {
        if ((member.remoteTaskId == null || member.remoteTaskId.isBlank())
                && outcome.remoteTaskId() != null && !outcome.remoteTaskId().isBlank()) {
            member.remoteTaskId = outcome.remoteTaskId();
        }
        member.state = MemberState.DELEGATION_PENDING;
        member.result = null;
        member.responseMetadata = Map.of();
        member.resultCategory = outcome.resultCategory();
        member.completedAt = null;
        member.errorMessage = null;
        member.remoteFailure = null;
    }

    private static MemberState memberStateValue(Object rawState) {
        String state = stringValue(rawState);
        if (LEGACY_MEMBER_STATE_BUS_PENDING.equals(state)) {
            return MemberState.DELEGATION_PENDING;
        }
        return MemberState.valueOf(state);
    }

    private static RemoteInvocationBatch.WaitPhase waitPhaseValue(Object rawPhase) {
        String phase = stringValue(rawPhase);
        if (phase.isBlank()) {
            return RemoteInvocationBatch.WaitPhase.NONE;
        }
        return RemoteInvocationBatch.WaitPhase.valueOf(phase);
    }

    private static String normalizeResultCategory(String category) {
        return LEGACY_RESULT_CATEGORY_BUS_PENDING.equals(category) ? RESULT_CATEGORY_DELEGATION_PENDING : category;
    }

    RemoteCallOutcome callbackOutcome(Task task) {
        TaskStatus status = task.status();
        TaskState state = status == null ? null : status.state();
        String statusText = status == null || status.message() == null ? "" : extractText(status.message().parts());
        String taskText = state == TaskState.TASK_STATE_COMPLETED ? "" : A2aPartContent.extractTaskResult(task);
        if (isResultBearingNonTerminalState(state) && (!taskText.isBlank() || !statusText.isBlank())) {
            state = TaskState.TASK_STATE_COMPLETED;
        }
        if (state == TaskState.TASK_STATE_INPUT_REQUIRED || state == TaskState.TASK_STATE_AUTH_REQUIRED) {
            return new RemoteCallOutcome(task.id(), state, resultCategory(state), null, inputPrompt(task));
        }
        String resultText = state == TaskState.TASK_STATE_COMPLETED
                ? A2aPartContent.extractTaskResult(task, statusText, taskResultHook)
                : (statusText.isBlank() ? taskText : statusText);
        AgentFailureDescriptor remoteFailure = status == null || status.message() == null ? null
                : A2aErrorMetadata.decode(status.message().metadata()).orElse(null);
        return new RemoteCallOutcome(task.id(), state, resultCategory(state), resultText, null, remoteFailure,
                state == TaskState.TASK_STATE_COMPLETED ? A2aPartContent.extractTaskResponseMetadata(task) : Map.of());
    }

    static String inputPrompt(Task task) {
        String statusText = task == null || task.status() == null || task.status().message() == null ? ""
                : extractText(task.status().message().parts());
        return statusText.isBlank() ? "Remote agent requires input" : statusText;
    }

    /**
     * Binds an accepted remote task id to a member without using the RUNNING-only
     * callback capture path.
     *
     * @param member member to bind
     * @param accepted accepted fact
     */
    void applyAccepted(Member member, RemoteAsyncDelegationSink.AsyncAccepted accepted) {
        if (accepted == null) {
            throw new IllegalArgumentException("accepted is required");
        }
        requireCorrelationMatch(member, accepted.correlationId());
        member.correlationId = accepted.correlationId();
        if (member.remoteTaskId == null || member.remoteTaskId.isBlank()) {
            member.remoteTaskId = accepted.remoteTaskId();
        } else if (!member.remoteTaskId.equals(accepted.remoteTaskId())) {
            throw new IllegalArgumentException("REMOTE_BATCH_REMOTE_TASK_MISMATCH");
        } else {
            member.remoteTaskId = accepted.remoteTaskId();
        }
        if (member.state == MemberState.QUEUED || member.state == MemberState.RUNNING) {
            member.state = MemberState.DELEGATION_PENDING;
        }
    }

    /**
     * Maps a complete terminal sink fact into a member. The Sink contract requires
     * the full terminal Task body; facts-only terminal facts never settle a member.
     *
     * @param member member to update
     * @param terminal terminal fact
     */
    void applyTerminalFacts(Member member, RemoteAsyncDelegationSink.AsyncTerminalTask terminal) {
        if (terminal == null) {
            throw new IllegalArgumentException("terminal is required");
        }
        if (terminal.bodyState() != RemoteAsyncDelegationSink.BodyState.COMPLETE || terminal.task() == null) {
            throw new IllegalArgumentException("terminal fact requires a complete terminal task");
        }
        requireCorrelationMatch(member, terminal.correlationId());
        member.correlationId = terminal.correlationId();
        member.remoteTaskId = terminal.remoteTaskId();
        member.terminalFact = terminalFact(terminal);
        applyCallbackOutcome(member, terminal.task());
        member.bodyState = RemoteInvocationBatch.BodyState.COMPLETE;
        member.clearWaitState();
        member.isInputProjectionPending = false;
        member.inputRequiredState = "";
    }

    /**
     * Maps an input-required sink fact into a member. Conflict and idempotency
     * checks remain the coordinator's responsibility.
     *
     * @param member member to update
     * @param input input-required fact
     */
    void applyInputRequired(Member member, RemoteAsyncDelegationSink.AsyncInputRequired input) {
        if (input == null) {
            throw new IllegalArgumentException("input is required");
        }
        requireCorrelationMatch(member, input.correlationId());
        member.correlationId = input.correlationId();
        member.inputRequiredState = input.task().status().state().name();
        try {
            applyOutcome(member, callbackOutcome(input.task()), null);
        } catch (A2aPartContent.ResultHookException error) {
            applyOutcome(member, null, error);
            member.result = null;
            member.isInputProjectionPending = false;
            member.bodyState = RemoteInvocationBatch.BodyState.TERMINAL_FACT;
            return;
        }
        member.result = null;
        member.isInputProjectionPending = true;
        member.bodyState = RemoteInvocationBatch.BodyState.NONE;
    }

    /**
     * Maps a rejected/failed sink fact into a member. Conflict and idempotency
     * checks remain the coordinator's responsibility.
     *
     * @param member member to update
     * @param failure failure fact
     */
    void applyFailure(Member member, RemoteAsyncDelegationSink.AsyncFailure failure) {
        if (failure == null) {
            throw new IllegalArgumentException("failure is required");
        }
        requireCorrelationMatch(member, failure.correlationId());
        // Keep adapter diagnostic codes (failure.code()) in terminalFact only; the Core-facing result category
        // stays transport-neutral and aligned with synchronous remote failure categories.
        String category = failure.category() == RemoteAsyncDelegationSink.FailureCategory.REJECTED
                ? "REMOTE_REJECTED" : "REMOTE_BUSINESS_FAILURE";
        RemoteCallOutcome outcome = new RemoteCallOutcome(failure.remoteTaskId(), TaskState.TASK_STATE_FAILED,
                category, failureMessage(failure), null);
        applyOutcome(member, outcome, null);
        member.terminalFact = failureFactMap(failure);
        member.bodyState = RemoteInvocationBatch.BodyState.TERMINAL_FACT;
        member.isInputProjectionPending = false;
    }

    /**
     * Upgrades a facts-only completed member to the full terminal body when the complete
     * terminal fact arrives later for the same remote task.
     *
     * @param member already-terminal member
     * @param terminal incoming complete terminal fact
     * @return true when the member body was upgraded
     */
    boolean upgradeTerminalBody(Member member, RemoteAsyncDelegationSink.AsyncTerminalTask terminal) {
        if (member == null || terminal == null || !isCompleteTerminalUpgrade(member, terminal)) {
            return false;
        }
        if (member.remoteTaskId == null || member.remoteTaskId.isBlank()
                || !member.remoteTaskId.equals(terminal.remoteTaskId())) {
            return false;
        }
        try {
            applyTerminalFacts(member, terminal);
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static boolean isCompleteTerminalUpgrade(Member member,
            RemoteAsyncDelegationSink.AsyncTerminalTask terminal) {
        return member.bodyState == RemoteInvocationBatch.BodyState.TERMINAL_FACT
                && terminal.bodyState() == RemoteAsyncDelegationSink.BodyState.COMPLETE
                && terminal.terminalState() == TaskState.TASK_STATE_COMPLETED
                && member.state == MemberState.COMPLETED
                && terminal.task() != null;
    }

    /**
     * Compares an already-terminal member with an incoming terminal fact.
     *
     * @param member terminal member
     * @param terminal incoming terminal fact
     * @return true when both represent the same terminal outcome
     */
    boolean sameTerminalTask(Member member, RemoteAsyncDelegationSink.AsyncTerminalTask terminal) {
        if (member.remoteTaskId == null || member.remoteTaskId.isBlank()
                || !member.remoteTaskId.equals(terminal.remoteTaskId())) {
            return false;
        }
        if (!memberTerminalStateMatches(member, terminal.terminalState())) {
            return false;
        }
        if (terminal.bodyState() == RemoteAsyncDelegationSink.BodyState.COMPLETE && terminal.task() != null) {
            return sameTerminalResult(member, terminal.task());
        }
        return false;
    }

    private boolean sameTerminalResult(Member member, Task task) {
        if (task == null) {
            return false;
        }
        RemoteCallOutcome outcome;
        try {
            outcome = callbackOutcome(task);
        } catch (A2aPartContent.ResultHookException error) {
            return false;
        }
        if (member.state == MemberState.COMPLETED) {
            Object expected = outcome.result() == null ? "" : outcome.result();
            return java.util.Objects.equals(member.result, expected);
        }
        String expectedMessage = outcome.result() == null || outcome.result().isBlank()
                ? "Remote task did not complete" : outcome.result();
        return java.util.Objects.equals(member.errorMessage, expectedMessage)
                && java.util.Objects.equals(member.resultCategory, outcome.resultCategory());
    }

    private void applyCallbackOutcome(Member member, Task task) {
        try {
            applyOutcome(member, callbackOutcome(task), null);
        } catch (A2aPartContent.ResultHookException error) {
            applyOutcome(member, null, error);
        }
    }

    private static boolean memberTerminalStateMatches(Member member, TaskState terminalState) {
        if (terminalState == null) {
            return false;
        }
        return switch (terminalState) {
            case TASK_STATE_COMPLETED -> member.state == MemberState.COMPLETED;
            case TASK_STATE_FAILED, TASK_STATE_CANCELED, TASK_STATE_REJECTED -> member.state == MemberState.FAILED;
            default -> false;
        };
    }

    static String failureMessage(RemoteAsyncDelegationSink.AsyncFailure failure) {
        return failure.reason();
    }

    private static Map<String, Object> failureFactMap(RemoteAsyncDelegationSink.AsyncFailure failure) {
        Map<String, Object> fact = new LinkedHashMap<>();
        fact.put("factType", "FAILURE");
        fact.put("category", failure.category().name());
        fact.put("reason", failure.reason());
        if (failure.remoteTaskId() != null) {
            fact.put("remoteTaskId", failure.remoteTaskId());
        }
        if (failure.code() != null) {
            fact.put("code", failure.code());
        }
        return fact;
    }

    private static void requireCorrelationMatch(Member member, String correlationId) {
        if (member.correlationId != null && !member.correlationId.isBlank()
                && !member.correlationId.equals(correlationId)) {
            throw new IllegalArgumentException("REMOTE_BATCH_CORRELATION_MISMATCH");
        }
    }

    private static Map<String, Object> terminalFact(RemoteAsyncDelegationSink.AsyncTerminalTask terminal) {
        Map<String, Object> fact = new LinkedHashMap<>();
        fact.put("bodyState", terminal.bodyState().name());
        fact.put("terminalState", terminal.terminalState().name());
        fact.put("remoteTaskId", terminal.remoteTaskId());
        return fact;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static boolean isResultBearingState(MemberState state) {
        return state == MemberState.COMPLETED || state == MemberState.FAILED || state == MemberState.TIMED_OUT;
    }

    Map<String, Object> snapshot(RemoteInvocationBatch batch, String state) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("batchId", batch.batchId);
        snapshot.put("parentTaskId", batch.parentTaskId);
        snapshot.put("resume", batch.shouldResume);
        snapshot.put("state", state);
        putIfNotBlank(snapshot, "executionRoundId", batch.executionRoundId);
        putIfTrue(snapshot, "resultReady", batch.isResultReady);
        putIfTrue(snapshot, "roundExited", batch.isRoundExited);
        putIfTrue(snapshot, "inputProjectionPending", batch.isInputProjectionPending);
        putIfTrue(snapshot, "waitingPersisted", batch.isWaitingPersisted);
        putIfTrue(snapshot, "resuming", batch.isResuming);
        putIfTrue(snapshot, "asyncDelegation", batch.isAsyncDelegation);
        snapshot.put("request", requestSnapshot(batch.request, batch.parentModelName, batch.parentParamsMetadata,
                batch.isAsyncDelegation));
        List<Map<String, Object>> members = new ArrayList<>();
        for (Member member : batch.members) {
            members.add(snapshotMember(member, batch.isAsyncDelegation));
        }
        snapshot.put("members", members);
        return snapshot;
    }

    private static Map<String, Object> snapshotMember(Member member, boolean isAsync) {
        Map<String, Object> value = new LinkedHashMap<>();
        putSnapshotIdentity(value, member, isAsync);
        putSnapshotWaitState(value, member, isAsync);
        putSnapshotResult(value, member, isAsync);
        return value;
    }

    private static void putSnapshotIdentity(Map<String, Object> value, Member member, boolean isAsync) {
        value.put("index", member.index);
        value.put("toolCallId", member.toolCallId);
        value.put("toolName", member.toolName);
        value.put("agentName", member.agentName);
        value.put("state", member.state.name());
        if (!member.requestMetadata.isEmpty()) {
            value.put("requestMetadata", isAsync ? cleanAsyncMemberRequestMetadata(member.requestMetadata)
                    : cleanMemberRequestMetadata(member.requestMetadata));
        }
        putIfNotBlank(value, "remoteTaskId", member.remoteTaskId);
        putIfNotBlank(value, "correlationId", member.correlationId);
        putIfNotBlank(value, "previousCorrelationId", member.previousCorrelationId);
        if (isAsync || member.isCurrentInvocationAccepted) {
            value.put("currentInvocationAccepted", member.isCurrentInvocationAccepted);
        }
        putIfNotBlank(value, "invocationId", member.invocationId);
        putIfNotBlank(value, "childInvocationId", member.childInvocationId);
        putIfPositive(value, "deadlineMillisEpoch", member.deadlineMillisEpoch);
    }

    private static void putSnapshotWaitState(Map<String, Object> value, Member member, boolean isAsync) {
        if (isAsync && member.waitPhase != RemoteInvocationBatch.WaitPhase.NONE) {
            value.put("waitPhase", member.waitPhase.name());
        }
        if (member.resultRemainingMillis != -1L) {
            value.put("resultRemainingMillis", member.resultRemainingMillis);
        }
        if (member.isExecutionNoticeReceived) {
            value.put("executionNoticeReceived", true);
        }
        if (member.isSubmissionAccepted) {
            value.put("submissionAccepted", true);
        }
        putIfNotBlank(value, "inputRequiredState", member.inputRequiredState);
        if (member.bodyState != null && member.bodyState != RemoteInvocationBatch.BodyState.NONE) {
            value.put("bodyState", member.bodyState.name());
        }
        if (member.terminalFact != null && !member.terminalFact.isEmpty()) {
            value.put("terminalFact", copyMap(member.terminalFact));
        }
        putIfTrue(value, "inputProjectionPending", member.isInputProjectionPending);
        if (!member.parts.isEmpty()) {
            value.put("parts", isAsync ? cleanParts(member.parts, true) : member.parts);
        }
    }

    private static void putSnapshotResult(Map<String, Object> value, Member member, boolean isAsync) {
        putIfNotBlank(value, "resultCategory", member.resultCategory);
        if (member.state != MemberState.INPUT_REQUIRED && isResultBearingState(member.state)) {
            Object result = member.state == MemberState.COMPLETED && member.result != null ? member.result
                    : toolResult(member);
            value.put("result", result);
        }
        if (member.state == MemberState.COMPLETED && !member.responseMetadata.isEmpty()) {
            value.put("responseMetadata", cleanResponseMetadata(member.responseMetadata, isAsync));
        }
        putIfNotBlank(value, "inputPrompt", member.inputPrompt);
    }

    ServeRequest continuationRequest(Map<?, ?> rawBatch, ServeRequest fallback) {
        if (!(rawBatch.get("request") instanceof Map<?, ?> rawRequest)) {
            return fallback;
        }
        boolean isAsync = RemoteInvocationBatchCoordinator.isAsyncSnapshot(rawBatch);
        ServeRequest request = new ServeRequest();
        request.setConversationId(stringValue(rawRequest.get("conversationId")));
        request.setModelName(ServeRequest.normalizeModelName(rawRequest.get("modelName")).orElse(null));
        request.setStream(!(rawRequest.get("stream") instanceof Boolean isStream) || isStream);
        request.setUserId(optionalNonBlank(stringValue(rawRequest.get("userId"))).orElse(null));
        request.setSpaceId(optionalNonBlank(stringValue(rawRequest.get("spaceId"))).orElse(null));
        request.setTenantId(optionalNonBlank(stringValue(rawRequest.get("tenantId"))).orElse(null));
        if (rawRequest.get("messages") instanceof List<?> messages) {
            List<Map<String, Object>> copiedMessages = new ArrayList<>();
            for (Object message : messages) {
                if (message instanceof Map<?, ?> map) {
                    copiedMessages.add(cleanMessage(map, isAsync));
                }
            }
            request.setMessages(copiedMessages);
        }
        request.setMetadata(rawRequest.get("metadata") instanceof Map<?, ?> metadata
                ? cleanRequestMetadata(metadata, isAsync)
                : Map.of());
        return request;
    }

    String shadowState(RemoteInvocationBatch batch) {
        boolean hasWaitingMember = batch.members.stream()
                .anyMatch(member -> member.state == MemberState.INPUT_REQUIRED);
        if (hasWaitingMember) {
            return "WAITING_INPUT";
        }
        boolean hasRemotePending = batch.members.stream()
                .anyMatch(member -> member.state == MemberState.DELEGATION_PENDING);
        if (hasRemotePending) {
            return RemoteInvocationBatch.SHADOW_STATE_WAITING_REMOTE;
        }
        if (batch.isResuming) {
            return RemoteInvocationBatch.SHADOW_STATE_RESUMING;
        }
        return "READY_TO_RESUME";
    }

    RemoteInvocationBatchCoordinator.BatchResolution resolution(RemoteInvocationBatch batch) {
        boolean hasWaitingMember = batch.members.stream()
                .anyMatch(member -> member.state == MemberState.INPUT_REQUIRED);
        if (hasWaitingMember) {
            clearNonCompletedResponseMetadata(batch);
            return new RemoteInvocationBatchCoordinator.BatchResolution(batch.batchId, false, Map.of(),
                    publicInterrupt(batch), batch.shouldResume, batch.parentParamsMetadata, Map.of(),
                    batch.parentModelName);
        }
        if (hasRemotePending(batch)) {
            clearNonCompletedResponseMetadata(batch);
            return new RemoteInvocationBatchCoordinator.BatchResolution(batch.batchId, false, Map.of(),
                    publicWaitingInterrupt(batch), batch.shouldResume, batch.parentParamsMetadata, Map.of(),
                    batch.parentModelName);
        }
        Map<String, Object> results = new LinkedHashMap<>();
        Map<String, Object> responseMetadata = new LinkedHashMap<>();
        batch.members.forEach(member -> results.put(member.toolCallId, toolResult(member)));
        batch.members.stream().filter(member -> member.state == MemberState.COMPLETED)
                .filter(member -> !member.responseMetadata.isEmpty())
                .forEach(member -> responseMetadata.put(member.toolCallId,
                        copyMetadataValue(cleanResponseMetadata(member.responseMetadata))));
        return new RemoteInvocationBatchCoordinator.BatchResolution(batch.batchId, true, results, Map.of(),
                batch.shouldResume, batch.parentParamsMetadata, responseMetadata, batch.parentModelName);
    }

    /**
     * Builds a non-ready waiting resolution used by the first asynchronous round even
     * when a remote result arrived early; the result is resumed only through
     * {@code tryAdvance} after the current round exits.
     *
     * @param batch batch whose result must not fast-feedback
     * @return waiting resolution with the internal batch outcome summary
     */
    RemoteInvocationBatchCoordinator.BatchResolution earlyWaitingResolution(RemoteInvocationBatch batch) {
        clearNonCompletedResponseMetadata(batch);
        Map<String, Object> interrupt = publicWaitingInterrupt(batch);
        return new RemoteInvocationBatchCoordinator.BatchResolution(batch.batchId, false, Map.of(), interrupt,
                batch.shouldResume, batch.parentParamsMetadata, Map.of(), batch.parentModelName);
    }

    private static boolean hasRemotePending(RemoteInvocationBatch batch) {
        return batch.members.stream().anyMatch(member -> member.state == MemberState.DELEGATION_PENDING
                || member.state == MemberState.QUEUED || member.state == MemberState.RUNNING);
    }

    private static void clearNonCompletedResponseMetadata(RemoteInvocationBatch batch) {
        for (Member member : batch.members) {
            if (member.state != MemberState.COMPLETED) {
                member.responseMetadata = Map.of();
            }
        }
    }

    private static void restoreFailure(Member member) {
        if (member.state == MemberState.COMPLETED || !(member.result instanceof Map<?, ?> error)) {
            return;
        }
        member.errorMessage = optionalNonBlank(stringValue(error.get("message"))).orElse(null);
        if (member.resultCategory == null) {
            member.resultCategory = optionalNonBlank(normalizeResultCategory(stringValue(error.get("code"))))
                    .orElse(null);
        }
        member.remoteFailure = A2aErrorMetadata.decodeValue(error.get("remoteError")).orElse(null);
    }

    private static List<Map<String, Object>> interruptItems(Map<String, Object> interrupt) {
        Object rawItems = interrupt.get("items");
        if (rawItems instanceof List<?> values) {
            List<Map<String, Object>> items = new ArrayList<>();
            for (Object value : values) {
                if (!(value instanceof Map<?, ?> map)) {
                    throw new IllegalArgumentException("CORE_INTERRUPT_BATCH_INVALID");
                }
                items.add(copyMap(map));
            }
            if (items.isEmpty()) {
                throw new IllegalArgumentException("CORE_INTERRUPT_BATCH_EMPTY");
            }
            return items;
        }
        return List.of(new LinkedHashMap<>(interrupt));
    }

    private static Map<String, Object> contextMetadata(Map<String, Object> context) {
        return contextMetadata(context, false);
    }

    private static Map<String, Object> contextMetadata(Map<String, Object> context, boolean isStripCredentials) {
        return cleanMemberRequestMetadata(context, isStripCredentials);
    }

    static Map<String, Object> cleanMemberRequestMetadata(Map<?, ?> source) {
        return cleanMemberRequestMetadata(source, false);
    }

    private static Map<String, Object> cleanAsyncMemberRequestMetadata(Map<?, ?> source) {
        return cleanMemberRequestMetadata(source, true);
    }

    private static Map<String, Object> cleanMemberRequestMetadata(Map<?, ?> source, boolean isStripCredentials) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (source != null) {
            source.forEach((key, value) -> {
                String name = String.valueOf(key);
                if (!MEMBER_INTERRUPT_CONTROL_KEYS.contains(name)
                        && !isInternalRuntimeKey(name, isStripCredentials)) {
                    metadata.put(name, copyMetadataValue(value, isStripCredentials && "headers".equals(name)));
                }
            });
        }
        return Collections.unmodifiableMap(metadata);
    }

    private static boolean isInternalRuntimeKey(String key, boolean isStripCredentials) {
        String name = key == null ? "" : key;
        if (isStripCredentials && "runtime.a2a.callbackToken".equals(name)) {
            return true;
        }
        if (PRESERVED_CALLBACK_METADATA.contains(name)) {
            return false;
        }
        if (RESERVED_RESUME_METADATA.contains(name)) {
            return true;
        }
        if (name.startsWith(RUNTIME_A2A_PREFIX)) {
            return true;
        }
        return isStripCredentials && ASYNC_SNAPSHOT_STRIPPED_CREDENTIAL_KEYS.contains(name.toLowerCase(Locale.ROOT));
    }

    static Map<String, Object> publicInterrupt(RemoteInvocationBatch batch) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (Member member : batch.members) {
            if (member.state != MemberState.INPUT_REQUIRED) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("toolCallId", member.toolCallId);
            putIfNotBlank(item, "toolName", member.toolName);
            putIfNotBlank(item, "correlationId", member.correlationId);
            item.put("message", member.inputPrompt == null || member.inputPrompt.isBlank()
                    ? "Remote agent requires input" : member.inputPrompt);
            items.add(item);
        }
        Map<String, Object> interrupt = new LinkedHashMap<>();
        interrupt.put("type", "__interaction__");
        interrupt.put("state", INTERRUPT_STATE_INPUT_REQUIRED);
        interrupt.put("batchId", batch.batchId);
        interrupt.put("message",
                items.size() == 1 ? items.get(0).get("message") : "Multiple remote agents require input");
        interrupt.put("items", items);
        return interrupt;
    }

    private static Map<String, Object> publicWaitingInterrupt(RemoteInvocationBatch batch) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (Member member : batch.members) {
            if (member.state == MemberState.DELEGATION_PENDING) {
                items.add(waitingInterruptItem(member));
            }
        }
        boolean hasActiveMember = batch.members.stream()
                .anyMatch(member -> member.state == MemberState.DELEGATION_PENDING
                        || member.state == MemberState.QUEUED || member.state == MemberState.RUNNING);
        if (items.isEmpty() && !hasActiveMember) {
            for (Member member : batch.members) {
                items.add(waitingInterruptItem(member));
            }
        }
        Map<String, Object> interrupt = new LinkedHashMap<>();
        interrupt.put("type", "__interaction__");
        interrupt.put("state", INTERRUPT_STATE_WAITING_REMOTE);
        interrupt.put("batchId", batch.batchId);
        interrupt.put("message",
                items.size() == 1 ? "Remote agent is still running" : "Remote agents are still running");
        interrupt.put("items", items);
        return interrupt;
    }

    private static Map<String, Object> waitingInterruptItem(Member member) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("toolCallId", member.toolCallId);
        putIfNotBlank(item, "toolName", member.toolName);
        putIfNotBlank(item, "correlationId", member.correlationId);
        item.put("message", "Remote agent is still running");
        return item;
    }

    private static Object toolResult(Member member) {
        if (member.state == MemberState.COMPLETED) {
            return member.result == null ? "" : member.result;
        }
        if (member.result instanceof Map<?, ?>) {
            return member.result;
        }
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("ok", false);
        error.put("code", member.resultCategory == null ? "REMOTE_FAILED" : member.resultCategory);
        error.put("message", member.errorMessage == null ? "Remote invocation failed" : member.errorMessage);
        error.put("remoteAgentId", member.agentName);
        if (member.remoteFailure != null) {
            error.put("remoteError", A2aErrorMetadata.encode(member.remoteFailure));
        }
        return error;
    }

    private static boolean completedState(MemberState state) {
        return state == MemberState.COMPLETED;
    }

    private static Map<String, Object> requestSnapshot(ServeRequest request, String parentModelName,
            Map<String, Object> parentMetadata, boolean isAsync) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("conversationId", request.getConversationId());
        putIfNotBlank(snapshot, "modelName", parentModelName);
        snapshot.put("stream", request.isStream());
        putIfNotBlank(snapshot, "userId", request.getUserId());
        putIfNotBlank(snapshot, "spaceId", request.getSpaceId());
        putIfNotBlank(snapshot, "tenantId", request.getTenantId());
        List<Map<String, Object>> messages = new ArrayList<>();
        if (request.getMessages() != null) {
            request.getMessages().forEach(message -> messages.add(cleanMessage(message, isAsync)));
        }
        snapshot.put("messages", messages);
        snapshot.put("metadata", cleanRequestMetadata(parentMetadata, isAsync));
        return snapshot;
    }

    static Map<String, Object> cleanRequestMetadata(Map<?, ?> source) {
        return cleanRequestMetadata(source, false);
    }

    private static Map<String, Object> cleanRequestMetadata(Map<?, ?> source, boolean isStripCredentials) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (source != null) {
            source.forEach((key, value) -> {
                String name = String.valueOf(key);
                if (!isInternalRuntimeKey(name, isStripCredentials)) {
                    metadata.put(name, copyMetadataValue(value, isStripCredentials && "headers".equals(name)));
                }
            });
        }
        return metadata;
    }

    static Map<String, Object> cleanResponseMetadata(Map<?, ?> source) {
        return cleanResponseMetadata(source, false);
    }

    private static Map<String, Object> cleanResponseMetadata(Map<?, ?> source, boolean isStripCredentials) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (source != null) {
            source.forEach((key, value) -> {
                String name = String.valueOf(key);
                if (!isInternalRuntimeKey(name, isStripCredentials)) {
                    metadata.put(name, copyMetadataValue(value, isStripCredentials && "headers".equals(name)));
                }
            });
        }
        return metadata;
    }

    private static Map<String, Object> cleanMessage(Map<?, ?> message) {
        return cleanMessage(message, false);
    }

    private static Map<String, Object> cleanMessage(Map<?, ?> message, boolean isStripCredentials) {
        Map<String, Object> copy = new LinkedHashMap<>();
        message.forEach((key, value) -> {
            String name = String.valueOf(key);
            if ("metadata".equals(name) && value instanceof Map<?, ?> metadata) {
                copy.put(name, cleanRequestMetadata(metadata, isStripCredentials));
            } else if ("parts".equals(name) && value instanceof List<?> parts && isStripCredentials) {
                copy.put(name, cleanParts(parts, true));
            } else {
                copy.put(name, copyMetadataValue(value));
            }
        });
        return copy;
    }

    private static List<Map<String, Object>> cleanParts(List<?> parts, boolean isStripCredentials) {
        List<Map<String, Object>> cleaned = new ArrayList<>();
        for (Object partValue : parts) {
            if (!(partValue instanceof Map<?, ?> part)) {
                continue;
            }
            Map<String, Object> copy = copyMap(part);
            if (isStripCredentials && copy.get("metadata") instanceof Map<?, ?> metadata) {
                copy.put("metadata", cleanRequestMetadata(metadata, true));
            }
            cleaned.add(copy);
        }
        return List.copyOf(cleaned);
    }

    private static Object copyMetadataValue(Object value) {
        return copyMetadataValue(value, false);
    }

    private static Object copyMetadataValue(Object value, boolean isStripHeadersCredentials) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((key, nested) -> {
                String name = String.valueOf(key);
                if (isStripHeadersCredentials && isAsyncCredentialHeader(name)) {
                    return;
                }
                copy.put(name, copyMetadataValue(nested, isStripHeadersCredentials));
            });
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>();
            list.forEach(item -> copy.add(copyMetadataValue(item, isStripHeadersCredentials)));
            return copy;
        }
        return value;
    }

    private static boolean isAsyncCredentialHeader(String key) {
        String name = key == null ? "" : key.toLowerCase(Locale.ROOT);
        return "token".equals(name) || "userid".equals(name)
                || ASYNC_SNAPSHOT_STRIPPED_CREDENTIAL_KEYS.contains(name);
    }

    private static String resultCategory(TaskState state) {
        if (state == null) {
            return "REMOTE_PROTOCOL_ERROR";
        }
        if (state == TaskState.TASK_STATE_COMPLETED) {
            return "COMPLETED";
        }
        if (state.isInterrupted()) {
            return "INPUT_REQUIRED";
        }
        if (state == TaskState.TASK_STATE_FAILED) {
            return "REMOTE_BUSINESS_FAILURE";
        }
        return "REMOTE_" + state.name().replaceFirst("^TASK_STATE_", "");
    }

    private static boolean isResultBearingNonTerminalState(TaskState state) {
        return state == null || state == TaskState.UNRECOGNIZED || state == TaskState.TASK_STATE_SUBMITTED
                || state == TaskState.TASK_STATE_WORKING;
    }

    private static String extractText(List<Part<?>> parts) {
        if (parts == null || parts.isEmpty()) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (Part<?> part : parts) {
            if (part instanceof TextPart textPart) {
                text.append(textPart.text());
            }
        }
        return text.toString();
    }

    private static String safeMessage(Throwable error) {
        return error.getMessage() == null || error.getMessage().isBlank() ? error.getClass().getSimpleName()
                : error.getMessage();
    }

    private static boolean isRateLimited(Throwable error) {
        String message = safeMessage(error).toLowerCase(Locale.ROOT);
        return message.contains("429") || message.contains("rate limit") || message.contains("too many requests");
    }

    private static boolean isProtocolFailure(Throwable error) {
        String message = safeMessage(error).toLowerCase(Locale.ROOT);
        return message.contains("json-rpc") || message.contains("jsonrpc") || message.contains("protocol")
                || message.contains("malformed") || message.contains("parse error");
    }

    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while ((current instanceof CompletionException || current instanceof java.util.concurrent.ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static Map<String, Object> copyMap(Map<?, ?> value) {
        Map<String, Object> result = new LinkedHashMap<>();
        value.forEach((key, item) -> result.put(String.valueOf(key), copyMetadataValue(item)));
        return result;
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static List<Map<String, Object>> parseMemberParts(Object rawParts, Member member) {
        if (rawParts == null) {
            return List.of();
        }
        if (!(rawParts instanceof List<?> values) || values.isEmpty()
                || values.stream().anyMatch(value -> !(value instanceof Map<?, ?>))) {
            member.fail(MemberState.FAILED, "CORE_INTERRUPT_PARTS_INVALID", "interrupt parts must be object list");
            return List.of();
        }
        List<Map<String, Object>> parts = normalizedParts(values);
        // 消费边界独立执行协议级卫生校验（PR 评审 6.6）：interrupt 可能来自旧版本、
        // 其他实现或外部恢复数据，不依赖中断产生方（S2 入站校验/S3b rail 映射）。
        Optional<String> violation = A2aPartRules.validate(parts, A2aPartLimits.DEFAULT_MAX_RAW_BYTES,
                A2aPartLimits.DEFAULT_MAX_TEXT_DATA_BYTES, A2aPartLimits.DEFAULT_MAX_PARTS);
        if (violation.isPresent()) {
            member.fail(MemberState.FAILED, "CORE_INTERRUPT_PARTS_INVALID", violation.get());
            return List.of();
        }
        return parts;
    }

    private static List<Map<String, Object>> normalizedParts(Object rawParts) {
        return normalizedParts(rawParts, false);
    }

    private static List<Map<String, Object>> normalizedParts(Object rawParts, boolean isStripCredentials) {
        if (!(rawParts instanceof List<?> values) || values.isEmpty()
                || values.stream().anyMatch(value -> !(value instanceof Map<?, ?>))) {
            return List.of();
        }
        return isStripCredentials ? cleanParts(values, true) : copyParts(values);
    }

    private static List<Map<String, Object>> copyParts(List<?> values) {
        List<Map<String, Object>> parts = new ArrayList<>();
        for (Object value : values) {
            parts.add(copyMap((Map<?, ?>) value));
        }
        return List.copyOf(parts);
    }

    private static Optional<String> optionalNonBlank(String value) {
        return value == null || value.isBlank() ? Optional.empty() : Optional.of(value);
    }

    private static boolean booleanValue(Object raw) {
        return raw instanceof Boolean isTrue && isTrue;
    }

    private static long longValue(Object raw) {
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw instanceof String text && !text.isBlank()) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        return 0L;
    }

    private static RemoteInvocationBatch.BodyState bodyStateValue(Object raw) {
        String value = optionalNonBlank(stringValue(raw)).orElse(null);
        if (value == null) {
            return RemoteInvocationBatch.BodyState.NONE;
        }
        try {
            return RemoteInvocationBatch.BodyState.valueOf(value);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("REMOTE_BATCH_SNAPSHOT_INVALID", ex);
        }
    }

    /**
     * Writes common resume metadata keys into a request metadata map.
     *
     * @param metadata target metadata map
     * @param parentTaskId parent task id when present
     * @param batchId remote batch id when present
     * @param interrupt interrupt payload to copy when present
     */
    static void putResumeMetadata(Map<String, Object> metadata, Object parentTaskId, String batchId,
            Object interrupt) {
        if (parentTaskId != null) {
            metadata.put("runtime.parentTaskId", parentTaskId);
        }
        if (batchId != null) {
            metadata.put("runtime.remoteBatchId", batchId);
        }
        if (interrupt == null) {
            return;
        }
        metadata.put("_interrupt", interrupt instanceof Map<?, ?> map ? copyMap(map) : interrupt);
    }

    private static void putIfNotBlank(Map<String, Object> map, String key, String value) {
        if (value != null && !value.isBlank()) {
            map.put(key, value);
        }
    }

    private static void putIfTrue(Map<String, Object> map, String key, boolean isTrue) {
        if (isTrue) {
            map.put(key, true);
        }
    }

    private static void putIfPositive(Map<String, Object> map, String key, long value) {
        if (value > 0) {
            map.put(key, value);
        }
    }
}
