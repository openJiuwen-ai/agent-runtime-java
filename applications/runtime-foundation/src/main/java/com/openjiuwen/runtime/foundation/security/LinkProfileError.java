/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

/**
 * Port of foundation/security/link_profile.py {@code LinkProfileError}.
 *
 * <p>Invalid, revoked or mismatched deployment identity. Python derives it from {@code ValueError},
 * so the Java port extends {@link IllegalArgumentException}. Python's {@code LinkMTLSError} in
 * {@code link_mtls_config.py} is an alias of this class; Java code uses this class directly.
 *
 * @since 2026-12-18
 */
public class LinkProfileError extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message safe message (never contains private material)
     */
    public LinkProfileError(String message) {
        super(message);
    }

    /**
     * Creates the error with a cause.
     *
     * @param message safe message
     * @param cause original exception
     */
    public LinkProfileError(String message, Throwable cause) {
        super(message, cause);
    }
}
