/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

/**
 * Port of service/errors.py (LockLost): The lock was lost while renewing (taken over by someone else or expired).
 * Default code {@code locked} via {@link ErrorCode#LOCKED}.
 *
 * @since 2026-12-18
 */
public class LockLost extends FrameworkError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error with the default code.
     *
     * @param message error message
     */
    public LockLost(String message) {
        super(message, ErrorCode.LOCKED);
    }

    /**
     * Creates the error with an explicit code (Python {@code code=} keyword).
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     */
    public LockLost(String message, String code) {
        super(message, code == null ? ErrorCode.LOCKED : code);
    }

    /**
     * Creates the error with the default code and a cause.
     *
     * @param message error message
     * @param cause original exception
     */
    public LockLost(String message, Throwable cause) {
        super(message, ErrorCode.LOCKED, cause);
    }

    /**
     * Creates the error with an explicit code and a cause.
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     * @param cause original exception
     */
    public LockLost(String message, String code, Throwable cause) {
        super(message, code == null ? ErrorCode.LOCKED : code, cause);
    }
}
