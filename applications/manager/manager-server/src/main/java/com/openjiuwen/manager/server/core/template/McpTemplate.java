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
import com.openjiuwen.manager.server.schemas.McpTemplateOut;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/core/template/mcp_template.py.
 *
 * <p>Module-level constants and pure helpers of the MCP template ({@code mcp_template}) business logic; the
 * service is {@link McpTemplateService}.
 *
 * @since 2026-12-18
 */
public final class McpTemplate {
    /** Python {@code _TABLE}. */
    static final String TABLE = TemplateModels.MCP_TEMPLATE_TABLE_DEF.tableName();

    /** Python {@code _LIST_ALL_CAP}. */
    static final int LIST_ALL_CAP = 10_000;

    /** Python {@code _ALLOWED_SORT_FIELDS}. */
    static final Set<String> ALLOWED_SORT_FIELDS = Set.of("template_name", "description", "updated_at");

    /** Mapper that validates a row dict into the output model (Python {@code McpTemplateOut(...)}). */
    private static final ObjectMapper OUT_MAPPER = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private McpTemplate() {
    }

    /**
     * Python {@code _matches_search}: case-insensitive substring match on template_id, template_name,
     * description and {@code mcp_entry.name}.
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
        Object mcpEntry = row.get("mcp_entry");
        String mcpName = "";
        if (mcpEntry instanceof Map) {
            mcpName = orEmpty(((Map<?, ?>) mcpEntry).get("name"));
        }
        List<String> fields = List.of(
                orEmpty(row.get("template_id")),
                orEmpty(row.get("template_name")),
                orEmpty(row.get("description")),
                mcpName);
        for (String field : fields) {
            if (field.toLowerCase(Locale.ROOT).contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Python {@code row_to_out(row)} with {@code reference_count=0}.
     *
     * @param row database row
     * @return output model
     */
    public static McpTemplateOut rowToOut(Map<String, Object> row) {
        return rowToOut(row, 0);
    }

    /**
     * Python {@code row_to_out(row, reference_count=...)}.
     *
     * @param row database row
     * @param referenceCount number of agent templates referencing the MCP template
     * @return output model
     */
    public static McpTemplateOut rowToOut(Map<String, Object> row, int referenceCount) {
        return OUT_MAPPER.convertValue(outDict(row, referenceCount), McpTemplateOut.class);
    }

    /**
     * Python {@code row_to_out(row, reference_count=...).model_dump(mode="json")}.
     *
     * @param row database row
     * @param referenceCount number of agent templates referencing the MCP template
     * @return JSON dict with the wire field names in declaration order
     */
    public static Map<String, Object> outDict(Map<String, Object> row, int referenceCount) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.get("id"));
        out.put("template_id", String.valueOf(row.get("template_id")));
        out.put("template_name", row.get("template_name"));
        out.put("description", row.get("description"));
        out.put("mcp_entry", row.get("mcp_entry"));
        Object enabled = row.get("enabled");
        out.put("enabled", enabled instanceof Number ? ((Number) enabled).intValue() != 0 : enabled);
        out.put("reference_count", referenceCount);
        out.put("data", row.get("data"));
        out.put("created_at", Utils.isoDatetime(row.get("created_at")));
        out.put("updated_at", Utils.isoDatetime(row.get("updated_at")));
        return out;
    }

    /** Python {@code str(x or "")}. */
    private static String orEmpty(Object value) {
        if (value == null || value instanceof Boolean && !((Boolean) value)) {
            return "";
        }
        String text = String.valueOf(value);
        return text.isEmpty() ? "" : text;
    }
}
