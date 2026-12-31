/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.extension;

import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpServerSpec;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * The skills and MCP servers of one chat turn, fixed when the turn starts.
 *
 * @param skillDirectories directories searched for skills, the first one that holds a skill wins
 * @param disabledSkills names the model must neither see nor read
 * @param mcpScope owner of the MCP servers
 * @param mcpServers the servers of the user the turn may use
 * @param mcpNames every server name the turn asked for, also one that is not a server of the user
 * @since 2026-12-23
 */
public record TurnEquipment(List<Path> skillDirectories, Set<String> disabledSkills, String mcpScope,
        List<McpServerSpec> mcpServers, List<String> mcpNames) {
    /** Equipment of a turn without skills and MCP servers. */
    public static final TurnEquipment NONE = new TurnEquipment(List.of(), Set.of(), "", List.of(), List.of());

    public TurnEquipment {
        skillDirectories = List.copyOf(skillDirectories);
        disabledSkills = Set.copyOf(disabledSkills);
        mcpServers = List.copyOf(mcpServers);
        mcpNames = List.copyOf(mcpNames);
    }

    /**
     * Creates the equipment of a turn that asked for the given servers only.
     *
     * @param skillDirectories directories searched for skills
     * @param disabledSkills names the model must neither see nor read
     * @param mcpScope owner of the MCP servers
     * @param mcpServers the servers the turn may use
     */
    public TurnEquipment(List<Path> skillDirectories, Set<String> disabledSkills, String mcpScope,
            List<McpServerSpec> mcpServers) {
        this(skillDirectories, disabledSkills, mcpScope, mcpServers,
                mcpServers.stream().map(McpServerSpec::name).toList());
    }
}
