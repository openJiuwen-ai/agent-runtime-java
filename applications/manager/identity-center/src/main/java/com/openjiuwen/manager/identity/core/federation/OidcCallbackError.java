/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation;

import com.openjiuwen.runtime.service.FederationError;

/**
 * Port of identity_center/core/federation/login_service.py ({@code _OidcCallbackError}).
 *
 * <p>Keeps the verified entry point after the single-use state has been consumed, so the callback error
 * redirect can return to the login page of the surface that started the login.
 *
 * @since 2026-12-18
 */
class OidcCallbackError extends FederationError {
    private static final long serialVersionUID = 1L;

    private final String surface;

    /**
     * Creates the error.
     *
     * @param message error message
     * @param surface login surface stored in the consumed state
     * @param cause original federation error
     */
    OidcCallbackError(String message, String surface, Throwable cause) {
        super(message, cause);
        this.surface = surface;
    }

    /**
     * Login surface that initiated the failed login.
     *
     * @return {@code manager} or {@code user}
     */
    String surface() {
        return surface;
    }
}
