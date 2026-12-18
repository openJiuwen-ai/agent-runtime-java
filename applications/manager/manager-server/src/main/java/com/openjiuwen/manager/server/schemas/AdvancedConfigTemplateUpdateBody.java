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
 * <p>Python model {@code AdvancedConfigTemplateUpdateBody(SafeTextMixin)} with {@code model_config =
 * ConfigDict(str_strip_whitespace=True)}.
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param templateName Python field {@code template_name: str | None}.
 * @param description Python field {@code description: str | None}.
 * @param enabled Python field {@code enabled: bool | None}.
 * @param progressiveToolEnabled Python field {@code progressive_tool_enabled: bool | None}.
 * @param progressiveToolOptimize Python field {@code progressive_tool_optimize: bool | None}.
 * @param a4pEnabled Python field {@code a4p_enabled: bool | None}.
 * @param enableKvCacheAffinity Python field {@code enable_kv_cache_affinity: bool | None}.
 * @param data Python field {@code data: dict[str, Any] | None}.
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record AdvancedConfigTemplateUpdateBody(
    String templateName,
    String description,
    Boolean enabled,
    Boolean progressiveToolEnabled,
    Boolean progressiveToolOptimize,
    Boolean a4pEnabled,
    Boolean enableKvCacheAffinity,
    Map<String, Object> data,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel, SafeTextMixin {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "template_name", "description", "enabled", "progressive_tool_enabled", "progressive_tool_optimize",
        "a4p_enabled", "enable_kv_cache_affinity", "data");

    private static final Spec S_TEMPLATE_NAME = Spec.str().minLen(1).maxLen(128).nullable();
    private static final Spec S_DESCRIPTION = Spec.str().maxLen(512).nullable();
    private static final Spec S_ENABLED = Spec.bool().nullable();
    private static final Spec S_PROGRESSIVE_TOOL_ENABLED = Spec.bool().nullable();
    private static final Spec S_PROGRESSIVE_TOOL_OPTIMIZE = Spec.bool().nullable();
    private static final Spec S_A4P_ENABLED = Spec.bool().nullable();
    private static final Spec S_ENABLE_KV_CACHE_AFFINITY = Spec.bool().nullable();
    private static final Spec S_DATA = Spec.dict(null).nullable();

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public AdvancedConfigTemplateUpdateBody {
        modelFieldsSet = TemplateSchemaParser.copySet(modelFieldsSet, FIELDS);
    }

    /**
     * All-fields constructor (Python keyword construction passing every field).
     *
     * @param templateName Python {@code template_name}
     * @param description Python {@code description}
     * @param enabled Python {@code enabled}
     * @param progressiveToolEnabled Python {@code progressive_tool_enabled}
     * @param progressiveToolOptimize Python {@code progressive_tool_optimize}
     * @param a4pEnabled Python {@code a4p_enabled}
     * @param enableKvCacheAffinity Python {@code enable_kv_cache_affinity}
     * @param data Python {@code data}
     */
    public AdvancedConfigTemplateUpdateBody(
        String templateName, String description, Boolean enabled, Boolean progressiveToolEnabled,
        Boolean progressiveToolOptimize, Boolean a4pEnabled, Boolean enableKvCacheAffinity, Map<String, Object> data) {
        this(
            templateName, description, enabled, progressiveToolEnabled, progressiveToolOptimize, a4pEnabled,
            enableKvCacheAffinity, data, null);
    }

    /**
     * Python {@code AdvancedConfigTemplateUpdateBody.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static AdvancedConfigTemplateUpdateBody modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(
            input, "AdvancedConfigTemplateUpdateBody", FIELDS, true, false);
        String templateName = p.field("template_name", S_TEMPLATE_NAME, false, null);
        String description = p.field("description", S_DESCRIPTION, false, null);
        Boolean enabled = p.field("enabled", S_ENABLED, false, null);
        Boolean progressiveToolEnabled = p.field("progressive_tool_enabled", S_PROGRESSIVE_TOOL_ENABLED, false, null);
        Boolean progressiveToolOptimize = p.field(
            "progressive_tool_optimize", S_PROGRESSIVE_TOOL_OPTIMIZE, false, null);
        Boolean a4pEnabled = p.field("a4p_enabled", S_A4P_ENABLED, false, null);
        Boolean enableKvCacheAffinity = p.field("enable_kv_cache_affinity", S_ENABLE_KV_CACHE_AFFINITY, false, null);
        Map<String, Object> data = p.field("data", S_DATA, false, null);
        p.finish();
        AdvancedConfigTemplateUpdateBody value = new AdvancedConfigTemplateUpdateBody(
            templateName, description, enabled, progressiveToolEnabled, progressiveToolOptimize, a4pEnabled,
            enableKvCacheAffinity, data, p.fieldsSet());
        p.enforceSafeText(value);
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        TemplateSchemaParser.dump(out, "template_name", templateName, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "description", description, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "enabled", enabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "progressive_tool_enabled", progressiveToolEnabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "progressive_tool_optimize", progressiveToolOptimize, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "a4p_enabled", a4pEnabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "enable_kv_cache_affinity", enableKvCacheAffinity, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "data", data, modelFieldsSet, excludeUnset, excludeNone);
        return out;
    }
}
