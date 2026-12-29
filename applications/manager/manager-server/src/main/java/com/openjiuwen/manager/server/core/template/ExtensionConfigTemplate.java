/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.ExtensionConfigTemplateOut;
import com.openjiuwen.manager.server.schemas.HookConfig;
import com.openjiuwen.manager.server.schemas.TemplateSchemas;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/core/template/extension_config_template.py.
 *
 * <p>Module-level constants and pure helpers of the extension config template business logic; the service class is
 * {@link ExtensionConfigTemplateService}.
 *
 * @since 2026-12-18
 */
public final class ExtensionConfigTemplate {
    /** Table name of extension config templates. */
    static final String TABLE = TemplateModels.EXTENSION_CONFIG_TEMPLATE_TABLE_DEF.tableName();

    /** Template kind used by the gateway push / reference checks. */
    static final String KIND = "extension_config_templates";

    /** Maximum number of rows scanned by an in-memory search. */
    static final int LIST_ALL_CAP = 10_000;

    /** Sort fields accepted by the list endpoint. */
    static final Set<String> ALLOWED_SORT_FIELDS = Set.of(
            "template_name",
            "description",
            "component",
            "hook_type",
            "updated_at");

    /** Field names of {@code HookConfig} ({@code extra="forbid"}). */
    private static final List<String> HOOK_CONFIG_FIELDS = List.of("handler", "params", "schedule", "data");

    private ExtensionConfigTemplate() {
    }

    /**
     * Case-insensitive substring search over template_id, template_name, description, component and hook_type.
     *
     * @param row DB row
     * @param query search text
     * @return whether the row matches (always true for a blank query)
     */
    static boolean matchesSearch(Map<String, Object> row, String query) {
        String needle = query.strip().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) {
            return true;
        }
        String[] fields = {
            str(row.get("template_id")),
            str(row.get("template_name")),
            str(row.get("description")),
            str(row.get("component")),
            str(row.get("hook_type")),
        };
        for (String field : fields) {
            if (field.toLowerCase(Locale.ROOT).contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Validates a hook config and returns its stored form ({@code model_dump(exclude_none=True)}) with a normalised
     * schedule. The schedule is required when {@code hookType} is {@code schedule}.
     *
     * @param hookConfig {@link HookConfig} or a JSON object map
     * @param hookType hook type of the template
     * @return hook config map to persist
     * @throws IllegalArgumentException when the hook config or schedule is invalid
     */
    public static Map<String, Object> validateHookConfig(Object hookConfig, Object hookType) {
        HookConfig cfg = hookConfigOf(hookConfig);
        String schedule = TemplateSchemas.normalizeHookSchedule(cfg.schedule(), "schedule".equals(hookType));
        Map<String, Object> data = dumpExcludeNone(cfg);
        if (schedule == null) {
            data.remove("schedule");
        } else {
            data.put("schedule", schedule);
        }
        return data;
    }

    /**
     * Converts a DB row to the API output model.
     *
     * @param row DB row
     * @param referenceCount number of agent templates referencing this template
     * @return output model
     */
    public static ExtensionConfigTemplateOut rowToOut(Map<String, Object> row, int referenceCount) {
        Object rawHook = row.get("hook_config");
        HookConfig hookConfig;
        if (rawHook instanceof HookConfig) {
            hookConfig = (HookConfig) rawHook;
        } else {
            hookConfig = hookConfigOf(rawHook == null ? Map.of() : rawHook);
        }
        Map<String, Object> customConfig = asMap(row.get("custom_config"), "custom_config");
        return new ExtensionConfigTemplateOut(
                asLong(row.get("id")),
                String.valueOf(row.get("template_id")),
                (String) row.get("template_name"),
                (String) row.get("description"),
                (String) row.get("component"),
                (String) row.get("hook_type"),
                hookConfig,
                customConfig,
                asBoolean(row.get("enabled")),
                referenceCount,
                asMap(row.get("data"), "data"),
                Utils.isoDatetime(row.get("created_at")),
                Utils.isoDatetime(row.get("updated_at")));
    }

    /**
     * Converts a DB row to the API output model with a zero reference count.
     *
     * @param row DB row
     * @return output model
     */
    public static ExtensionConfigTemplateOut rowToOut(Map<String, Object> row) {
        return rowToOut(row, 0);
    }

    /**
     * Python {@code HookConfig.model_validate(...)}: strips strings, forbids unknown keys and requires a non-empty
     * {@code handler}.
     */
    private static HookConfig hookConfigOf(Object raw) {
        if (raw instanceof HookConfig) {
            return (HookConfig) raw;
        }
        if (!(raw instanceof Map)) {
            throw new IllegalArgumentException("hook_config: Input should be a valid dictionary or instance of "
                    + "HookConfig");
        }
        Map<?, ?> map = (Map<?, ?>) raw;
        for (Object key : map.keySet()) {
            if (!HOOK_CONFIG_FIELDS.contains(String.valueOf(key))) {
                throw new IllegalArgumentException("hook_config." + key + ": Extra inputs are not permitted");
            }
        }
        Object handlerRaw = map.get("handler");
        if (handlerRaw == null) {
            throw new IllegalArgumentException(map.containsKey("handler")
                    ? "hook_config.handler: Input should be a valid string"
                    : "hook_config.handler: Field required");
        }
        if (!(handlerRaw instanceof String)) {
            throw new IllegalArgumentException("hook_config.handler: Input should be a valid string");
        }
        String handler = ((String) handlerRaw).strip();
        if (handler.isEmpty()) {
            throw new IllegalArgumentException("hook_config.handler: String should have at least 1 character");
        }
        Object scheduleRaw = map.get("schedule");
        if (scheduleRaw != null && !(scheduleRaw instanceof String)) {
            throw new IllegalArgumentException("hook_config.schedule: Input should be a valid string");
        }
        String schedule = scheduleRaw == null ? null : ((String) scheduleRaw).strip();
        Map<String, Object> params = asMap(map.get("params"), "hook_config.params");
        Map<String, Object> data = asMap(map.get("data"), "hook_config.data");
        return new HookConfig(handler, params, schedule, data);
    }

    /** {@code HookConfig.model_dump(exclude_none=True)} in field order. */
    private static Map<String, Object> dumpExcludeNone(HookConfig cfg) {
        Map<String, Object> out = new LinkedHashMap<>();
        putIfNotNull(out, "handler", cfg.handler());
        putIfNotNull(out, "params", cfg.params());
        putIfNotNull(out, "schedule", cfg.schedule());
        putIfNotNull(out, "data", cfg.data());
        return out;
    }

    private static void putIfNotNull(Map<String, Object> out, String key, Object value) {
        if (value != null) {
            out.put(key, value);
        }
    }

    /** Python {@code str(value or "")}. */
    static String str(Object value) {
        if (value == null || Boolean.FALSE.equals(value) || "".equals(value)) {
            return "";
        }
        return String.valueOf(value);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object value, String field) {
        if (value == null) {
            return null;
        }
        if (value instanceof Map) {
            return (Map<String, Object>) value;
        }
        throw new IllegalArgumentException(field + ": Input should be a valid dictionary");
    }

    static Long asLong(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        return Long.parseLong(String.valueOf(value).strip());
    }

    static Boolean asBoolean(Object value) {
        if (value == null || value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof Number) {
            return ((Number) value).intValue() != 0;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    /** Python {@code bool(value)} for DB column values. */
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
        if (value instanceof CharSequence) {
            return ((CharSequence) value).length() > 0;
        }
        return true;
    }

    /** Reads a reference count from a {@code template_id -> count} map (Python {@code counts.get(id, 0)}). */
    static int refCount(Map<String, ? extends Number> counts, Object templateId) {
        Number n = counts.get(String.valueOf(templateId));
        return n == null ? 0 : n.intValue();
    }
}
