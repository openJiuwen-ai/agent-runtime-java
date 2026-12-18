/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.AdvancedConfigTemplateOut;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Port of manager_server/core/template/advanced_config_template.py.
 *
 * <p>Module-level constants and pure helpers of the advanced config template business logic. The
 * service itself is {@link AdvancedConfigTemplateService}.
 *
 * @since 2026-12-18
 */
public final class AdvancedConfigTemplate {
    /** Table of advanced config templates. */
    static final String TABLE = TemplateModels.ADVANCED_CONFIG_TEMPLATE_TABLE_DEF.tableName();

    /** Template kind used by the gateway push / reference checks. */
    static final String KIND = "advanced_config_templates";

    /** Upper bound of rows loaded when a free-text search filters in memory. */
    static final int LIST_ALL_CAP = 10_000;

    /** Columns the list endpoint may sort by. */
    static final Set<String> ALLOWED_SORT_FIELDS = Set.of("template_name", "description", "updated_at");

    private AdvancedConfigTemplate() {
    }

    /**
     * Case-insensitive substring match over template_id, template_name and description.
     *
     * @param row DB row
     * @param query search text
     * @return true when the row matches (an empty query matches everything)
     */
    static boolean matchesSearch(Map<String, Object> row, String query) {
        String needle = query.strip().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) {
            return true;
        }
        List<String> fields = List.of(
                text(row.get("template_id")),
                text(row.get("template_name")),
                text(row.get("description")));
        return fields.stream().anyMatch(field -> field.toLowerCase(Locale.ROOT).contains(needle));
    }

    /**
     * Converts a DB row into the API output model.
     *
     * @param row DB row
     * @param referenceCount number of agent templates referencing this template
     * @return output model
     */
    @SuppressWarnings("unchecked")
    public static AdvancedConfigTemplateOut rowToOut(Map<String, Object> row, int referenceCount) {
        return new AdvancedConfigTemplateOut(
                toLong(row.get("id")),
                String.valueOf(row.get("template_id")),
                (String) row.get("template_name"),
                (String) row.get("description"),
                truthy(row.get("enabled")),
                referenceCount,
                truthy(row.get("progressive_tool_enabled")),
                truthy(row.get("progressive_tool_optimize")),
                truthy(row.get("a4p_enabled")),
                truthy(row.get("enable_kv_cache_affinity")),
                (Map<String, Object>) row.get("data"),
                Utils.isoDatetime(row.get("created_at")),
                Utils.isoDatetime(row.get("updated_at")));
    }

    /**
     * Converts a DB row into the API output model with a zero reference count.
     *
     * @param row DB row
     * @return output model
     */
    public static AdvancedConfigTemplateOut rowToOut(Map<String, Object> row) {
        return rowToOut(row, 0);
    }

    /** Python {@code str(value or "")}. */
    static String text(Object value) {
        return Objects.toString(value, "");
    }

    /** Python {@code bool(value)} for DB scalars. */
    static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0D;
        }
        if (value instanceof String) {
            return !((String) value).isEmpty();
        }
        return true;
    }

    /** Python {@code bool(getattr(row, key, default))}. */
    static boolean truthy(Map<String, Object> row, String key, boolean defaultValue) {
        return row.containsKey(key) ? truthy(row.get(key)) : defaultValue;
    }

    /** Integer DB id as long; missing ids map to 0. */
    static long toLong(Object value) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        if (value == null) {
            return 0L;
        }
        return Long.parseLong(value.toString());
    }

    /** {@code counts.get(template_id, 0)}. */
    static int refCount(Map<String, ? extends Number> counts, Object templateId) {
        Number n = counts.get(String.valueOf(templateId));
        return n == null ? 0 : n.intValue();
    }

    /** Page number / size with a default for a missing query value. */
    static int intValue(Integer value, int defaultValue) {
        return value == null ? defaultValue : value;
    }

    /** Builds the paged list response {@code {items, total, page, page_size}}. */
    static Map<String, Object> pageResult(List<?> items, long total, int page, int pageSize) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", total);
        out.put("page", page);
        out.put("page_size", pageSize);
        return out;
    }

    /** Python slice {@code items[offset:offset + size]}. */
    static <T> List<T> slice(List<T> items, int offset, int size) {
        int from = Math.min(Math.max(offset, 0), items.size());
        int to = Math.min(from + size, items.size());
        return List.copyOf(items.subList(from, to));
    }
}
