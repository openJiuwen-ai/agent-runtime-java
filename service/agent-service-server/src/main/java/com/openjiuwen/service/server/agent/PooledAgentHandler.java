/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * An agent the {@code AgentPool} lent to one request.
 *
 * <p>Every call is forwarded to the agent. Stopping this handler does not stop the agent: it hands the agent
 * back to the pool, which keeps it for the next request of the tenant or releases it. The hand-back happens
 * once, however often the handler is stopped.
 *
 * @since 2026-12-23
 */
public final class PooledAgentHandler implements AgentHandler {

    private final AgentHandler agent;
    private final Runnable handBack;
    private final AtomicBoolean handedBack = new AtomicBoolean();

    /**
     * Creates the handler of one request.
     *
     * @param agent the pooled agent
     * @param handBack gives the agent back to the pool
     */
    public PooledAgentHandler(AgentHandler agent, Runnable handBack) {
        this.agent = agent;
        this.handBack = handBack;
    }

    @Override
    public Optional<Object> prepareTask(ServeRequest request) {
        return agent.prepareTask(request);
    }

    @Override
    public void completeTask(Optional<Object> taskToken) {
        agent.completeTask(taskToken);
    }

    @Override
    public QueryResponse query(ServeRequest request) {
        return agent.query(request);
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        agent.streamQuery(request, observer);
    }

    @Override
    public void clearSession(String conversationId) {
        agent.clearSession(conversationId);
    }

    @Override
    public boolean supportsSessionOperations() {
        return agent.supportsSessionOperations();
    }

    @Override
    public void stop() {
        if (handedBack.compareAndSet(false, true)) {
            handBack.run();
        }
    }
}
