/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.concurrency;

import com.openjiuwen.service.spec.concurrency.TaskAdmissionListener;

import org.a2aproject.sdk.server.ServerCallContext;

import java.util.Optional;

/**
 * App-internal admission runtime used by executor, continuation, and coordinator/intake
 * implementations. This type is never registered as a Spring bean and is not part of the
 * adapter-visible contract.
 *
 * @since 0.1.6
 */
public interface TaskAdmissionRuntime {
    /**
     * Recovery context used to bind an execution ticket for a parent recovery attempt.
     */
    record RecoveryContext(ServerCallContext callContext, String parentTaskId, String batchId, String roundToken,
            String recoveryClaimId) {
    }

    /**
     * Identity of an execution round adopted by the executor.
     */
    record ExecutionIdentity(String taskId, String conversationId, String attemptId) {
    }

    /**
     * Adopted round admission backed by the original release lease handle.
     */
    interface ExecutionAdmission {
        /**
         * Returns the task identifier of the adopted round.
         *
         * @return task identifier
         */
        String taskId();

        /**
         * Returns the conversation identifier of the adopted round.
         *
         * @return conversation identifier
         */
        String conversationId();

        /**
         * Returns the attempt identifier of the adopted round.
         *
         * @return attempt identifier
         */
        String attemptId();

        /**
         * Completes the adopted round through its original release lease.
         */
        void completeRound();

        /**
         * Releases the adopted round before start through its original release lease.
         */
        void releaseBeforeStart();
    }

    /**
     * Transfers a response/recovery poll ticket into an app-internal execution ticket stored
     * in the recovery call context.
     *
     * <p>A {@code null} ticket is the no-permit success path (unlimited/no gate): callers must
     * branch on input nullness rather than treating an empty return as a binding failure.
     * An empty return for a non-null ticket means the ticket was invalid or context binding
     * failed and must not dispatch under a finite quota.</p>
     *
     * @param ticketOrNull current poll ticket, or {@code null} for the no-permit path
     * @param context recovery context carrying the call context
     * @return the bound execution ticket; empty when no ticket was supplied or binding failed
     */
    Optional<ExecutionTicket> bindRecoveryExecution(PollTicket ticketOrNull, RecoveryContext context);

    /**
     * Adopts an execution ticket into a round lease on the final normal-start success point.
     *
     * @param ticket execution ticket read from the call context
     * @param identity execution round identity
     * @param listener admission listener paired with this round
     * @return the adopted admission backed by the original lease handle; empty when takeover
     *         failed (for example invalid ticket or lease registration returned empty)
     */
    Optional<ExecutionAdmission> takeover(ExecutionTicket ticket, ExecutionIdentity identity,
            TaskAdmissionListener listener);

    /**
     * Atomically removes and returns the execution ticket stored in the call context.
     *
     * @param callContext SDK call context; may be {@code null}
     * @return the removed execution ticket, if present
     */
    Optional<ExecutionTicket> takeExecutionTicket(ServerCallContext callContext);

    /**
     * Atomically removes and returns the execution signal stored in the call context.
     *
     * @param callContext SDK call context; may be {@code null}
     * @return the removed execution signal, if present
     */
    Optional<RequestExecutionSignal> takeExecutionSignal(ServerCallContext callContext);

    /**
     * Reads and removes a bound execution ticket directly from the SDK call context state.
     * Used by legacy executor constructors that do not hold the internal admission runtime.
     *
     * @param callContext SDK call context; may be {@code null}
     * @return the removed execution ticket, if present
     */
    static Optional<ExecutionTicket> takeExecutionTicketFromContext(ServerCallContext callContext) {
        return takeContextValue(callContext, AdmissionContextKeys.EXECUTION_TICKET)
                .filter(ExecutionTicket.class::isInstance)
                .map(ExecutionTicket.class::cast);
    }

    /**
     * Reads and removes a bound request execution signal directly from the SDK call context state.
     * Used by legacy executor constructors that do not hold the internal admission runtime.
     *
     * @param callContext SDK call context; may be {@code null}
     * @return the removed execution signal, if present
     */
    static Optional<RequestExecutionSignal> takeExecutionSignalFromContext(ServerCallContext callContext) {
        return takeContextValue(callContext, AdmissionContextKeys.EXECUTION_SIGNAL)
                .filter(RequestExecutionSignal.class::isInstance)
                .map(RequestExecutionSignal.class::cast);
    }

    /**
     * Atomically removes a context state value from the SDK call context.
     *
     * @param callContext SDK call context; may be {@code null}
     * @param key state key to remove
     * @return the removed value, if present
     */
    private static Optional<Object> takeContextValue(ServerCallContext callContext, String key) {
        if (callContext == null) {
            return Optional.empty();
        }
        var state = callContext.getState();
        if (state == null) {
            return Optional.empty();
        }
        synchronized (state) {
            return Optional.ofNullable(state.remove(key));
        }
    }
}
