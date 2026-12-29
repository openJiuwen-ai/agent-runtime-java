/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.agentdefinition;

import java.io.Serial;

/**
 * Port of manager_server/core/agent_definition/service.py (AgentDefinitionExists).
 *
 * <p>A row for this agent config template and runtime template pair already exists.
 *
 * @since 2026-12-18
 */
public class AgentDefinitionExists extends RuntimeException {
    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message the agent id of the existing row
     */
    public AgentDefinitionExists(String message) {
        super(message);
    }
}
