/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

/**
 * Port of manager_server/security/jwt_verify.py.
 *
 * <p>The Identity public key cannot be obtained; authentication is never bypassed. Callers map it to
 * HTTP 503 {@code authentication service unavailable}.
 *
 * @since 2026-12-18
 */
public class PublicKeyUnavailableError extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message reason
     * @param cause last fetch failure, may be {@code null}
     */
    public PublicKeyUnavailableError(String message, Throwable cause) {
        super(message, cause);
    }
}
