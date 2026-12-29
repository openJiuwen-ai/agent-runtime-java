/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.applicationconfig;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.runtime.foundation.configcontract.PyCompat;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Port of manager_server/core/application_config/memory_config.py ({@code MemoryConfigService}).
 *
 * <p>Memory configuration service: wraps the database operations and the Gateway push (push to the Gateway
 * first, then write the Manager DB).
 *
 * @since 2026-12-18
 */
@Service
public class MemoryConfigService {
    private static final String TABLE = MemoryConfig.MEMORY_CONFIG_TABLE;
    private static final String DEFAULT_SOURCE = "manager";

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
    public MemoryConfigService(DbHandler handler, Client client, ObjectProvider<Clock> clock) {
        this.handler = handler;
        this.client = client;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * Returns the memory configuration of an instance.
     *
     * @param clusterId instance (cluster) id
     * @return the configuration dictionary, empty when none is stored
     */
    public Optional<Map<String, Object>> get(String clusterId) {
        return handler.get(TABLE, Map.of("cluster_id", clusterId)).map(MemoryConfig::rowToDict);
    }

    /**
     * Creates or updates the memory configuration with the default source {@code "manager"}.
     *
     * @param clusterId instance (cluster) id
     * @param body memory body
     * @return the stored configuration dictionary
     * @throws IllegalArgumentException on an invalid body, Gateway sync failure or DB write failure
     */
    public Map<String, Object> upsert(String clusterId, Map<String, Object> body) {
        return upsert(clusterId, body, DEFAULT_SOURCE);
    }

    /**
     * Creates or updates the memory configuration: validates the body, PUTs {@code {"body": body}} to the Gateway,
     * then writes the Manager DB (the revision is incremented on update).
     *
     * @param clusterId instance (cluster) id
     * @param body memory body
     * @param source configuration source recorded in the DB
     * @return the stored configuration dictionary
     * @throws IllegalArgumentException on an invalid body, Gateway sync failure or DB write failure
     */
    public Map<String, Object> upsert(String clusterId, Map<String, Object> body, String source) {
        MemoryConfig.validateMemoryBody(body);
        OffsetDateTime now = AppConfigRowValues.utcNow(clock);
        Optional<Map<String, Object>> existing = handler.get(TABLE, Map.of("cluster_id", clusterId));

        Map<String, Object> gatewayBody = new LinkedHashMap<>();
        gatewayBody.put("body", body);
        try {
            client.gatewayRequest(clusterId, "PUT", MemoryConfig.GATEWAY_PATH, gatewayBody);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": any push failure becomes a ValueError for the router.
            throw AppConfigRowValues.gatewaySyncFailed(exc);
        }

        if (existing.isPresent()) {
            Map<String, Object> updateData = new LinkedHashMap<>();
            updateData.put("body", body);
            updateData.put("source", source);
            updateData.put("updated_at", now);
            updateData.put("revision",
                    AppConfigRowValues.pyInt(orOne(AppConfigRowValues.attr(existing.get(), "revision", 1))) + 1);
            return handler.update(TABLE, Map.of("cluster_id", clusterId), updateData)
                    .map(MemoryConfig::rowToDict)
                    .orElseThrow(() -> new IllegalArgumentException("failed to update memory config"));
        }

        Map<String, Object> rowData = new LinkedHashMap<>();
        rowData.put("cluster_id", clusterId);
        rowData.put("body", body);
        rowData.put("source", source);
        rowData.put("revision", 1);
        rowData.put("created_at", now);
        rowData.put("updated_at", now);
        Map<String, Object> created = handler.create(TABLE, rowData);
        if (created == null) {
            throw new IllegalArgumentException("failed to create memory config");
        }
        return MemoryConfig.rowToDict(created);
    }

    /**
     * Deletes the memory configuration: DELETE on the Gateway first, then the Manager DB row.
     *
     * @param clusterId instance (cluster) id
     * @throws IllegalArgumentException when not found ({@code "memory config not found"}), on Gateway sync failure
     *     or when the delete fails
     */
    public void delete(String clusterId) {
        Optional<Map<String, Object>> existing = handler.get(TABLE, Map.of("cluster_id", clusterId));
        if (existing.isEmpty()) {
            throw new IllegalArgumentException("memory config not found");
        }
        try {
            client.gatewayRequest(clusterId, "DELETE", MemoryConfig.GATEWAY_PATH, new LinkedHashMap<>());
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": any push failure becomes a ValueError for the router.
            throw AppConfigRowValues.gatewaySyncFailed(exc);
        }
        boolean deleted = handler.delete(TABLE, Map.of("cluster_id", clusterId));
        if (!deleted) {
            throw new IllegalArgumentException("failed to delete memory config");
        }
    }

    private static Object orOne(Object value) {
        return PyCompat.truthy(value) ? value : 1;
    }
}
