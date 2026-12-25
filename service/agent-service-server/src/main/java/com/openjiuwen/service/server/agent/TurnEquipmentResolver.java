/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.server.extension.TurnEquipment;

import java.util.List;

/**
 * Finds the skills and MCP servers of one turn in the storage of the user who sent it.
 *
 * @since 2026-12-23
 */
@FunctionalInterface
public interface TurnEquipmentResolver {

    /**
     * Resolves the equipment as it is at this moment. No server is connected yet.
     *
     * @param request the chat request; its identity selects the storage
     * @param mcpNames names of the MCP servers the turn uses
     * @return the equipment
     */
    TurnEquipment resolve(E2ARequestContext request, List<String> mcpNames);
}
