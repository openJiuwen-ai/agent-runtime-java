/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

/**
 * A request to create a goal.
 *
 * @param agentId agent that works on the goal
 * @param sessionId session the goal belongs to
 * @param tenantId tenant the goal belongs to; may be {@code null}
 * @param userId user the goal belongs to
 * @param description what the user asked for
 * @param spaceId optional space of the owner
 * @param projectId optional project of the owner
 * @since 0.1.6
 */
public record CreateGoal(String agentId, String sessionId, String tenantId, String userId, String description,
        String spaceId, String projectId) {

    /** For hosts without project isolation. */
    public CreateGoal(String agentId, String sessionId, String tenantId, String userId, String description,
            String spaceId) {
        this(agentId, sessionId, tenantId, userId, description, spaceId, null);
    }

    /** For hosts without space or project isolation. */
    public CreateGoal(String agentId, String sessionId, String tenantId, String userId, String description) {
        this(agentId, sessionId, tenantId, userId, description, null, null);
    }

    public CreateGoal {
        require(agentId, "agentId");
        require(sessionId, "sessionId");
        require(userId, "userId");
        require(description, "description");
    }

    private static void require(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
    }
}
