/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.A2AAccessPolicyTemplateOut;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/core/template/a2a_access_policy_template.py.
 *
 * <p>Module-level constants and pure helpers of the manager-owned outbound A2A access policy CRUD; the service is
 * {@link A2AAccessPolicyTemplateService}.
 *
 * @since 2026-12-18
 */
public final class A2aAccessPolicyTemplate {
    /** Python {@code _TABLE}. */
    static final String TABLE = TemplateModels.A2A_ACCESS_POLICY_TEMPLATE_TABLE_DEF.tableName();

    /** Python {@code _AGENT_TABLE}: the A2A outbound template table (members of a policy). */
    static final String AGENT_TABLE = TemplateModels.A2A_OUTBOUND_TEMPLATE_TABLE_DEF.tableName();

    /** Python {@code _AGENT_TEMPLATE_TABLE}. */
    static final String AGENT_TEMPLATE_TABLE = TemplateModels.AGENT_TEMPLATE_TABLE_DEF.tableName();

    /** Python {@code _LIST_ALL_CAP}. */
    static final int LIST_ALL_CAP = 10_000;

    /** Python {@code _REFERENCE_SCAN_PAGE_SIZE}. */
    static final int REFERENCE_SCAN_PAGE_SIZE = 500;

    /** Python {@code _ALLOWED_SORT_FIELDS}. */
    static final Set<String> ALLOWED_SORT_FIELDS = Set.of("policy_name", "mode", "enabled", "updated_at");

    /** Mapper that validates a row dict into the output model (Python {@code A2AAccessPolicyTemplateOut(...)}). */
    private static final ObjectMapper OUT_MAPPER = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private A2aAccessPolicyTemplate() {
    }

    /**
     * Python {@code row_to_out(row)} with {@code reference_count=0}.
     *
     * @param row database row
     * @return output model
     */
    public static A2AAccessPolicyTemplateOut rowToOut(Map<String, Object> row) {
        return rowToOut(row, 0);
    }

    /**
     * Python {@code row_to_out(row, reference_count=...)}.
     *
     * @param row database row
     * @param referenceCount number of agent templates referencing the policy
     * @return output model
     */
    public static A2AAccessPolicyTemplateOut rowToOut(Map<String, Object> row, int referenceCount) {
        return OUT_MAPPER.convertValue(outDict(row, referenceCount), A2AAccessPolicyTemplateOut.class);
    }

    /**
     * Python {@code row_to_out(row, reference_count=...).model_dump(mode="json")}: the output model as a JSON
     * dict with the wire field names in declaration order.
     *
     * @param row database row
     * @param referenceCount number of agent templates referencing the policy
     * @return JSON dict
     */
    public static Map<String, Object> outDict(Map<String, Object> row, int referenceCount) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.get("id"));
        out.put("policy_id", String.valueOf(row.get("policy_id")));
        out.put("policy_name", row.get("policy_name"));
        out.put("description", row.get("description"));
        out.put("mode", row.get("mode"));
        out.put("member_template_ids", memberTemplateIds(row.get("member_template_ids")));
        out.put("enabled", row.get("enabled") instanceof Number
                ? ((Number) row.get("enabled")).intValue() != 0 : row.get("enabled"));
        out.put("revision", row.get("revision"));
        out.put("reference_count", referenceCount);
        Object data = row.get("data");
        out.put("data", data instanceof Map ? data : null);
        out.put("created_at", Utils.isoDatetime(row.get("created_at")));
        out.put("updated_at", Utils.isoDatetime(row.get("updated_at")));
        return out;
    }

    /** Normalizes the member list: JSON text is decoded, anything that is not a list becomes empty. */
    private static List<String> memberTemplateIds(Object raw) {
        Object members = raw;
        if (members instanceof String) {
            try {
                members = OUT_MAPPER.readValue((String) members, Object.class);
            } catch (JsonProcessingException exc) {
                // Python: except (TypeError, ValueError) -> members = []
                members = List.of();
            }
        }
        List<String> out = new ArrayList<>();
        if (!(members instanceof List)) {
            return out;
        }
        for (Object item : (List<?>) members) {
            if (truthy(item)) {
                out.add(String.valueOf(item));
            }
        }
        return out;
    }

    /**
     * Python {@code _matches_search}: case-insensitive substring match on policy_id, policy_name, description
     * and mode.
     *
     * @param row database row
     * @param query search text
     * @return whether the row matches
     */
    static boolean matchesSearch(Map<String, Object> row, String query) {
        String needle = query.strip().toLowerCase(Locale.ROOT);
        for (String key : List.of("policy_id", "policy_name", "description", "mode")) {
            Object value = row.get(key);
            String text = truthy(value) ? String.valueOf(value) : "";
            if (text.toLowerCase(Locale.ROOT).contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Python {@code row_to_sync}: the gateway sync payload, i.e. the output model without {@code id},
     * {@code created_at} and {@code reference_count}.
     *
     * @param row database row
     * @return sync payload
     */
    public static Map<String, Object> rowToSync(Map<String, Object> row) {
        Map<String, Object> payload = outDict(row, 0);
        for (String key : List.of("id", "created_at", "reference_count")) {
            payload.remove(key);
        }
        return payload;
    }

    /**
     * Converts a schema value to its wire form for storage: enums become their JSON value, everything else is
     * returned unchanged (Python {@code model_dump()} of a {@code Literal}/{@code Enum} field).
     *
     * @param value schema value
     * @return wire value
     */
    static Object wireValue(Object value) {
        if (value instanceof Enum) {
            return OUT_MAPPER.convertValue(value, String.class);
        }
        return value;
    }

    /** Python truthiness for JSON-shaped values. */
    static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0;
        }
        if (value instanceof String) {
            return !((String) value).isEmpty();
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        if (value instanceof java.util.Collection) {
            return !((java.util.Collection<?>) value).isEmpty();
        }
        return true;
    }
}
