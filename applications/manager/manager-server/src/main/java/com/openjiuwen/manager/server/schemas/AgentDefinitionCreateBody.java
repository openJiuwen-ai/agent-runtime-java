/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Port of manager_server/schemas/agent_definition_schemas.py (AgentDefinitionCreateBody).
 *
 * <p>{@code str_strip_whitespace=True}: strings are stripped before the length checks.
 *
 * @param agentConfigTemplateId agent config template id, 1..100 chars
 * @param runtimeTemplateId runtime template id, 1..100 chars
 * @param agentName agent name, 1..128 chars
 * @since 2026-12-18
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record AgentDefinitionCreateBody(
    @NotNull @Size(min = 1, max = 100) String agentConfigTemplateId,
    @NotNull @Size(min = 1, max = 100) String runtimeTemplateId,
    @NotNull @Size(min = 1, max = 128) String agentName) {

    /**
     * Strips whitespace like pydantic {@code str_strip_whitespace}.
     */
    public AgentDefinitionCreateBody {
        agentConfigTemplateId = agentConfigTemplateId == null ? null : agentConfigTemplateId.strip();
        runtimeTemplateId = runtimeTemplateId == null ? null : runtimeTemplateId.strip();
        agentName = agentName == null ? null : agentName.strip();
    }
}
