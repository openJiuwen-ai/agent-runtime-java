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
 * <p>Python model {@code SkillPrebuiltTemplateUpdateBody(SafeTextMixin)} with {@code model_config =
 * ConfigDict(str_strip_whitespace=True)}.
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param templateName Python field {@code template_name: str | None}.
 * @param description Python field {@code description: str | None}.
 * @param skillId Python field {@code skill_id: str | None}.
 * @param packageUrl Python field {@code package_url: str | None}.
 * @param sourceId Python field {@code source_id: str | None}.
 * @param versionId Python field {@code version_id: str | None}.
 * @param enabled Python field {@code enabled: bool | None}.
 * @param data Python field {@code data: dict[str, Any] | None}.
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record SkillPrebuiltTemplateUpdateBody(
    String templateName,
    String description,
    String skillId,
    String packageUrl,
    String sourceId,
    String versionId,
    Boolean enabled,
    Map<String, Object> data,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel, SafeTextMixin {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "template_name", "description", "skill_id", "package_url", "source_id", "version_id", "enabled", "data");

    private static final Spec S_TEMPLATE_NAME = Spec.str().minLen(1).maxLen(128).nullable();
    private static final Spec S_DESCRIPTION = Spec.str().maxLen(512).nullable();
    private static final Spec S_SKILL_ID = Spec.str().minLen(1).maxLen(512).nullable();
    private static final Spec S_PACKAGE_URL = Spec.str().nullable();
    private static final Spec S_SOURCE_ID = Spec.str().maxLen(64).nullable();
    private static final Spec S_VERSION_ID = Spec.str().maxLen(128).nullable();
    private static final Spec S_ENABLED = Spec.bool().nullable();
    private static final Spec S_DATA = Spec.dict(null).nullable();

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public SkillPrebuiltTemplateUpdateBody {
        modelFieldsSet = TemplateSchemaParser.copySet(modelFieldsSet, FIELDS);
    }

    /**
     * All-fields constructor (Python keyword construction passing every field).
     *
     * @param templateName Python {@code template_name}
     * @param description Python {@code description}
     * @param skillId Python {@code skill_id}
     * @param packageUrl Python {@code package_url}
     * @param sourceId Python {@code source_id}
     * @param versionId Python {@code version_id}
     * @param enabled Python {@code enabled}
     * @param data Python {@code data}
     */
    public SkillPrebuiltTemplateUpdateBody(
        String templateName, String description, String skillId, String packageUrl, String sourceId, String versionId,
        Boolean enabled, Map<String, Object> data) {
        this(templateName, description, skillId, packageUrl, sourceId, versionId, enabled, data, null);
    }

    /**
     * Python {@code SkillPrebuiltTemplateUpdateBody.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static SkillPrebuiltTemplateUpdateBody modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(
            input, "SkillPrebuiltTemplateUpdateBody", FIELDS, true, false);
        String templateName = p.field("template_name", S_TEMPLATE_NAME, false, null);
        String description = p.field("description", S_DESCRIPTION, false, null);
        String skillId = p.field("skill_id", S_SKILL_ID, false, null);
        String packageUrl = p.field("package_url", S_PACKAGE_URL, false, null, TemplateSchemas::optionalSkillSourceUrl);
        String sourceId = p.field("source_id", S_SOURCE_ID, false, null);
        String versionId = p.field("version_id", S_VERSION_ID, false, null);
        Boolean enabled = p.field("enabled", S_ENABLED, false, null);
        Map<String, Object> data = p.field("data", S_DATA, false, null);
        p.finish();
        SkillPrebuiltTemplateUpdateBody value = new SkillPrebuiltTemplateUpdateBody(
            templateName, description, skillId, packageUrl, sourceId, versionId, enabled, data, p.fieldsSet());
        p.enforceSafeText(value);
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        TemplateSchemaParser.dump(out, "template_name", templateName, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "description", description, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "skill_id", skillId, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "package_url", packageUrl, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "source_id", sourceId, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "version_id", versionId, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "enabled", enabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "data", data, modelFieldsSet, excludeUnset, excludeNone);
        return out;
    }
}
