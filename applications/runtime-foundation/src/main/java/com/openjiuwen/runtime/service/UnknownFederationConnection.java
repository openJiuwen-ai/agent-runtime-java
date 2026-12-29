/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

/**
 * Port of service/auth/federation/errors.py (UnknownFederationConnection): raised when a request
 * names a connection that is not configured.
 *
 * @since 2026-12-18
 */
public class UnknownFederationConnection extends FederationError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message error message
     */
    public UnknownFederationConnection(String message) {
        super(message);
    }
}
