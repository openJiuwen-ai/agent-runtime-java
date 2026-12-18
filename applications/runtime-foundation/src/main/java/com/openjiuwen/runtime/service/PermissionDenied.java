/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

/**
 * Port of service/errors.py (PermissionDenied): The caller or service identity lacks permission for an operation.
 * Default code {@code forbidden} via {@link ErrorCode#FORBIDDEN}.
 *
 * @since 2026-12-18
 */
public class PermissionDenied extends FrameworkError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error with the default code.
     *
     * @param message error message
     */
    public PermissionDenied(String message) {
        super(message, ErrorCode.FORBIDDEN);
    }

    /**
     * Creates the error with an explicit code (Python {@code code=} keyword).
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     */
    public PermissionDenied(String message, String code) {
        super(message, code == null ? ErrorCode.FORBIDDEN : code);
    }

    /**
     * Creates the error with the default code and a cause.
     *
     * @param message error message
     * @param cause original exception
     */
    public PermissionDenied(String message, Throwable cause) {
        super(message, ErrorCode.FORBIDDEN, cause);
    }

    /**
     * Creates the error with an explicit code and a cause.
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     * @param cause original exception
     */
    public PermissionDenied(String message, String code, Throwable cause) {
        super(message, code == null ? ErrorCode.FORBIDDEN : code, cause);
    }
}
