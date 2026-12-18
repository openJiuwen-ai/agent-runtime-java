/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.agentdefinition;

import java.io.Serial;

/**
 * Port of manager_server/core/agent_definition/service.py (TemplateUnavailable).
 *
 * <p>The given agent config template or runtime template does not exist or is not enabled.
 *
 * @since 2026-12-18
 */
public class TemplateUnavailable extends RuntimeException {
    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message error message
     */
    public TemplateUnavailable(String message) {
        super(message);
    }
}
