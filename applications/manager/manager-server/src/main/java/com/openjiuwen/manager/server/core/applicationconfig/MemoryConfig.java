/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.applicationconfig;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.runtime.foundation.configcontract.PyCompat;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * Port of manager_server/core/application_config/memory_config.py.
 *
 * <p>Memory configuration business logic: database operations plus Gateway push. This class holds the
 * module-level functions and helpers; the service class is {@link MemoryConfigService}.
 *
 * @since 2026-12-18
 */
@Component
public class MemoryConfig {
    /** Python {@code _MEMORY_CONFIG_TABLE}. */
    static final String MEMORY_CONFIG_TABLE = "memory_config";

    /** Gateway path of the memory configuration. */
    static final String GATEWAY_PATH = "/api/v1/memory";

    /** Python {@code _VALID_ENGINES}. */
    static final Set<String> VALID_ENGINES = Set.of("builtin", "external", "both", "none");

    /** Python {@code _VALID_MODES}. */
    static final Set<String> VALID_MODES = Set.of("local", "cloud");

    private final Client client;

    /**
     * Creates the module bean.
     *
     * @param client Manager to Gateway config push client ({@code gateway_request})
     */
    public MemoryConfig(Client client) {
        this.client = client;
    }

    /**
     * Full sync: PUTs the memory configuration of this instance stored in the Manager DB to the Gateway.
     * Python {@code push_memory_config_sync_to_gateway}.
     *
     * @param handler DB handler
     * @param clusterId instance (cluster) id
     * @return the gateway response, or the "not synced" envelope when no row exists
     * @throws IllegalArgumentException when {@code clusterId} is blank
     */
    public Map<String, Object> pushMemoryConfigSyncToGateway(DbHandler handler, String clusterId) {
        String jid = AppConfigRowValues.stripOrEmpty(clusterId);
        if (jid.isEmpty()) {
            throw new IllegalArgumentException("cluster_id is required");
        }
        Optional<Map<String, Object>> row = handler.get(MEMORY_CONFIG_TABLE, Map.of("cluster_id", jid));
        if (row.isEmpty()) {
            return AppConfigRowValues.notSynced();
        }
        Object body = AppConfigRowValues.attr(row.get(), "body", null);
        Object pushed;
        if (body instanceof Map) {
            pushed = copyDict((Map<?, ?>) body);
        } else {
            pushed = PyCompat.truthy(body) ? body : new LinkedHashMap<String, Object>();
        }
        Map<String, Object> gatewayBody = new LinkedHashMap<>();
        gatewayBody.put("body", pushed);
        return client.gatewayRequest(jid, "PUT", GATEWAY_PATH, gatewayBody);
    }

    /**
     * Python {@code _row_to_dict}.
     *
     * @param row DB row
     * @return the API dictionary
     */
    static Map<String, Object> rowToDict(Map<String, Object> row) {
        Object body = AppConfigRowValues.attr(row, "body", null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.get("id"));
        out.put("cluster_id", row.get("cluster_id"));
        out.put("body", body instanceof Map ? copyDict((Map<?, ?>) body) : body);
        out.put("source", AppConfigRowValues.attr(row, "source", "manager"));
        out.put("revision", AppConfigRowValues.attr(row, "revision", 1));
        out.put("created_at", AppConfigRowValues.formatTs(row.get("created_at")).orElse(null));
        out.put("updated_at", AppConfigRowValues.formatTs(row.get("updated_at")).orElse(null));
        return out;
    }

    /**
     * Python {@code _validate_memory_body}: shape checks of the memory body ({@code engine}, {@code mode},
     * {@code external}, {@code forbidden_memory_definition}).
     *
     * @param body the memory body
     * @throws IllegalArgumentException when the body is invalid
     */
    static void validateMemoryBody(Object body) {
        if (!(body instanceof Map)) {
            throw new IllegalArgumentException("body must be an object");
        }
        Map<?, ?> map = (Map<?, ?>) body;
        Object engine = map.get("engine");
        if (engine != null) {
            String value = PyCompat.str(engine).strip().toLowerCase(Locale.ROOT);
            if (!value.isEmpty() && !VALID_ENGINES.contains(value)) {
                throw new IllegalArgumentException("invalid memory.engine: " + PyCompat.repr(engine));
            }
        }
        Object mode = map.get("mode");
        if (mode != null) {
            String value = PyCompat.str(mode).strip().toLowerCase(Locale.ROOT);
            if (!value.isEmpty() && !VALID_MODES.contains(value)) {
                throw new IllegalArgumentException("invalid memory.mode: " + PyCompat.repr(mode));
            }
        }
        Object external = map.get("external");
        if (external != null && !(external instanceof Map)) {
            throw new IllegalArgumentException("memory.external must be an object");
        }
        Object forbidden = map.get("forbidden_memory_definition");
        if (forbidden != null && !(forbidden instanceof Map)) {
            throw new IllegalArgumentException("memory.forbidden_memory_definition must be an object");
        }
    }

    /**
     * Python {@code dict(value)}: shallow, insertion-ordered copy.
     *
     * @param source source map
     * @return the copy
     */
    static Map<String, Object> copyDict(Map<?, ?> source) {
        Map<String, Object> out = new LinkedHashMap<>();
        source.forEach((key, value) -> out.put(String.valueOf(key), value));
        return out;
    }
}
