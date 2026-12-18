/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.applicationconfig;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.server.infrastructure.logmasking.Engine;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.runtime.foundation.configcontract.PyCompat;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.PatternSyntaxException;

import org.springframework.stereotype.Component;

/**
 * Port of manager_server/core/application_config/content_masking_config.py.
 *
 * <p>Content masking configuration business logic: stored by the Manager and pushed to the Gateway for hot reload.
 * Aligned with the jiuwenswarm Gateway {@code PUT/DELETE /api/v1/content-masking}:
 * {@code {"enabled": bool, "rules": [{"title": str, "pattern": str}]}}, replaced as a whole. This class holds the
 * module-level functions; the service class is {@link ContentMaskingConfigService}.
 *
 * @since 2026-12-18
 */
@Component
public class ContentMaskingConfig {
    /** Python {@code _CONTENT_MASKING_TABLE}. */
    static final String CONTENT_MASKING_TABLE = "content_masking_config";

    /** Gateway path used for PUT/DELETE. */
    static final String GATEWAY_PATH = "/api/v1/content-masking";

    /** Python {@code _MAX_RULES}. */
    static final int MAX_RULES = 32;

    /** Python {@code _MAX_TITLE}. */
    static final int MAX_TITLE = 64;

    /** Python {@code _MAX_PATTERN}. */
    static final int MAX_PATTERN = 256;

    /** Rejects trailing data after the JSON value, like Python {@code json.loads} ("Extra data"). */
    private static final ObjectMapper JSON =
            new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final Client client;

    /**
     * Creates the module bean.
     *
     * @param client Manager to Gateway config push client ({@code gateway_request})
     */
    public ContentMaskingConfig(Client client) {
        this.client = client;
    }

    /**
     * Full sync: PUTs this instance's content masking configuration from the Manager DB to the Gateway.
     * Python {@code push_content_masking_config_sync_to_gateway}.
     *
     * @param handler DB handler
     * @param clusterId instance (cluster) id
     * @return the gateway response envelope, or the "not synced" envelope when no managed row exists
     * @throws IllegalArgumentException when {@code clusterId} is blank
     */
    public Map<String, Object> pushContentMaskingConfigSyncToGateway(DbHandler handler, String clusterId) {
        String jid = clusterId == null ? "" : clusterId.strip();
        if (jid.isEmpty()) {
            throw new IllegalArgumentException("cluster_id is required");
        }
        Optional<Map<String, Object>> row = handler.get(CONTENT_MASKING_TABLE, Map.of("cluster_id", jid));
        if (row.isEmpty()) {
            return AuditLogConfig.notSynced();
        }
        Map<String, Object> data = rowToDict(row.get());
        Map<String, Object> business = new LinkedHashMap<>();
        business.put("enabled", data.get("enabled"));
        business.put("rules", data.get("rules"));
        return client.gatewayRequest(jid, "PUT", GATEWAY_PATH, business);
    }

    private static int pyLen(String text) {
        return text.codePointCount(0, text.length());
    }

    /**
     * Python {@code _normalize_rules}: validates and normalizes the masking rules.
     *
     * @param rules {@code null}, a JSON array string or a list of {@code {"title", "pattern"}} objects
     * @return the cleaned rules
     * @throws IllegalArgumentException with the Python error message when a rule is invalid
     */
    public static List<Map<String, String>> normalizeRules(Object rules) {
        if (rules == null) {
            return new ArrayList<>();
        }
        Object value = rules;
        if (value instanceof String) {
            try {
                value = JSON.readValue((String) value, Object.class);
            } catch (JsonProcessingException exc) {
                throw new IllegalArgumentException("rules must be a JSON array", exc);
            }
        }
        if (!(value instanceof List)) {
            throw new IllegalArgumentException("rules must be an array");
        }
        List<?> items = (List<?>) value;
        if (items.size() > MAX_RULES) {
            throw new IllegalArgumentException("at most " + MAX_RULES + " rules are allowed");
        }

        List<Map<String, String>> cleaned = new ArrayList<>();
        for (int index = 0; index < items.size(); index++) {
            Object item = items.get(index);
            if (!(item instanceof Map)) {
                throw new IllegalArgumentException("rule[" + index + "] must be an object");
            }
            Map<?, ?> rule = (Map<?, ?>) item;
            String title = PyCompat.str(rule.containsKey("title") ? rule.get("title") : "").strip();
            String pattern = PyCompat.str(rule.containsKey("pattern") ? rule.get("pattern") : "").strip();
            if (title.isEmpty()) {
                throw new IllegalArgumentException("rule[" + index + "].title is required");
            }
            if (pyLen(title) > MAX_TITLE) {
                throw new IllegalArgumentException("rule[" + index + "].title exceeds " + MAX_TITLE + " characters");
            }
            if (pattern.isEmpty()) {
                throw new IllegalArgumentException("rule[" + index + "].pattern is required");
            }
            if (pyLen(pattern) > MAX_PATTERN) {
                throw new IllegalArgumentException(
                        "rule[" + index + "].pattern exceeds " + MAX_PATTERN + " characters");
            }
            try {
                // Python re syntax (named groups (?P<name>...), \Z, ...) translated to Java regex.
                Engine.compilePythonRegex(pattern);
            } catch (PatternSyntaxException exc) {
                throw new IllegalArgumentException("rule[" + index + "].pattern is invalid: "
                        + exc.getDescription() + " at position " + Math.max(exc.getIndex(), 0), exc);
            }
            Map<String, String> entry = new LinkedHashMap<>();
            entry.put("title", title);
            entry.put("pattern", pattern);
            cleaned.add(entry);
        }
        return cleaned;
    }

    /**
     * Python {@code _row_to_dict}: API view of a DB row.
     *
     * @param row DB row
     * @return the API dictionary
     */
    static Map<String, Object> rowToDict(Map<String, Object> row) {
        Object rules = row.get("rules");
        if (rules instanceof String) {
            try {
                rules = JSON.readValue((String) rules, Object.class);
            } catch (JsonProcessingException exc) {
                rules = new ArrayList<>();
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.get("id"));
        out.put("cluster_id", row.get("cluster_id"));
        out.put("enabled", PyCompat.truthy(AuditLogConfig.attr(row, "enabled", false)));
        out.put("rules", rules instanceof List ? rules : new ArrayList<>());
        out.put("source", AuditLogConfig.attr(row, "source", "manager"));
        out.put("revision", AuditLogConfig.attr(row, "revision", 1));
        out.put("created_at", AuditLogConfig.formatTs(row.get("created_at")).orElse(null));
        out.put("updated_at", AuditLogConfig.formatTs(row.get("updated_at")).orElse(null));
        return out;
    }
}
