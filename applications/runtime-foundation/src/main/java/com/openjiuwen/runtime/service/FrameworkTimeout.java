/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

/**
 * Port of service/errors.py (FrameworkTimeout): Handler timeout.
 * Default code {@code timeout} via {@link ErrorCode#TIMEOUT}.
 *
 * @since 2026-12-18
 */
public class FrameworkTimeout extends FrameworkError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error with the default code.
     *
     * @param message error message
     */
    public FrameworkTimeout(String message) {
        super(message, ErrorCode.TIMEOUT);
    }

    /**
     * Creates the error with an explicit code (Python {@code code=} keyword).
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     */
    public FrameworkTimeout(String message, String code) {
        super(message, code == null ? ErrorCode.TIMEOUT : code);
    }

    /**
     * Creates the error with the default code and a cause.
     *
     * @param message error message
     * @param cause original exception
     */
    public FrameworkTimeout(String message, Throwable cause) {
        super(message, ErrorCode.TIMEOUT, cause);
    }

    /**
     * Creates the error with an explicit code and a cause.
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     * @param cause original exception
     */
    public FrameworkTimeout(String message, String code, Throwable cause) {
        super(message, code == null ? ErrorCode.TIMEOUT : code, cause);
    }
}
