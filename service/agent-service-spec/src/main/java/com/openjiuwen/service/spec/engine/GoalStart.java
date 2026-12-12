/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * Tells an agent that a goal is about to run for the first time.
 *
 * @param goalId goal identifier
 * @param sessionId session the goal belongs to
 * @param subject identity on whose behalf the goal runs
 * @since 0.1.6
 */
public record GoalStart(String goalId, String sessionId, TrustedSubject subject) {

    public GoalStart {
        if (goalId == null || goalId.isBlank() || sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("goalId and sessionId are required");
        }
        if (subject == null) {
            throw new IllegalArgumentException("subject is required");
        }
    }
}
