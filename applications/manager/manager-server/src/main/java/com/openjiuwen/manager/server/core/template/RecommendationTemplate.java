/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.asBoolean;
import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.asLong;
import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.asMap;
import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.str;
import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.truthy;

import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.RecommendationTemplateOut;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/core/template/recommendation_template.py.
 *
 * <p>Module-level constants and pure helpers of the recommendation template business logic; the service class is
 * {@link RecommendationTemplateService}.
 *
 * @since 2026-12-18
 */
public final class RecommendationTemplate {
    /** Table name of recommendation templates. */
    static final String TABLE = TemplateModels.RECOMMENDATION_TEMPLATE_TABLE_DEF.tableName();

    /** Template kind used by the gateway push / reference checks. */
    static final String KIND = "recommendation_templates";

    /** Sort fields accepted by the list endpoint. */
    static final Set<String> ALLOWED_SORT_FIELDS = Set.of(
            "template_name",
            "description",
            "updated_at");

    private RecommendationTemplate() {
    }

    /**
     * Escapes LIKE wildcards so that user input {@code %}/{@code _} is not treated as a pattern.
     *
     * @param value raw search text
     * @return escaped text (escape character is a backslash)
     */
    static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /**
     * Case-insensitive substring search over template_id, template_name and description.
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
    public static RecommendationTemplateOut rowToOut(Map<String, Object> row, int referenceCount) {
        return new RecommendationTemplateOut(
                asLong(row.get("id")),
                String.valueOf(row.get("template_id")),
                (String) row.get("template_name"),
                (String) row.get("description"),
                asBoolean(row.get("enabled")),
                referenceCount,
                truthy(row.get("topic_enabled")),
                truthy(row.get("prompt_enabled")),
                str(row.get("model")),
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
    public static RecommendationTemplateOut rowToOut(Map<String, Object> row) {
        return rowToOut(row, 0);
    }
}
