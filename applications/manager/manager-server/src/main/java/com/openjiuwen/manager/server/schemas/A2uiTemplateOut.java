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
 * <p>Python model {@code A2uiTemplateOut(BaseModel)}.
 *
 * Response model; built with the canonical constructor (Python keyword construction) or {@link
 * #modelValidate(Object)} (Python {@code model_validate}). Nulls are serialised.
 *
 * @param id Python field {@code id: int} (required).
 * @param templateId Python field {@code template_id: str} (required).
 * @param templateName Python field {@code template_name: str} (required).
 * @param description Python field {@code description: str | None} (required).
 * @param enabled Python field {@code enabled: bool} (required).
 * @param referenceCount Python field {@code reference_count: int} (default {@code 0}).
 * @param a2uiEnabled Python field {@code a2ui_enabled: bool} (required).
 * @param protocolVersion Python field {@code protocol_version: str} (required).
 * @param streamValidationEnabled Python field {@code stream_validation_enabled: bool} (required).
 * @param devSmokeToolsEnabled Python field {@code dev_smoke_tools_enabled: bool} (required).
 * @param data Python field {@code data: dict[str, Any] | None} (required).
 * @param createdAt Python field {@code created_at: str | None} (required).
 * @param updatedAt Python field {@code updated_at: str | None} (required).
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record A2uiTemplateOut(
    long id,
    String templateId,
    String templateName,
    String description,
    boolean enabled,
    int referenceCount,
    boolean a2uiEnabled,
    String protocolVersion,
    boolean streamValidationEnabled,
    boolean devSmokeToolsEnabled,
    Map<String, Object> data,
    String createdAt,
    String updatedAt) implements TemplateSchemaModel {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "id", "template_id", "template_name", "description", "enabled", "reference_count", "a2ui_enabled",
        "protocol_version", "stream_validation_enabled", "dev_smoke_tools_enabled", "data", "created_at", "updated_at");

    private static final Spec S_ID = Spec.longInt();
    private static final Spec S_TEMPLATE_ID = Spec.str();
    private static final Spec S_TEMPLATE_NAME = Spec.str();
    private static final Spec S_DESCRIPTION = Spec.str().nullable();
    private static final Spec S_ENABLED = Spec.bool();
    private static final Spec S_REFERENCE_COUNT = Spec.integer();
    private static final Spec S_A2UI_ENABLED = Spec.bool();
    private static final Spec S_PROTOCOL_VERSION = Spec.str();
    private static final Spec S_STREAM_VALIDATION_ENABLED = Spec.bool();
    private static final Spec S_DEV_SMOKE_TOOLS_ENABLED = Spec.bool();
    private static final Spec S_DATA = Spec.dict(null).nullable();
    private static final Spec S_CREATED_AT = Spec.str().nullable();
    private static final Spec S_UPDATED_AT = Spec.str().nullable();

    /**
     * Python {@code A2uiTemplateOut.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static A2uiTemplateOut modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(input, "A2uiTemplateOut", FIELDS, false, false);
        Long id = p.field("id", S_ID, true, null);
        String templateId = p.field("template_id", S_TEMPLATE_ID, true, null);
        String templateName = p.field("template_name", S_TEMPLATE_NAME, true, null);
        String description = p.field("description", S_DESCRIPTION, true, null);
        Boolean enabled = p.field("enabled", S_ENABLED, true, null);
        Integer referenceCount = p.field("reference_count", S_REFERENCE_COUNT, false, () -> 0);
        Boolean a2uiEnabled = p.field("a2ui_enabled", S_A2UI_ENABLED, true, null);
        String protocolVersion = p.field("protocol_version", S_PROTOCOL_VERSION, true, null);
        Boolean streamValidationEnabled = p.field("stream_validation_enabled", S_STREAM_VALIDATION_ENABLED, true, null);
        Boolean devSmokeToolsEnabled = p.field("dev_smoke_tools_enabled", S_DEV_SMOKE_TOOLS_ENABLED, true, null);
        Map<String, Object> data = p.field("data", S_DATA, true, null);
        String createdAt = p.field("created_at", S_CREATED_AT, true, null);
        String updatedAt = p.field("updated_at", S_UPDATED_AT, true, null);
        p.finish();
        A2uiTemplateOut value = new A2uiTemplateOut(
            id, templateId, templateName, description, enabled, referenceCount, a2uiEnabled, protocolVersion,
            streamValidationEnabled, devSmokeToolsEnabled, data, createdAt, updatedAt);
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
        TemplateSchemaParser.dump(out, "enabled", enabled, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "reference_count", referenceCount, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "a2ui_enabled", a2uiEnabled, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "protocol_version", protocolVersion, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "stream_validation_enabled", streamValidationEnabled, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "dev_smoke_tools_enabled", devSmokeToolsEnabled, fieldsSet, excludeUnset, excludeNone);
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
