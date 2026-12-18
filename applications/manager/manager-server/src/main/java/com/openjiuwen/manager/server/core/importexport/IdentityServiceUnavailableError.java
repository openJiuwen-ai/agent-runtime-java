/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

/**
 * Port of manager_server/core/import_export/registry.py.
 *
 * <p>An import/export operation cannot reach the identity service (Python
 * {@code IdentityServiceUnavailableError(RuntimeError)}). The router maps it to HTTP 503.
 */
public class IdentityServiceUnavailableError extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message human readable message (returned as the HTTP detail)
     */
    public IdentityServiceUnavailableError(String message) {
        super(message);
    }

    /**
     * Creates the error keeping the transport cause.
     *
     * @param message human readable message (returned as the HTTP detail)
     * @param cause underlying transport failure
     */
    public IdentityServiceUnavailableError(String message, Throwable cause) {
        super(message, cause);
    }
}
