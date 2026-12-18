/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

/**
 * Port of service/errors.py (IdempotentConflict): Idempotency conflict: duplicate request_id with mode=reject.
 * Default code {@code idempotent} via {@link ErrorCode#IDEMPOTENT}.
 *
 * @since 2026-12-18
 */
public class IdempotentConflict extends FrameworkError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error with the default code.
     *
     * @param message error message
     */
    public IdempotentConflict(String message) {
        super(message, ErrorCode.IDEMPOTENT);
    }

    /**
     * Creates the error with an explicit code (Python {@code code=} keyword).
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     */
    public IdempotentConflict(String message, String code) {
        super(message, code == null ? ErrorCode.IDEMPOTENT : code);
    }

    /**
     * Creates the error with the default code and a cause.
     *
     * @param message error message
     * @param cause original exception
     */
    public IdempotentConflict(String message, Throwable cause) {
        super(message, ErrorCode.IDEMPOTENT, cause);
    }

    /**
     * Creates the error with an explicit code and a cause.
     *
     * @param message error message
     * @param code error code, {@code null} for the default
     * @param cause original exception
     */
    public IdempotentConflict(String message, String code, Throwable cause) {
        super(message, code == null ? ErrorCode.IDEMPOTENT : code, cause);
    }
}
