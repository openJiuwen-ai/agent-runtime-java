/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

/**
 * Port of service/errors.py (Interrupted): Request processing was interrupted explicitly.
 * Default code {@code interrupted} via {@link ErrorCode#INTERRUPTED}.
 *
 * @since 2026-12-18
 */
public class Interrupted extends FrameworkError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error with the default code.
     *
     * @param message error message
     */
    public Interrupted(String message) {
        super(message, ErrorCode.INTERRUPTED);
    }

    /**
     * Creates the error with an explicit code (Python {@code code=} keyword).
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     */
    public Interrupted(String message, String code) {
        super(message, code == null ? ErrorCode.INTERRUPTED : code);
    }

    /**
     * Creates the error with the default code and a cause.
     *
     * @param message error message
     * @param cause original exception
     */
    public Interrupted(String message, Throwable cause) {
        super(message, ErrorCode.INTERRUPTED, cause);
    }

    /**
     * Creates the error with an explicit code and a cause.
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     * @param cause original exception
     */
    public Interrupted(String message, String code, Throwable cause) {
        super(message, code == null ? ErrorCode.INTERRUPTED : code, cause);
    }
}
