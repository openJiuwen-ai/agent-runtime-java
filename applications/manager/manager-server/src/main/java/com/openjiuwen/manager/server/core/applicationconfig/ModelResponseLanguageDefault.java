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
 * Port of manager_server/core/application_config/model_response_language_default.py.
 *
 * <p>Cluster default model response language: push the Gateway {@code __default__} first, then write the Manager
 * mirror on success. There is no DELETE. This class holds the module-level functions and helpers; the service class
 * is {@link ModelResponseLanguageDefaultService}. Python {@code ModelResponseLanguage} is
 * {@code Literal["auto", "zh", "en"]}, represented here as the validated string.
 *
 * @since 2026-12-18
 */
@Component
public class ModelResponseLanguageDefault {
    /** Python {@code _TABLE}. */
    static final String TABLE = "model_response_language_default";

    /** Python {@code _GATEWAY_PATH}. */
    static final String GATEWAY_PATH = "/api/v1/model-response-language-default";

    /** Python {@code _ALLOWED}. */
    static final Set<String> ALLOWED = Set.of("auto", "zh", "en");

    private static final String LANGUAGE_ERROR = "model_response_language must be auto, zh or en";

    private final Client client;

    /**
     * Creates the module bean.
     *
     * @param client Manager to Gateway config push client ({@code gateway_request})
     */
    public ModelResponseLanguageDefault(Client client) {
        this.client = client;
    }

    /**
     * Full sync: PUTs the Gateway only when a mirror row exists; without a mirror no {@code __default__} is created.
     * Python {@code push_model_response_language_default_sync_to_gateway}.
     *
     * @param handler DB handler
     * @param clusterId instance (cluster) id
     * @return the gateway response, or the "not synced" envelope when no row exists
     * @throws IllegalArgumentException when {@code clusterId} is blank or the stored language is invalid
     */
    public Map<String, Object> pushModelResponseLanguageDefaultSyncToGateway(DbHandler handler, String clusterId) {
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
     * @return the normalised language ({@code auto}, {@code zh} or {@code en})
     * @throws IllegalArgumentException when the value is not a string or not allowed
     */
    static String requireLanguage(Object raw) {
        if (!(raw instanceof String)) {
            throw new IllegalArgumentException(LANGUAGE_ERROR);
        }
        String token = ((String) raw).strip().toLowerCase(Locale.ROOT);
        if (!ALLOWED.contains(token)) {
            throw new IllegalArgumentException(LANGUAGE_ERROR);
        }
        return token;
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
        out.put("model_response_language",
                requireLanguage(AppConfigRowValues.attr(row, "model_response_language", null)));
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
        out.put("model_response_language",
                requireLanguage(AppConfigRowValues.attr(row, "model_response_language", null)));
        return out;
    }
}
