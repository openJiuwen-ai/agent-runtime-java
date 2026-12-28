/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.mcp;

import java.util.List;

/**
 * MCP servers a turn asked for that could not be connected. The turn must not start.
 *
 * @since 2026-12-23
 */
public final class McpUnavailableException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final List<String> names;

    /**
     * Creates the failure.
     *
     * @param names the servers that are not available
     */
    public McpUnavailableException(List<String> names) {
        super("Requested MCP capability unavailable: " + String.join(", ", names));
        this.names = List.copyOf(names);
    }

    /**
     * Returns the servers that are not available.
     *
     * @return the servers that are not available
     */
    public List<String> names() {
        return names;
    }
}
