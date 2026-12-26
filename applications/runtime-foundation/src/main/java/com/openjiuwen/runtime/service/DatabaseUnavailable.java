/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

/**
 * Port of service/errors.py (DatabaseUnavailable): The request requires a database handler that is not configured.
 * Default code {@code database_unavailable} via {@link ErrorCode#DATABASE_UNAVAILABLE}.
 *
 * @since 2026-12-18
 */
public class DatabaseUnavailable extends FrameworkError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error with the default code.
     *
     * @param message error message
     */
    public DatabaseUnavailable(String message) {
        super(message, ErrorCode.DATABASE_UNAVAILABLE);
    }

    /**
     * Creates the error with an explicit code (Python {@code code=} keyword).
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     */
    public DatabaseUnavailable(String message, String code) {
        super(message, code == null ? ErrorCode.DATABASE_UNAVAILABLE : code);
    }

    /**
     * Creates the error with the default code and a cause.
     *
     * @param message error message
     * @param cause original exception
     */
    public DatabaseUnavailable(String message, Throwable cause) {
        super(message, ErrorCode.DATABASE_UNAVAILABLE, cause);
    }

    /**
     * Creates the error with an explicit code and a cause.
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     * @param cause original exception
     */
    public DatabaseUnavailable(String message, String code, Throwable cause) {
        super(message, code == null ? ErrorCode.DATABASE_UNAVAILABLE : code, cause);
    }
}
