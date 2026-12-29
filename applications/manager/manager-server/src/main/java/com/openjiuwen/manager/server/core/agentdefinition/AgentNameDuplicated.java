/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.agentdefinition;

import java.io.Serial;

/**
 * Port of manager_server/core/agent_definition/service.py (AgentNameDuplicated).
 *
 * <p>The agent name collides with another row (case-insensitive).
 *
 * @since 2026-12-18
 */
public class AgentNameDuplicated extends RuntimeException {
    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param name the duplicated name
     */
    public AgentNameDuplicated(String name) {
        super(name);
    }
}
