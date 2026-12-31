/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.mcp;

import java.util.List;
import java.util.stream.Stream;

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
     * Returns the servers that could not be connected when the lease was acquired. Only a lease of
     * {@link McpConnections#acquireAvailable} can have any.
     *
     * @return the server names
     */
    default List<String> missing() {
        return List.of();
    }

    /**
     * Tells whether an agent built with this lease can serve another turn: every server still answers, and none that
     * was missing is due for another attempt. May ask the servers and therefore take a moment.
     *
     * @return false when the agent should be built again with a new lease
     */
    default boolean isCurrent() {
        return true;
    }

    /**
     * Combines two leases. When both offer a tool of the same name, that of the first one is used.
     *
     * @param first the first lease
     * @param second the second lease
     * @return a lease that ends both
     */
    static McpLease of(McpLease first, McpLease second) {
        return new McpLease() {
            @Override
            public void attachTo(Object agent) {
                first.attachTo(agent);
                second.attachTo(agent);
            }

            @Override
            public void close() {
                try {
                    first.close();
                } finally {
                    second.close();
                }
            }

            @Override
            public List<String> missing() {
                return Stream.concat(first.missing().stream(), second.missing().stream()).toList();
            }

            @Override
            public boolean isCurrent() {
                return first.isCurrent() && second.isCurrent();
            }
        };
    }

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
