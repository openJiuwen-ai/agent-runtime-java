/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

/**
 * Port of manager_server/security/jwt_verify.py.
 *
 * <p>Stands in for PyJWT's {@code jwt.InvalidTokenError} / {@code jwt.PyJWTError} family raised by
 * {@code decode_token}: the token is malformed, has a bad signature, or fails a claim check. Callers map
 * it to HTTP 401 {@code unauthorized}.
 *
 * @since 2026-12-18
 */
public class InvalidTokenError extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message reason
     */
    public InvalidTokenError(String message) {
        super(message);
    }

    /**
     * Creates the error with a cause.
     *
     * @param message reason
     * @param cause cause
     */
    public InvalidTokenError(String message, Throwable cause) {
        super(message, cause);
    }
}
