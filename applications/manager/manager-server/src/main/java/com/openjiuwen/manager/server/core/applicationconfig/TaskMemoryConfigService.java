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
 * Port of manager_server/core/application_config/task_memory_config.py ({@code TaskMemoryConfigService}).
 *
 * <p>Task-memory configuration service: wraps the database operations and the Gateway push (push to the Gateway
 * first, then write the Manager DB).
 *
 * @since 2026-12-18
 */
@Service
public class TaskMemoryConfigService {
    private static final String TABLE = TaskMemoryConfig.TASK_MEMORY_CONFIG_TABLE;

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
    public TaskMemoryConfigService(DbHandler handler, Client client, ObjectProvider<Clock> clock) {
        this.handler = handler;
        this.client = client;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * Creates or updates the task-memory configuration. On update, empty strings and {@code null} algorithms keep
     * the stored values (both in the Gateway body and in the DB update).
     *
     * @param clusterId instance (cluster) id
     * @param params upsert parameters
     * @return the stored configuration dictionary
     * @throws IllegalArgumentException on an invalid algorithm, Gateway sync failure or DB write failure
     */
    public Map<String, Object> upsert(String clusterId, TaskMemoryUpsertParams params) {
        boolean enabled = params.enabled();
        String llmModel = params.llmModel().strip();
        String embeddingModel = params.embeddingModel().strip();
        String apiKey = params.apiKey().strip();
        String apiBase = params.apiBase().strip();
        Optional<String> retrievalAlgo = TaskMemoryConfig.validateAlgo(params.retrievalAlgo(), "retrieval_algo");
        Optional<String> summaryAlgo = TaskMemoryConfig.validateAlgo(params.summaryAlgo(), "summary_algo");

        Optional<Map<String, Object>> existing = handler.get(TABLE, Map.of("cluster_id", clusterId));

        OffsetDateTime now = AppConfigRowValues.utcNow(clock);
        Map<String, Object> gatewayBody = new LinkedHashMap<>();
        gatewayBody.put("enabled", enabled);
        if (existing.isPresent()) {
            Map<String, Object> row = existing.get();
            gatewayBody.put("llm_model", keepOrStored(llmModel, row, "llm_model"));
            gatewayBody.put("embedding_model", keepOrStored(embeddingModel, row, "embedding_model"));
            gatewayBody.put("api_key", keepOrStored(apiKey, row, "api_key"));
            gatewayBody.put("api_base", keepOrStored(apiBase, row, "api_base"));
            gatewayBody.put("retrieval_algo", retrievalAlgo.orElseGet(() -> storedStr(row, "retrieval_algo")));
            gatewayBody.put("summary_algo", summaryAlgo.orElseGet(() -> storedStr(row, "summary_algo")));
        } else {
            gatewayBody.put("llm_model", llmModel);
            gatewayBody.put("embedding_model", embeddingModel);
            gatewayBody.put("api_key", apiKey);
            gatewayBody.put("api_base", apiBase);
            gatewayBody.put("retrieval_algo", retrievalAlgo.orElse(""));
            gatewayBody.put("summary_algo", summaryAlgo.orElse(""));
        }
        gatewayBody.put("updated_at", AppConfigRowValues.formatTs(now).orElse(null));

        try {
            client.gatewayRequest(clusterId, "PUT", TaskMemoryConfig.GATEWAY_PATH, gatewayBody);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": any push failure becomes a ValueError for the router.
            throw AppConfigRowValues.gatewaySyncFailed(exc);
        }

        if (existing.isPresent()) {
            Map<String, Object> updateData = new LinkedHashMap<>();
            updateData.put("enabled", enabled);
            updateData.put("updated_at", now);
            putIfNotEmpty(updateData, "llm_model", llmModel);
            putIfNotEmpty(updateData, "embedding_model", embeddingModel);
            putIfNotEmpty(updateData, "api_key", apiKey);
            putIfNotEmpty(updateData, "api_base", apiBase);
            retrievalAlgo.ifPresent(value -> updateData.put("retrieval_algo", value));
            summaryAlgo.ifPresent(value -> updateData.put("summary_algo", value));
            return handler.update(TABLE, Map.of("cluster_id", clusterId), updateData)
                    .map(TaskMemoryConfig::rowToDict)
                    .orElseThrow(() -> new IllegalArgumentException("failed to update task_memory config"));
        }

        Map<String, Object> rowData = new LinkedHashMap<>();
        rowData.put("cluster_id", clusterId);
        rowData.put("enabled", enabled);
        rowData.put("llm_model", llmModel);
        rowData.put("embedding_model", embeddingModel);
        rowData.put("api_key", apiKey);
        rowData.put("api_base", apiBase);
        rowData.put("retrieval_algo", retrievalAlgo.orElse(""));
        rowData.put("summary_algo", summaryAlgo.orElse(""));
        rowData.put("created_at", now);
        rowData.put("updated_at", now);
        Map<String, Object> created = handler.create(TABLE, rowData);
        if (created == null) {
            throw new IllegalArgumentException("failed to create task_memory config");
        }
        return TaskMemoryConfig.rowToDict(created);
    }

    /**
     * Returns the task-memory configuration.
     *
     * @param clusterId instance (cluster) id
     * @return the configuration dictionary
     * @throws IllegalArgumentException when not found ({@code "task_memory config not found"})
     */
    public Map<String, Object> get(String clusterId) {
        return handler.get(TABLE, Map.of("cluster_id", clusterId))
                .map(TaskMemoryConfig::rowToDict)
                .orElseThrow(() -> new IllegalArgumentException("task_memory config not found"));
    }

    /**
     * Deletes the task-memory configuration: DELETE on the Gateway first, then the Manager DB row.
     *
     * @param clusterId instance (cluster) id
     * @throws IllegalArgumentException when not found ({@code "task_memory config not found"}), on Gateway sync
     *     failure or when the delete fails
     */
    public void delete(String clusterId) {
        Optional<Map<String, Object>> existing = handler.get(TABLE, Map.of("cluster_id", clusterId));
        if (existing.isEmpty()) {
            throw new IllegalArgumentException("task_memory config not found");
        }
        try {
            client.gatewayRequest(clusterId, "DELETE", TaskMemoryConfig.GATEWAY_PATH, new LinkedHashMap<>());
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": any push failure becomes a ValueError for the router.
            throw AppConfigRowValues.gatewaySyncFailed(exc);
        }
        boolean deleted = handler.delete(TABLE, Map.of("cluster_id", clusterId));
        if (!deleted) {
            throw new IllegalArgumentException("failed to delete task_memory config");
        }
    }

    private static String keepOrStored(String value, Map<String, Object> row, String column) {
        return value.isEmpty() ? storedStr(row, column) : value;
    }

    private static String storedStr(Map<String, Object> row, String column) {
        return AppConfigRowValues.strOrEmpty(AppConfigRowValues.attr(row, column, ""));
    }

    private static void putIfNotEmpty(Map<String, Object> target, String column, String value) {
        if (!value.isEmpty()) {
            target.put(column, value);
        }
    }
}
