/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.orchestrator;

import com.openjiuwen.service.spec.dto.ServeRequest;

import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Runtime-side asynchronous delegation sink contract (app-internal, not part of
 * {@code agent-service-spec}).
 *
 * <p>Solution routes validated asynchronous delegation facts to the Runtime
 * through this interface. Four business facts are supported
 * ({@code ACCEPTED}, real {@code INPUT_REQUIRED}, terminal Task, and
 * rejected/failed). Implementations return a structured receipt so callers
 * can distinguish durable acceptance, idempotent replay, conflicts, and
 * retryable failures before confirming transport delivery.</p>
 *
 * @since 0.1.6
 */
public interface RemoteAsyncDelegationSink {
    /**
     * Records a child acceptance fact.
     *
     * @param accepted acceptance fact with a non-blank correlation id and remote task id
     * @return structured receipt
     */
    AsyncDelegationReceipt onAccepted(AsyncAccepted accepted);

    /**
     * Records a real remote input-required fact.
     *
     * @param input input-required fact carrying a complete, consistent task
     * @return structured receipt
     */
    AsyncDelegationReceipt onInputRequired(AsyncInputRequired input);

    /**
     * Records a terminal task fact.
     *
     * @param terminal terminal fact with either complete body or facts only
     * @return structured receipt
     */
    AsyncDelegationReceipt onTerminalTask(AsyncTerminalTask terminal);

    /**
     * Records a rejected or failed delegation fact.
     *
     * @param failure generic failure description
     * @return structured receipt
     */
    AsyncDelegationReceipt onRejectedOrFailed(AsyncFailure failure);

    /**
     * Registers a listener notified when Runtime closes a correlation and will no longer accept late facts for it.
     * The transport adapter uses this app-internal hook to release local pending/retry resources without projecting
     * the parent's closure as a remote task failure.
     *
     * @param listener close listener
     */
    default void registerClosedListener(AsyncClosedListener listener) {
    }

    /** App-internal notification for correlations closed by Runtime. */
    @FunctionalInterface
    interface AsyncClosedListener {
        /**
         * Called once when Runtime closes the correlation.
         *
         * @param correlationId closed invocation correlation id
         */
        void onCorrelationClosed(String correlationId);
    }

    /** Structured acceptance receipt returned by every sink branch. */
    enum AsyncDelegationReceipt {
        /** The fact was durably persisted. */
        PERSISTED,
        /** The same fact was already durably persisted. */
        IDEMPOTENT,
        /** The key already holds a different fact or binding. */
        CONFLICT,
        /** No active binding/shadow exists for this correlation (already settled/removed or unknown). */
        UNKNOWN_CORRELATION,
        /** Runtime explicitly closed this correlation; late facts must not retry or overwrite state. */
        CLOSED,
        /** The fact could not be persisted now and may be retried. */
        RETRYABLE
    }

    /** Distinguishes a complete terminal body from terminal facts only. */
    enum BodyState {
        /** Full terminal task body is present. */
        COMPLETE,
        /** Only terminal facts are present; available result content is delivered directly. */
        FACTS_ONLY
    }

    /** Distinguishable rejection and failure categories. */
    enum FailureCategory {
        /** The remote explicitly rejected the delegation. */
        REJECTED,
        /** The remote failed the delegation. */
        FAILED
    }

    /**
     * Child acceptance fact. An execution notice ends T1 and starts T2; a
     * binding-only fact (for example a process projection) only binds the remote
     * task id and never advances T1/T2.
     *
     * @param correlationId non-blank invocation correlation id
     * @param remoteTaskId non-blank remote task id
     * @param isExecutionNotice whether this fact is the execution notice
     */
    record AsyncAccepted(String correlationId, String remoteTaskId, boolean isExecutionNotice) {
        public AsyncAccepted {
            correlationId = requireNonBlank(correlationId, "correlationId");
            remoteTaskId = requireNonBlank(remoteTaskId, "remoteTaskId");
        }

        /**
         * Creates an execution-notice acceptance fact.
         *
         * @param correlationId invocation correlation id
         * @param remoteTaskId remote task id
         */
        public AsyncAccepted(String correlationId, String remoteTaskId) {
            this(correlationId, remoteTaskId, true);
        }

        /**
         * Creates a binding-only acceptance fact that does not advance T1/T2.
         *
         * @param correlationId invocation correlation id
         * @param remoteTaskId remote task id
         * @return binding-only fact
         */
        public static AsyncAccepted bindingOnly(String correlationId, String remoteTaskId) {
            return new AsyncAccepted(correlationId, remoteTaskId, false);
        }
    }

    /**
     * Real remote input-required fact.
     *
     * @param correlationId non-blank invocation correlation id
     * @param task complete task whose id is non-blank and state is interrupted
     */
    record AsyncInputRequired(String correlationId, Task task) {
        public AsyncInputRequired {
            correlationId = requireNonBlank(correlationId, "correlationId");
            requireNonNull(task, "task");
            requireNonBlank(task.id(), "task.id");
            if (task.status() == null || task.status().state() == null
                    || !task.status().state().isInterrupted()) {
                throw new IllegalArgumentException("task.status.state must be INPUT_REQUIRED or AUTH_REQUIRED");
            }
        }

        /**
         * Returns the remote task id carried by the task.
         *
         * @return task id
         */
        public String remoteTaskId() {
            return task.id();
        }
    }

    /**
     * Terminal task fact.
     *
     * <p>For {@link BodyState#COMPLETE} the {@code task} is required and must
     * carry a terminal state. For {@link BodyState#FACTS_ONLY} the terminal
     * state and remote task id are required; a full body is not required and
     * any available result content is delivered directly.</p>
     *
     * @param correlationId non-blank invocation correlation id
     * @param bodyState whether a complete body or terminal facts only are supplied
     * @param task terminal task; required for {@code COMPLETE}, optional for {@code FACTS_ONLY}
     * @param terminalState terminal task state; derived from {@code task} for {@code COMPLETE}
     * @param remoteTaskId remote task id; derived from {@code task} for {@code COMPLETE}
     * @param deadlineMillisEpoch absolute deadline in epoch milliseconds, or zero when unset
     */
    record AsyncTerminalTask(String correlationId, BodyState bodyState, Task task, TaskState terminalState,
            String remoteTaskId, long deadlineMillisEpoch) {
        public AsyncTerminalTask {
            correlationId = requireNonBlank(correlationId, "correlationId");
            requireNonNull(bodyState, "bodyState");
            if (deadlineMillisEpoch < 0) {
                throw new IllegalArgumentException("deadlineMillisEpoch must not be negative");
            }
            if (bodyState == BodyState.COMPLETE) {
                requireNonNull(task, "task");
                String taskId = requireNonBlank(task.id(), "task.id");
                if (task.status() == null || task.status().state() == null || !task.status().state().isFinal()) {
                    throw new IllegalArgumentException("task.status.state must be terminal");
                }
                if (remoteTaskId == null || remoteTaskId.isBlank()) {
                    remoteTaskId = taskId;
                } else if (!remoteTaskId.equals(taskId)) {
                    throw new IllegalArgumentException("remoteTaskId must match task.id");
                } else {
                    remoteTaskId = taskId;
                }
                if (terminalState == null) {
                    terminalState = task.status().state();
                } else if (terminalState != task.status().state()) {
                    throw new IllegalArgumentException("terminalState must match task.status.state");
                } else {
                    terminalState = task.status().state();
                }
            } else {
                requireNonNull(terminalState, "terminalState");
                if (!terminalState.isFinal()) {
                    throw new IllegalArgumentException("terminalState must be terminal");
                }
                remoteTaskId = requireNonBlank(remoteTaskId, "remoteTaskId");
                if (task != null) {
                    if (!remoteTaskId.equals(task.id())) {
                        throw new IllegalArgumentException("task.id must match remoteTaskId");
                    }
                    if (task.status() == null || task.status().state() != terminalState) {
                        throw new IllegalArgumentException("task.status.state must match terminalState");
                    }
                }
            }
        }

        /**
         * Creates a complete terminal task fact.
         *
         * @param correlationId invocation correlation id
         * @param task complete terminal task
         * @return terminal task fact
         */
        public static AsyncTerminalTask complete(String correlationId, Task task) {
            return new AsyncTerminalTask(correlationId, BodyState.COMPLETE, task, null, null, 0L);
        }

        /**
         * Creates a complete terminal task fact with optional deadline metadata.
         *
         * @param correlationId invocation correlation id
         * @param task complete terminal task
         * @param deadlineMillisEpoch absolute deadline in epoch milliseconds, or zero
         * @return terminal task fact
         */
        public static AsyncTerminalTask complete(String correlationId, Task task, long deadlineMillisEpoch) {
            return new AsyncTerminalTask(correlationId, BodyState.COMPLETE, task, null, null, deadlineMillisEpoch);
        }

        /**
         * Creates a facts-only terminal task fact deriving state and id from the task.
         *
         * @param correlationId invocation correlation id
         * @param task terminal task carrying available result content
         * @param deadlineMillisEpoch absolute deadline in epoch milliseconds, or zero
         * @return terminal task fact
         */
        public static AsyncTerminalTask factsOnly(String correlationId, Task task, long deadlineMillisEpoch) {
            requireNonNull(task, "task");
            if (task.status() == null || task.status().state() == null) {
                throw new IllegalArgumentException("task.status.state must be terminal");
            }
            return new AsyncTerminalTask(correlationId, BodyState.FACTS_ONLY, task, task.status().state(),
                    task.id(), deadlineMillisEpoch);
        }

        /**
         * Creates a facts-only terminal task fact without a task body.
         *
         * @param correlationId invocation correlation id
         * @param terminalState terminal task state
         * @param remoteTaskId remote task id
         * @param deadlineMillisEpoch absolute deadline in epoch milliseconds, or zero
         * @return terminal task fact
         */
        public static AsyncTerminalTask factsOnly(String correlationId, TaskState terminalState,
                String remoteTaskId, long deadlineMillisEpoch) {
            return new AsyncTerminalTask(correlationId, BodyState.FACTS_ONLY, null, terminalState, remoteTaskId,
                    deadlineMillisEpoch);
        }
    }

    /**
     * Generic rejected or failed delegation fact.
     *
     * <p>Carries only the transport-agnostic failure description: {@code category},
     * {@code code}, {@code reason}, and optional {@code remoteTaskId}. Protocol-specific
     * or authorization detail fields stay on the caller side and are not part of the
     * Runtime contract.</p>
     *
     * @param correlationId non-blank invocation correlation id
     * @param category distinguishable failure category
     * @param reason non-blank real failure reason
     * @param remoteTaskId optional remote task id; when present it must match any bound id
     * @param code online failure/verdict code, when present
     */
    record AsyncFailure(String correlationId, FailureCategory category, String reason, String remoteTaskId,
            String code) {
        public AsyncFailure {
            correlationId = requireNonBlank(correlationId, "correlationId");
            requireNonNull(category, "category");
            reason = requireNonBlank(reason, "reason");
            remoteTaskId = optionalNonBlank(remoteTaskId).orElse(null);
            code = optionalNonBlank(code).orElse(null);
        }

        /**
         * Creates a minimal failure fact.
         *
         * @param correlationId invocation correlation id
         * @param category failure category
         * @param reason failure reason
         */
        public AsyncFailure(String correlationId, FailureCategory category, String reason) {
            this(correlationId, category, reason, null, null);
        }
    }

    /**
     * Controlled per-parent serialization gate shared by input projection and
     * execution entry. A permit must be closed exactly once.
     */
    interface AsyncParentGate {
        /**
         * Acquires the per-parent permit.
         *
         * @param parentTaskId parent task id
         * @return permit that must be closed by its owner
         */
        Permit acquire(String parentTaskId);

        /** Per-parent permit. */
        interface Permit extends AutoCloseable {
            @Override
            void close();
        }
    }

    /**
     * Controlled runtime hooks shared by the executor, continuation and Core
     * handler. The orchestrator implements this interface by delegating to the
     * package-private batch coordinator so cross-package callers never touch the
     * coordinator directly.
     */
    interface AsyncRuntimeHooks {
        /**
         * Shared per-parent serialization gate.
         *
         * @return gate used by input projection and execution entry
         */
        AsyncParentGate parentGate();

        /**
         * Reads the current durable round snapshot for a parent task.
         *
         * @param parentTaskId parent task id
         * @return snapshot, or empty when no batch shadow exists
         */
        Optional<AsyncRoundSnapshot> roundSnapshot(String parentTaskId);

        /**
         * Starts a new execution round and returns the new round token.
         *
         * @param parentTaskId parent task id
         * @param batchId batch id
         * @return new round token, or empty when the shadow is absent
         */
        Optional<String> beginExecutionRound(String parentTaskId, String batchId);

        /**
         * Marks the waiting projection as persisted for the given round.
         *
         * @param parentTaskId parent task id
         * @param batchId batch id
         * @param roundToken round token
         * @return whether the token matched
         */
        boolean markWaitingPersisted(String parentTaskId, String batchId, String roundToken);

        /**
         * Marks the current round as exited and attempts the unique advance.
         *
         * @param parentTaskId parent task id
         * @param batchId batch id
         * @param roundToken round token
         * @return whether the exit was accepted
         */
        boolean markRoundExited(String parentTaskId, String batchId, String roundToken);

        /**
         * Releases a simple pre-claimed resume marker when dispatch cannot proceed.
         *
         * @param parentTaskId parent task id
         * @param batchId batch id
         * @param roundToken current round token
         * @return true when an active claim was released
         */
        boolean releasePreClaimedResume(String parentTaskId, String batchId, String roundToken);

        /**
         * Checks whether a request carries a currently valid pre-claimed resume.
         *
         * @param request continuation request
         * @param batchId batch id
         * @return true when the claim is valid
         */
        boolean isPreClaimedResume(ServeRequest request, String batchId);

        /**
         * Triggers the unique advance for a batch and round token.
         *
         * @param parentTaskId parent task id
         * @param batchId batch id
         * @param roundToken round token
         */
        void tryAdvance(String parentTaskId, String batchId, String roundToken);

        /**
         * Closes a failed async resume attempt: fails the parent Task with the given reason code and keeps the
         * shadow closed to further resume attempts without reopening {@code READY_TO_RESUME}.
         *
         * @param parentTaskId parent task id
         * @param batchId batch id
         * @param roundToken current round token
         * @param reasonCode stable failure reason code (for example {@code RESUME_FAILED})
         * @return {@code true} when the failure was recorded
         */
        default boolean failResume(String parentTaskId, String batchId, String roundToken, String reasonCode) {
            return false;
        }
    }

    /**
     * Immutable snapshot of the durable async round state for one parent task.
     *
     * @param parentTaskId parent task id
     * @param batchId batch id
     * @param state persisted shadow state
     * @param executionRoundId current round token
     * @param isAsyncDelegation whether this batch uses the async state machine
     * @param isResultReady whether durable result/failure/deadline conditions are satisfied
     * @param isRoundExited whether the current round exited
     * @param isWaitingPersisted whether the waiting projection is confirmed persisted
     * @param isResuming whether a resume claim is active
     * @param members member snapshots keyed by toolCallId
     */
    record AsyncRoundSnapshot(String parentTaskId, String batchId, String state, String executionRoundId,
            boolean isAsyncDelegation, boolean isResultReady, boolean isRoundExited, boolean isWaitingPersisted,
            boolean isResuming, Map<String, AsyncMemberSnapshot> members) {
        public AsyncRoundSnapshot {
            members = members == null ? Map.of() : Map.copyOf(members);
        }
    }

    /**
     * Immutable member summary carried by {@link AsyncRoundSnapshot}.
     *
     * @param toolCallId member tool call id
     * @param correlationId current member correlation id
     * @param remoteTaskId bound remote task id
     * @param state member state name
     * @param deadlineMillisEpoch member absolute deadline in epoch milliseconds
     */
    record AsyncMemberSnapshot(String toolCallId, String correlationId, String remoteTaskId, String state,
            long deadlineMillisEpoch) {
    }

    /**
     * Checks whether a parent task is currently waiting for, or actively working
     * on, the given async batch.
     *
     * @param parent parent task
     * @param batchId async batch id
     * @return true when the parent task is bound to the batch
     */
    static boolean parentTaskMatchesBatch(Task parent, String batchId) {
        if (parent == null || parent.status() == null || batchId == null || batchId.isBlank()) {
            return false;
        }
        TaskState state = parent.status().state();
        if (state != TaskState.TASK_STATE_INPUT_REQUIRED && state != TaskState.TASK_STATE_WORKING) {
            return false;
        }
        if (parent.metadata() != null
                && batchId.equals(String.valueOf(parent.metadata().get("runtime.remoteBatchId")))) {
            return true;
        }
        if (parent.status().message() == null || parent.status().message().metadata() == null) {
            return false;
        }
        Map<String, Object> metadata = parent.status().message().metadata();
        if (batchId.equals(String.valueOf(metadata.get("batchId")))
                || batchId.equals(String.valueOf(metadata.get("runtime.remoteBatchId")))) {
            return true;
        }
        return metadata.get("_interrupt") instanceof Map<?, ?> interrupt
                && batchId.equals(String.valueOf(interrupt.get("batchId")));
    }

    /**
     * Validates the common async continuation binding: shadow batch, round token,
     * pre-claimed resume marker, and parent task binding.
     *
     * @param snapshot async round snapshot
     * @param batchId expected batch id
     * @param roundToken expected execution round token
     * @param isPreClaimed whether the request carries a valid pre-claimed resume
     * @param isParentMatches whether the parent task is bound to the batch
     * @return reject business code, or empty when valid
     */
    static String asyncContinuationRejectCode(AsyncRoundSnapshot snapshot, String batchId, String roundToken,
            boolean isPreClaimed, boolean isParentMatches) {
        if (snapshot == null || !snapshot.isAsyncDelegation() || !batchId.equals(snapshot.batchId())) {
            return "REMOTE_BATCH_PARENT_MISMATCH";
        }
        if (roundToken == null || roundToken.isBlank() || !roundToken.equals(snapshot.executionRoundId())) {
            return "REMOTE_BATCH_PARENT_MISMATCH";
        }
        if (!isPreClaimed) {
            return "REMOTE_BATCH_NOT_READY";
        }
        if (!isParentMatches) {
            return "REMOTE_BATCH_PARENT_MISMATCH";
        }
        return "";
    }

    /**
     * Validates targeted member input answers against the async round snapshot.
     *
     * @param snapshot async round snapshot
     * @param toolCallIds targeted tool call ids
     * @param requestedCorrelation resolver returning the request correlation for a tool call id
     * @param shouldRequireRequestedCorrelation whether a blank requested correlation is rejected
     * @return reject business code, or empty when valid
     */
    static String targetedMemberRejectCode(AsyncRoundSnapshot snapshot, Set<String> toolCallIds,
            Function<String, String> requestedCorrelation, boolean shouldRequireRequestedCorrelation) {
        if (toolCallIds == null || toolCallIds.isEmpty()) {
            return "";
        }
        for (String toolCallId : toolCallIds) {
            AsyncMemberSnapshot member = snapshot.members().get(toolCallId);
            if (member == null) {
                return "REMOTE_TOOL_INPUT_TARGET_UNKNOWN";
            }
            if (!"INPUT_REQUIRED".equals(member.state())) {
                return "REMOTE_TOOL_INPUT_STATE_CONFLICT";
            }
            String expected = member.correlationId() == null ? "" : member.correlationId();
            String requested = requestedCorrelation == null ? "" : requestedCorrelation.apply(toolCallId);
            if (requested == null) {
                requested = "";
            }
            if (expected.isBlank()) {
                return "REMOTE_TOOL_INPUT_CORRELATION_MISMATCH";
            }
            if (shouldRequireRequestedCorrelation && requested.isBlank()) {
                return "REMOTE_TOOL_INPUT_CORRELATION_MISMATCH";
            }
            if (!requested.isBlank() && !expected.equals(requested)) {
                return "REMOTE_TOOL_INPUT_CORRELATION_MISMATCH";
            }
        }
        return "";
    }

    /**
     * Validates that a string value is present and not blank.
     *
     * @param value the value to validate
     * @param field the field name used in the error message
     * @return the validated non-blank value
     * @throws IllegalArgumentException when the value is null or blank
     */
    private static String requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value;
    }

    /**
     * Validates that a value is not null.
     *
     * @param value the value to validate
     * @param field the field name used in the error message
     * @param <T> the value type
     * @return the validated non-null value
     * @throws IllegalArgumentException when the value is null
     */
    private static <T> T requireNonNull(T value, String field) {
        if (value == null) {
            throw new IllegalArgumentException(field + " must not be null");
        }
        return value;
    }

    /**
     * Normalizes an optional string by dropping null and blank values.
     *
     * @param value the optional string value
     * @return the value when non-blank, otherwise empty
     */
    private static Optional<String> optionalNonBlank(String value) {
        return value == null || value.isBlank() ? Optional.empty() : Optional.of(value);
    }
}
