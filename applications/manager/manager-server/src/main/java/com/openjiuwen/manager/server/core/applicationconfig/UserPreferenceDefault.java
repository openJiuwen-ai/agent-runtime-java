/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.applicationconfig;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * Port of manager_server/core/application_config/user_preference_default.py.
 *
 * <p>Cluster default language: Manager DB mirror plus push to the Gateway {@code user_preference.__default__}.
 * There is no DELETE: by design C14 the Manager does not offer deleting the default row; the lifecycle only pushes
 * when a mirror exists. This class holds the module-level functions and helpers; the service class is
 * {@link UserPreferenceDefaultService}. Python {@code PreferredLanguage} is {@code Literal["zh", "en"]},
 * represented here as the validated string.
 *
 * @since 2026-12-18
 */
@Component
public class UserPreferenceDefault {
    /** Python {@code _TABLE}. */
    static final String TABLE = "user_preference_default";

    /** Python {@code _GATEWAY_PATH}. */
    static final String GATEWAY_PATH = "/api/v1/user-preference-default";

    /** Python {@code _ALLOWED}. */
    static final Set<String> ALLOWED = Set.of("zh", "en");

    private static final String LANGUAGE_ERROR = "preferred_language must be zh or en";

    private final Client client;

    /**
     * Creates the module bean.
     *
     * @param client Manager to Gateway config push client ({@code gateway_request})
     */
    public UserPreferenceDefault(Client client) {
        this.client = client;
    }

    /**
     * Full sync: PUTs the Gateway only when a mirror row exists; without a mirror the push is skipped (no
     * {@code __default__} is created automatically). Python {@code push_user_preference_default_sync_to_gateway}.
     *
     * @param handler DB handler
     * @param clusterId instance (cluster) id
     * @return the gateway response, or the "not synced" envelope when no row exists
     * @throws IllegalArgumentException when {@code clusterId} is blank or the stored language is invalid
     */
    public Map<String, Object> pushUserPreferenceDefaultSyncToGateway(DbHandler handler, String clusterId) {
        String jid = AppConfigRowValues.stripOrEmpty(clusterId);
        if (jid.isEmpty()) {
            throw new IllegalArgumentException("cluster_id is required");
        }
        Optional<Map<String, Object>> row = handler.get(TABLE, Map.of("cluster_id", jid));
        if (row.isEmpty()) {
            return AppConfigRowValues.notSynced();
        }
        return client.gatewayRequest(jid, "PUT", GATEWAY_PATH, rowToGatewayBody(row.get()));
    }

    /**
     * Python {@code _require_language}.
     *
     * @param raw raw value
     * @return the normalised language ({@code zh} or {@code en})
     * @throws IllegalArgumentException when the value is not a string or not allowed
     */
    static String requireLanguage(Object raw) {
        if (!(raw instanceof String)) {
            throw new IllegalArgumentException(LANGUAGE_ERROR);
        }
        String lang = ((String) raw).strip().toLowerCase(Locale.ROOT);
        if (!ALLOWED.contains(lang)) {
            throw new IllegalArgumentException(LANGUAGE_ERROR);
        }
        return lang;
    }

    /**
     * Python {@code _normalize_extras}: {@code null} stays {@code null}; otherwise a JSON object that must not carry
     * {@code preferred_language}.
     *
     * @param raw raw extras
     * @return a copy of the extras, empty for {@code null}
     * @throws IllegalArgumentException when the extras are not an object or contain {@code preferred_language}
     */
    static Optional<Map<String, Object>> normalizeExtras(Object raw) {
        if (raw == null) {
            return Optional.empty();
        }
        if (!(raw instanceof Map)) {
            throw new IllegalArgumentException("extras must be a JSON object or null");
        }
        Map<?, ?> map = (Map<?, ?>) raw;
        if (map.containsKey("preferred_language")) {
            throw new IllegalArgumentException("preferred_language must not be stored in extras");
        }
        return Optional.of(MemoryConfig.copyDict(map));
    }

    /**
     * Python {@code _row_extras}: the stored extras when they are a JSON object.
     *
     * @param row DB row
     * @return a copy of the extras, empty when absent or not an object
     */
    static Optional<Map<String, Object>> rowExtras(Map<String, Object> row) {
        Object raw = AppConfigRowValues.attr(row, "extras", null);
        if (raw instanceof Map) {
            return Optional.of(MemoryConfig.copyDict((Map<?, ?>) raw));
        }
        return Optional.empty();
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
        out.put("preferred_language", requireLanguage(AppConfigRowValues.attr(row, "preferred_language", null)));
        out.put("extras", rowExtras(row).orElse(null));
        out.put("created_at", AppConfigRowValues.formatTs(row.get("created_at")).orElse(null));
        out.put("updated_at", AppConfigRowValues.formatTs(row.get("updated_at")).orElse(null));
        return out;
    }

    /**
     * Python {@code _row_to_gateway_body}: {@code preferred_language} plus {@code extras} when stored.
     *
     * @param row DB row
     * @return the Gateway PUT body
     */
    static Map<String, Object> rowToGatewayBody(Map<String, Object> row) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("preferred_language", requireLanguage(AppConfigRowValues.attr(row, "preferred_language", null)));
        rowExtras(row).ifPresent(extras -> body.put("extras", extras));
        return body;
    }
}
