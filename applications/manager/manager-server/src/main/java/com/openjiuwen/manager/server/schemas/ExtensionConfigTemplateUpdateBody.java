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
 * <p>Python model {@code ExtensionConfigTemplateUpdateBody(SafeTextMixin)} with {@code model_config =
 * ConfigDict(str_strip_whitespace=True)}.
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param templateName Python field {@code template_name: str | None}.
 * @param description Python field {@code description: str | None}.
 * @param component Python field {@code component: EXTENSION_COMPONENT_LITERAL | None}.
 * @param hookType Python field {@code hook_type: EXTENSION_HOOK_TYPE_LITERAL | None}.
 * @param hookConfig Python field {@code hook_config: HookConfig | None}.
 * @param customConfig Python field {@code custom_config: dict[str, Any] | None}.
 * @param enabled Python field {@code enabled: bool | None}.
 * @param data Python field {@code data: dict[str, Any] | None}.
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record ExtensionConfigTemplateUpdateBody(
    String templateName,
    String description,
    String component,
    String hookType,
    HookConfig hookConfig,
    Map<String, Object> customConfig,
    Boolean enabled,
    Map<String, Object> data,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel, SafeTextMixin {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "template_name", "description", "component", "hook_type", "hook_config", "custom_config", "enabled", "data");

    private static final Spec S_TEMPLATE_NAME = Spec.str().minLen(1).maxLen(128).nullable();
    private static final Spec S_DESCRIPTION = Spec.str().maxLen(512).nullable();
    private static final Spec S_COMPONENT = Spec.literal(TemplateSchemas.EXTENSION_COMPONENT_LITERAL).nullable();
    private static final Spec S_HOOK_TYPE = Spec.literal(TemplateSchemas.EXTENSION_HOOK_TYPE_LITERAL).nullable();
    private static final Spec S_HOOK_CONFIG = Spec.model(HookConfig.class, HookConfig::modelValidate).nullable();
    private static final Spec S_CUSTOM_CONFIG = Spec.dict(null).nullable();
    private static final Spec S_ENABLED = Spec.bool().nullable();
    private static final Spec S_DATA = Spec.dict(null).nullable();

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public ExtensionConfigTemplateUpdateBody {
        modelFieldsSet = TemplateSchemaParser.copySet(modelFieldsSet, FIELDS);
    }

    /**
     * All-fields constructor (Python keyword construction passing every field).
     *
     * @param templateName Python {@code template_name}
     * @param description Python {@code description}
     * @param component Python {@code component}
     * @param hookType Python {@code hook_type}
     * @param hookConfig Python {@code hook_config}
     * @param customConfig Python {@code custom_config}
     * @param enabled Python {@code enabled}
     * @param data Python {@code data}
     */
    public ExtensionConfigTemplateUpdateBody(
        String templateName, String description, String component, String hookType, HookConfig hookConfig,
        Map<String, Object> customConfig, Boolean enabled, Map<String, Object> data) {
        this(templateName, description, component, hookType, hookConfig, customConfig, enabled, data, null);
    }

    /**
     * Python {@code ExtensionConfigTemplateUpdateBody.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ExtensionConfigTemplateUpdateBody modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(
            input, "ExtensionConfigTemplateUpdateBody", FIELDS, true, false);
        String templateName = p.field("template_name", S_TEMPLATE_NAME, false, null);
        String description = p.field("description", S_DESCRIPTION, false, null);
        String component = p.field("component", S_COMPONENT, false, null);
        String hookType = p.field("hook_type", S_HOOK_TYPE, false, null);
        HookConfig hookConfig = p.field("hook_config", S_HOOK_CONFIG, false, null);
        Map<String, Object> customConfig = p.field("custom_config", S_CUSTOM_CONFIG, false, null);
        Boolean enabled = p.field("enabled", S_ENABLED, false, null);
        Map<String, Object> data = p.field("data", S_DATA, false, null);
        p.finish();
        ExtensionConfigTemplateUpdateBody value = new ExtensionConfigTemplateUpdateBody(
            templateName, description, component, hookType, hookConfig, customConfig, enabled, data, p.fieldsSet());
        p.enforceSafeText(value);
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        TemplateSchemaParser.dump(out, "template_name", templateName, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "description", description, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "component", component, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "hook_type", hookType, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "hook_config", hookConfig, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "custom_config", customConfig, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "enabled", enabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "data", data, modelFieldsSet, excludeUnset, excludeNone);
        return out;
    }
}
