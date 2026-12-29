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
 * <p>Python model {@code A2AOutboundTemplateCreateBody(SafeTextMixin)} with {@code model_config =
 * ConfigDict(str_strip_whitespace=True, extra="forbid")}.
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param discoveryId Python field {@code discovery_id: str} (required).
 * @param templateName Python field {@code template_name: str} (required).
 * @param description Python field {@code description: str | None}.
 * @param credential Python field {@code credential: str | None}.
 * @param connectTimeoutSeconds Python field {@code connect_timeout_seconds: float} (default {@code 10.0}).
 * @param syncWaitSeconds Python field {@code sync_wait_seconds: float} (default {@code 120.0}).
 * @param enabled Python field {@code enabled: bool} (default {@code true}).
 * @param data Python field {@code data: dict[str, Any] | None}.
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record A2AOutboundTemplateCreateBody(
    String discoveryId,
    String templateName,
    String description,
    String credential,
    double connectTimeoutSeconds,
    double syncWaitSeconds,
    boolean enabled,
    Map<String, Object> data,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel, SafeTextMixin {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "discovery_id", "template_name", "description", "credential", "connect_timeout_seconds", "sync_wait_seconds",
        "enabled", "data");

    private static final Spec S_DISCOVERY_ID = Spec.str().minLen(1).maxLen(128);
    private static final Spec S_TEMPLATE_NAME = Spec.str().minLen(1).maxLen(128);
    private static final Spec S_DESCRIPTION = Spec.str().maxLen(512).nullable();
    private static final Spec S_CREDENTIAL = Spec.str().maxLen(4096).nullable();
    private static final Spec S_CONNECT_TIMEOUT_SECONDS = Spec.number().gt(0);
    private static final Spec S_SYNC_WAIT_SECONDS = Spec.number().gt(0);
    private static final Spec S_ENABLED = Spec.bool();
    private static final Spec S_DATA = Spec.dict(null).nullable();

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public A2AOutboundTemplateCreateBody {
        modelFieldsSet = TemplateSchemaParser.copySet(modelFieldsSet, FIELDS);
    }

    /**
     * All-fields constructor (Python keyword construction passing every field).
     *
     * @param discoveryId Python {@code discovery_id}
     * @param templateName Python {@code template_name}
     * @param description Python {@code description}
     * @param credential Python {@code credential}
     * @param connectTimeoutSeconds Python {@code connect_timeout_seconds}
     * @param syncWaitSeconds Python {@code sync_wait_seconds}
     * @param enabled Python {@code enabled}
     * @param data Python {@code data}
     */
    public A2AOutboundTemplateCreateBody(
        String discoveryId, String templateName, String description, String credential, double connectTimeoutSeconds,
        double syncWaitSeconds, boolean enabled, Map<String, Object> data) {
        this(
            discoveryId, templateName, description, credential, connectTimeoutSeconds, syncWaitSeconds, enabled, data,
            null);
    }

    /**
     * Python {@code A2AOutboundTemplateCreateBody.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static A2AOutboundTemplateCreateBody modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(input, "A2AOutboundTemplateCreateBody", FIELDS, true, true);
        String discoveryId = p.field("discovery_id", S_DISCOVERY_ID, true, null);
        String templateName = p.field("template_name", S_TEMPLATE_NAME, true, null);
        String description = p.field("description", S_DESCRIPTION, false, null);
        String credential = p.field("credential", S_CREDENTIAL, false, null);
        Double connectTimeoutSeconds = p.field("connect_timeout_seconds", S_CONNECT_TIMEOUT_SECONDS, false, () -> 10.0);
        Double syncWaitSeconds = p.field("sync_wait_seconds", S_SYNC_WAIT_SECONDS, false, () -> 120.0);
        Boolean enabled = p.field("enabled", S_ENABLED, false, () -> true);
        Map<String, Object> data = p.field("data", S_DATA, false, null);
        p.finish();
        A2AOutboundTemplateCreateBody value = new A2AOutboundTemplateCreateBody(
            discoveryId, templateName, description, credential, connectTimeoutSeconds, syncWaitSeconds, enabled, data,
            p.fieldsSet());
        p.enforceSafeText(value);
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        TemplateSchemaParser.dump(out, "discovery_id", discoveryId, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "template_name", templateName, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "description", description, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "credential", credential, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "connect_timeout_seconds", connectTimeoutSeconds, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "sync_wait_seconds", syncWaitSeconds, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "enabled", enabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "data", data, modelFieldsSet, excludeUnset, excludeNone);
        return out;
    }
}
