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
 * Port of manager_server/core/application_config/user_preference_default.py ({@code UserPreferenceDefaultService}).
 *
 * <p>Cluster default language service: push the Gateway {@code __default__} first, then write the Manager mirror.
 * There is no DELETE. Python's {@code _UNSET} sentinel for {@code extras} maps to the two {@code upsert} overloads:
 * {@link #upsert(String, String)} leaves the stored extras untouched, {@link #upsert(String, String, Object)} sets
 * them ({@code null} clears them).
 *
 * @since 2026-12-18
 */
@Service
public class UserPreferenceDefaultService {
    private static final String TABLE = UserPreferenceDefault.TABLE;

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
    public UserPreferenceDefaultService(DbHandler handler, Client client, ObjectProvider<Clock> clock) {
        this.handler = handler;
        this.client = client;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * Returns the cluster default language mirror.
     *
     * @param clusterId instance (cluster) id
     * @return the mirror dictionary, empty when none is stored
     */
    public Optional<Map<String, Object>> get(String clusterId) {
        return handler.get(TABLE, Map.of("cluster_id", clusterId)).map(UserPreferenceDefault::rowToDict);
    }

    /**
     * Sets the cluster default language without touching {@code extras} (Python: {@code extras} not passed).
     *
     * @param clusterId instance (cluster) id
     * @param preferredLanguage {@code zh} or {@code en}
     * @return the stored mirror dictionary
     * @throws IllegalArgumentException on an invalid language, Gateway sync failure or DB write failure
     */
    public Map<String, Object> upsert(String clusterId, String preferredLanguage) {
        return doUpsert(clusterId, preferredLanguage, false, null);
    }

    /**
     * Sets the cluster default language and the extras (Python: {@code extras} passed; {@code null} clears them).
     *
     * @param clusterId instance (cluster) id
     * @param preferredLanguage {@code zh} or {@code en}
     * @param extras JSON object or {@code null}
     * @return the stored mirror dictionary
     * @throws IllegalArgumentException on an invalid language or extras, Gateway sync failure or DB write failure
     */
    public Map<String, Object> upsert(String clusterId, String preferredLanguage, Object extras) {
        return doUpsert(clusterId, preferredLanguage, true, extras);
    }

    private Map<String, Object> doUpsert(String clusterId, String preferredLanguage, boolean extrasProvided,
            Object extras) {
        String lang = UserPreferenceDefault.requireLanguage(preferredLanguage);
        Map<String, Object> extrasValue = extrasProvided
                ? UserPreferenceDefault.normalizeExtras(extras).orElse(null)
                : null;
        OffsetDateTime now = AppConfigRowValues.utcNow(clock);
        Map<String, Object> gatewayBody = new LinkedHashMap<>();
        gatewayBody.put("preferred_language", lang);
        if (extrasProvided) {
            gatewayBody.put("extras", extrasValue);
        }
        try {
            client.gatewayRequest(clusterId, "PUT", UserPreferenceDefault.GATEWAY_PATH, gatewayBody);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": any push failure becomes a ValueError for the router.
            throw AppConfigRowValues.gatewaySyncFailed(exc);
        }

        Optional<Map<String, Object>> existing = handler.get(TABLE, Map.of("cluster_id", clusterId));
        if (existing.isPresent()) {
            Map<String, Object> updates = new LinkedHashMap<>();
            updates.put("preferred_language", lang);
            updates.put("updated_at", now);
            if (extrasProvided) {
                updates.put("extras", extrasValue);
            }
            return handler.update(TABLE, Map.of("cluster_id", clusterId), updates)
                    .map(UserPreferenceDefault::rowToDict)
                    .orElseThrow(() -> new IllegalArgumentException("failed to update user preference default"));
        }

        Map<String, Object> rowData = new LinkedHashMap<>();
        rowData.put("cluster_id", clusterId);
        rowData.put("preferred_language", lang);
        rowData.put("extras", extrasProvided ? extrasValue : null);
        rowData.put("created_at", now);
        rowData.put("updated_at", now);
        Map<String, Object> created = handler.create(TABLE, rowData);
        if (created == null) {
            throw new IllegalArgumentException("failed to create user preference default");
        }
        return UserPreferenceDefault.rowToDict(created);
    }
}
