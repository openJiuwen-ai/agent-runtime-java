/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.applicationconfig;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.runtime.foundation.configcontract.PyCompat;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * Port of manager_server/core/application_config/logging_config.py.
 *
 * <p>Logging configuration business logic: database operations plus Gateway push. This class holds the
 * module-level functions and helpers; the service class is {@link LoggingConfigService}.
 *
 * @since 2026-12-18
 */
@Component
public class LoggingConfig {
    /** Python {@code _LOGGING_CONFIG_TABLE}. */
    static final String LOGGING_CONFIG_TABLE = "logging_config";

    /** Gateway path of the logging configuration. */
    static final String GATEWAY_PATH = "/api/v1/logging";

    /** Python {@code _VALID_LOG_LEVELS}. */
    static final Set<String> VALID_LOG_LEVELS = Set.of("DEBUG", "INFO", "WARNING", "ERROR", "CRITICAL", "NOTSET");

    private static final String DEFAULT_LEVEL = "INFO";

    private final Client client;

    /**
     * Creates the module bean.
     *
     * @param client Manager to Gateway config push client ({@code gateway_request})
     */
    public LoggingConfig(Client client) {
        this.client = client;
    }

    /**
     * Full sync: PUTs the logging configuration of this instance stored in the Manager DB to the Gateway.
     * Python {@code push_logging_config_sync_to_gateway}.
     *
     * @param handler DB handler
     * @param clusterId instance (cluster) id
     * @return the gateway response, or the "not synced" envelope when no row exists
     * @throws IllegalArgumentException when {@code clusterId} is blank
     */
    public Map<String, Object> pushLoggingConfigSyncToGateway(DbHandler handler, String clusterId) {
        String jid = AppConfigRowValues.stripOrEmpty(clusterId);
        if (jid.isEmpty()) {
            throw new IllegalArgumentException("cluster_id is required");
        }
        Optional<Map<String, Object>> row = handler.get(LOGGING_CONFIG_TABLE, Map.of("cluster_id", jid));
        if (row.isEmpty()) {
            return AppConfigRowValues.notSynced();
        }
        return client.gatewayRequest(jid, "PUT", GATEWAY_PATH, rowToGatewayBody(row.get()));
    }

    /**
     * Python {@code _validate_level}: strips and upper-cases a level name and checks it is valid.
     *
     * @param value raw level, may be {@code null}
     * @param fieldName field name used in the error message
     * @return the normalised level, empty when {@code value} is {@code null}
     * @throws IllegalArgumentException when the level is not one of {@link #VALID_LOG_LEVELS}
     */
    static Optional<String> validateLevel(String value, String fieldName) {
        if (value == null) {
            return Optional.empty();
        }
        String normalized = value.strip().toUpperCase(Locale.ROOT);
        if (!VALID_LOG_LEVELS.contains(normalized)) {
            List<String> sorted = PyCompat.sorted(VALID_LOG_LEVELS);
            throw new IllegalArgumentException("invalid " + fieldName + ": " + PyCompat.repr(value)
                    + " (valid: " + PyCompat.repr(sorted) + ")");
        }
        return Optional.of(normalized);
    }

    /**
     * Python {@code _row_to_dict}.
     *
     * @param row DB row
     * @return the API dictionary
     */
    static Map<String, Object> rowToDict(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.get("id"));
        out.put("cluster_id", row.get("cluster_id"));
        out.put("level", AppConfigRowValues.attr(row, "level", DEFAULT_LEVEL));
        out.put("console_level", AppConfigRowValues.attr(row, "console_level", null));
        out.put("gateway", AppConfigRowValues.attr(row, "gateway", null));
        out.put("channel", AppConfigRowValues.attr(row, "channel", null));
        out.put("agent_server", AppConfigRowValues.attr(row, "agent_server", null));
        out.put("full", AppConfigRowValues.attr(row, "full", null));
        out.put("harness", AppConfigRowValues.attr(row, "harness", null));
        out.put("created_at", AppConfigRowValues.formatTs(row.get("created_at")).orElse(null));
        out.put("updated_at", AppConfigRowValues.formatTs(row.get("updated_at")).orElse(null));
        return out;
    }

    /**
     * Python {@code _row_to_gateway_body}.
     *
     * @param row DB row
     * @return the Gateway PUT body
     */
    static Map<String, Object> rowToGatewayBody(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        Object level = AppConfigRowValues.attr(row, "level", DEFAULT_LEVEL);
        out.put("level", PyCompat.truthy(level) ? level : DEFAULT_LEVEL);
        out.put("console_level", AppConfigRowValues.attr(row, "console_level", null));
        out.put("gateway", AppConfigRowValues.attr(row, "gateway", null));
        out.put("channel", AppConfigRowValues.attr(row, "channel", null));
        out.put("agent_server", AppConfigRowValues.attr(row, "agent_server", null));
        out.put("full", AppConfigRowValues.attr(row, "full", null));
        out.put("harness", AppConfigRowValues.attr(row, "harness", null));
        return out;
    }
}
