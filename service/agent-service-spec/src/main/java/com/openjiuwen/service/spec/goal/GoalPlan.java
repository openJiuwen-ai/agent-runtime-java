/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

import java.util.List;

/**
 * One version of the plan of a goal.
 *
 * <p>A goal keeps every version of its plan. A version is created when the user changes the
 * request in a way that affects the plan.
 *
 * @param version version number, starting at 1
 * @param isConfirmed whether the user confirmed the version
 * @param todos steps of the version
 * @since 0.1.6
 */
public record GoalPlan(int version, boolean isConfirmed, List<GoalTodo> todos) {

    public GoalPlan {
        if (version < 1) {
            throw new IllegalArgumentException("plan version must start at 1");
        }
        todos = todos == null ? List.of() : List.copyOf(todos);
    }

    /**
     * Whether the version is the one the goal currently follows.
     *
     * @param goal goal the plan belongs to
     * @return {@code true} when no later version exists
     */
    public boolean isLatest(GoalContext goal) {
        return goal.getPlans().isEmpty() || goal.getPlans().get(goal.getPlans().size() - 1).version() == version;
    }
}
