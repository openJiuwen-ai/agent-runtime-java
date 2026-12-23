/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** A in-memory {@link GatewayAccess} for tests that only answer user preferences. */
public final class GatewayAccessStub implements GatewayAccess {

    private final Map<String, String> preferences;

    /** @param preferences language per user id */
    public GatewayAccessStub(Map<String, String> preferences) {
        this.preferences = preferences;
    }

    @Override
    public List<Map<String, Object>> findWorkspaceQuotaPolicies() {
        return List.of();
    }

    @Override
    public List<Map<String, Object>> findLoggingConfigs() {
        return List.of();
    }

    @Override
    public Optional<Map<String, Object>> findUserPreference(String userId) {
        String language = preferences.get(userId);
        return language == null ? Optional.empty() : Optional.of(Map.of("preferred_language", language));
    }

    @Override
    public Optional<Map<String, Object>> findWorkspaceQuotaUsage(String userId, String groupId, String botId) {
        return Optional.empty();
    }

    @Override
    public void insertWorkspaceQuotaUsage(String userId, String groupId, String botId, long usedBytes,
            LocalDateTime reportedAt) {
    }

    @Override
    public void updateWorkspaceQuotaUsage(String userId, String groupId, String botId, long usedBytes,
            LocalDateTime reportedAt) {
    }

    @Override
    public void close() {
    }
}
