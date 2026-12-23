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
 * @param subject identity of the caller. When it is given, the goal or the run must belong to the
 *     same session and subject; {@code null} leaves the ownership unchecked
 * @param agentId optional agent boundary, supplied by endpoints with an agent in the path
 * @since 0.1.6
 */
public record SubscriptionRequest(String goalId, String runId, Long afterSequence, TrustedSubject subject,
        String agentId) {

    public SubscriptionRequest(String goalId, String runId, Long afterSequence, TrustedSubject subject) {
        this(goalId, runId, afterSequence, subject, null);
    }

    public SubscriptionRequest {
        boolean noGoal = goalId == null || goalId.isBlank();
        boolean noRun = runId == null || runId.isBlank();
        if (noGoal == noRun) {
            throw new IllegalArgumentException("exactly one of goalId and runId is required");
        }
    }

    /** A subscription without an identity of the caller: the ownership is not checked. */
    public SubscriptionRequest(String goalId, String runId, Long afterSequence) {
        this(goalId, runId, afterSequence, null);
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
