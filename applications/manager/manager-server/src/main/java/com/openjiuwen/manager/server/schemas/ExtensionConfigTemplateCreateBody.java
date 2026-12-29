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
 * <p>Python model {@code ExtensionConfigTemplateCreateBody(SafeTextMixin)} with {@code model_config =
 * ConfigDict(str_strip_whitespace=True)}.
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param templateName Python field {@code template_name: str} (required).
 * @param description Python field {@code description: str | None}.
 * @param component Python field {@code component: EXTENSION_COMPONENT_LITERAL} (required).
 * @param hookType Python field {@code hook_type: EXTENSION_HOOK_TYPE_LITERAL} (required).
 * @param hookConfig Python field {@code hook_config: HookConfig} (required).
 * @param customConfig Python field {@code custom_config: dict[str, Any] | None}.
 * @param enabled Python field {@code enabled: bool} (default {@code true}).
 * @param data Python field {@code data: dict[str, Any] | None}.
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record ExtensionConfigTemplateCreateBody(
    String templateName,
    String description,
    String component,
    String hookType,
    HookConfig hookConfig,
    Map<String, Object> customConfig,
    boolean enabled,
    Map<String, Object> data,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel, SafeTextMixin {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "template_name", "description", "component", "hook_type", "hook_config", "custom_config", "enabled", "data");

    private static final Spec S_TEMPLATE_NAME = Spec.str().minLen(1).maxLen(128);
    private static final Spec S_DESCRIPTION = Spec.str().maxLen(512).nullable();
    private static final Spec S_COMPONENT = Spec.literal(TemplateSchemas.EXTENSION_COMPONENT_LITERAL);
    private static final Spec S_HOOK_TYPE = Spec.literal(TemplateSchemas.EXTENSION_HOOK_TYPE_LITERAL);
    private static final Spec S_HOOK_CONFIG = Spec.model(HookConfig.class, HookConfig::modelValidate);
    private static final Spec S_CUSTOM_CONFIG = Spec.dict(null).nullable();
    private static final Spec S_ENABLED = Spec.bool();
    private static final Spec S_DATA = Spec.dict(null).nullable();

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public ExtensionConfigTemplateCreateBody {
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
    public ExtensionConfigTemplateCreateBody(
        String templateName, String description, String component, String hookType, HookConfig hookConfig,
        Map<String, Object> customConfig, boolean enabled, Map<String, Object> data) {
        this(templateName, description, component, hookType, hookConfig, customConfig, enabled, data, null);
    }

    /**
     * Python {@code ExtensionConfigTemplateCreateBody.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ExtensionConfigTemplateCreateBody modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(
            input, "ExtensionConfigTemplateCreateBody", FIELDS, true, false);
        String templateName = p.field("template_name", S_TEMPLATE_NAME, true, null);
        String description = p.field("description", S_DESCRIPTION, false, null);
        String component = p.field("component", S_COMPONENT, true, null);
        String hookType = p.field("hook_type", S_HOOK_TYPE, true, null);
        HookConfig hookConfig = p.field("hook_config", S_HOOK_CONFIG, true, null);
        Map<String, Object> customConfig = p.field("custom_config", S_CUSTOM_CONFIG, false, null);
        Boolean enabled = p.field("enabled", S_ENABLED, false, () -> true);
        Map<String, Object> data = p.field("data", S_DATA, false, null);
        p.finish();
        ExtensionConfigTemplateCreateBody value = new ExtensionConfigTemplateCreateBody(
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
