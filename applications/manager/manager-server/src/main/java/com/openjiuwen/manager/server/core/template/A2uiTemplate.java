/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.A2uiTemplateOut;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/core/template/a2ui_template.py.
 *
 * <p>Module-level constants and pure helpers of the A2UI template business logic; the service itself is
 * {@link A2uiTemplateService}.
 *
 * @since 2026-12-18
 */
public final class A2uiTemplate {
    /** Python {@code _TABLE}: the A2UI template table name. */
    static final String TABLE = TemplateModels.A2UI_TEMPLATE_TABLE_DEF.tableName();

    /** Python {@code _KIND}: template kind used for gateway sync and reference checks. */
    static final String KIND = "a2ui_templates";

    /** Python {@code _ALLOWED_SORT_FIELDS}. */
    static final Set<String> ALLOWED_SORT_FIELDS = Set.of("template_name", "description", "updated_at");

    /** Mapper used to validate a row dict into the output model (Python {@code A2uiTemplateOut(...)}). */
    private static final ObjectMapper OUT_MAPPER = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private A2uiTemplate() {
    }

    /**
     * Escapes LIKE wildcards so that user-provided {@code %}/{@code _} are not treated as patterns.
     *
     * @param value raw value
     * @return escaped value (escape character is a backslash)
     */
    static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /**
     * In-process search fallback: case-insensitive substring match on template_id, template_name and
     * description.
     *
     * @param row database row
     * @param query search text
     * @return whether the row matches
     */
    static boolean matchesSearch(Map<String, Object> row, String query) {
        String needle = query.strip().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) {
            return true;
        }
        List<String> fields = List.of(
                orEmpty(row.get("template_id")),
                orEmpty(row.get("template_name")),
                orEmpty(row.get("description")));
        for (String field : fields) {
            if (field.toLowerCase(Locale.ROOT).contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Converts a database row to the API output model with a reference count of 0.
     *
     * @param row database row
     * @return output model
     */
    public static A2uiTemplateOut rowToOut(Map<String, Object> row) {
        return rowToOut(row, 0);
    }

    /**
     * Converts a database row to the API output model.
     *
     * @param row database row
     * @param referenceCount number of agent templates referencing this template
     * @return output model
     */
    public static A2uiTemplateOut rowToOut(Map<String, Object> row, int referenceCount) {
        Object protocolVersion = row.get("protocol_version");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.get("id"));
        out.put("template_id", String.valueOf(row.get("template_id")));
        out.put("template_name", row.get("template_name"));
        out.put("description", row.get("description"));
        out.put("enabled", row.get("enabled"));
        out.put("reference_count", referenceCount);
        out.put("a2ui_enabled", truthy(row.get("a2ui_enabled")));
        out.put("protocol_version", truthy(protocolVersion) ? String.valueOf(protocolVersion) : "0.8");
        out.put("stream_validation_enabled", truthy(row.get("stream_validation_enabled")));
        out.put("dev_smoke_tools_enabled", truthy(row.get("dev_smoke_tools_enabled")));
        out.put("data", row.get("data"));
        out.put("created_at", Utils.isoDatetime(row.get("created_at")));
        out.put("updated_at", Utils.isoDatetime(row.get("updated_at")));
        return OUT_MAPPER.convertValue(out, A2uiTemplateOut.class);
    }

    /** Python {@code str(value or "")}. */
    private static String orEmpty(Object value) {
        return truthy(value) ? String.valueOf(value) : "";
    }

    /**
     * Python truthiness of a database value.
     *
     * @param value value
     * @return {@code bool(value)}
     */
    static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0.0d;
        }
        if (value instanceof CharSequence s) {
            return s.length() > 0;
        }
        if (value instanceof java.util.Collection<?> c) {
            return !c.isEmpty();
        }
        if (value instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        return true;
    }
}
