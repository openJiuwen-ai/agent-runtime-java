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
 * @param tenantId tenant boundary, if present
 * @param spaceId space boundary, if present
 * @since 0.1.6
 */
public record SessionKey(String agentId, String sessionId, String userId,
        String tenantId, String spaceId) {
    /** Compatibility constructor for callers without a space. */
    public SessionKey(String agentId, String sessionId, String userId) {
        this(agentId, sessionId, userId, null, null);
    }


    public SessionKey {
        if (agentId == null || agentId.isBlank() || sessionId == null || sessionId.isBlank() || userId == null
                || userId.isBlank()) {
            throw new IllegalArgumentException("agentId, sessionId and userId are required");
        }
    }
}
