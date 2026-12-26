/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

/**
 * Port of agent_runtime/errors.py (StateUnavailable).
 *
 * <p>Connection-level failure of Redis/DB (translated in the handler layer, see the handlers' infra
 * exception list). HTTP 503, retryable.
 *
 * @since 2026-12-18
 */
public class StateUnavailable extends AgentRuntimeError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error without a retry interval.
     *
     * @param message error message
     */
    public StateUnavailable(String message) {
        this(message, null, null);
    }

    /**
     * Creates the error.
     *
     * @param message error message
     * @param retryAfter suggested retry interval in seconds, {@code null} for none
     */
    public StateUnavailable(String message, Integer retryAfter) {
        this(message, retryAfter, null);
    }

    /**
     * Creates the error with a cause (Python {@code raise ... from exc}).
     *
     * @param message error message
     * @param retryAfter suggested retry interval in seconds, {@code null} for none
     * @param cause original exception, may be {@code null}
     */
    public StateUnavailable(String message, Integer retryAfter, Throwable cause) {
        super(message, ErrorCode.STATE_UNAVAILABLE, retryAfter, cause);
    }
}
