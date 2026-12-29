/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

/**
 * Port of manager_server/security/jwt_verify.py.
 *
 * <p>Stands in for PyJWT's {@code jwt.InvalidSignatureError}: signature verification failed. Raised
 * after {@code decode_token} has already retried once with a freshly fetched public key.
 *
 * @since 2026-12-18
 */
public class InvalidSignatureError extends InvalidTokenError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message reason
     */
    public InvalidSignatureError(String message) {
        super(message);
    }
}
