/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.asBoolean;
import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.asLong;
import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.asMap;
import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.str;

import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.SkillPrebuiltTemplateOut;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/core/template/skill_prebuilt_template.py.
 *
 * <p>Module-level constants and pure helpers of the prebuilt skill template business logic; the service class is
 * {@link SkillPrebuiltTemplateService}.
 *
 * @since 2026-12-18
 */
public final class SkillPrebuiltTemplate {
    /** Table name of prebuilt skill templates. */
    static final String TABLE = TemplateModels.SKILL_PREBUILT_TEMPLATE_TABLE_DEF.tableName();

    /** Template kind used by the gateway push / reference checks. */
    static final String KIND = "skill_prebuilt_templates";

    /** Maximum number of rows scanned by an in-memory search. */
    static final int LIST_ALL_CAP = 10_000;

    /** Sort fields accepted by the list endpoint. */
    static final Set<String> ALLOWED_SORT_FIELDS = Set.of(
            "template_name",
            "description",
            "package_url",
            "skill_id",
            "source_id",
            "version_id",
            "updated_at");

    private SkillPrebuiltTemplate() {
    }

    /**
     * Python {@code _package_url_of}: the stripped package URL, or null when blank.
     *
     * @param packageUrl raw package URL
     * @return stripped value or null
     */
    static String packageUrlOf(String packageUrl) {
        return stripToNull(packageUrl);
    }

    /** Python {@code (value or "").strip() or None}. */
    static String stripToNull(String value) {
        String text = (value == null ? "" : value).strip();
        return text.isEmpty() ? null : text;
    }

    /**
     * Case-insensitive substring search over the identifying columns.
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
            str(row.get("package_url")),
            str(row.get("skill_id")),
            str(row.get("source_id")),
            str(row.get("version_id")),
        };
        for (String field : fields) {
            if (field.toLowerCase(Locale.ROOT).contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Converts a DB row to the API output model.
     *
     * @param row DB row
     * @param referenceCount number of agent templates referencing this template
     * @return output model
     */
    public static SkillPrebuiltTemplateOut rowToOut(Map<String, Object> row, int referenceCount) {
        return new SkillPrebuiltTemplateOut(
                asLong(row.get("id")),
                String.valueOf(row.get("template_id")),
                (String) row.get("template_name"),
                (String) row.get("description"),
                (String) row.get("skill_id"),
                (String) row.get("package_url"),
                (String) row.get("source_id"),
                (String) row.get("version_id"),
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
    public static SkillPrebuiltTemplateOut rowToOut(Map<String, Object> row) {
        return rowToOut(row, 0);
    }
}
