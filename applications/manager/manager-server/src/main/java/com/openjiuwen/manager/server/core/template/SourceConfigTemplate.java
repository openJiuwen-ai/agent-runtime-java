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
import com.openjiuwen.manager.server.schemas.SourceConfigTemplateOut;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/core/template/source_config_template.py.
 *
 * <p>Module-level constants and pure helpers of the source config template business logic (plaza display
 * names, search matching, row conversion); the service itself is {@link SourceConfigTemplateService}.
 *
 * @since 2026-12-18
 */
public final class SourceConfigTemplate {
    /** Python {@code _TABLE}: the source config template table name. */
    static final String TABLE = TemplateModels.SOURCE_CONFIG_TEMPLATE_TABLE_DEF.tableName();

    /** Python {@code _LIST_ALL_CAP}: upper bound of rows scanned for in-process search/uniqueness checks. */
    static final int LIST_ALL_CAP = 10_000;

    /** Template kind used for gateway sync and reference checks. */
    static final String KIND = "source_config_templates";

    /** Python {@code _ALLOWED_SORT_FIELDS}. */
    static final Set<String> ALLOWED_SORT_FIELDS = Set.of("template_name", "description", "kind", "updated_at");

    /**
     * Default plaza display names per provider type, kept in line with the agent-side extension defaults
     * (fallback when {@code options.display_name} is empty).
     */
    private static final Map<String, String> PROVIDER_DEFAULT_DISPLAY_NAMES = Map.of(
            "openjiuwen-hub", "OpenJiuwen Hub",
            "swarmskillhub", "SwarmSkillHub");

    /** Mapper used to validate a row dict into the output model (Python {@code SourceConfigTemplateOut(...)}). */
    private static final ObjectMapper OUT_MAPPER = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private SourceConfigTemplate() {
    }

    /**
     * Effective plaza tab display name: explicit {@code options.display_name}, then the provider default name,
     * then {@code source_id}.
     *
     * @param sourceEntry source entry (a JSON object; anything else yields an empty name)
     * @param kind template kind, reserved for per-kind default names (currently unused: provider_type suffices)
     * @return effective display name, possibly empty
     */
    public static String effectivePlazaDisplayName(Object sourceEntry, String kind) {
        if (!(sourceEntry instanceof Map<?, ?> entry)) {
            return "";
        }
        Object options = entry.get("options");
        if (options instanceof Map<?, ?> opts) {
            String explicit = pyStrOrEmpty(opts.get("display_name")).strip();
            if (!explicit.isEmpty()) {
                return explicit;
            }
        }
        String providerType = pyStrOrEmpty(entry.get("provider_type")).strip();
        String defaultName = PROVIDER_DEFAULT_DISPLAY_NAMES.get(providerType);
        if (defaultName != null && !defaultName.isEmpty()) {
            return defaultName;
        }
        return pyStrOrEmpty(entry.get("source_id")).strip();
    }

    /**
     * Effective plaza tab display name without a kind.
     *
     * @param sourceEntry source entry
     * @return effective display name, possibly empty
     */
    public static String effectivePlazaDisplayName(Object sourceEntry) {
        return effectivePlazaDisplayName(sourceEntry, null);
    }

    /**
     * Comparison key of a display name (Python {@code str(name or "").strip().casefold()}).
     *
     * @param name display name
     * @return case-folded key
     */
    public static String displayNameKey(String name) {
        String value = name == null ? "" : name.strip();
        // Upper- then lower-casing approximates str.casefold() (e.g. "ß" folds to "ss").
        return value.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
    }

    /**
     * The explicit {@code options.display_name} of a source entry, or an empty string.
     *
     * @param sourceEntry source entry
     * @return explicit display name
     */
    static String explicitDisplayName(Object sourceEntry) {
        if (!(sourceEntry instanceof Map<?, ?> entry)) {
            return "";
        }
        if (!(entry.get("options") instanceof Map<?, ?> options)) {
            return "";
        }
        return pyStrOrEmpty(options.get("display_name")).strip();
    }

    /**
     * Requires a non-empty explicit {@code options.display_name}.
     *
     * @param sourceEntry source entry
     * @throws IllegalArgumentException when the display name is missing (Python {@code ValueError})
     */
    public static void assertExplicitDisplayName(Object sourceEntry) {
        if (explicitDisplayName(sourceEntry).isEmpty()) {
            throw new IllegalArgumentException("source_entry.options.display_name is required");
        }
    }

    /**
     * In-process search: case-insensitive substring match on template_id, name, description, kind,
     * source_id and provider_type.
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
        String sourceId = "";
        String providerType = "";
        if (row.get("source_entry") instanceof Map<?, ?> sourceEntry) {
            sourceId = pyStrOrEmpty(sourceEntry.get("source_id"));
            providerType = pyStrOrEmpty(sourceEntry.get("provider_type"));
        }
        List<String> fields = List.of(
                pyStrOrEmpty(row.get("template_id")),
                pyStrOrEmpty(row.get("template_name")),
                pyStrOrEmpty(row.get("description")),
                pyStrOrEmpty(row.get("kind")),
                sourceId,
                providerType);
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
    public static SourceConfigTemplateOut rowToOut(Map<String, Object> row) {
        return rowToOut(row, 0);
    }

    /**
     * Converts a database row to the API output model.
     *
     * @param row database row
     * @param referenceCount number of agent templates referencing this template
     * @return output model
     */
    public static SourceConfigTemplateOut rowToOut(Map<String, Object> row, int referenceCount) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.get("id"));
        out.put("template_id", String.valueOf(row.get("template_id")));
        out.put("template_name", row.get("template_name"));
        out.put("description", row.get("description"));
        out.put("kind", row.get("kind"));
        out.put("source_entry", row.get("source_entry"));
        out.put("enabled", row.get("enabled"));
        out.put("reference_count", referenceCount);
        out.put("data", row.get("data"));
        out.put("created_at", Utils.isoDatetime(row.get("created_at")));
        out.put("updated_at", Utils.isoDatetime(row.get("updated_at")));
        return OUT_MAPPER.convertValue(out, SourceConfigTemplateOut.class);
    }

    /**
     * Python {@code str(value or "")}: falsy values become the empty string, others their {@code str()}.
     *
     * @param value value
     * @return string form
     */
    static String pyStrOrEmpty(Object value) {
        if (!truthy(value)) {
            return "";
        }
        if (value instanceof Boolean b) {
            return b ? "True" : "False";
        }
        return String.valueOf(value);
    }

    /**
     * Python truthiness of a value.
     *
     * @param value value
     * @return {@code bool(value)}
     */
    static boolean truthy(Object value) {
        return A2uiTemplate.truthy(value);
    }

    /**
     * Python {@code repr()} of a string (quote choice and backslash escaping as CPython does).
     *
     * @param value string
     * @return repr form
     */
    static String pyRepr(String value) {
        char quote = value.indexOf('\'') >= 0 && value.indexOf('"') < 0 ? '"' : '\'';
        StringBuilder sb = new StringBuilder().append(quote);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\') {
                sb.append("\\\\");
            } else if (c == quote) {
                sb.append('\\').append(c);
            } else if (c == '\n') {
                sb.append("\\n");
            } else if (c == '\r') {
                sb.append("\\r");
            } else if (c == '\t') {
                sb.append("\\t");
            } else if (c < 0x20 || c == 0x7f) {
                sb.append(String.format(Locale.ROOT, "\\x%02x", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.append(quote).toString();
    }
}
