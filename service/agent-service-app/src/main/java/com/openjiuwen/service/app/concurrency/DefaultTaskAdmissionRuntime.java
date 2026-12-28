/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.concurrency;

import com.openjiuwen.service.spec.concurrency.TaskAdmissionListener;

import org.a2aproject.sdk.server.ServerCallContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * Default app-internal admission runtime. Created and wired explicitly by
 * {@code AdmissionReleaseCoordinator}; never registered as a Spring bean and never exposed
 * to adapter modules.
 *
 * @since 0.1.6
 */
public final class DefaultTaskAdmissionRuntime implements TaskAdmissionRuntime {
    private static final Logger log = LoggerFactory.getLogger(DefaultTaskAdmissionRuntime.class);

    private final BooleanSupplier permitAcquire;
    private final Runnable permitRelease;
    private final LeaseRegistrar leaseRegistrar;

    /**
     * Creates the runtime with coordinator-supplied permit and lease operations.
     *
     * @param permitAcquire non-blocking permit acquisition operation
     * @param permitRelease permit count release operation for unused tickets
     * @param leaseRegistrar round lease registration operation
     */
    public DefaultTaskAdmissionRuntime(BooleanSupplier permitAcquire, Runnable permitRelease,
            LeaseRegistrar leaseRegistrar) {
        this.permitAcquire = permitAcquire;
        this.permitRelease = permitRelease;
        this.leaseRegistrar = leaseRegistrar;
    }

    /**
     * Acquires a poll ticket when the underlying gate has a free slot.
     *
     * @return a new current poll ticket; empty when no permit is available
     */
    public Optional<PollTicket> acquirePollTicket() {
        if (permitAcquire == null || !permitAcquire.getAsBoolean()) {
            return Optional.empty();
        }
        DefaultAdmissionTicket ticket = new DefaultAdmissionTicket(permitRelease);
        return Optional.of(ticket.pollTicket());
    }

    /**
     * Binds a dispatched request execution to an internal execution ticket and signal.
     *
     * @param ticketOrNull current poll ticket, or empty for the no-permit path
     * @param context request execution context
     * @param executionSignal one-shot signal
     * @param isTicketRequired whether the request scope is quota-gated and therefore requires a ticket
     * @return {@code true} when binding succeeded
     */
    public boolean bindRequestExecution(Optional<PollTicket> ticketOrNull,
            TaskAdmissionHandoff.ExecutionContext context, RequestExecutionSignal executionSignal,
            boolean isTicketRequired) {
        if (context == null || context.callContext() == null || executionSignal == null) {
            return false;
        }
        Map<String, Object> state = context.callContext().getState();
        if (state == null) {
            return false;
        }
        Optional<PollTicket> ticket = Objects.requireNonNullElse(ticketOrNull, Optional.empty());
        synchronized (state) {
            if (state.containsKey(AdmissionContextKeys.EXECUTION_TICKET)
                    || state.containsKey(AdmissionContextKeys.EXECUTION_SIGNAL)) {
                log.warn("[CONCURRENCY] request_bind_rejected reason=\"context already carries admission state\"");
                return false;
            }
            if (ticket.isPresent()) {
                Optional<ExecutionTicket> executionTicket = bindPollTicket(ticket.get());
                if (executionTicket.isEmpty()) {
                    return false;
                }
                state.put(AdmissionContextKeys.EXECUTION_TICKET, executionTicket.get());
                state.put(AdmissionContextKeys.EXECUTION_SIGNAL, executionSignal);
                return true;
            }
            if (isTicketRequired) {
                log.warn("[CONCURRENCY] request_bind_rejected reason=\"quota-gated request requires a poll ticket\"");
                return false;
            }
            state.put(AdmissionContextKeys.EXECUTION_SIGNAL, executionSignal);
            return true;
        }
    }

    /**
     * Atomically removes a bound-but-unstarted execution ticket/signal from the call context
     * and abandons the ticket when still pre-start owned.
     *
     * @param context request execution context
     * @return true when a current execution ticket was abandoned
     */
    public boolean abandonUnstartedRequest(TaskAdmissionHandoff.ExecutionContext context) {
        if (context == null || context.callContext() == null) {
            return false;
        }
        Map<String, Object> state = context.callContext().getState();
        if (state == null) {
            return false;
        }
        ExecutionTicket ticket = null;
        synchronized (state) {
            Object rawTicket = state.remove(AdmissionContextKeys.EXECUTION_TICKET);
            state.remove(AdmissionContextKeys.EXECUTION_SIGNAL);
            if (rawTicket instanceof ExecutionTicket executionTicket) {
                ticket = executionTicket;
            }
        }
        return ticket != null && ticket.abandonBeforeStart();
    }

    @Override
    public Optional<ExecutionTicket> bindRecoveryExecution(PollTicket ticketOrNull, RecoveryContext context) {
        if (ticketOrNull == null || context == null || context.callContext() == null) {
            return Optional.empty();
        }
        Map<String, Object> state = context.callContext().getState();
        if (state == null) {
            return Optional.empty();
        }
        synchronized (state) {
            if (state.containsKey(AdmissionContextKeys.EXECUTION_TICKET)) {
                log.warn("[CONCURRENCY] recovery_bind_rejected reason=\"context already carries execution ticket\"");
                return Optional.empty();
            }
            Optional<ExecutionTicket> executionTicket = bindPollTicket(ticketOrNull);
            if (executionTicket.isEmpty()) {
                return Optional.empty();
            }
            state.put(AdmissionContextKeys.EXECUTION_TICKET, executionTicket.get());
            return executionTicket;
        }
    }

    @Override
    public Optional<ExecutionAdmission> takeover(ExecutionTicket ticket, ExecutionIdentity identity,
            TaskAdmissionListener listener) {
        if (ticket == null || identity == null) {
            return Optional.empty();
        }
        if (!(ticket instanceof DefaultAdmissionTicket.ExecutionHandle handle)) {
            log.warn("[CONCURRENCY] takeover_rejected reason=\"unknown execution ticket implementation\"");
            return Optional.empty();
        }
        DefaultAdmissionTicket owner = handle.owner();
        synchronized (owner) {
            if (!owner.isCurrentExecution(handle)) {
                log.warn("[CONCURRENCY] takeover_rejected reason=\"execution ticket is not current\"");
                return Optional.empty();
            }
            Optional<LeaseHandle> lease = leaseRegistrar == null ? Optional.empty()
                    : leaseRegistrar.register(identity.taskId(), identity.conversationId(), listener);
            if (lease.isEmpty()) {
                log.warn("[CONCURRENCY] takeover_rejected reason=\"round lease registration returned empty\"");
                return Optional.empty();
            }
            if (!owner.markAdopted(handle)) {
                // Defensive: owner is locked, but never leak a registered lease if adoption fails.
                lease.get().releaseBeforeStart();
                return Optional.empty();
            }
            return Optional.of(new AdoptedExecutionAdmission(identity, lease.get()));
        }
    }

    @Override
    public Optional<ExecutionTicket> takeExecutionTicket(ServerCallContext callContext) {
        Optional<Object> value = takeStateValue(callContext, AdmissionContextKeys.EXECUTION_TICKET);
        if (value.isEmpty()) {
            return Optional.empty();
        }
        if (value.get() instanceof ExecutionTicket ticket) {
            return Optional.of(ticket);
        }
        log.warn("[CONCURRENCY] execution_ticket_state_invalid type={}", value.get().getClass().getName());
        return Optional.empty();
    }

    @Override
    public Optional<RequestExecutionSignal> takeExecutionSignal(ServerCallContext callContext) {
        Optional<Object> value = takeStateValue(callContext, AdmissionContextKeys.EXECUTION_SIGNAL);
        if (value.isEmpty()) {
            return Optional.empty();
        }
        if (value.get() instanceof RequestExecutionSignal signal) {
            return Optional.of(signal);
        }
        log.warn("[CONCURRENCY] execution_signal_state_invalid type={}", value.get().getClass().getName());
        return Optional.empty();
    }

    private static Optional<ExecutionTicket> bindPollTicket(PollTicket pollTicket) {
        if (!(pollTicket instanceof DefaultAdmissionTicket.PollHandle handle)) {
            log.warn("[CONCURRENCY] bind_rejected reason=\"unknown poll ticket implementation\"");
            return Optional.empty();
        }
        return handle.owner().bindToExecution();
    }

    private static Optional<Object> takeStateValue(ServerCallContext callContext, String key) {
        if (callContext == null) {
            return Optional.empty();
        }
        Map<String, Object> state = callContext.getState();
        if (state == null) {
            return Optional.empty();
        }
        synchronized (state) {
            return Optional.ofNullable(state.remove(key));
        }
    }

    private static final class AdoptedExecutionAdmission implements ExecutionAdmission {
        private final ExecutionIdentity identity;
        private final LeaseHandle lease;

        private AdoptedExecutionAdmission(ExecutionIdentity identity, LeaseHandle lease) {
            this.identity = Objects.requireNonNull(identity);
            this.lease = Objects.requireNonNull(lease);
        }

        @Override
        public String taskId() {
            return identity.taskId();
        }

        @Override
        public String conversationId() {
            return identity.conversationId();
        }

        @Override
        public String attemptId() {
            return identity.attemptId();
        }

        @Override
        public void completeRound() {
            lease.completeRound();
        }

        @Override
        public void releaseBeforeStart() {
            lease.releaseBeforeStart();
        }
    }

    /** Lease registration callback supplied by the admission-release coordinator. */
    @FunctionalInterface
    public interface LeaseRegistrar {
        /**
         * Registers a round lease for the given task and conversation.
         *
         * @param taskId task identifier
         * @param conversationId conversation identifier
         * @param listener admission listener paired with the round
         * @return registered lease handle, or empty when registration failed
         */
        Optional<LeaseHandle> register(String taskId, String conversationId, TaskAdmissionListener listener);
    }

    /** Internal lease handle preserving the original coordinator release handle. */
    public interface LeaseHandle {
        /**
         * Completes the round through the original coordinator release handle.
         */
        void completeRound();

        /**
         * Releases a pre-start round through the original coordinator release handle.
         */
        void releaseBeforeStart();
    }
}
