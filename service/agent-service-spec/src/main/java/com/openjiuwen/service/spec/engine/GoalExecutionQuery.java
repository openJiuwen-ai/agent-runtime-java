/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * Filter for the goals the runtime engine knows about.
 *
 * @param agentId agent identifier; {@code null} for any agent
 * @param sessionId session identifier; {@code null} for any session
 * @param userId user identifier; {@code null} for any user
 * @since 0.1.6
 */
public record GoalExecutionQuery(String agentId, String sessionId, String userId) {

    /** A query for the goals of one session. */
    public static GoalExecutionQuery ofSession(String sessionId) {
        return new GoalExecutionQuery(null, sessionId, null);
    }
}
