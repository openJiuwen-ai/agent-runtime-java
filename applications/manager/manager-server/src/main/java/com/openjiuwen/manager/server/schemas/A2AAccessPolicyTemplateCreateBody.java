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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/schemas/template_schemas.py.
 *
 * <p>Python model {@code A2AAccessPolicyTemplateCreateBody(SafeTextMixin)} with {@code model_config =
 * ConfigDict(str_strip_whitespace=True, extra="forbid")}.
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param policyName Python field {@code policy_name: str} (required).
 * @param description Python field {@code description: str | None}.
 * @param mode Python field {@code mode: A2A_ACCESS_POLICY_MODE} (required).
 * @param memberTemplateIds Python field {@code member_template_ids: list[str]} (default {@code ArrayList.new}).
 * @param enabled Python field {@code enabled: bool} (default {@code true}).
 * @param data Python field {@code data: dict[str, Any] | None}.
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record A2AAccessPolicyTemplateCreateBody(
    String policyName,
    String description,
    String mode,
    List<String> memberTemplateIds,
    boolean enabled,
    Map<String, Object> data,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel, SafeTextMixin {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "policy_name", "description", "mode", "member_template_ids", "enabled", "data");

    private static final Spec S_POLICY_NAME = Spec.str().minLen(1).maxLen(128);
    private static final Spec S_DESCRIPTION = Spec.str().maxLen(512).nullable();
    private static final Spec S_MODE = Spec.literal(TemplateSchemas.A2A_ACCESS_POLICY_MODE);
    private static final Spec S_MEMBER_TEMPLATE_IDS = Spec.list(Spec.str().minLen(1).maxLen(100));
    private static final Spec S_ENABLED = Spec.bool();
    private static final Spec S_DATA = Spec.dict(null).nullable();

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public A2AAccessPolicyTemplateCreateBody {
        modelFieldsSet = TemplateSchemaParser.copySet(modelFieldsSet, FIELDS);
    }

    /**
     * All-fields constructor (Python keyword construction passing every field).
     *
     * @param policyName Python {@code policy_name}
     * @param description Python {@code description}
     * @param mode Python {@code mode}
     * @param memberTemplateIds Python {@code member_template_ids}
     * @param enabled Python {@code enabled}
     * @param data Python {@code data}
     */
    public A2AAccessPolicyTemplateCreateBody(
        String policyName, String description, String mode, List<String> memberTemplateIds, boolean enabled,
        Map<String, Object> data) {
        this(policyName, description, mode, memberTemplateIds, enabled, data, null);
    }

    /**
     * Python {@code A2AAccessPolicyTemplateCreateBody.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static A2AAccessPolicyTemplateCreateBody modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(
            input, "A2AAccessPolicyTemplateCreateBody", FIELDS, true, true);
        String policyName = p.field("policy_name", S_POLICY_NAME, true, null);
        String description = p.field("description", S_DESCRIPTION, false, null);
        String mode = p.field("mode", S_MODE, true, null);
        List<String> memberTemplateIds = p.field("member_template_ids", S_MEMBER_TEMPLATE_IDS, false, ArrayList::new);
        Boolean enabled = p.field("enabled", S_ENABLED, false, () -> true);
        Map<String, Object> data = p.field("data", S_DATA, false, null);
        memberTemplateIds = p.after(
            "member_template_ids", memberTemplateIds, true, TemplateSchemas::deduplicateMembers);
        p.finish();
        A2AAccessPolicyTemplateCreateBody value = new A2AAccessPolicyTemplateCreateBody(
            policyName, description, mode, memberTemplateIds, enabled, data, p.fieldsSet());
        p.enforceSafeText(value);
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        TemplateSchemaParser.dump(out, "policy_name", policyName, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "description", description, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "mode", mode, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "member_template_ids", memberTemplateIds, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "enabled", enabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "data", data, modelFieldsSet, excludeUnset, excludeNone);
        return out;
    }
}
