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
 * Port of manager_server/core/application_config/audit_log_config.py ({@code AuditLogConfigService}).
 *
 * <p>Audit-log configuration service: pre-check, push to the Gateway first, then write the Manager DB.
 *
 * @since 2026-12-18
 */
@Service
public class AuditLogConfigService {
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
    public AuditLogConfigService(DbHandler handler, Client client, ObjectProvider<Clock> clock) {
        this.handler = handler;
        this.client = client;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * Returns the audit-log configuration of an instance.
     *
     * @param clusterId instance (cluster) id
     * @return the configuration dictionary, empty when none is stored
     */
    public Optional<Map<String, Object>> get(String clusterId) {
        return handler.get(AuditLogConfig.AUDIT_LOG_CONFIG_TABLE, Map.of("cluster_id", clusterId))
                .map(AuditLogConfig::rowToDict);
    }

    /**
     * Creates or replaces the audit-log configuration with {@code source="manager"}.
     *
     * @param clusterId instance (cluster) id
     * @param payload request payload
     * @return the stored configuration dictionary
     * @throws IllegalArgumentException on validation, gateway or DB failures (Python {@code ValueError})
     */
    public Map<String, Object> upsert(String clusterId, Map<String, ?> payload) {
        return upsert(clusterId, payload, "manager");
    }

    /**
     * Creates or replaces the audit-log configuration.
     *
     * @param clusterId instance (cluster) id
     * @param payload request payload
     * @param source config source written to the row and the Gateway body
     * @return the stored configuration dictionary
     * @throws IllegalArgumentException on validation, gateway or DB failures (Python {@code ValueError})
     */
    public Map<String, Object> upsert(String clusterId, Map<String, ?> payload, String source) {
        Map<String, Object> body = AuditLogConfig.precheckAndBuildBody(payload);
        Map<String, Object> flat = AuditLogConfig.projectFlatColumns(body);
        OffsetDateTime now = AppConfigRowValues.utcNow(clock);
        Optional<Map<String, Object>> existing =
                handler.get(AuditLogConfig.AUDIT_LOG_CONFIG_TABLE, Map.of("cluster_id", clusterId));

        int revision = existing
                .map(row -> AuditLogConfig.revisionOf(AuditLogConfig.attr(row, "revision", 1)) + 1)
                .orElse(1);

        Map<String, Object> gatewayBody = AuditLogConfig.gatewayBodyFromParts(flat, body, source, revision);
        try {
            client.gatewayRequest(clusterId, "PUT", AuditLogConfig.GATEWAY_PATH, gatewayBody);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": any push failure becomes a ValueError for the router.
            throw AuditLogConfig.syncFailure(exc);
        }

        if (existing.isPresent()) {
            Map<String, Object> updateData = new LinkedHashMap<>(flat);
            updateData.put("body", body);
            updateData.put("source", source);
            updateData.put("revision", revision);
            updateData.put("updated_at", now);
            Map<String, Object> updated = handler
                    .update(AuditLogConfig.AUDIT_LOG_CONFIG_TABLE, Map.of("cluster_id", clusterId), updateData)
                    .orElseThrow(() -> new IllegalArgumentException("failed to update audit log config"));
            return AuditLogConfig.rowToDict(updated);
        }

        Map<String, Object> rowData = new LinkedHashMap<>();
        rowData.put("cluster_id", clusterId);
        rowData.putAll(flat);
        rowData.put("body", body);
        rowData.put("source", source);
        rowData.put("revision", revision);
        rowData.put("created_at", now);
        rowData.put("updated_at", now);
        Map<String, Object> created = handler.create(AuditLogConfig.AUDIT_LOG_CONFIG_TABLE, rowData);
        if (created == null) {
            throw new IllegalArgumentException("failed to create audit log config");
        }
        return AuditLogConfig.rowToDict(created);
    }

    /**
     * Deletes the audit-log configuration (Gateway first, then the DB).
     *
     * @param clusterId instance (cluster) id
     * @throws IllegalArgumentException when not found or when the gateway/DB delete fails
     */
    public void delete(String clusterId) {
        if (handler.get(AuditLogConfig.AUDIT_LOG_CONFIG_TABLE, Map.of("cluster_id", clusterId)).isEmpty()) {
            throw new IllegalArgumentException("audit log config not found");
        }
        try {
            client.gatewayRequest(clusterId, "DELETE", AuditLogConfig.GATEWAY_PATH, new LinkedHashMap<>());
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": any push failure becomes a ValueError for the router.
            throw AuditLogConfig.syncFailure(exc);
        }
        boolean deleted = handler.delete(AuditLogConfig.AUDIT_LOG_CONFIG_TABLE, Map.of("cluster_id", clusterId));
        if (!deleted) {
            throw new IllegalArgumentException("failed to delete audit log config");
        }
    }
}
