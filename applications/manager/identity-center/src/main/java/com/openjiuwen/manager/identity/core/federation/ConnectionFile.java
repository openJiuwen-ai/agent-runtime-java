/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.identity.core.federation.oidc.OidcConnectionConfig;
import com.openjiuwen.manager.identity.core.federation.oidc.OidcConnectionConfig.InvalidConfig;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Port of identity_center/core/federation/connections.py.
 *
 * <p>Federation connection file ({@code IDENTITY_FEDERATION_CONFIG_FILE}): {@code {"connections": [...]}} with
 * {@code extra="forbid"} and {@code hide_input_in_errors=True}.
 *
 * @param connections declared OIDC connections, in file order
 */
public record ConnectionFile(List<OidcConnectionConfig> connections) {

    private static final String TITLE = "ConnectionFile";
    private static final ObjectMapper JSON =
            new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /**
     * Copies the connection list.
     */
    public ConnectionFile {
        connections = List.copyOf(connections);
    }

    /**
     * Validates a JSON document like Pydantic {@code ConnectionFile.model_validate_json}.
     *
     * @param json document text
     * @return the validated file
     * @throws InvalidConfig when the document or one of its connections is invalid
     */
    public static ConnectionFile modelValidateJson(String json) {
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (JsonProcessingException exc) {
            InvalidConfig error = new InvalidConfig(TITLE, null, "Invalid JSON", "json_invalid");
            error.initCause(exc);
            throw error;
        }
        if (root == null || !root.isObject()) {
            throw new InvalidConfig(TITLE, null, "Input should be an object", "model_type");
        }
        // Pydantic validates the declared fields before it reports forbidden extra keys, so the first reported
        // error (the one this port raises) is a "connections" error whenever that field is invalid.
        JsonNode items = root.get("connections");
        if (items == null) {
            throw new InvalidConfig(TITLE, "connections", "Field required", "missing");
        }
        if (!items.isArray()) {
            throw new InvalidConfig(TITLE, "connections", "Input should be a valid list", "list_type");
        }
        List<OidcConnectionConfig> connections = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            try {
                connections.add(OidcConnectionConfig.fromJson(items.get(i)));
            } catch (InvalidConfig exc) {
                throw exc.nestedIn(TITLE, "connections." + i);
            }
        }
        for (Map.Entry<String, JsonNode> property : root.properties()) {
            String name = property.getKey();
            if (!"connections".equals(name)) {
                throw new InvalidConfig(TITLE, name, "Extra inputs are not permitted", "extra_forbidden");
            }
        }
        return new ConnectionFile(connections);
    }
}
