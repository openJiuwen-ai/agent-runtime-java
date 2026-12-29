/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

/**
 * Port of manager_server/core/template/agent_template.py {@code TemplateMutationTimeout}.
 *
 * <p>A template mutation exceeded its deadline (Python subclasses {@code TimeoutError}; the router maps it to
 * HTTP 502).
 *
 * @since 2026-12-18
 */
public class TemplateMutationTimeout extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message message
     */
    public TemplateMutationTimeout(String message) {
        super(message);
    }
}
