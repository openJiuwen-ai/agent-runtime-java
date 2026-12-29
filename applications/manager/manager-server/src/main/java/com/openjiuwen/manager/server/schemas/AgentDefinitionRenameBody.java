/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Port of manager_server/schemas/agent_definition_schemas.py (AgentDefinitionRenameBody).
 *
 * <p>{@code str_strip_whitespace=True}: the name is stripped before the length check.
 *
 * @param agentName new agent name, 1..128 chars
 * @since 2026-12-18
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record AgentDefinitionRenameBody(@NotNull @Size(min = 1, max = 128) String agentName) {

    /**
     * Strips whitespace like pydantic {@code str_strip_whitespace}.
     */
    public AgentDefinitionRenameBody {
        agentName = agentName == null ? null : agentName.strip();
    }
}
