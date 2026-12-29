/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.security;

/**
 * Port of identity_center/security/tokens.py (the {@code jwt.PyJWTError} family raised by
 * {@code decode_access_token}).
 *
 * <p>Thrown by {@link Tokens#decodeAccessToken(String)} for every validation failure PyJWT reports
 * (malformed token, disallowed algorithm, bad signature, missing required claim, expired, wrong audience or
 * issuer). The message is the PyJWT message; {@link #kind()} is the PyJWT exception class name
 * (for example {@code ExpiredSignatureError}), so callers that only catch {@code PyJWTError} map every case to
 * the same response, exactly like {@code routers/deps.py}.
 *
 * @since 2026-12-18
 */
public class PyJWTError extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String kind;

    /**
     * Creates the error.
     *
     * @param kind PyJWT exception class name
     * @param message PyJWT error message
     */
    public PyJWTError(String kind, String message) {
        super(message);
        this.kind = kind;
    }

    /**
     * Creates the error with a cause.
     *
     * @param kind PyJWT exception class name
     * @param message PyJWT error message
     * @param cause original exception
     */
    public PyJWTError(String kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    /**
     * Returns the PyJWT exception class name this error corresponds to.
     *
     * @return PyJWT exception class name
     */
    public String kind() {
        return kind;
    }
}
