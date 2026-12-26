/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.mcp;

/**
 * The MCP servers one agent may use. Obtained from {@link McpConnections#acquire}, closed when the agent stops.
 *
 * <p>The connection outlives the lease; closing only ends this agent's use of it.
 *
 * @since 2026-12-23
 */
public interface McpLease extends AutoCloseable {

    /**
     * Makes the servers of this lease, and no others, available to an agent.
     *
     * @param agent the built agent; typed as {@code Object} so that callers outside the adapter see no agent-core type
     */
    void attachTo(Object agent);

    /**
     * Ends the use. Closing twice has no effect.
     */
    @Override
    void close();

    /**
     * Returns a lease without servers.
     *
     * @return a lease without servers
     */
    static McpLease none() {
        return new McpLease() {
            @Override
            public void attachTo(Object agent) {
                // No server was selected, so the agent keeps the tools it has.
            }

            @Override
            public void close() {
                // Nothing was acquired.
            }
        };
    }
}
