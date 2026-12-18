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
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Port of manager_server/core/application_config/content_masking_config.py ({@code ContentMaskingConfigService}).
 *
 * <p>Outbound web content masking configuration: a single document per instance; PUT replaces it as a whole,
 * DELETE falls back to the Gateway's {@code config.yaml}.
 *
 * @since 2026-12-18
 */
@Service
public class ContentMaskingConfigService {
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
    public ContentMaskingConfigService(DbHandler handler, Client client, ObjectProvider<Clock> clock) {
        this.handler = handler;
        this.client = client;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * Returns the content masking configuration of an instance.
     *
     * @param clusterId instance (cluster) id
     * @return the configuration dictionary, empty when none is stored
     */
    public Optional<Map<String, Object>> get(String clusterId) {
        return handler.get(ContentMaskingConfig.CONTENT_MASKING_TABLE, Map.of("cluster_id", clusterId))
                .map(ContentMaskingConfig::rowToDict);
    }

    /**
     * Creates or replaces the configuration: pushes to the Gateway first and writes the Manager mirror table only
     * after success (same as logging/audit-log).
     *
     * @param clusterId instance (cluster) id
     * @param enabled whether masking is enabled
     * @param rules raw rules ({@code null}, JSON array string or list of objects)
     * @return the stored configuration dictionary
     * @throws IllegalArgumentException on validation, gateway or DB failures (Python {@code ValueError})
     */
    public Map<String, Object> upsert(String clusterId, boolean enabled, Object rules) {
        List<Map<String, String>> cleaned = ContentMaskingConfig.normalizeRules(rules);
        Map<String, Object> gatewayBody = new LinkedHashMap<>();
        gatewayBody.put("enabled", enabled);
        gatewayBody.put("rules", cleaned);

        try {
            client.gatewayRequest(clusterId, "PUT", ContentMaskingConfig.GATEWAY_PATH, gatewayBody);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": any push failure becomes a ValueError for the router.
            throw AuditLogConfig.syncFailure(exc);
        }

        OffsetDateTime now = AppConfigRowValues.utcNow(clock);
        Optional<Map<String, Object>> existing =
                handler.get(ContentMaskingConfig.CONTENT_MASKING_TABLE, Map.of("cluster_id", clusterId));
        if (existing.isPresent()) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("enabled", enabled);
            data.put("rules", cleaned);
            data.put("source", "manager");
            data.put("revision", AuditLogConfig.revisionOf(AuditLogConfig.attr(existing.get(), "revision", 1)) + 1);
            data.put("updated_at", now);
            Map<String, Object> updated = handler
                    .update(ContentMaskingConfig.CONTENT_MASKING_TABLE, Map.of("cluster_id", clusterId), data)
                    .orElseThrow(() -> new IllegalArgumentException("failed to update content masking config"));
            return ContentMaskingConfig.rowToDict(updated);
        }

        Map<String, Object> rowData = new LinkedHashMap<>();
        rowData.put("cluster_id", clusterId);
        rowData.put("enabled", enabled);
        rowData.put("rules", cleaned);
        rowData.put("source", "manager");
        rowData.put("revision", 1);
        rowData.put("created_at", now);
        rowData.put("updated_at", now);
        Map<String, Object> created = handler.create(ContentMaskingConfig.CONTENT_MASKING_TABLE, rowData);
        if (created == null) {
            throw new IllegalArgumentException("failed to create content masking config");
        }
        return ContentMaskingConfig.rowToDict(created);
    }

    /**
     * Deletes the configuration (Gateway first, then the DB).
     *
     * @param clusterId instance (cluster) id
     * @throws IllegalArgumentException when not found or when the gateway/DB delete fails
     */
    public void delete(String clusterId) {
        if (handler.get(ContentMaskingConfig.CONTENT_MASKING_TABLE, Map.of("cluster_id", clusterId)).isEmpty()) {
            throw new IllegalArgumentException("content masking config not found");
        }
        try {
            client.gatewayRequest(clusterId, "DELETE", ContentMaskingConfig.GATEWAY_PATH, new LinkedHashMap<>());
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": any push failure becomes a ValueError for the router.
            throw AuditLogConfig.syncFailure(exc);
        }
        boolean deleted = handler.delete(ContentMaskingConfig.CONTENT_MASKING_TABLE, Map.of("cluster_id", clusterId));
        if (!deleted) {
            throw new IllegalArgumentException("failed to delete content masking config");
        }
    }
}
