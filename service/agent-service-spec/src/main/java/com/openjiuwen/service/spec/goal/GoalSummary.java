/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

import java.time.Instant;

/**
 * Summary of a goal, returned by queries.
 *
 * @param goalId goal identifier
 * @param sessionId session identifier
 * @param userId user identifier
 * @param description what the user asked for
 * @param status state of the goal
 * @param waitReason why the goal waits; {@code null} when it does not wait
 * @param outcome conclusion; {@code null} while the goal is open
 * @param closeReason why the goal was closed; {@code null} while the goal is open
 * @param createdAt creation time
 * @param closedAt closing time; {@code null} while the goal is open
 * @since 0.1.6
 */
public record GoalSummary(String goalId, String sessionId, String userId, String description,
        GoalStatus status, GoalWaitReason waitReason, GoalOutcome outcome, GoalCloseReason closeReason,
        Instant createdAt, Instant closedAt) {

    public GoalSummary {
        if (goalId == null || status == null || createdAt == null) {
            throw new IllegalArgumentException("goalId, status and createdAt are required");
        }
    }

    /**
     * Creates a summary of a goal.
     *
     * @param goal goal to inspect
     * @return summary of the supplied goal
     */
    public static GoalSummary of(GoalContext goal) {
        return new GoalSummary(goal.getGoalId(), goal.getSessionId(), goal.getUserId(),
                goal.getDescription(), goal.getStatus(), goal.getWaitReason(), goal.getOutcome(),
                goal.getCloseReason(), goal.getCreatedAt(), goal.getClosedAt());
    }

    /**
     * Whether the goal is closed.
     *
     * @return {@code true} when the status is {@link GoalStatus#CLOSED}
     */
    public boolean isClosed() {
        return status == GoalStatus.CLOSED;
    }
}
