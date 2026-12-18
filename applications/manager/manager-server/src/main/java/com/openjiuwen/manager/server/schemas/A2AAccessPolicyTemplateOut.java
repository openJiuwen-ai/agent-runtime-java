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
 * <p>Python model {@code A2AAccessPolicyTemplateOut(BaseModel)}.
 *
 * Response model; built with the canonical constructor (Python keyword construction) or {@link
 * #modelValidate(Object)} (Python {@code model_validate}). Nulls are serialised.
 *
 * @param id Python field {@code id: int} (required).
 * @param policyId Python field {@code policy_id: str} (required).
 * @param policyName Python field {@code policy_name: str} (required).
 * @param description Python field {@code description: str | None} (required).
 * @param mode Python field {@code mode: A2A_ACCESS_POLICY_MODE} (required).
 * @param memberTemplateIds Python field {@code member_template_ids: list[str]} (required).
 * @param enabled Python field {@code enabled: bool} (required).
 * @param revision Python field {@code revision: int} (required).
 * @param referenceCount Python field {@code reference_count: int} (default {@code 0}).
 * @param data Python field {@code data: dict[str, Any] | None}.
 * @param createdAt Python field {@code created_at: str | None} (required).
 * @param updatedAt Python field {@code updated_at: str | None} (required).
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record A2AAccessPolicyTemplateOut(
    long id,
    String policyId,
    String policyName,
    String description,
    String mode,
    List<String> memberTemplateIds,
    boolean enabled,
    int revision,
    int referenceCount,
    Map<String, Object> data,
    String createdAt,
    String updatedAt) implements TemplateSchemaModel {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "id", "policy_id", "policy_name", "description", "mode", "member_template_ids", "enabled", "revision",
        "reference_count", "data", "created_at", "updated_at");

    private static final Spec S_ID = Spec.longInt();
    private static final Spec S_POLICY_ID = Spec.str();
    private static final Spec S_POLICY_NAME = Spec.str();
    private static final Spec S_DESCRIPTION = Spec.str().nullable();
    private static final Spec S_MODE = Spec.literal(TemplateSchemas.A2A_ACCESS_POLICY_MODE);
    private static final Spec S_MEMBER_TEMPLATE_IDS = Spec.list(Spec.str());
    private static final Spec S_ENABLED = Spec.bool();
    private static final Spec S_REVISION = Spec.integer();
    private static final Spec S_REFERENCE_COUNT = Spec.integer();
    private static final Spec S_DATA = Spec.dict(null).nullable();
    private static final Spec S_CREATED_AT = Spec.str().nullable();
    private static final Spec S_UPDATED_AT = Spec.str().nullable();

    /**
     * Python {@code A2AAccessPolicyTemplateOut.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static A2AAccessPolicyTemplateOut modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(input, "A2AAccessPolicyTemplateOut", FIELDS, false, false);
        Long id = p.field("id", S_ID, true, null);
        String policyId = p.field("policy_id", S_POLICY_ID, true, null);
        String policyName = p.field("policy_name", S_POLICY_NAME, true, null);
        String description = p.field("description", S_DESCRIPTION, true, null);
        String mode = p.field("mode", S_MODE, true, null);
        List<String> memberTemplateIds = p.field("member_template_ids", S_MEMBER_TEMPLATE_IDS, true, null);
        Boolean enabled = p.field("enabled", S_ENABLED, true, null);
        Integer revision = p.field("revision", S_REVISION, true, null);
        Integer referenceCount = p.field("reference_count", S_REFERENCE_COUNT, false, () -> 0);
        Map<String, Object> data = p.field("data", S_DATA, false, null);
        String createdAt = p.field("created_at", S_CREATED_AT, true, null);
        String updatedAt = p.field("updated_at", S_UPDATED_AT, true, null);
        p.finish();
        A2AAccessPolicyTemplateOut value = new A2AAccessPolicyTemplateOut(
            id, policyId, policyName, description, mode, memberTemplateIds, enabled, revision, referenceCount, data,
            createdAt, updatedAt);
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        Set<String> fieldsSet = modelFieldsSet();
        TemplateSchemaParser.dump(out, "id", id, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "policy_id", policyId, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "policy_name", policyName, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "description", description, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "mode", mode, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "member_template_ids", memberTemplateIds, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "enabled", enabled, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "revision", revision, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "reference_count", referenceCount, fieldsSet, excludeUnset, excludeNone);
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
