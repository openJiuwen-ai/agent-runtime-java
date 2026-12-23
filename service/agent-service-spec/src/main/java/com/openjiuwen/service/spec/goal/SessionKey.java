/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

/**
 * Identifies the record of one session that is shared by the goals of the session.
 *
 * @param agentId agent identifier
 * @param sessionId session identifier
 * @param userId user identifier
 * @param tenantId verified tenant scope
 * @param spaceId verified space scope
 * @param projectId verified project scope
 * @since 0.1.6
 */
public record SessionKey(String agentId, String sessionId, String userId, String tenantId, String spaceId,
        String projectId) {

    /** For hosts without project isolation. */
    public SessionKey(String agentId, String sessionId, String userId, String tenantId, String spaceId) {
        this(agentId, sessionId, userId, tenantId, spaceId, null);
    }

    /** For unscoped session records only. */
    public SessionKey(String agentId, String sessionId, String userId) {
        this(agentId, sessionId, userId, null, null, null);
    }

    /** Uses the original, immutable ownership fields carried by the goal. */
    public static SessionKey of(GoalContext goal) {
        return new SessionKey(goal.getAgentId(), goal.getSessionId(), goal.getUserId(), goal.getTenantId(),
                goal.getSpaceId(), goal.getProjectId());
    }

    public SessionKey {
        if (agentId == null || agentId.isBlank() || sessionId == null || sessionId.isBlank() || userId == null
                || userId.isBlank()) {
            throw new IllegalArgumentException("agentId, sessionId and userId are required");
        }
    }
}
