/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * Selects retained and live events for an authenticated caller.
 *
 * @param agentId the selected agent
 * @param goalId goal to observe, mutually exclusive with runId
 * @param runId run without a goal
 * @param afterSequence last fully processed event, or null for the retained window
 * @param subject identity verified by the host
 * @since 0.1.6
 */
public record SubscriptionRequest(String agentId, String goalId, String runId, Long afterSequence,
        TrustedSubject subject) {
    public SubscriptionRequest {
        if (agentId == null || agentId.isBlank() || subject == null) {
            throw new IllegalArgumentException("agentId and subject are required");
        }
        if ((goalId == null) == (runId == null) || (goalId != null ? goalId : runId).isBlank()) {
            throw new IllegalArgumentException("exactly one of goalId and runId is required");
        }
        if (afterSequence != null && afterSequence < 0) {
            throw new IllegalArgumentException("afterSequence cannot be negative");
        }
    }

    /**
     * Observes a goal from the retained window.
     *
     * @param agentId identifier of the addressed agent
     * @param goalId identifier of the goal
     * @param subject authenticated caller
     * @return subscription to the goal's available events
     */
    public static SubscriptionRequest goal(String agentId, String goalId, TrustedSubject subject) {
        return new SubscriptionRequest(agentId, goalId, null, null, subject);
    }

    /**
     * Observes a run without a goal from the retained window.
     *
     * @param agentId identifier of the addressed agent
     * @param runId identifier of the standalone run
     * @param subject authenticated caller
     * @return subscription to the run's available events
     */
    public static SubscriptionRequest run(String agentId, String runId, TrustedSubject subject) {
        return new SubscriptionRequest(agentId, null, runId, null, subject);
    }
}
