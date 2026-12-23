/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import com.openjiuwen.service.spec.spi.AgentHandler;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * An agent as the runtime engine hosts it.
 *
 * <p>The engine does not know how to build the handler of an agent, so the application hands it a
 * way to obtain one: {@link #handlers()}. The handler is what runs. The engine asks for a new
 * handler for every goal and for every run without a goal, starts it, and lets go of it when the
 * goal closes. Nothing of a goal lives in the handler after that.
 *
 * <p>How inputs are placed is told by {@link #classifier()}. An agent without a classifier does
 * not work with goals: every input is one run on its own.
 *
 * @param classifier decides which goal an input belongs to; {@code null} when the agent does not
 *     work with goals
 * @param handlers supplies a handler that has not run yet; never {@code null}
 * @since 0.1.6
 */
public record GoalAgentRegistration(GoalInputClassifier classifier, Supplier<? extends AgentHandler> handlers) {

    public GoalAgentRegistration {
        Objects.requireNonNull(handlers, "handlers is required");
    }

    /**
     * Registers an agent that does not work with goals.
     *
     * @param handlers supplies a handler that has not run yet
     * @return the registration
     */
    public static GoalAgentRegistration withoutGoals(Supplier<? extends AgentHandler> handlers) {
        return new GoalAgentRegistration(null, handlers);
    }

    /**
     * Returns whether the agent works with goals.
     *
     * @return {@code true} when inputs of the agent are placed by a classifier
     */
    public boolean worksWithGoals() {
        return classifier != null;
    }
}
