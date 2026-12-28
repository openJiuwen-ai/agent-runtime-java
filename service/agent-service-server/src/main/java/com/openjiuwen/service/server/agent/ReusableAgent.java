/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import java.util.Collection;

/**
 * An agent that knows whether it can serve another turn.
 *
 * @since 2026-12-28
 */
interface ReusableAgent {

    /**
     * Tells whether the agent can serve a turn, or has to be built again because one of its MCP servers was lost or is
     * worth another attempt. May ask the servers and therefore take a moment.
     *
     * @param mcpNames the servers the turn asks for
     * @return true when the agent can be used as it is
     */
    boolean isReusable(Collection<String> mcpNames);
}
