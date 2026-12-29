/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core;

/**
 * Port of identity_center/core/authorization.py ({@code AuthorizationSessionInvalidError}).
 *
 * <p>The authorization service rejected the caller's login session.
 *
 * @since 2026-12-18
 */
public class AuthorizationSessionInvalidError extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message reason
     */
    public AuthorizationSessionInvalidError(String message) {
        super(message);
    }
}
