/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The rows of the gateway database that the enterprise capabilities use besides the templates (design D1).
 *
 * <p>The same JDBC store that reads the templates answers these; the interface is separate so that the
 * configuration loader stays small. Every read throws {@link IllegalStateException} when the database cannot
 * be queried: a caller decides whether that fails its request or keeps its last known data.
 *
 * @since 2026-12-23
 */
public interface GatewayAccess extends AutoCloseable {
    /**
     * The answer of the personal edition: no policy, no stored usage, nothing written.
     */
    GatewayAccess NONE = new GatewayAccess() {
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
            return Optional.empty();
        }

        @Override
        public Optional<Map<String, Object>> findWorkspaceQuotaUsage(String userId, String groupId,
                                                                     String botId) {
            return Optional.empty();
        }

        @Override
        public void insertWorkspaceQuotaUsage(String userId, String groupId, String botId, long usedBytes,
                                              LocalDateTime reportedAt) {
            // The personal edition reports nothing.
        }

        @Override
        public void updateWorkspaceQuotaUsage(String userId, String groupId, String botId, long usedBytes,
                                              LocalDateTime reportedAt) {
            // The personal edition reports nothing.
        }

        @Override
        public void close() {
            // Nothing to release.
        }
    };

    /**
     * Reads the enabled workspace quota policies, in the order of their priority.
     *
     * @return the {@code workspace_quota_policy} rows
     */
    List<Map<String, Object>> findWorkspaceQuotaPolicies();

    /**
     * Reads the logging configuration rows.
     *
     * @return the {@code logging_config} rows, usually one
     */
    List<Map<String, Object>> findLoggingConfigs();

    /**
     * Reads the enterprise task-memory configuration row, if one has been published.
     *
     * @return the {@code task_memory_config} row, empty when no configuration exists
     */
    default Optional<Map<String, Object>> findTaskMemoryConfig() {
        return Optional.empty();
    }

    /**
     * Reads the preferred-language row of one user.
     *
     * @param userId the user id, or {@code __default__} for the default row
     * @return the {@code user_preference} row, empty when there is none
     */
    Optional<Map<String, Object>> findUserPreference(String userId);

    /**
     * Reads the stored usage of one identity.
     *
     * @param userId  the user of the identity
     * @param groupId the group of the identity
     * @param botId   the bot of the identity
     * @return the {@code workspace_quota_usage} row, empty when there is none
     */
    Optional<Map<String, Object>> findWorkspaceQuotaUsage(String userId, String groupId, String botId);

    /**
     * Stores the first usage of an identity.
     *
     * @param userId     the user of the identity
     * @param groupId    the group of the identity
     * @param botId      the bot of the identity
     * @param usedBytes  the bytes the profile uses
     * @param reportedAt the time of the measurement
     */
    void insertWorkspaceQuotaUsage(String userId, String groupId, String botId, long usedBytes,
                                   LocalDateTime reportedAt);

    /**
     * Updates the stored usage of an identity.
     *
     * @param userId     the user of the identity
     * @param groupId    the group of the identity
     * @param botId      the bot of the identity
     * @param usedBytes  the bytes the profile uses
     * @param reportedAt the time of the measurement
     */
    void updateWorkspaceQuotaUsage(String userId, String groupId, String botId, long usedBytes,
                                   LocalDateTime reportedAt);

    /**
     * Releases the connections the access holds.
     */
    @Override
    void close();
}
