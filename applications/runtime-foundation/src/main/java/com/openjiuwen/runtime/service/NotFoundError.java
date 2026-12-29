/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

/**
 * Port of service/errors.py (NotFoundError): Resource or route not found.
 * Default code {@code not_found} via {@link ErrorCode#NOT_FOUND}.
 *
 * @since 2026-12-18
 */
public class NotFoundError extends FrameworkError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error with the default code.
     *
     * @param message error message
     */
    public NotFoundError(String message) {
        super(message, ErrorCode.NOT_FOUND);
    }

    /**
     * Creates the error with an explicit code (Python {@code code=} keyword).
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     */
    public NotFoundError(String message, String code) {
        super(message, code == null ? ErrorCode.NOT_FOUND : code);
    }

    /**
     * Creates the error with the default code and a cause.
     *
     * @param message error message
     * @param cause original exception
     */
    public NotFoundError(String message, Throwable cause) {
        super(message, ErrorCode.NOT_FOUND, cause);
    }

    /**
     * Creates the error with an explicit code and a cause.
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     * @param cause original exception
     */
    public NotFoundError(String message, String code, Throwable cause) {
        super(message, code == null ? ErrorCode.NOT_FOUND : code, cause);
    }
}
