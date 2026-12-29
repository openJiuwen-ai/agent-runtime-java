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
 * <p>Python model {@code ModelTemplateConnectionTestBody(SafeTextMixin)} with {@code model_config =
 * ConfigDict(str_strip_whitespace=True)}.
 *
 * Connectivity probe request for an unsaved draft (the "Test connection" button in the dialog).
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param apiBase Python field {@code api_base: str} (required).
 * @param apiKey Python field {@code api_key: str} (required).
 * @param modelId Python field {@code model_id: str} (required).
 * @param modelProvider Python field {@code model_provider: str} (required).
 * @param timeout Python field {@code timeout: int} (default {@code 15}).
 * @param verifySsl Python field {@code verify_ssl: bool} (default {@code false}).
 * @param data Python field {@code data: dict[str, Any] | None}.
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record ModelTemplateConnectionTestBody(
    String apiBase,
    String apiKey,
    String modelId,
    String modelProvider,
    int timeout,
    boolean verifySsl,
    Map<String, Object> data,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel, SafeTextMixin {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "api_base", "api_key", "model_id", "model_provider", "timeout", "verify_ssl", "data");

    private static final Spec S_API_BASE = Spec.str().minLen(1).maxLen(512);
    private static final Spec S_API_KEY = Spec.str().minLen(1);
    private static final Spec S_MODEL_ID = Spec.str().minLen(1).maxLen(128);
    private static final Spec S_MODEL_PROVIDER = Spec.str().minLen(1).maxLen(64);
    private static final Spec S_TIMEOUT = Spec.integer().ge(1).le(CommonSchemas.INT32_MAX);
    private static final Spec S_VERIFY_SSL = Spec.bool();
    private static final Spec S_DATA = Spec.dict(null).nullable();

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public ModelTemplateConnectionTestBody {
        modelFieldsSet = TemplateSchemaParser.copySet(modelFieldsSet, FIELDS);
    }

    /**
     * All-fields constructor (Python keyword construction passing every field).
     *
     * @param apiBase Python {@code api_base}
     * @param apiKey Python {@code api_key}
     * @param modelId Python {@code model_id}
     * @param modelProvider Python {@code model_provider}
     * @param timeout Python {@code timeout}
     * @param verifySsl Python {@code verify_ssl}
     * @param data Python {@code data}
     */
    public ModelTemplateConnectionTestBody(
        String apiBase, String apiKey, String modelId, String modelProvider, int timeout, boolean verifySsl,
        Map<String, Object> data) {
        this(apiBase, apiKey, modelId, modelProvider, timeout, verifySsl, data, null);
    }

    /**
     * Python {@code ModelTemplateConnectionTestBody.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ModelTemplateConnectionTestBody modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(
            input, "ModelTemplateConnectionTestBody", FIELDS, true, false);
        String apiBase = p.field("api_base", S_API_BASE, true, null);
        String apiKey = p.field("api_key", S_API_KEY, true, null);
        String modelId = p.field("model_id", S_MODEL_ID, true, null);
        String modelProvider = p.field("model_provider", S_MODEL_PROVIDER, true, null);
        Integer timeout = p.field("timeout", S_TIMEOUT, false, () -> 15);
        Boolean verifySsl = p.field("verify_ssl", S_VERIFY_SSL, false, () -> false);
        Map<String, Object> data = p.field("data", S_DATA, false, null);
        apiBase = p.after("api_base", apiBase, true, TemplateSchemas::validateHttpUrl);
        data = p.after("data", data, false, TemplateSchemas::normalizeModelTemplateData);
        p.finish();
        ModelTemplateConnectionTestBody value = new ModelTemplateConnectionTestBody(
            apiBase, apiKey, modelId, modelProvider, timeout, verifySsl, data, p.fieldsSet());
        p.enforceSafeText(value);
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        TemplateSchemaParser.dump(out, "api_base", apiBase, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "api_key", apiKey, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "model_id", modelId, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "model_provider", modelProvider, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "timeout", timeout, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "verify_ssl", verifySsl, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "data", data, modelFieldsSet, excludeUnset, excludeNone);
        return out;
    }
}
