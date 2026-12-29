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
 * <p>Python model {@code A2uiTemplateCreateBody(SafeTextMixin)} with {@code model_config =
 * ConfigDict(str_strip_whitespace=True)}.
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param templateName Python field {@code template_name: str} (required).
 * @param description Python field {@code description: str | None}.
 * @param enabled Python field {@code enabled: bool} (default {@code true}).
 * @param a2uiEnabled Python field {@code a2ui_enabled: bool} (default {@code false}).
 * @param protocolVersion Python field {@code protocol_version: str} (default {@code '0.8'}).
 * @param streamValidationEnabled Python field {@code stream_validation_enabled: bool} (default {@code true}).
 * @param devSmokeToolsEnabled Python field {@code dev_smoke_tools_enabled: bool} (default {@code false}).
 * @param data Python field {@code data: dict[str, Any] | None}.
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record A2uiTemplateCreateBody(
    String templateName,
    String description,
    boolean enabled,
    boolean a2uiEnabled,
    String protocolVersion,
    boolean streamValidationEnabled,
    boolean devSmokeToolsEnabled,
    Map<String, Object> data,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel, SafeTextMixin {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "template_name", "description", "enabled", "a2ui_enabled", "protocol_version", "stream_validation_enabled",
        "dev_smoke_tools_enabled", "data");

    private static final Spec S_TEMPLATE_NAME = Spec.str().minLen(1).maxLen(128);
    private static final Spec S_DESCRIPTION = Spec.str().maxLen(512).nullable();
    private static final Spec S_ENABLED = Spec.bool();
    private static final Spec S_A2UI_ENABLED = Spec.bool();
    private static final Spec S_PROTOCOL_VERSION = Spec.str().minLen(1).maxLen(16);
    private static final Spec S_STREAM_VALIDATION_ENABLED = Spec.bool();
    private static final Spec S_DEV_SMOKE_TOOLS_ENABLED = Spec.bool();
    private static final Spec S_DATA = Spec.dict(null).nullable();

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public A2uiTemplateCreateBody {
        modelFieldsSet = TemplateSchemaParser.copySet(modelFieldsSet, FIELDS);
    }

    /**
     * All-fields constructor (Python keyword construction passing every field).
     *
     * @param templateName Python {@code template_name}
     * @param description Python {@code description}
     * @param enabled Python {@code enabled}
     * @param a2uiEnabled Python {@code a2ui_enabled}
     * @param protocolVersion Python {@code protocol_version}
     * @param streamValidationEnabled Python {@code stream_validation_enabled}
     * @param devSmokeToolsEnabled Python {@code dev_smoke_tools_enabled}
     * @param data Python {@code data}
     */
    public A2uiTemplateCreateBody(
        String templateName, String description, boolean enabled, boolean a2uiEnabled, String protocolVersion,
        boolean streamValidationEnabled, boolean devSmokeToolsEnabled, Map<String, Object> data) {
        this(
            templateName, description, enabled, a2uiEnabled, protocolVersion, streamValidationEnabled,
            devSmokeToolsEnabled, data, null);
    }

    /**
     * Python {@code A2uiTemplateCreateBody.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static A2uiTemplateCreateBody modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(input, "A2uiTemplateCreateBody", FIELDS, true, false);
        String templateName = p.field("template_name", S_TEMPLATE_NAME, true, null);
        String description = p.field("description", S_DESCRIPTION, false, null);
        Boolean enabled = p.field("enabled", S_ENABLED, false, () -> true);
        Boolean a2uiEnabled = p.field("a2ui_enabled", S_A2UI_ENABLED, false, () -> false);
        String protocolVersion = p.field("protocol_version", S_PROTOCOL_VERSION, false, () -> "0.8");
        Boolean streamValidationEnabled = p.field(
            "stream_validation_enabled", S_STREAM_VALIDATION_ENABLED, false, () -> true);
        Boolean devSmokeToolsEnabled = p.field(
            "dev_smoke_tools_enabled", S_DEV_SMOKE_TOOLS_ENABLED, false, () -> false);
        Map<String, Object> data = p.field("data", S_DATA, false, null);
        p.finish();
        A2uiTemplateCreateBody value = new A2uiTemplateCreateBody(
            templateName, description, enabled, a2uiEnabled, protocolVersion, streamValidationEnabled,
            devSmokeToolsEnabled, data, p.fieldsSet());
        p.enforceSafeText(value);
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        TemplateSchemaParser.dump(out, "template_name", templateName, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "description", description, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "enabled", enabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "a2ui_enabled", a2uiEnabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "protocol_version", protocolVersion, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "stream_validation_enabled", streamValidationEnabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "dev_smoke_tools_enabled", devSmokeToolsEnabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "data", data, modelFieldsSet, excludeUnset, excludeNone);
        return out;
    }
}
