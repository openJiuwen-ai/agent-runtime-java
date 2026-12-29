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
import com.openjiuwen.manager.server.schemas.ModelTemplateConnectionTestOut;
import com.openjiuwen.manager.server.schemas.ModelTemplateOut;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/core/template/model_template.py.
 *
 * <p>Module-level constants and pure helpers of the model template business logic; the service itself is
 * {@link ModelTemplateService}.
 *
 * @since 2026-12-18
 */
public final class ModelTemplate {
    /**
     * Stored value of the retry_count column. The column is kept to satisfy its NOT NULL constraint; requests no
     * longer write it - the retry count now lives in the execution guard template's transient_max_retries.
     */
    public static final int MODEL_TEMPLATE_STORED_RETRY_COUNT = 3;

    /** Python {@code _MODEL_TEMPLATE_TABLE}. */
    static final String TABLE = TemplateModels.MODEL_TEMPLATE_TABLE_DEF.tableName();

    /** Template kind used for gateway sync and reference checks. */
    static final String KIND = "model_templates";

    /** Upper bound of rows scanned for in-process search / model_type filtering. */
    static final int LIST_ALL_CAP = 10_000;

    /** Python {@code _ALLOWED_SORT_FIELDS}. */
    static final Set<String> ALLOWED_SORT_FIELDS = Set.of(
            "template_name",
            "description",
            "model_provider",
            "model_id",
            "model_type",
            "api_base",
            "updated_at");

    /**
     * The compressor inline config (model/model_client) depends only on these fields: react templates
     * referencing this model are re-pushed only when one of them changes, so edits of template_name/description
     * etc. do not trigger a full re-push.
     */
    static final Set<String> RESOLVER_RELEVANT_FIELDS = Set.of(
            "model_id",
            "model_provider",
            "api_key",
            "api_base",
            "timeout",
            "retry_count",
            "verify_ssl",
            "parameters",
            "data");

    /** Mapper used to validate dicts into output models (Python pydantic construction / model_validate). */
    private static final ObjectMapper OUT_MAPPER = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private ModelTemplate() {
    }

    /**
     * Model types of a row ({@code getattr(row, "model_type", None) or []}).
     *
     * @param row database row
     * @return model type strings
     */
    static List<String> rowModelTypes(Map<String, Object> row) {
        List<String> types = new ArrayList<>();
        if (row.get("model_type") instanceof Collection<?> values) {
            for (Object value : values) {
                types.add(String.valueOf(value));
            }
        }
        return types;
    }

    /**
     * In-process search: case-insensitive substring match on id, name, description, provider, model id,
     * api base and model types.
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
        List<String> fields = new ArrayList<>(List.of(
                SourceConfigTemplate.pyStrOrEmpty(row.get("template_id")),
                SourceConfigTemplate.pyStrOrEmpty(row.get("template_name")),
                SourceConfigTemplate.pyStrOrEmpty(row.get("description")),
                SourceConfigTemplate.pyStrOrEmpty(row.get("model_provider")),
                SourceConfigTemplate.pyStrOrEmpty(row.get("model_id")),
                SourceConfigTemplate.pyStrOrEmpty(row.get("api_base"))));
        fields.addAll(rowModelTypes(row));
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
    public static ModelTemplateOut rowToOut(Map<String, Object> row) {
        return rowToOut(row, 0);
    }

    /**
     * Converts a database row to the API output model.
     *
     * @param row database row
     * @param referenceCount number of references (agent template slots plus react compressors)
     * @return output model
     */
    public static ModelTemplateOut rowToOut(Map<String, Object> row, int referenceCount) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.get("id"));
        out.put("template_id", String.valueOf(row.get("template_id")));
        out.put("template_name", row.get("template_name"));
        out.put("description", row.get("description"));
        out.put("model_type", row.get("model_type"));
        out.put("api_base", row.get("api_base"));
        out.put("api_key", row.get("api_key"));
        out.put("model_id", row.get("model_id"));
        out.put("model_provider", row.get("model_provider"));
        out.put("parameters", row.get("parameters"));
        out.put("timeout", row.get("timeout"));
        out.put("retry_count", row.get("retry_count"));
        out.put("verify_ssl", row.get("verify_ssl"));
        out.put("enabled", row.get("enabled"));
        out.put("reference_count", referenceCount);
        out.put("data", row.get("data"));
        out.put("created_at", Utils.isoDatetime(row.get("created_at")));
        out.put("updated_at", Utils.isoDatetime(row.get("updated_at")));
        return OUT_MAPPER.convertValue(out, ModelTemplateOut.class);
    }

    /**
     * Validates a probe result dict into the connection test output (Python
     * {@code ModelTemplateConnectionTestOut.model_validate(result)}).
     *
     * @param result probe result
     * @return connection test output
     */
    static ModelTemplateConnectionTestOut toConnectionTestOut(Map<String, Object> result) {
        return OUT_MAPPER.convertValue(result, ModelTemplateConnectionTestOut.class);
    }
}
