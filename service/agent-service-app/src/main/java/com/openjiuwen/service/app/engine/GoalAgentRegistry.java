/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.engine;

import com.openjiuwen.service.spec.engine.GoalAgentRegistration;
import com.openjiuwen.service.spec.engine.GoalInputClassifier;
import com.openjiuwen.service.spec.spi.AgentHandler;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * The agents that work through the runtime engine, by agent identifier.
 *
 * <p>An application registers each agent once. The runtime engine asks the registry for the agent
 * of every input, and for a new handler of the agent for every goal.
 *
 * @since 0.1.6
 */
public class GoalAgentRegistry {

    private final Map<String, GoalAgentRegistration> agents = new ConcurrentHashMap<>();

    /**
     * Registers an agent that works with goals.
     *
     * @param agentId agent identifier
     * @param classifier decides which goal an input of the agent belongs to
     * @param handlers supplies a handler of the agent that has not run yet
     * @return this registry
     */
    public GoalAgentRegistry register(String agentId, GoalInputClassifier classifier,
            Supplier<? extends AgentHandler> handlers) {
        if (classifier == null) {
            throw new IllegalArgumentException("classifier is required; use registerWithoutGoals");
        }
        return add(agentId, new GoalAgentRegistration(classifier, handlers));
    }

    /**
     * Registers an agent that does not work with goals: every input is one run on its own.
     *
     * @param agentId agent identifier
     * @param handlers supplies a handler of the agent that has not run yet
     * @return this registry
     */
    public GoalAgentRegistry registerWithoutGoals(String agentId, Supplier<? extends AgentHandler> handlers) {
        return add(agentId, GoalAgentRegistration.withoutGoals(handlers));
    }

    /**
     * Returns how an agent is hosted.
     *
     * @param agentId agent identifier
     * @return the registration of the agent, or {@code null} when it is not registered
     */
    public GoalAgentRegistration resolve(String agentId) {
        return agents.get(agentId);
    }

    private GoalAgentRegistry add(String agentId, GoalAgentRegistration registration) {
        if (agentId == null || agentId.isBlank()) {
            throw new IllegalArgumentException("agentId is required");
        }
        agents.put(agentId, registration);
        return this;
    }
}
