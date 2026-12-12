/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import com.openjiuwen.service.spec.goal.GoalPlan;
import com.openjiuwen.service.spec.goal.GoalSummary;

import java.util.List;

/**
 * A goal as it is presented to an agent that decides where an input belongs.
 *
 * @param goal the goal as the goal service knows it
 * @param execution what the runtime engine knows about running the goal
 * @param plans the plans of the goal, with the state of every todo
 * @param pendingQuestion what the goal last asked the user; {@code null} when it asks nothing
 * @since 0.1.6
 */
public record GoalView(GoalSummary goal, GoalExecutionView execution, List<GoalPlan> plans,
        String pendingQuestion) {

    public GoalView {
        if (goal == null || execution == null) {
            throw new IllegalArgumentException("goal and execution are required");
        }
        plans = plans == null ? List.of() : List.copyOf(plans);
    }

    /**
     * Creates a view without plans and without a pending question.
     *
     * @param summary the goal as the goal service knows it
     * @param state what the runtime engine knows about running the goal
     */
    public GoalView(GoalSummary summary, GoalExecutionView state) {
        this(summary, state, List.of(), null);
    }
}
