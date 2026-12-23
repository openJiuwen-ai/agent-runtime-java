/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

import java.util.List;

/**
 * Thrown when the changed context of a goal is rejected.
 *
 * <p>The violations say what is wrong. The stored context is left unchanged.
 *
 * @since 0.1.6
 */
public class GoalValidationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String goalId;
    private final List<GoalViolation> violations;

    /**
     * Creates the exception.
     *
     * @param newGoalId identifier of the goal
     * @param newViolations reasons of the rejection
     */
    public GoalValidationException(String newGoalId, List<GoalViolation> newViolations) {
        super("goal context rejected: " + newViolations);
        this.goalId = newGoalId;
        this.violations = List.copyOf(newViolations);
    }

    /**
     * Returns the identifier of the goal.
     *
     * @return goal identifier
     */
    public String getGoalId() {
        return goalId;
    }

    /**
     * Returns the reasons of the rejection.
     *
     * @return an unmodifiable list of violations
     */
    public List<GoalViolation> getViolations() {
        return violations;
    }
}
