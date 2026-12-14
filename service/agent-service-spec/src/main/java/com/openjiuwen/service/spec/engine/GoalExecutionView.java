/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import java.time.Instant;

/**
 * What the runtime engine knows about the execution of a goal.
 *
 * <p>The state of the goal itself, such as whether it is waiting or closed, is kept by the goal
 * service and written by the agent. The engine only records what it needs to run the goal.
 *
 * @param goalId goal identifier
 * @param sessionId session the goal belongs to
 * @param agentId agent that works on the goal
 * @param isRunning whether a run of the agent is in progress
 * @param waitingFor what the engine holds the goal for; {@code null} when the goal waits for
 *     nothing
 * @param hasPendingInput whether inputs arrived that were not given to the agent yet
 * @param firstRunAt when the first run of the goal started
 * @since 0.1.6
 */
public record GoalExecutionView(String goalId, String sessionId, String agentId, boolean isRunning,
        WaitReason waitingFor, boolean hasPendingInput, Instant firstRunAt) {

    public GoalExecutionView {
        if (goalId == null || goalId.isBlank()) {
            throw new IllegalArgumentException("goalId is required");
        }
        if (isRunning && waitingFor != null) {
            throw new IllegalArgumentException("a goal cannot run and wait at the same time");
        }
    }
}
