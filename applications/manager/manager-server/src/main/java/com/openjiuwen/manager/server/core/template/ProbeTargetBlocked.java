/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

/**
 * Port of manager_server/core/template/model_template_connectivity.py (class {@code ProbeTargetBlocked}).
 *
 * <p>The probe target did not pass network admission (SSRF protection). Python derives it from
 * {@code ValueError}; the Java port maps {@code ValueError} to {@link IllegalArgumentException}.
 *
 * @since 2026-12-18
 */
public class ProbeTargetBlocked extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message detail message
     */
    public ProbeTargetBlocked(String message) {
        super(message);
    }

    /**
     * Creates the exception with a cause.
     *
     * @param message detail message
     * @param cause underlying cause
     */
    public ProbeTargetBlocked(String message, Throwable cause) {
        super(message, cause);
    }
}
