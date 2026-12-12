/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.engine;

import com.openjiuwen.service.spec.engine.GoalAgentHandler;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The agents that work through the runtime engine, by agent identifier.
 *
 * <p>An application registers each agent once. The runtime engine asks the registry for the agent
 * of every input.
 *
 * @since 0.1.6
 */
public class GoalAgentRegistry {
    private final Map<String, GoalAgentHandler> agents = new ConcurrentHashMap<>();

    /**
     * Registers an agent.
     *
     * @param agentId agent identifier
     * @param handler the agent
     * @return this registry
     */
    public GoalAgentRegistry register(String agentId, GoalAgentHandler handler) {
        if (agentId == null || agentId.isBlank() || handler == null) {
            throw new IllegalArgumentException("agentId and handler are required");
        }
        agents.put(agentId, handler);
        return this;
    }

    /**
     * Returns the agent with the given identifier.
     *
     * @param agentId agent identifier
     * @return the agent, or {@code null} when it is not registered
     */
    public GoalAgentHandler resolve(String agentId) {
        return agents.get(agentId);
    }
}
