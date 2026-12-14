/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * Identity of the caller on whose behalf an input is submitted.
 *
 * <p>The network layer verifies it and injects it; a Java host supplies it directly. It is never
 * derived from the content of a message.
 *
 * @param tenantId tenant identifier, may be {@code null} when tenancy is not used
 * @param userId user identifier, required
 * @param spaceId space identifier, may be {@code null}
 * @since 0.1.6
 */
public record TrustedSubject(String tenantId, String userId, String spaceId) {

    public TrustedSubject {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId is required");
        }
    }
}
