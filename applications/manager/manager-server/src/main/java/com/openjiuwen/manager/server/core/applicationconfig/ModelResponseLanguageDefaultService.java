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
 * Port of manager_server/core/application_config/model_response_language_default.py
 * ({@code ModelResponseLanguageDefaultService}).
 *
 * <p>Cluster default model response language service: push the Gateway first, then write the Manager mirror.
 * There is no DELETE.
 *
 * @since 2026-12-18
 */
@Service
public class ModelResponseLanguageDefaultService {
    private static final String TABLE = ModelResponseLanguageDefault.TABLE;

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
    public ModelResponseLanguageDefaultService(DbHandler handler, Client client, ObjectProvider<Clock> clock) {
        this.handler = handler;
        this.client = client;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * Returns the cluster default model response language.
     *
     * @param clusterId instance (cluster) id
     * @return the mirror dictionary, empty when none is stored
     */
    public Optional<Map<String, Object>> get(String clusterId) {
        return handler.get(TABLE, Map.of("cluster_id", clusterId)).map(ModelResponseLanguageDefault::rowToDict);
    }

    /**
     * Sets the cluster default model response language: PUT to the Gateway first, then create or update the mirror.
     *
     * @param clusterId instance (cluster) id
     * @param modelResponseLanguage {@code auto}, {@code zh} or {@code en} (case/whitespace-insensitive)
     * @return the stored mirror dictionary
     * @throws IllegalArgumentException on an invalid language, Gateway sync failure or DB write failure
     */
    public Map<String, Object> upsert(String clusterId, String modelResponseLanguage) {
        String token = ModelResponseLanguageDefault.requireLanguage(modelResponseLanguage);
        OffsetDateTime now = AppConfigRowValues.utcNow(clock);
        Map<String, Object> gatewayBody = new LinkedHashMap<>();
        gatewayBody.put("model_response_language", token);
        try {
            client.gatewayRequest(clusterId, "PUT", ModelResponseLanguageDefault.GATEWAY_PATH, gatewayBody);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": any push failure becomes a ValueError for the router.
            throw AppConfigRowValues.gatewaySyncFailed(exc);
        }

        Optional<Map<String, Object>> existing = handler.get(TABLE, Map.of("cluster_id", clusterId));
        if (existing.isPresent()) {
            Map<String, Object> updates = new LinkedHashMap<>();
            updates.put("model_response_language", token);
            updates.put("updated_at", now);
            return handler.update(TABLE, Map.of("cluster_id", clusterId), updates)
                    .map(ModelResponseLanguageDefault::rowToDict)
                    .orElseThrow(() -> new IllegalArgumentException(
                            "failed to update model response language default"));
        }

        Map<String, Object> rowData = new LinkedHashMap<>();
        rowData.put("cluster_id", clusterId);
        rowData.put("model_response_language", token);
        rowData.put("created_at", now);
        rowData.put("updated_at", now);
        Map<String, Object> created = handler.create(TABLE, rowData);
        if (created == null) {
            throw new IllegalArgumentException("failed to create model response language default");
        }
        return ModelResponseLanguageDefault.rowToDict(created);
    }
}
