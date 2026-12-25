/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.adapters.agentcore.harness.file.FileDownloadTokens;
import com.openjiuwen.service.server.extension.ExtensionPathResolver;
import com.openjiuwen.service.server.mcp.McpRequestHandler;
import com.openjiuwen.service.server.skill.SkillRequestHandler;

import java.util.Objects;

/**
 * The parts of the {@link AgentServerHandler} that deal with skills and MCP servers.
 *
 * @param paths resolves the directories of a request
 * @param skills answers the skill RPCs
 * @param mcp answers the MCP RPCs
 * @param equipment finds the skills and MCP servers of a turn
 * @param tokens issues the download tokens of files the agent delivers
 * @since 2026-12-23
 */
public record AgentServerExtensions(ExtensionPathResolver paths, SkillRequestHandler skills, McpRequestHandler mcp,
        TurnEquipmentResolver equipment, FileDownloadTokens tokens) {

    public AgentServerExtensions {
        Objects.requireNonNull(paths, "paths");
        Objects.requireNonNull(skills, "skills");
        Objects.requireNonNull(mcp, "mcp");
        Objects.requireNonNull(equipment, "equipment");
        Objects.requireNonNull(tokens, "tokens");
    }
}
