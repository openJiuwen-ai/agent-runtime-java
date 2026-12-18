/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.openjiuwen.manager.server.schemas.TemplateSchemaParser.Spec;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/schemas/template_schemas.py.
 *
 * <p>Python model {@code EmbeddingTemplateCreateBody(SafeTextMixin)} with {@code model_config =
 * ConfigDict(str_strip_whitespace=True)}.
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param templateName Python field {@code template_name: str} (required).
 * @param description Python field {@code description: str | None}.
 * @param apiBase Python field {@code api_base: str} (required).
 * @param apiKey Python field {@code api_key: str} (required).
 * @param modelId Python field {@code model_id: str} (required).
 * @param modelProvider Python field {@code model_provider: str} (required).
 * @param parameters Python field {@code parameters: dict[str, Any] | None}.
 * @param clientConfig Python field {@code client_config: dict[str, Any] | None} (default {@code
 *     EmbeddingTemplateCreateBody.defaultClientConfig}).
 * @param enabled Python field {@code enabled: bool} (default {@code true}).
 * @param data Python field {@code data: dict[str, Any] | None}.
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record EmbeddingTemplateCreateBody(
    String templateName,
    String description,
    String apiBase,
    String apiKey,
    String modelId,
    String modelProvider,
    Map<String, Object> parameters,
    Map<String, Object> clientConfig,
    boolean enabled,
    Map<String, Object> data,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel, SafeTextMixin {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "template_name", "description", "api_base", "api_key", "model_id", "model_provider", "parameters",
        "client_config", "enabled", "data");

    private static final Spec S_TEMPLATE_NAME = Spec.str().minLen(1).maxLen(128);
    private static final Spec S_DESCRIPTION = Spec.str().maxLen(512).nullable();
    private static final Spec S_API_BASE = Spec.str().minLen(1).maxLen(512);
    private static final Spec S_API_KEY = Spec.str().minLen(1);
    private static final Spec S_MODEL_ID = Spec.str().minLen(1).maxLen(128);
    private static final Spec S_MODEL_PROVIDER = Spec.str().minLen(1).maxLen(64);
    private static final Spec S_PARAMETERS = Spec.dict(null).nullable();
    private static final Spec S_CLIENT_CONFIG = Spec.dict(null).nullable();
    private static final Spec S_ENABLED = Spec.bool();
    private static final Spec S_DATA = Spec.dict(null).nullable();

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public EmbeddingTemplateCreateBody {
        modelFieldsSet = TemplateSchemaParser.copySet(modelFieldsSet, FIELDS);
    }

    /**
     * All-fields constructor (Python keyword construction passing every field).
     *
     * @param templateName Python {@code template_name}
     * @param description Python {@code description}
     * @param apiBase Python {@code api_base}
     * @param apiKey Python {@code api_key}
     * @param modelId Python {@code model_id}
     * @param modelProvider Python {@code model_provider}
     * @param parameters Python {@code parameters}
     * @param clientConfig Python {@code client_config}
     * @param enabled Python {@code enabled}
     * @param data Python {@code data}
     */
    public EmbeddingTemplateCreateBody(
        String templateName, String description, String apiBase, String apiKey, String modelId, String modelProvider,
        Map<String, Object> parameters, Map<String, Object> clientConfig, boolean enabled, Map<String, Object> data) {
        this(
            templateName, description, apiBase, apiKey, modelId, modelProvider, parameters, clientConfig, enabled,
            data, null);
    }

    /**
     * Python {@code EmbeddingTemplateCreateBody.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static EmbeddingTemplateCreateBody modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(input, "EmbeddingTemplateCreateBody", FIELDS, true, false);
        String templateName = p.field("template_name", S_TEMPLATE_NAME, true, null);
        String description = p.field("description", S_DESCRIPTION, false, null);
        String apiBase = p.field("api_base", S_API_BASE, true, null);
        String apiKey = p.field("api_key", S_API_KEY, true, null);
        String modelId = p.field("model_id", S_MODEL_ID, true, null);
        String modelProvider = p.field("model_provider", S_MODEL_PROVIDER, true, null);
        Map<String, Object> parameters = p.field("parameters", S_PARAMETERS, false, null);
        Map<String, Object> clientConfig = p.field(
            "client_config", S_CLIENT_CONFIG, false, EmbeddingTemplateCreateBody::defaultClientConfig);
        Boolean enabled = p.field("enabled", S_ENABLED, false, () -> true);
        Map<String, Object> data = p.field("data", S_DATA, false, null);
        apiBase = p.after("api_base", apiBase, true, TemplateSchemas::validateHttpUrl);
        p.finish();
        EmbeddingTemplateCreateBody value = new EmbeddingTemplateCreateBody(
            templateName, description, apiBase, apiKey, modelId, modelProvider, parameters, clientConfig, enabled,
            data, p.fieldsSet());
        p.enforceSafeText(value);
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        TemplateSchemaParser.dump(out, "template_name", templateName, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "description", description, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "api_base", apiBase, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "api_key", apiKey, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "model_id", modelId, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "model_provider", modelProvider, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "parameters", parameters, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "client_config", clientConfig, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "enabled", enabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "data", data, modelFieldsSet, excludeUnset, excludeNone);
        return out;
    }

    /**
     * Default factory of {@code client_config}: timeout 60, retry_count 3, verify_ssl true.
     *
     * @return new mutable map
     */
    static Map<String, Object> defaultClientConfig() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("timeout", 60);
        out.put("retry_count", 3);
        out.put("verify_ssl", true);
        return out;
    }
}
