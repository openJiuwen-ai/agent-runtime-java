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
 * <p>Python model {@code ModelTemplateOut(BaseModel)}.
 *
 * Response model; built with the canonical constructor (Python keyword construction) or {@link
 * #modelValidate(Object)} (Python {@code model_validate}). Nulls are serialised.
 *
 * @param id Python field {@code id: int} (required).
 * @param templateId Python field {@code template_id: str} (required).
 * @param templateName Python field {@code template_name: str} (required).
 * @param description Python field {@code description: str | None} (required).
 * @param modelType Python field {@code model_type: list[str]} (required).
 * @param apiBase Python field {@code api_base: str} (required).
 * @param apiKey Python field {@code api_key: str} (required).
 * @param modelId Python field {@code model_id: str} (required).
 * @param modelProvider Python field {@code model_provider: str} (required).
 * @param parameters Python field {@code parameters: dict[str, Any] | None} (required).
 * @param timeout Python field {@code timeout: int} (required).
 * @param retryCount Python field {@code retry_count: int} (required).
 * @param verifySsl Python field {@code verify_ssl: bool} (required).
 * @param enabled Python field {@code enabled: bool} (required).
 * @param referenceCount Python field {@code reference_count: int} (default {@code 0}).
 * @param data Python field {@code data: dict[str, Any] | None} (required).
 * @param createdAt Python field {@code created_at: str | None} (required).
 * @param updatedAt Python field {@code updated_at: str | None} (required).
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record ModelTemplateOut(
    long id,
    String templateId,
    String templateName,
    String description,
    List<String> modelType,
    String apiBase,
    String apiKey,
    String modelId,
    String modelProvider,
    Map<String, Object> parameters,
    int timeout,
    int retryCount,
    boolean verifySsl,
    boolean enabled,
    int referenceCount,
    Map<String, Object> data,
    String createdAt,
    String updatedAt) implements TemplateSchemaModel {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "id", "template_id", "template_name", "description", "model_type", "api_base", "api_key", "model_id",
        "model_provider", "parameters", "timeout", "retry_count", "verify_ssl", "enabled", "reference_count", "data",
        "created_at", "updated_at");

    private static final Spec S_ID = Spec.longInt();
    private static final Spec S_TEMPLATE_ID = Spec.str();
    private static final Spec S_TEMPLATE_NAME = Spec.str();
    private static final Spec S_DESCRIPTION = Spec.str().nullable();
    private static final Spec S_MODEL_TYPE = Spec.list(Spec.str());
    private static final Spec S_API_BASE = Spec.str();
    private static final Spec S_API_KEY = Spec.str();
    private static final Spec S_MODEL_ID = Spec.str();
    private static final Spec S_MODEL_PROVIDER = Spec.str();
    private static final Spec S_PARAMETERS = Spec.dict(null).nullable();
    private static final Spec S_TIMEOUT = Spec.integer();
    private static final Spec S_RETRY_COUNT = Spec.integer();
    private static final Spec S_VERIFY_SSL = Spec.bool();
    private static final Spec S_ENABLED = Spec.bool();
    private static final Spec S_REFERENCE_COUNT = Spec.integer();
    private static final Spec S_DATA = Spec.dict(null).nullable();
    private static final Spec S_CREATED_AT = Spec.str().nullable();
    private static final Spec S_UPDATED_AT = Spec.str().nullable();

    /**
     * Python {@code ModelTemplateOut.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ModelTemplateOut modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(input, "ModelTemplateOut", FIELDS, false, false);
        Long id = p.field("id", S_ID, true, null);
        String templateId = p.field("template_id", S_TEMPLATE_ID, true, null);
        String templateName = p.field("template_name", S_TEMPLATE_NAME, true, null);
        String description = p.field("description", S_DESCRIPTION, true, null);
        List<String> modelType = p.field("model_type", S_MODEL_TYPE, true, null);
        String apiBase = p.field("api_base", S_API_BASE, true, null);
        String apiKey = p.field("api_key", S_API_KEY, true, null);
        String modelId = p.field("model_id", S_MODEL_ID, true, null);
        String modelProvider = p.field("model_provider", S_MODEL_PROVIDER, true, null);
        Map<String, Object> parameters = p.field("parameters", S_PARAMETERS, true, null);
        Integer timeout = p.field("timeout", S_TIMEOUT, true, null);
        Integer retryCount = p.field("retry_count", S_RETRY_COUNT, true, null);
        Boolean verifySsl = p.field("verify_ssl", S_VERIFY_SSL, true, null);
        Boolean enabled = p.field("enabled", S_ENABLED, true, null);
        Integer referenceCount = p.field("reference_count", S_REFERENCE_COUNT, false, () -> 0);
        Map<String, Object> data = p.field("data", S_DATA, true, null);
        String createdAt = p.field("created_at", S_CREATED_AT, true, null);
        String updatedAt = p.field("updated_at", S_UPDATED_AT, true, null);
        p.finish();
        ModelTemplateOut value = new ModelTemplateOut(
            id, templateId, templateName, description, modelType, apiBase, apiKey, modelId, modelProvider, parameters,
            timeout, retryCount, verifySsl, enabled, referenceCount, data, createdAt, updatedAt);
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        Set<String> fieldsSet = modelFieldsSet();
        TemplateSchemaParser.dump(out, "id", id, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "template_id", templateId, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "template_name", templateName, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "description", description, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "model_type", modelType, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "api_base", apiBase, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "api_key", apiKey, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "model_id", modelId, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "model_provider", modelProvider, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "parameters", parameters, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "timeout", timeout, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "retry_count", retryCount, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "verify_ssl", verifySsl, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "enabled", enabled, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "reference_count", referenceCount, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "data", data, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "created_at", createdAt, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "updated_at", updatedAt, fieldsSet, excludeUnset, excludeNone);
        return out;
    }

    /**
     * Every field counts as set for a response model.
     *
     * @return all declared field names
     */
    @Override
    @JsonIgnore
    public Set<String> modelFieldsSet() {
        return TemplateSchemaParser.allSet(FIELDS);
    }
}
