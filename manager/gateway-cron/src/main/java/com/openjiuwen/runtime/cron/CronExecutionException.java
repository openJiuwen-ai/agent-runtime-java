/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

/**
 * Raised by {@link CronExecutionClient} implementations when a session
 * cannot be opened or the agent run fails at the transport layer.
 *
 * @since 0.1.5
 */
public class CronExecutionException extends RuntimeException {
    /** Code used when a client does not name one; mirrors Python's generic failure code. */
    public static final String DEFAULT_CODE = "EXECUTION_ERROR";

    private static final long serialVersionUID = 1L;

    private final String code;

    /**
     * Creates an execution exception.
     *
     * @param message failure description
     */
    public CronExecutionException(String message) {
        this(message, DEFAULT_CODE);
    }

    /**
     * Creates an execution exception.
     *
     * @param message failure description
     * @param cause underlying cause
     */
    public CronExecutionException(String message, Throwable cause) {
        this(message, cause, DEFAULT_CODE);
    }

    /**
     * Creates an execution exception with a protocol error code.
     *
     * @param message failure description
     * @param code error code such as {@code SESSION_BUSY} or {@code DELETE_FAILED}
     */
    public CronExecutionException(String message, String code) {
        super(message);
        this.code = code == null || code.isBlank() ? DEFAULT_CODE : code;
    }

    /**
     * Creates an execution exception with a protocol error code and a cause.
     *
     * @param message failure description
     * @param cause underlying cause
     * @param code error code
     */
    public CronExecutionException(String message, Throwable cause, String code) {
        super(message, cause);
        this.code = code == null || code.isBlank() ? DEFAULT_CODE : code;
    }

    /**
     * Returns the protocol error code of the failure.
     *
     * @return error code
     */
    public String getCode() {
        return code;
    }
}
