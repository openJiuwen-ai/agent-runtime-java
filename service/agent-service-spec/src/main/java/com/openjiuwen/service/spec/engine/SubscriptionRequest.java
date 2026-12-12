/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * A request to receive the output events of a goal, or of a run that has no goal.
 *
 * @param goalId goal to subscribe to; {@code null} when subscribing to a run
 * @param runId run to subscribe to when it has no goal; {@code null} otherwise
 * @param afterSequence position to resume after. Retained events with a greater sequence are
 *     delivered first; {@code null} starts with every retained event
 * @since 0.1.6
 */
public record SubscriptionRequest(String goalId, String runId, Long afterSequence) {

    public SubscriptionRequest {
        boolean noGoal = goalId == null || goalId.isBlank();
        boolean noRun = runId == null || runId.isBlank();
        if (noGoal == noRun) {
            throw new IllegalArgumentException("exactly one of goalId and runId is required");
        }
    }

    /** A subscription that receives every retained event of a goal and then the live ones. */
    public static SubscriptionRequest goal(String goalId) {
        return new SubscriptionRequest(goalId, null, null);
    }

    /** A subscription that receives every retained event of a run and then the live ones. */
    public static SubscriptionRequest run(String runId) {
        return new SubscriptionRequest(null, runId, null);
    }
}
