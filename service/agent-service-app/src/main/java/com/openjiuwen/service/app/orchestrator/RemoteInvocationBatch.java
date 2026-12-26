/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.orchestrator;

import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;
import com.openjiuwen.service.spec.dto.ServeRequest;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Mutable state for one remote invocation batch. */
final class RemoteInvocationBatch {
    static final String SHADOW_STATE_WAITING_REMOTE = "WAITING_REMOTE";

    static final String SHADOW_STATE_RESUMING = "RESUMING";

    final String batchId;

    final String parentTaskId;

    final ServeRequest request;

    /** Local selection for this execution round; null means the deployment default. */
    final String parentModelName;

    /** Business params metadata of the local-agent invocation that created this batch. */
    final Map<String, Object> parentParamsMetadata;

    final SerialQueryStreamObserver observer;

    final List<Member> members;

    final boolean shouldResume;

    final CompletableFuture<RemoteInvocationBatchCoordinator.BatchResolution> completion = new CompletableFuture<>();

    Map<String, Member> resumedMembers = Map.of();

    volatile boolean isResolved;

    /** Current execution round token generated inside the startWork gate. */
    volatile String executionRoundId = "";

    /** Whether a durable result/failure/deadline condition is satisfied. */
    volatile boolean isResultReady;

    /** Whether the current execution round's waiting projection was persisted and exited. */
    volatile boolean isRoundExited;

    /** Whether a real input was durably accepted and awaits parent task projection. */
    volatile boolean isInputProjectionPending;

    /** Whether the waiting projection was persisted and confirmed. */
    volatile boolean isWaitingPersisted;

    /** Whether the batch currently owns the resume claim. */
    volatile boolean isResuming;

    /** Whether this batch uses the asynchronous bus delegation state machine. */
    volatile boolean isAsyncDelegation;

    RemoteInvocationBatch(String batchId, String parentTaskId, ServeRequest request, SerialQueryStreamObserver observer,
            List<Member> members, boolean shouldResume) {
        this(batchId, parentTaskId, request, request.getMetadata(),
                observer, members, shouldResume);
    }

    RemoteInvocationBatch(String batchId, String parentTaskId, ServeRequest request,
            Map<String, Object> parentParamsMetadata,
            SerialQueryStreamObserver observer, List<Member> members,
            boolean shouldResume) {
        this.batchId = batchId;
        this.parentTaskId = parentTaskId;
        this.request = request;
        this.parentModelName = request.getModelName();
        this.parentParamsMetadata = RemoteInvocationBatchMapper.cleanRequestMetadata(parentParamsMetadata);
        this.observer = observer;
        this.members = members;
        this.shouldResume = shouldResume;
    }

    enum MemberState {
        QUEUED, RUNNING, DELEGATION_PENDING, COMPLETED, INPUT_REQUIRED, FAILED, TIMED_OUT
    }

    /** Internal member body state; never a public A2A TaskState. */
    enum BodyState {
        NONE, TERMINAL_FACT, COMPLETE
    }

    /** Internal async waiting phase; never a public A2A TaskState. */
    enum WaitPhase {
        /** No async wait phase is active. */
        NONE,
        /** T1: submitted successfully, waiting for the execution notice. */
        WAITING_EXECUTION_NOTICE,
        /** T2: execution notice received, waiting for a terminal result/failure. */
        WAITING_RESULT,
        /** T2 is paused while the remote task waits for caller input/auth. */
        PAUSED_INPUT_REQUIRED
    }

    /** Mutable state for one member of a batch. */
    static final class Member {
        final int index;

        final String toolCallId;

        final String toolName;

        final String agentName;

        final Map<String, Object> requestMetadata;

        String message;

        /** Normalized Part list carried from the interrupt payload; empty when absent. */
        List<Map<String, Object>> parts = List.of();

        volatile MemberState state = MemberState.QUEUED;

        String remoteTaskId = "";

        /** Current member correlation id used to guard targeted input and late facts. */
        String correlationId = "";

        /** Correlation id replaced by the latest targeted-resume rotation; empty before any rotation. */
        String previousCorrelationId = "";

        /** Whether the current invocation correlation has been accepted or confirmed by the remote side. */
        boolean isCurrentInvocationAccepted;

        /** Local invocation id (never used as async eligibility). */
        String invocationId = "";

        /** Solution child invocation id explicitly mapped on Runtime members. */
        String childInvocationId = "";

        /** Member-level active wait deadline in epoch milliseconds (0 when unset/disabled/paused). */
        long deadlineMillisEpoch;

        /** Internal async wait phase. */
        WaitPhase waitPhase = WaitPhase.NONE;

        /** Remaining T2 budget in milliseconds while paused; {@code -1} means no timeout. */
        long resultRemainingMillis = -1L;

        /** Whether the execution notice (or an earlier real interrupt) has been observed. */
        boolean isExecutionNoticeReceived;

        /** Whether this invocation's submission was confirmed accepted by the transport. */
        boolean isSubmissionAccepted;

        /** Remote interrupt state (INPUT_REQUIRED or AUTH_REQUIRED) while paused, for dedupe/presentation. */
        String inputRequiredState = "";

        /** Internal body state of this member. */
        BodyState bodyState = BodyState.NONE;

        /** Terminal fact summary persisted for facts-only terminal tasks. */
        Map<String, Object> terminalFact = Map.of();

        /** Whether this member's real input awaits parent task projection. */
        boolean isInputProjectionPending;

        Object result;

        /** Response-side metadata exported only when this remote member completes successfully. */
        Map<String, Object> responseMetadata = Map.of();

        String resultCategory;

        String inputPrompt;

        String errorMessage;

        AgentFailureDescriptor remoteFailure;

        Instant queuedAt = Instant.now();

        Instant startedAt;

        Instant completedAt;

        Member(int index, String toolCallId, String toolName, String agentName, String message) {
            this(index, toolCallId, toolName, agentName, message, Map.of());
        }

        Member(int index, String toolCallId, String toolName, String agentName, String message,
                Map<String, Object> requestMetadata) {
            this.index = index;
            this.toolCallId = toolCallId;
            this.toolName = toolName;
            this.agentName = agentName;
            this.message = message;
            this.requestMetadata = RemoteInvocationBatchMapper.cleanMemberRequestMetadata(requestMetadata);
        }

        boolean isTerminal() {
            return state == MemberState.COMPLETED || state == MemberState.FAILED
                    || state == MemberState.TIMED_OUT;
        }

        void clearWaitState() {
            waitPhase = WaitPhase.NONE;
            deadlineMillisEpoch = 0L;
            resultRemainingMillis = -1L;
        }

        void fail(MemberState failedState, String category, String failureMessage) {
            responseMetadata = Map.of();
            resultCategory = category;
            errorMessage = failureMessage;
            remoteFailure = null;
            completedAt = Instant.now();
            state = failedState;
            clearWaitState();
        }
    }
}
