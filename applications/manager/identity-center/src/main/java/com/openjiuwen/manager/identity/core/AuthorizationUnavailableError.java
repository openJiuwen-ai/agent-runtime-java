/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core;

/**
 * Port of identity_center/core/authorization.py ({@code AuthorizationUnavailableError}).
 *
 * <p>The authorization service did not return a valid decision.
 *
 * @since 2026-12-18
 */
public class AuthorizationUnavailableError extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message reason
     */
    public AuthorizationUnavailableError(String message) {
        super(message);
    }

    /**
     * Creates the error with a cause.
     *
     * @param message reason
     * @param cause cause
     */
    public AuthorizationUnavailableError(String message, Throwable cause) {
        super(message, cause);
    }
}
