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
 * <p>Python model {@code HookConfig(BaseModel)} with {@code model_config = ConfigDict(str_strip_whitespace=True,
 * extra="forbid")}.
 *
 * hook_config structure of extension templates (as in the design document).
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param handler Python field {@code handler: str} (required). Hook implementation path or module identifier.
 * @param params Python field {@code params: dict[str, Any] | None}. Static parameters passed to the hook function.
 * @param schedule Python field {@code schedule: str | None}. Required only when hook_type=schedule; cron expression
 *     (5/6/7 fields).
 * @param data Python field {@code data: dict[str, Any] | None}. Extension configuration of this single hook.
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record HookConfig(
    String handler,
    Map<String, Object> params,
    String schedule,
    Map<String, Object> data,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of("handler", "params", "schedule", "data");

    private static final Spec S_HANDLER = Spec.str().minLen(1);
    private static final Spec S_PARAMS = Spec.dict(null).nullable();
    private static final Spec S_SCHEDULE = Spec.str().nullable();
    private static final Spec S_DATA = Spec.dict(null).nullable();

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public HookConfig {
        modelFieldsSet = TemplateSchemaParser.copySet(modelFieldsSet, FIELDS);
    }

    /**
     * All-fields constructor (Python keyword construction passing every field).
     *
     * @param handler Python {@code handler}
     * @param params Python {@code params}
     * @param schedule Python {@code schedule}
     * @param data Python {@code data}
     */
    public HookConfig(String handler, Map<String, Object> params, String schedule, Map<String, Object> data) {
        this(handler, params, schedule, data, null);
    }

    /**
     * Python {@code HookConfig.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static HookConfig modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(input, "HookConfig", FIELDS, true, true);
        String handler = p.field("handler", S_HANDLER, true, null);
        Map<String, Object> params = p.field("params", S_PARAMS, false, null);
        String schedule = p.field("schedule", S_SCHEDULE, false, null);
        Map<String, Object> data = p.field("data", S_DATA, false, null);
        p.finish();
        HookConfig value = new HookConfig(handler, params, schedule, data, p.fieldsSet());
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        TemplateSchemaParser.dump(out, "handler", handler, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "params", params, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "schedule", schedule, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "data", data, modelFieldsSet, excludeUnset, excludeNone);
        return out;
    }
}
