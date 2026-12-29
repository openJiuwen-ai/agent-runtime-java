/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

/**
 * Port of agent_runtime/errors.py (ConfigSyncBusy).
 *
 * <p>The previous configuration hot update has not finished. HTTP 409.
 *
 * @since 2026-12-18
 */
public class ConfigSyncBusy extends AgentRuntimeError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error without a retry interval.
     *
     * @param message error message
     */
    public ConfigSyncBusy(String message) {
        this(message, null, null);
    }

    /**
     * Creates the error.
     *
     * @param message error message
     * @param retryAfter suggested retry interval in seconds, {@code null} for none
     */
    public ConfigSyncBusy(String message, Integer retryAfter) {
        this(message, retryAfter, null);
    }

    /**
     * Creates the error with a cause (Python {@code raise ... from exc}).
     *
     * @param message error message
     * @param retryAfter suggested retry interval in seconds, {@code null} for none
     * @param cause original exception, may be {@code null}
     */
    public ConfigSyncBusy(String message, Integer retryAfter, Throwable cause) {
        super(message, ErrorCode.CONFIG_SYNC_BUSY, retryAfter, cause);
    }
}
