/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

/**
 * Port of foundation/audit/errors.py (AuditError): base exception of the audit module.
 *
 * @since 2026-12-18
 */
public class AuditError extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message error message
     */
    public AuditError(String message) {
        super(message);
    }

    /**
     * Creates the error with a cause.
     *
     * @param message error message
     * @param cause original exception
     */
    public AuditError(String message, Throwable cause) {
        super(message, cause);
    }
}
