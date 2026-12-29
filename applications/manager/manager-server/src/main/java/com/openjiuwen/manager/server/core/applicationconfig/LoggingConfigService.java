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
 * Port of manager_server/core/application_config/logging_config.py ({@code LoggingConfigService}).
 *
 * <p>Logging configuration service: wraps the database operations and the Gateway push (push to the Gateway
 * first, then write the Manager DB).
 *
 * @since 2026-12-18
 */
@Service
public class LoggingConfigService {
    private static final String TABLE = LoggingConfig.LOGGING_CONFIG_TABLE;
    private static final String[] COMPONENT_FIELDS = {
        "console_level", "gateway", "channel", "agent_server", "full", "harness",
    };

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
    public LoggingConfigService(DbHandler handler, Client client, ObjectProvider<Clock> clock) {
        this.handler = handler;
        this.client = client;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * Returns the logging configuration of an instance.
     *
     * @param clusterId instance (cluster) id
     * @return the configuration dictionary, empty when none is stored
     */
    public Optional<Map<String, Object>> get(String clusterId) {
        return handler.get(TABLE, Map.of("cluster_id", clusterId)).map(LoggingConfig::rowToDict);
    }

    /**
     * Creates or updates the logging configuration: validates the levels, PUTs the merged configuration to the
     * Gateway and then writes the Manager DB. {@code null} component levels keep the stored value on update.
     *
     * @param clusterId instance (cluster) id
     * @param level root level; {@code null} means {@code INFO}
     * @param consoleLevel console level or {@code null}
     * @param gateway gateway component level or {@code null}
     * @param channel channel component level or {@code null}
     * @param agentServer agent-server component level or {@code null}
     * @param full full-log level or {@code null}
     * @param harness harness component level or {@code null}
     * @return the stored configuration dictionary
     * @throws IllegalArgumentException on invalid levels, Gateway sync failure or DB write failure
     */
    public Map<String, Object> upsert(String clusterId, String level, String consoleLevel, String gateway,
            String channel, String agentServer, String full, String harness) {
        Map<String, String> components = new LinkedHashMap<>();
        String normalizedLevel = LoggingConfig.validateLevel(level, "level").orElse("INFO");
        String[] raw = {consoleLevel, gateway, channel, agentServer, full, harness};
        for (int i = 0; i < COMPONENT_FIELDS.length; i++) {
            components.put(COMPONENT_FIELDS[i],
                    LoggingConfig.validateLevel(raw[i], COMPONENT_FIELDS[i]).orElse(null));
        }

        OffsetDateTime now = AppConfigRowValues.utcNow(clock);
        Optional<Map<String, Object>> existing = handler.get(TABLE, Map.of("cluster_id", clusterId));

        Map<String, Object> gatewayBody = new LinkedHashMap<>();
        gatewayBody.put("level", normalizedLevel);
        for (String field : COMPONENT_FIELDS) {
            String value = components.get(field);
            if (existing.isPresent() && value == null) {
                gatewayBody.put(field, AppConfigRowValues.attr(existing.get(), field, null));
            } else {
                gatewayBody.put(field, value);
            }
        }

        try {
            client.gatewayRequest(clusterId, "PUT", LoggingConfig.GATEWAY_PATH, gatewayBody);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": any push failure becomes a ValueError for the router.
            throw AppConfigRowValues.gatewaySyncFailed(exc);
        }

        if (existing.isPresent()) {
            Map<String, Object> updateData = new LinkedHashMap<>();
            updateData.put("level", normalizedLevel);
            updateData.put("updated_at", now);
            for (String field : COMPONENT_FIELDS) {
                String value = components.get(field);
                if (value != null) {
                    updateData.put(field, value);
                }
            }
            return handler.update(TABLE, Map.of("cluster_id", clusterId), updateData)
                    .map(LoggingConfig::rowToDict)
                    .orElseThrow(() -> new IllegalArgumentException("failed to update logging config"));
        }

        Map<String, Object> rowData = new LinkedHashMap<>();
        rowData.put("cluster_id", clusterId);
        rowData.put("level", normalizedLevel);
        for (String field : COMPONENT_FIELDS) {
            rowData.put(field, components.get(field));
        }
        rowData.put("created_at", now);
        rowData.put("updated_at", now);
        Map<String, Object> created = handler.create(TABLE, rowData);
        if (created == null) {
            throw new IllegalArgumentException("failed to create logging config");
        }
        return LoggingConfig.rowToDict(created);
    }

    /**
     * Deletes the logging configuration: DELETE on the Gateway first, then the Manager DB row.
     *
     * @param clusterId instance (cluster) id
     * @throws IllegalArgumentException when not found ({@code "logging config not found"}), on Gateway sync failure
     *     or when the delete fails
     */
    public void delete(String clusterId) {
        Optional<Map<String, Object>> existing = handler.get(TABLE, Map.of("cluster_id", clusterId));
        if (existing.isEmpty()) {
            throw new IllegalArgumentException("logging config not found");
        }
        try {
            client.gatewayRequest(clusterId, "DELETE", LoggingConfig.GATEWAY_PATH, new LinkedHashMap<>());
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": any push failure becomes a ValueError for the router.
            throw AppConfigRowValues.gatewaySyncFailed(exc);
        }
        boolean deleted = handler.delete(TABLE, Map.of("cluster_id", clusterId));
        if (!deleted) {
            throw new IllegalArgumentException("failed to delete logging config");
        }
    }
}
