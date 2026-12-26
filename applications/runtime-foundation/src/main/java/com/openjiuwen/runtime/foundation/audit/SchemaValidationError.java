/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

/**
 * Port of foundation/audit/errors.py (SchemaValidationError): a custom format / otel block failed
 * the pre-check, so the configuration must not take effect.
 *
 * @since 2026-12-18
 */
public class SchemaValidationError extends AuditError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message joined validation messages
     */
    public SchemaValidationError(String message) {
        super(message);
    }
}
