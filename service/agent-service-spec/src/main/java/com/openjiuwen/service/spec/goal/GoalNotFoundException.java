/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

/**
 * Thrown when a goal does not exist.
 *
 * @since 0.1.6
 */
public class GoalNotFoundException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param goalId identifier of the goal that was not found
     */
    public GoalNotFoundException(String goalId) {
        super("goal not found: " + goalId);
    }
}
