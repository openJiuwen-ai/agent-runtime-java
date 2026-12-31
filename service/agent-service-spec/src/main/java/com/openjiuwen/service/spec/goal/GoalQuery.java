/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

import java.time.Instant;
import java.util.List;

/**
 * Filter for querying goals.
 *
 * @param agentId agent identifier; {@code null} for any agent
 * @param sessionId session identifier; {@code null} for any session
 * @param userId user identifier; {@code null} for any user
 * @param statuses states to match; empty for any state
 * @param closedFrom earliest closing time to match; {@code null} for no lower bound
 * @param closedTo latest closing time to match; {@code null} for no upper bound
 * @since 0.1.6
 */
public record GoalQuery(String agentId, String sessionId, String userId, List<GoalStatus> statuses,
        Instant closedFrom, Instant closedTo) {

    public GoalQuery {
        statuses = statuses == null ? List.of() : List.copyOf(statuses);
    }

    /**
     * A query for the open goals of a session.
     *
     * @param sessionId identifier of the conversation
     * @return query covering active, waiting and suspended goals in the session
     */
    public static GoalQuery openGoalsOf(String sessionId) {
        return new GoalQuery(null, sessionId, null,
                List.of(GoalStatus.ACTIVE, GoalStatus.WAITING, GoalStatus.SUSPENDED), null, null);
    }

    /**
     * Whether the query selects the given closing time.
     *
     * @param time closing time to test; {@code null} is never selected
     * @return {@code true} when the time is within the bounds
     */
    public boolean acceptsClosedAt(Instant time) {
        if (time == null) {
            return closedFrom == null && closedTo == null;
        }
        return (closedFrom == null || !time.isBefore(closedFrom)) && (closedTo == null || !time.isAfter(closedTo));
    }
}
