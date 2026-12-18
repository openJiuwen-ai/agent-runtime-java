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
 * <p>Python model {@code SourceConfigTemplateUpdateBody(SafeTextMixin)} with {@code model_config =
 * ConfigDict(str_strip_whitespace=True)}.
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param templateName Python field {@code template_name: str | None}.
 * @param description Python field {@code description: str | None}.
 * @param kind Python field {@code kind: str | None}.
 * @param sourceEntry Python field {@code source_entry: dict[str, Any] | None}.
 * @param enabled Python field {@code enabled: bool | None}.
 * @param data Python field {@code data: dict[str, Any] | None}.
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record SourceConfigTemplateUpdateBody(
    String templateName,
    String description,
    String kind,
    Map<String, Object> sourceEntry,
    Boolean enabled,
    Map<String, Object> data,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel, SafeTextMixin {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "template_name", "description", "kind", "source_entry", "enabled", "data");

    private static final Spec S_TEMPLATE_NAME = Spec.str().minLen(1).maxLen(128).nullable();
    private static final Spec S_DESCRIPTION = Spec.str().maxLen(512).nullable();
    private static final Spec S_KIND = Spec.str().minLen(1).maxLen(32).nullable();
    private static final Spec S_SOURCE_ENTRY = Spec.dict(null).nullable();
    private static final Spec S_ENABLED = Spec.bool().nullable();
    private static final Spec S_DATA = Spec.dict(null).nullable();

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public SourceConfigTemplateUpdateBody {
        modelFieldsSet = TemplateSchemaParser.copySet(modelFieldsSet, FIELDS);
    }

    /**
     * All-fields constructor (Python keyword construction passing every field).
     *
     * @param templateName Python {@code template_name}
     * @param description Python {@code description}
     * @param kind Python {@code kind}
     * @param sourceEntry Python {@code source_entry}
     * @param enabled Python {@code enabled}
     * @param data Python {@code data}
     */
    public SourceConfigTemplateUpdateBody(
        String templateName, String description, String kind, Map<String, Object> sourceEntry, Boolean enabled,
        Map<String, Object> data) {
        this(templateName, description, kind, sourceEntry, enabled, data, null);
    }

    /**
     * Python {@code SourceConfigTemplateUpdateBody.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static SourceConfigTemplateUpdateBody modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(
            input, "SourceConfigTemplateUpdateBody", FIELDS, true, false);
        String templateName = p.field("template_name", S_TEMPLATE_NAME, false, null);
        String description = p.field("description", S_DESCRIPTION, false, null);
        String kind = p.field("kind", S_KIND, false, null);
        Map<String, Object> sourceEntry = p.field("source_entry", S_SOURCE_ENTRY, false, null);
        Boolean enabled = p.field("enabled", S_ENABLED, false, null);
        Map<String, Object> data = p.field("data", S_DATA, false, null);
        kind = p.after("kind", kind, true, TemplateSchemas::validateSourceKind);
        sourceEntry = p.after("source_entry", sourceEntry, true, TemplateSchemas::validateSourceEntry);
        p.finish();
        SourceConfigTemplateUpdateBody value = new SourceConfigTemplateUpdateBody(
            templateName, description, kind, sourceEntry, enabled, data, p.fieldsSet());
        p.enforceSafeText(value);
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        TemplateSchemaParser.dump(out, "template_name", templateName, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "description", description, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "kind", kind, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "source_entry", sourceEntry, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "enabled", enabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "data", data, modelFieldsSet, excludeUnset, excludeNone);
        return out;
    }
}
