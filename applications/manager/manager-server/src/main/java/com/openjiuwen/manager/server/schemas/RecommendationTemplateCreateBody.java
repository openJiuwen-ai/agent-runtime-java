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
 * <p>Python model {@code RecommendationTemplateCreateBody(SafeTextMixin)} with {@code model_config =
 * ConfigDict(str_strip_whitespace=True)}.
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param templateName Python field {@code template_name: str} (required).
 * @param description Python field {@code description: str | None}.
 * @param enabled Python field {@code enabled: bool} (default {@code true}).
 * @param topicEnabled Python field {@code topic_enabled: bool} (default {@code false}).
 * @param promptEnabled Python field {@code prompt_enabled: bool} (default {@code true}).
 * @param model Python field {@code model: str} (default {@code ''}).
 * @param data Python field {@code data: dict[str, Any] | None}.
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record RecommendationTemplateCreateBody(
    String templateName,
    String description,
    boolean enabled,
    boolean topicEnabled,
    boolean promptEnabled,
    String model,
    Map<String, Object> data,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel, SafeTextMixin {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "template_name", "description", "enabled", "topic_enabled", "prompt_enabled", "model", "data");

    private static final Spec S_TEMPLATE_NAME = Spec.str().minLen(1).maxLen(128);
    private static final Spec S_DESCRIPTION = Spec.str().maxLen(512).nullable();
    private static final Spec S_ENABLED = Spec.bool();
    private static final Spec S_TOPIC_ENABLED = Spec.bool();
    private static final Spec S_PROMPT_ENABLED = Spec.bool();
    private static final Spec S_MODEL = Spec.str().maxLen(128);
    private static final Spec S_DATA = Spec.dict(null).nullable();

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public RecommendationTemplateCreateBody {
        modelFieldsSet = TemplateSchemaParser.copySet(modelFieldsSet, FIELDS);
    }

    /**
     * All-fields constructor (Python keyword construction passing every field).
     *
     * @param templateName Python {@code template_name}
     * @param description Python {@code description}
     * @param enabled Python {@code enabled}
     * @param topicEnabled Python {@code topic_enabled}
     * @param promptEnabled Python {@code prompt_enabled}
     * @param model Python {@code model}
     * @param data Python {@code data}
     */
    public RecommendationTemplateCreateBody(
        String templateName, String description, boolean enabled, boolean topicEnabled, boolean promptEnabled,
        String model, Map<String, Object> data) {
        this(templateName, description, enabled, topicEnabled, promptEnabled, model, data, null);
    }

    /**
     * Python {@code RecommendationTemplateCreateBody.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static RecommendationTemplateCreateBody modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(
            input, "RecommendationTemplateCreateBody", FIELDS, true, false);
        String templateName = p.field("template_name", S_TEMPLATE_NAME, true, null);
        String description = p.field("description", S_DESCRIPTION, false, null);
        Boolean enabled = p.field("enabled", S_ENABLED, false, () -> true);
        Boolean topicEnabled = p.field("topic_enabled", S_TOPIC_ENABLED, false, () -> false);
        Boolean promptEnabled = p.field("prompt_enabled", S_PROMPT_ENABLED, false, () -> true);
        String model = p.field("model", S_MODEL, false, () -> "");
        Map<String, Object> data = p.field("data", S_DATA, false, null);
        p.finish();
        RecommendationTemplateCreateBody value = new RecommendationTemplateCreateBody(
            templateName, description, enabled, topicEnabled, promptEnabled, model, data, p.fieldsSet());
        p.enforceSafeText(value);
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        TemplateSchemaParser.dump(out, "template_name", templateName, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "description", description, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "enabled", enabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "topic_enabled", topicEnabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "prompt_enabled", promptEnabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "model", model, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "data", data, modelFieldsSet, excludeUnset, excludeNone);
        return out;
    }
}
