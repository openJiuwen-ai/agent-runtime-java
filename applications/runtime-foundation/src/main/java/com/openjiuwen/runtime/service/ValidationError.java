/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

/**
 * Port of service/errors.py (ValidationError): Request validation failed.
 * Default code {@code validation} via {@link ErrorCode#VALIDATION}.
 *
 * @since 2026-12-18
 */
public class ValidationError extends FrameworkError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error with the default code.
     *
     * @param message error message
     */
    public ValidationError(String message) {
        super(message, ErrorCode.VALIDATION);
    }

    /**
     * Creates the error with an explicit code (Python {@code code=} keyword).
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     */
    public ValidationError(String message, String code) {
        super(message, code == null ? ErrorCode.VALIDATION : code);
    }

    /**
     * Creates the error with the default code and a cause.
     *
     * @param message error message
     * @param cause original exception
     */
    public ValidationError(String message, Throwable cause) {
        super(message, ErrorCode.VALIDATION, cause);
    }

    /**
     * Creates the error with an explicit code and a cause.
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     * @param cause original exception
     */
    public ValidationError(String message, String code, Throwable cause) {
        super(message, code == null ? ErrorCode.VALIDATION : code, cause);
    }
}
