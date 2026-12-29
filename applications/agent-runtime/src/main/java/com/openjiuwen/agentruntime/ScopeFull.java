/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

/**
 * Port of agent_runtime/errors.py (ScopeFull).
 *
 * <p>Scope is full (gate: scope_concurrency or the max_pods x pod_concurrency budget).
 *
 * <p>Scenario F fast-fail (2026-09): no queueing, no subscription; an immediate 503 with
 * {@code retry_after}. Back-pressure is the gateway's responsibility (the exponential back-off contract of SM
 * design section 8.3 is unchanged). Bounded waiting was removed entirely, see
 * .agents/agent-docs/features/2026-09-scope-full-fastfail.md.
 *
 * @since 2026-12-18
 */
public class ScopeFull extends AgentRuntimeError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error without a retry interval.
     *
     * @param message error message
     */
    public ScopeFull(String message) {
        this(message, null, null);
    }

    /**
     * Creates the error.
     *
     * @param message error message
     * @param retryAfter suggested retry interval in seconds, {@code null} for none
     */
    public ScopeFull(String message, Integer retryAfter) {
        this(message, retryAfter, null);
    }

    /**
     * Creates the error with a cause (Python {@code raise ... from exc}).
     *
     * @param message error message
     * @param retryAfter suggested retry interval in seconds, {@code null} for none
     * @param cause original exception, may be {@code null}
     */
    public ScopeFull(String message, Integer retryAfter, Throwable cause) {
        super(message, ErrorCode.SCOPE_FULL, retryAfter, cause);
    }
}
