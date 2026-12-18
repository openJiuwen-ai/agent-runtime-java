/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

/**
 * Port of service/errors.py (LockBackendUnavailable): The lock backend is not configured or lacks a capability
 * the request declared.
 * Default code {@code lock_backend_unavailable} via {@link ErrorCode#LOCK_BACKEND_UNAVAILABLE}.
 *
 * @since 2026-12-18
 */
public class LockBackendUnavailable extends FrameworkError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error with the default code.
     *
     * @param message error message
     */
    public LockBackendUnavailable(String message) {
        super(message, ErrorCode.LOCK_BACKEND_UNAVAILABLE);
    }

    /**
     * Creates the error with an explicit code (Python {@code code=} keyword).
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     */
    public LockBackendUnavailable(String message, String code) {
        super(message, code == null ? ErrorCode.LOCK_BACKEND_UNAVAILABLE : code);
    }

    /**
     * Creates the error with the default code and a cause.
     *
     * @param message error message
     * @param cause original exception
     */
    public LockBackendUnavailable(String message, Throwable cause) {
        super(message, ErrorCode.LOCK_BACKEND_UNAVAILABLE, cause);
    }

    /**
     * Creates the error with an explicit code and a cause.
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     * @param cause original exception
     */
    public LockBackendUnavailable(String message, String code, Throwable cause) {
        super(message, code == null ? ErrorCode.LOCK_BACKEND_UNAVAILABLE : code, cause);
    }
}
