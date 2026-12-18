/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

/**
 * Port of foundation/audit/errors.py (FormatError): invalid logging arguments (for example a
 * missing level or an illegal event_type).
 *
 * @since 2026-12-18
 */
public class FormatError extends AuditError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message error message
     */
    public FormatError(String message) {
        super(message);
    }
}
