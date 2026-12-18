/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

/**
 * Port of agent_runtime/errors.py (NoPodAvailable).
 *
 * <p>No pod available: acquire failed (capped or deploy failed). HTTP 503.
 *
 * @since 2026-12-18
 */
public class NoPodAvailable extends AgentRuntimeError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error without a retry interval.
     *
     * @param message error message
     */
    public NoPodAvailable(String message) {
        this(message, null, null);
    }

    /**
     * Creates the error.
     *
     * @param message error message
     * @param retryAfter suggested retry interval in seconds, {@code null} for none
     */
    public NoPodAvailable(String message, Integer retryAfter) {
        this(message, retryAfter, null);
    }

    /**
     * Creates the error with a cause (Python {@code raise ... from exc}).
     *
     * @param message error message
     * @param retryAfter suggested retry interval in seconds, {@code null} for none
     * @param cause original exception, may be {@code null}
     */
    public NoPodAvailable(String message, Integer retryAfter, Throwable cause) {
        super(message, ErrorCode.NO_POD_AVAILABLE, retryAfter, cause);
    }
}
