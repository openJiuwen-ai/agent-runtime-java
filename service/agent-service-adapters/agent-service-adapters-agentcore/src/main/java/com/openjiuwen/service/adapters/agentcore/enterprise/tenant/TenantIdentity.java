/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.tenant;

/**
 * The identity a request carries (port of the Python {@code tenant_identity} triple plus the Agent id).
 *
 * @param groupId the group of the request, normalized to {@code default} when blank
 * @param botId the bot of the request, normalized to {@code default} when blank
 * @param userId the user of the request, normalized to {@code default} when blank
 * @param agentId the Agent the request names, empty when it names none
 */
public record TenantIdentity(String groupId, String botId, String userId, String agentId) {

    /** Value a missing or blank identity part normalizes to. */
    public static final String DEFAULT_PART = "default";

    /**
     * Normalizes the parts the way the tenant key does.
     */
    public TenantIdentity {
        groupId = normalizePart(groupId);
        botId = normalizePart(botId);
        userId = normalizePart(userId);
        agentId = agentId == null ? "" : agentId.strip();
    }

    /**
     * Returns the identity of a request that names no tenant.
     *
     * @return the identity of a request that names no tenant
     */
    public static TenantIdentity defaultIdentity() {
        return new TenantIdentity(DEFAULT_PART, DEFAULT_PART, DEFAULT_PART, "");
    }

    private static String normalizePart(String value) {
        return value == null || value.isBlank() ? DEFAULT_PART : value.strip();
    }
}
