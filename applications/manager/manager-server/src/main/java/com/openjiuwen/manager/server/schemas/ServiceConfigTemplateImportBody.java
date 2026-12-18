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
 * <p>Python model {@code ServiceConfigTemplateImportBody(BaseModel)}.
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param templates Python field {@code templates: list[ServiceConfigTemplateCreateBody]} (required).
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record ServiceConfigTemplateImportBody(
    List<ServiceConfigTemplateCreateBody> templates,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of("templates");

    private static final Spec S_TEMPLATES =
        Spec.list(Spec.model(
            ServiceConfigTemplateCreateBody.class, ServiceConfigTemplateCreateBody::modelValidate)).minLen(1);

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public ServiceConfigTemplateImportBody {
        modelFieldsSet = TemplateSchemaParser.copySet(modelFieldsSet, FIELDS);
    }

    /**
     * All-fields constructor (Python keyword construction passing every field).
     *
     * @param templates Python {@code templates}
     */
    public ServiceConfigTemplateImportBody(List<ServiceConfigTemplateCreateBody> templates) {
        this(templates, null);
    }

    /**
     * Python {@code ServiceConfigTemplateImportBody.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ServiceConfigTemplateImportBody modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(
            input, "ServiceConfigTemplateImportBody", FIELDS, false, false);
        List<ServiceConfigTemplateCreateBody> templates = p.field("templates", S_TEMPLATES, true, null);
        p.finish();
        ServiceConfigTemplateImportBody value = new ServiceConfigTemplateImportBody(templates, p.fieldsSet());
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        TemplateSchemaParser.dump(out, "templates", templates, modelFieldsSet, excludeUnset, excludeNone);
        return out;
    }
}
