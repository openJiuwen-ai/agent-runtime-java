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
 * <p>Python model {@code ExpertPackageTemplateCreateBody(SafeTextMixin)} with {@code model_config =
 * ConfigDict(str_strip_whitespace=True)}.
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param templateName Python field {@code template_name: str} (required).
 * @param description Python field {@code description: str | None}.
 * @param packages Python field {@code packages: list[ExpertPackageItem]} (required).
 * @param enabled Python field {@code enabled: bool} (default {@code true}).
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record ExpertPackageTemplateCreateBody(
    String templateName,
    String description,
    List<ExpertPackageItem> packages,
    boolean enabled,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel, SafeTextMixin {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of("template_name", "description", "packages", "enabled");

    private static final Spec S_TEMPLATE_NAME = Spec.str().minLen(1).maxLen(128);
    private static final Spec S_DESCRIPTION = Spec.str().maxLen(512).nullable();
    private static final Spec S_PACKAGES =
        Spec.list(Spec.model(ExpertPackageItem.class, ExpertPackageItem::modelValidate)).minLen(1);
    private static final Spec S_ENABLED = Spec.bool();

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public ExpertPackageTemplateCreateBody {
        modelFieldsSet = TemplateSchemaParser.copySet(modelFieldsSet, FIELDS);
    }

    /**
     * All-fields constructor (Python keyword construction passing every field).
     *
     * @param templateName Python {@code template_name}
     * @param description Python {@code description}
     * @param packages Python {@code packages}
     * @param enabled Python {@code enabled}
     */
    public ExpertPackageTemplateCreateBody(
        String templateName, String description, List<ExpertPackageItem> packages, boolean enabled) {
        this(templateName, description, packages, enabled, null);
    }

    /**
     * Python {@code ExpertPackageTemplateCreateBody.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ExpertPackageTemplateCreateBody modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(
            input, "ExpertPackageTemplateCreateBody", FIELDS, true, false);
        String templateName = p.field("template_name", S_TEMPLATE_NAME, true, null);
        String description = p.field("description", S_DESCRIPTION, false, null);
        List<ExpertPackageItem> packages = p.field("packages", S_PACKAGES, true, null);
        Boolean enabled = p.field("enabled", S_ENABLED, false, () -> true);
        p.finish();
        ExpertPackageTemplateCreateBody value = new ExpertPackageTemplateCreateBody(
            templateName, description, packages, enabled, p.fieldsSet());
        p.enforceSafeText(value);
        try {
            value = value.withPackages(TemplateSchemas.normalizePackages(value.packages()));
        } catch (IllegalArgumentException ex) {
            throw p.modelError(ex);
        }
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        TemplateSchemaParser.dump(out, "template_name", templateName, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "description", description, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "packages", packages, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "enabled", enabled, modelFieldsSet, excludeUnset, excludeNone);
        return out;
    }

    /**
     * Copy with normalised packages (the after-validator's assignment).
     *
     * @param packages normalised packages
     * @return new instance with the same fields set
     */
    ExpertPackageTemplateCreateBody withPackages(List<ExpertPackageItem> packages) {
        return new ExpertPackageTemplateCreateBody(templateName, description, packages, enabled, modelFieldsSet);
    }
}
