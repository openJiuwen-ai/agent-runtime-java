/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.infrastructure.TemplateRef;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.schemas.TemplateSchemas;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/core/template/agent_template.py.
 *
 * <p>Module-level pure helpers of the agent template catalog (platform-global directory): the public projection of
 * a row ({@code agent_template_out}), the gateway sync payload ({@code row_to_sync}) and the handling of the
 * in-row mutation marker stored under {@code TemplateSchemas.AGENT_TEMPLATE_OPERATION_KEY}.
 *
 * @since 2026-12-18
 */
public final class AgentTemplate {
    /** Python {@code _MUTATION_TIMEOUT}: deadline of one reserved mutation in seconds. */
    static final int MUTATION_TIMEOUT_SECONDS = 120;

    /** Python {@code _MUTATION_LEASE}: the lease outlives the network operation (seconds). */
    static final int MUTATION_LEASE_SECONDS = 300;

    /** Python {@code _ALLOWED_SORT_FIELDS}. */
    static final Set<String> ALLOWED_SORT_FIELDS = Set.of("template_name", "description", "template_id",
            "updated_at");

    private AgentTemplate() {
    }

    /**
     * Python {@code _g(row, key, default)}: attribute access with a default used only when the column is absent.
     *
     * @param row DB row
     * @param key column name
     * @param defaultValue value when the column is absent
     * @return column value
     */
    static Object g(Map<String, Object> row, String key, Object defaultValue) {
        if (row == null || !row.containsKey(key)) {
            return defaultValue;
        }
        return row.get(key);
    }

    /**
     * Python {@code _matches_search}: case-insensitive substring match on id, name and description.
     *
     * @param row DB row
     * @param query search text
     * @return whether the row matches
     */
    static boolean matchesSearch(Map<String, Object> row, String query) {
        String needle = query.strip().toLowerCase(java.util.Locale.ROOT);
        if (needle.isEmpty()) {
            return true;
        }
        for (String key : List.of("template_id", "template_name", "description")) {
            Object value = g(row, key, "");
            String field = isTruthy(value) ? String.valueOf(value) : "";
            if (field.toLowerCase(java.util.Locale.ROOT).contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Python {@code _operation}: the in-row mutation marker, or an empty map.
     *
     * @param data the {@code data} column value
     * @return marker map (never null)
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> operation(Object data) {
        if (!(data instanceof Map)) {
            return Map.of();
        }
        Object marker = ((Map<String, Object>) data).get(TemplateSchemas.AGENT_TEMPLATE_OPERATION_KEY);
        if (marker instanceof Map) {
            return (Map<String, Object>) marker;
        }
        return Map.of();
    }

    /**
     * Python {@code _template_data}: the {@code data} column without the mutation marker. When only the marker was
     * stored and the original value was null, returns null again.
     *
     * @param data the {@code data} column value
     * @return the template data
     */
    @SuppressWarnings("unchecked")
    static Object templateData(Object data) {
        if (!(data instanceof Map)
                || !((Map<String, Object>) data).containsKey(TemplateSchemas.AGENT_TEMPLATE_OPERATION_KEY)) {
            return data;
        }
        Map<String, Object> remaining = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : ((Map<String, Object>) data).entrySet()) {
            if (!TemplateSchemas.AGENT_TEMPLATE_OPERATION_KEY.equals(entry.getKey())) {
                remaining.put(entry.getKey(), entry.getValue());
            }
        }
        if (remaining.isEmpty() && isTruthy(operation(data).get("was_null"))) {
            return null;
        }
        return remaining;
    }

    /**
     * Python {@code public_agent_template_data}: the template data as published to clients and gateways. Never
     * publishes private fields left by an earlier Manager; an empty result becomes null.
     *
     * @param data the {@code data} column value
     * @return public data, null or the original falsy value
     */
    @SuppressWarnings("unchecked")
    public static Object publicAgentTemplateData(Object data) {
        Object current = templateData(data);
        if (!isTruthy(current)) {
            return current;
        }
        if (!(current instanceof Map)) {
            return current;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : ((Map<String, Object>) current).entrySet()) {
            if (!TemplateSchemas.PRIVATE_AGENT_TEMPLATE_KEYS.contains(entry.getKey())) {
                out.put(entry.getKey(), entry.getValue());
            }
        }
        return out.isEmpty() ? null : out;
    }

    /**
     * Python {@code agent_template_out}: API projection of an agent template row.
     *
     * @param row DB row
     * @param referenceCount number of agents that reference the template
     * @return response map (snake_case keys, Python key order)
     */
    public static Map<String, Object> agentTemplateOut(Map<String, Object> row, int referenceCount) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", g(row, "id", null));
        result.put("template_id", g(row, "template_id", null));
        result.put("template_name", g(row, "template_name", null));
        result.put("description", g(row, "description", null));
        result.put("template_ref", TemplateRef.readTemplateRefFromRow(row));
        result.put("enabled", isTruthy(g(row, "enabled", Boolean.TRUE)));
        result.put("data", publicAgentTemplateData(g(row, "data", null)));
        result.put("reference_count", referenceCount);
        result.put("created_at", Utils.isoDatetime(g(row, "created_at", null)));
        result.put("updated_at", Utils.isoDatetime(g(row, "updated_at", null)));
        return result;
    }

    /**
     * Python {@code agent_template_out(row)} with the default reference count of 0.
     *
     * @param row DB row
     * @return response map
     */
    public static Map<String, Object> agentTemplateOut(Map<String, Object> row) {
        return agentTemplateOut(row, 0);
    }

    /**
     * Python {@code row_to_sync}: gateway sync payload (the API projection without id, timestamps and reference
     * count).
     *
     * @param row DB row
     * @return sync payload
     */
    public static Map<String, Object> rowToSync(Map<String, Object> row) {
        Map<String, Object> payload = agentTemplateOut(row);
        for (String key : List.of("id", "created_at", "updated_at", "reference_count")) {
            payload.remove(key);
        }
        return payload;
    }

    /**
     * Python truthiness of a JSON-like value.
     *
     * @param value value
     * @return whether Python would treat it as true
     */
    static boolean isTruthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0.0;
        }
        if (value instanceof CharSequence) {
            return ((CharSequence) value).length() > 0;
        }
        if (value instanceof java.util.Collection) {
            return !((java.util.Collection<?>) value).isEmpty();
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        return true;
    }
}
