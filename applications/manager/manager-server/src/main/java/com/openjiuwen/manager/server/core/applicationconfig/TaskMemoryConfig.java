/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.applicationconfig;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.runtime.foundation.configcontract.PyCompat;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * Port of manager_server/core/application_config/task_memory_config.py.
 *
 * <p>Task-memory configuration business logic: database operations plus Gateway push. This class holds the
 * module-level functions and helpers; the service class is {@link TaskMemoryConfigService} and the parameter
 * dataclass is {@link TaskMemoryUpsertParams}.
 *
 * @since 2026-12-18
 */
@Component
public class TaskMemoryConfig {
    /** Python {@code _TASK_MEMORY_CONFIG_TABLE}. */
    static final String TASK_MEMORY_CONFIG_TABLE = "task_memory_config";

    /** Gateway path of the task-memory configuration. */
    static final String GATEWAY_PATH = "/api/v1/task-memory";

    /** Python {@code _VALID_ALGOS}. */
    static final Set<String> VALID_ALGOS = Set.of("ACE", "ReasoningBank", "ReMe");

    private final Client client;

    /**
     * Creates the module bean.
     *
     * @param client Manager to Gateway config push client ({@code gateway_request})
     */
    public TaskMemoryConfig(Client client) {
        this.client = client;
    }

    /**
     * Full sync: PUTs the task-memory configuration of this instance stored in the Manager DB to the Gateway.
     * Python {@code push_task_memory_config_sync_to_gateway}.
     *
     * @param handler DB handler
     * @param clusterId instance (cluster) id
     * @return the gateway response, or the "not synced" envelope when no row exists
     * @throws IllegalArgumentException when {@code clusterId} is blank
     */
    public Map<String, Object> pushTaskMemoryConfigSyncToGateway(DbHandler handler, String clusterId) {
        String jid = AppConfigRowValues.stripOrEmpty(clusterId);
        if (jid.isEmpty()) {
            throw new IllegalArgumentException("cluster_id is required");
        }
        Optional<Map<String, Object>> row = handler.get(TASK_MEMORY_CONFIG_TABLE, Map.of("cluster_id", jid));
        if (row.isEmpty()) {
            return AppConfigRowValues.notSynced();
        }
        return client.gatewayRequest(jid, "PUT", GATEWAY_PATH, rowToGatewayBody(row.get()));
    }

    /**
     * Python {@code _validate_algo}: strips the value and checks it against {@link #VALID_ALGOS}.
     *
     * @param value raw algorithm, may be {@code null}
     * @param fieldName field name used in the error message
     * @return the algorithm, empty when {@code value} is {@code null} or blank
     * @throws IllegalArgumentException when a non-blank value is not a valid algorithm
     */
    static Optional<String> validateAlgo(String value, String fieldName) {
        if (value == null) {
            return Optional.empty();
        }
        String normalized = value.strip();
        if (!normalized.isEmpty() && !VALID_ALGOS.contains(normalized)) {
            throw new IllegalArgumentException("invalid " + fieldName + ": " + PyCompat.repr(value)
                    + " (valid: " + PyCompat.repr(PyCompat.sorted(VALID_ALGOS)) + ")");
        }
        return normalized.isEmpty() ? Optional.empty() : Optional.of(normalized);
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
        out.put("enabled", AppConfigRowValues.attr(row, "enabled", false));
        out.put("llm_model", AppConfigRowValues.attr(row, "llm_model", ""));
        out.put("embedding_model", AppConfigRowValues.attr(row, "embedding_model", ""));
        out.put("api_key", AppConfigRowValues.attr(row, "api_key", ""));
        out.put("api_base", AppConfigRowValues.attr(row, "api_base", ""));
        out.put("retrieval_algo", AppConfigRowValues.attr(row, "retrieval_algo", ""));
        out.put("summary_algo", AppConfigRowValues.attr(row, "summary_algo", ""));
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
        out.put("enabled", PyCompat.truthy(AppConfigRowValues.attr(row, "enabled", false)));
        out.put("llm_model", AppConfigRowValues.strOrEmpty(AppConfigRowValues.attr(row, "llm_model", "")));
        out.put("embedding_model",
                AppConfigRowValues.strOrEmpty(AppConfigRowValues.attr(row, "embedding_model", "")));
        out.put("api_key", AppConfigRowValues.strOrEmpty(AppConfigRowValues.attr(row, "api_key", "")));
        out.put("api_base", AppConfigRowValues.strOrEmpty(AppConfigRowValues.attr(row, "api_base", "")));
        out.put("retrieval_algo", emptyToNull(AppConfigRowValues.attr(row, "retrieval_algo", "")));
        out.put("summary_algo", emptyToNull(AppConfigRowValues.attr(row, "summary_algo", "")));
        return out;
    }

    /**
     * Python {@code str(value or "") or None}.
     *
     * @param value raw value
     * @return the string, or {@code null} when it is empty
     */
    private static String emptyToNull(Object value) {
        String text = AppConfigRowValues.strOrEmpty(value);
        return text.isEmpty() ? null : text;
    }
}
