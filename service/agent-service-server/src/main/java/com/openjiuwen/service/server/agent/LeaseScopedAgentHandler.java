/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpLease;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import java.util.Collection;
import java.util.Collections;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pairs the request agent with the lease on its MCP servers.
 *
 * <p>The lease is acquired when the agent is built and released when the agent stops, which the routing
 * handler guarantees to do exactly once per built agent, whether the request ran to its end, failed or was
 * refused before it started. Stopping twice is harmless.
 *
 * @since 2026-12-19
 */
public final class LeaseScopedAgentHandler implements AgentHandler, ReusableAgent {
    private final AgentHandler delegate;
    private final McpLease lease;
    private final AtomicBoolean released = new AtomicBoolean();

    /**
     * Wraps an agent with the lease on the MCP servers it uses.
     *
     * @param delegate the agent handler
     * @param lease the MCP servers of the agent
     */
    LeaseScopedAgentHandler(AgentHandler delegate, McpLease lease) {
        this.delegate = delegate;
        this.lease = lease;
    }

    @Override
    public Optional<Object> prepareTask(ServeRequest request) {
        return delegate.prepareTask(request);
    }

    @Override
    public void completeTask(Optional<Object> taskToken) {
        delegate.completeTask(taskToken);
    }

    @Override
    public QueryResponse query(ServeRequest request) {
        return delegate.query(request);
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        delegate.streamQuery(request, observer);
    }

    @Override
    public void clearSession(String conversationId) {
        delegate.clearSession(conversationId);
    }

    @Override
    public boolean supportsSessionOperations() {
        return delegate.supportsSessionOperations();
    }

    /**
     * A missing server the turn asks for is tried at once: the user expects it, and the turn fails without it.
     *
     * @param mcpNames names of the MCP servers the turn asks for
     * @return whether none of them is missing in this agent and its connections are current
     */
    @Override
    public boolean isReusable(Collection<String> mcpNames) {
        return Collections.disjoint(lease.missing(), mcpNames) && lease.isCurrent();
    }

    /**
     * Stops the agent, then releases the MCP servers; a failure of the first does not skip the second.
     */
    @Override
    public void stop() {
        try {
            delegate.stop();
        } finally {
            if (released.compareAndSet(false, true)) {
                lease.close();
            }
        }
    }
}
