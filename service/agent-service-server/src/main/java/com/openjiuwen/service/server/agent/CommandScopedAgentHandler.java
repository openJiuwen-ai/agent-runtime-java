/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.adapters.agentcore.harness.tools.ManagedCommandRuntime;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pairs the request agent with the command runtime it borrowed from a {@link CommandRuntimeRegistry}.
 *
 * <p>The runtime is acquired when the agent is built and released when the agent stops, which the routing
 * handler guarantees to do exactly once per built agent, whether the request ran to its end, failed or was
 * refused before it started. Stopping twice is harmless.
 *
 * @since 2026-12-19
 */
public final class CommandScopedAgentHandler implements AgentHandler {
    private final AgentHandler delegate;
    private final CommandRuntimeRegistry runtimes;
    private final Path workspace;
    private final AtomicBoolean released = new AtomicBoolean();

    /**
     * Wraps an agent with the runtime it uses.
     *
     * @param delegate the agent handler
     * @param runtimes the registry the runtime was acquired from
     * @param workspace the workspace the runtime is confined to
     */
    public CommandScopedAgentHandler(AgentHandler delegate, CommandRuntimeRegistry runtimes, Path workspace) {
        this.delegate = delegate;
        this.runtimes = runtimes;
        this.workspace = workspace;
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

    @Override
    public void stop() {
        try {
            delegate.stop();
        } finally {
            if (released.compareAndSet(false, true)) {
                runtimes.release(workspace);
            }
        }
    }
}
