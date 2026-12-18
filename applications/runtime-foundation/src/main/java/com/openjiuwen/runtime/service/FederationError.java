/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

/**
 * Port of service/auth/federation/errors.py (FederationError): base error for invalid federation
 * requests or trusted configuration. Python derives it from {@code ValueError}; the Java type
 * derives from {@link IllegalArgumentException} accordingly.
 *
 * @since 2026-12-18
 */
public class FederationError extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message error message
     */
    public FederationError(String message) {
        super(message);
    }

    /**
     * Creates the error with a cause.
     *
     * @param message error message
     * @param cause original exception
     */
    public FederationError(String message, Throwable cause) {
        super(message, cause);
    }
}
