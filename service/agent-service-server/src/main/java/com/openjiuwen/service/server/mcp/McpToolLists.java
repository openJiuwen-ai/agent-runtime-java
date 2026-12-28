/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpConnectException;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpConnections;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpServerSpec;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpToolInfo;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

/**
 * Finds the tools of connected servers for the detail page.
 *
 * @since 2026-12-28
 */
final class McpToolLists {

    private static final Logger log = LoggerFactory.getLogger(McpToolLists.class);

    private final McpConnections connections;

    /** The detail page shares its threads with other requests; at most one of them may wait for a server. */
    private final Semaphore refresh = new Semaphore(1);

    /**
     * Creates the part.
     *
     * @param connections owner of the open connections
     */
    McpToolLists(McpConnections connections) {
        this.connections = connections;
    }

    /**
     * Returns the tools of a connected server. After a restart it has no open connection yet, so this opens it.
     *
     * @param scope owner of the server
     * @param spec the server
     * @param current resolves the server again, empty once it is no longer connected
     * @param discard drops the connection when the server was disconnected or edited meanwhile
     * @return the tools, empty when they cannot be read now
     */
    List<McpToolInfo> of(String scope, McpServerSpec spec, Supplier<List<McpServerSpec>> current, Runnable discard) {
        List<McpToolInfo> tools = connections.tools(scope, spec.name());
        if (!tools.isEmpty() || !refresh.tryAcquire()) {
            return tools;
        }
        try {
            tools = connections.connect(scope, spec);
            if (!current.get().contains(spec)) {
                // The connection just opened must not outlive the server.
                discard.run();
            }
            return tools;
        } catch (McpConnectException e) {
            // The page is useful without tools, and the failure shows up again when the server is used.
            log.warn("MCP tools cannot be listed, server={} code={}", spec.name(), e.code());
            return List.of();
        } finally {
            refresh.release();
        }
    }
}
