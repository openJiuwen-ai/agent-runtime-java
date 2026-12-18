/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.applicationconfig;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Port of manager_server/core/application_config/cron_policy.py ({@code CronPolicyService}).
 *
 * <p>Per-instance cron policy service: push to the Gateway first, then write the Manager DB.
 *
 * @since 2026-12-18
 */
@Service
public class CronPolicyService {
    private final DbHandler handler;
    private final Client client;
    private final Clock clock;

    /**
     * Creates the service.
     *
     * @param handler DB handler
     * @param client Manager to Gateway config push client
     * @param clock clock provider (defaults to {@link Clock#systemUTC()} when no bean exists)
     */
    public CronPolicyService(DbHandler handler, Client client, ObjectProvider<Clock> clock) {
        this.handler = handler;
        this.client = client;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * Returns the cron policy of an instance.
     *
     * @param clusterId instance (cluster) id
     * @return the policy dictionary, empty when none is stored
     */
    public Optional<Map<String, Object>> get(String clusterId) {
        return handler.get(CronPolicy.CRON_POLICY_TABLE, Map.of("cluster_id", clusterId)).map(CronPolicy::rowToDict);
    }

    /**
     * Creates or updates the cron policy.
     *
     * @param clusterId instance (cluster) id
     * @param maxJobsPerUser raw limit (validated like Python {@code _require_limit})
     * @return the stored policy dictionary
     * @throws IllegalArgumentException on validation, gateway or DB failures (Python {@code ValueError})
     */
    public Map<String, Object> upsert(String clusterId, Object maxJobsPerUser) {
        long limit = CronPolicy.requireLimit(maxJobsPerUser);
        OffsetDateTime now = AppConfigRowValues.utcNow(clock);
        Map<String, Object> gatewayBody = new LinkedHashMap<>();
        gatewayBody.put("max_jobs_per_user", limit);
        try {
            client.gatewayRequest(clusterId, "PUT", CronPolicy.GATEWAY_PATH, gatewayBody);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": any push failure becomes a ValueError for the router.
            throw AuditLogConfig.syncFailure(exc);
        }

        Optional<Map<String, Object>> existing =
                handler.get(CronPolicy.CRON_POLICY_TABLE, Map.of("cluster_id", clusterId));
        if (existing.isPresent()) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("max_jobs_per_user", limit);
            data.put("updated_at", now);
            Map<String, Object> updated = handler
                    .update(CronPolicy.CRON_POLICY_TABLE, Map.of("cluster_id", clusterId), data)
                    .orElseThrow(() -> new IllegalArgumentException("failed to update cron policy"));
            return CronPolicy.rowToDict(updated);
        }

        Map<String, Object> rowData = new LinkedHashMap<>();
        rowData.put("cluster_id", clusterId);
        rowData.put("max_jobs_per_user", limit);
        rowData.put("created_at", now);
        rowData.put("updated_at", now);
        Map<String, Object> created = handler.create(CronPolicy.CRON_POLICY_TABLE, rowData);
        if (created == null) {
            throw new IllegalArgumentException("failed to create cron policy");
        }
        return CronPolicy.rowToDict(created);
    }

    /**
     * Deletes the cron policy (Gateway first, then the DB).
     *
     * @param clusterId instance (cluster) id
     * @throws IllegalArgumentException when not found or when the gateway/DB delete fails
     */
    public void delete(String clusterId) {
        if (handler.get(CronPolicy.CRON_POLICY_TABLE, Map.of("cluster_id", clusterId)).isEmpty()) {
            throw new IllegalArgumentException("cron policy not found");
        }
        try {
            client.gatewayRequest(clusterId, "DELETE", CronPolicy.GATEWAY_PATH, new LinkedHashMap<>());
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": any push failure becomes a ValueError for the router.
            throw AuditLogConfig.syncFailure(exc);
        }
        boolean deleted = handler.delete(CronPolicy.CRON_POLICY_TABLE, Map.of("cluster_id", clusterId));
        if (!deleted) {
            throw new IllegalArgumentException("failed to delete cron policy");
        }
    }
}
