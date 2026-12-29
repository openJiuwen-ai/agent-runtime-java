/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

/**
 * Port of foundation/security/link_auth.py {@code LinkAuthError}: malformed token, bad signature or
 * fingerprint mismatch.
 *
 * @since 2026-12-18
 */
public class LinkAuthError extends Exception {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message reason
     */
    public LinkAuthError(String message) {
        super(message);
    }

    /**
     * Creates the error with a cause.
     *
     * @param message reason
     * @param cause original exception
     */
    public LinkAuthError(String message, Throwable cause) {
        super(message, cause);
    }
}
