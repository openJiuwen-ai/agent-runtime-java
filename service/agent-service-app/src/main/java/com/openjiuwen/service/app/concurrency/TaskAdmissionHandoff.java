/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.concurrency;

import org.a2aproject.sdk.server.ServerCallContext;

import java.util.Optional;

/**
 * Adapter-visible admission handoff contract exposed by {@code agent-service-app}.
 *
 * <p>This is the only admission seam the bus-consumer adapter depends on. It supports
 * acquiring a real pre-poll permit, checking whether quota gating is active for a scope,
 * and binding a dispatched request to an internal execution ticket plus one-shot execution
 * signal without exposing internal ticket types.</p>
 *
 * @since 0.1.6
 */
public interface TaskAdmissionHandoff {
    /** Poll/response loop scope used to decide whether quota gating is active. */
    enum Scope {
        REQUEST,
        RESPONSE
    }

    /**
     * Request execution context carrying the A2A SDK call context state map.
     *
     * @param callContext SDK call context for the dispatched request
     */
    record ExecutionContext(ServerCallContext callContext) {
    }

    /**
     * Returns whether quota gating is active for the given scope.
     *
     * @param scope request or response loop scope
     * @return {@code true} when the loop must acquire a permit before polling
     */
    boolean isEnabled(Scope scope);

    /**
     * Attempts to acquire a real admission permit for a poll/response scope.
     *
     * @param scope request or response loop scope
     * @return a current {@link PollTicket} when a permit was acquired; empty when gating is
     *         disabled or no slot is currently available
     */
    Optional<PollTicket> tryAcquireForPoll(Scope scope);

    /**
     * Binds a dispatched request execution to the pre-acquired permit and one-shot signal.
     *
     * <p>When a ticket is supplied, the old {@link PollTicket} becomes invalid and an internal
     * execution ticket is stored in the call context. When quota gating is disabled for the
     * request scope (for example {@code max-concurrent-tasks=-1} or no gate), a missing ticket
     * is accepted and only the signal is bound. A finite gated request without a ticket fails
     * binding.</p>
     *
     * @param ticketOrNull current poll ticket, or empty for the no-permit path
     * @param context request execution context
     * @param executionSignal one-shot signal completed by the executor
     * @return {@code true} when binding succeeded; {@code false} means the caller must close
     *         any still-current ticket and must not dispatch or wait for the signal
     */
    boolean bindRequestExecution(Optional<PollTicket> ticketOrNull, ExecutionContext context,
            RequestExecutionSignal executionSignal);

    /**
     * Atomically removes a bound-but-unstarted execution ticket from the call context and
     * abandons it when it is still owned by that execution handle.
     *
     * <p>Used by the adapter when synchronous dispatch fails after binding but before the
     * executor takes the ticket. Idempotent: returns {@code false} when the executor already
     * adopted/abandoned the ticket or no ticket is present.</p>
     *
     * @param context request execution context
     * @return {@code true} when a current pre-start execution ticket was abandoned
     */
    boolean abandonUnstartedRequest(ExecutionContext context);
}
