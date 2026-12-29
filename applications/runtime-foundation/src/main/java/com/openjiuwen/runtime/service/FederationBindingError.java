/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

/**
 * Port of service/auth/federation/errors.py (FederationBindingError): raised when an external
 * identity does not match its trusted connection.
 *
 * @since 2026-12-18
 */
public class FederationBindingError extends FederationError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message error message
     */
    public FederationBindingError(String message) {
        super(message);
    }
}
