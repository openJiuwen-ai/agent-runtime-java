/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

/**
 * Port of service/errors.py (DeadlineExceeded): The absolute request deadline has elapsed.
 * Default code {@code deadline_exceeded} via {@link ErrorCode#DEADLINE_EXCEEDED}.
 *
 * @since 2026-12-18
 */
public class DeadlineExceeded extends FrameworkError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error with the default code.
     *
     * @param message error message
     */
    public DeadlineExceeded(String message) {
        super(message, ErrorCode.DEADLINE_EXCEEDED);
    }

    /**
     * Creates the error with an explicit code (Python {@code code=} keyword).
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     */
    public DeadlineExceeded(String message, String code) {
        super(message, code == null ? ErrorCode.DEADLINE_EXCEEDED : code);
    }

    /**
     * Creates the error with the default code and a cause.
     *
     * @param message error message
     * @param cause original exception
     */
    public DeadlineExceeded(String message, Throwable cause) {
        super(message, ErrorCode.DEADLINE_EXCEEDED, cause);
    }

    /**
     * Creates the error with an explicit code and a cause.
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     * @param cause original exception
     */
    public DeadlineExceeded(String message, String code, Throwable cause) {
        super(message, code == null ? ErrorCode.DEADLINE_EXCEEDED : code, cause);
    }
}
