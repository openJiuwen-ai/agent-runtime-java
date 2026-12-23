/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import com.openjiuwen.service.spec.goal.SessionKey;

/**
 * Identity of the caller on whose behalf an input is submitted.
 *
 * <p>The network layer verifies it and injects it; a Java host supplies it directly. It is never
 * derived from the content of a message.
 *
 * @param tenantId tenant identifier, may be {@code null} when tenancy is not used
 * @param userId user identifier, required
 * @param spaceId space identifier, may be {@code null}
 * @param projectId optional project supplied by the trusted host
 * @since 0.1.6
 */
public record TrustedSubject(String tenantId, String userId, String spaceId, String projectId) {

    /** For hosts without project isolation. */
    public TrustedSubject(String tenantId, String userId, String spaceId) {
        this(tenantId, userId, spaceId, null);
    }

    public TrustedSubject {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId is required");
        }
    }

    /** Scope the client-supplied session to its authenticated owner. */
    public SessionKey sessionKey(String agentId, String sessionId) {
        return new SessionKey(agentId, sessionId, userId, tenantId, spaceId, projectId);
    }
}
