/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

/**
 * Port of manager_server/core/template/agent_template.py {@code TemplateMutationBusy}.
 *
 * <p>Another mutation of the same template is in progress (Python subclasses {@code RuntimeError}; the router maps
 * it to HTTP 409 with {@code {"code": "template_busy", "message": ...}}).
 *
 * @since 2026-12-18
 */
public class TemplateMutationBusy extends RuntimeException {
    /** Python class attribute {@code code}. */
    public static final String CODE = "template_busy";

    private static final long serialVersionUID = 1L;

    /**
     * Creates the error with the fixed Python message.
     */
    public TemplateMutationBusy() {
        super("This template is being changed. Retry shortly.");
    }

    /**
     * Returns the error code.
     *
     * @return {@value #CODE}
     */
    public String getCode() {
        return CODE;
    }

    /**
     * Python attribute-style accessor of the error code.
     *
     * @return {@value #CODE}
     */
    public String code() {
        return CODE;
    }
}
