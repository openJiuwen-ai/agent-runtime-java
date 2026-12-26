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
 * <p>Python model {@code A2AOutboundTemplateUpdateBody(SafeTextMixin)} with {@code model_config =
 * ConfigDict(str_strip_whitespace=True, extra="forbid")}.
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param templateName Python field {@code template_name: str | None}.
 * @param description Python field {@code description: str | None}.
 * @param credential Python field {@code credential: str | None}.
 * @param clearCredential Python field {@code clear_credential: bool} (default {@code false}).
 * @param connectTimeoutSeconds Python field {@code connect_timeout_seconds: float | None}.
 * @param syncWaitSeconds Python field {@code sync_wait_seconds: float | None}.
 * @param enabled Python field {@code enabled: bool | None}.
 * @param data Python field {@code data: dict[str, Any] | None}.
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record A2AOutboundTemplateUpdateBody(
    String templateName,
    String description,
    String credential,
    boolean clearCredential,
    Double connectTimeoutSeconds,
    Double syncWaitSeconds,
    Boolean enabled,
    Map<String, Object> data,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel, SafeTextMixin {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "template_name", "description", "credential", "clear_credential", "connect_timeout_seconds",
        "sync_wait_seconds", "enabled", "data");

    private static final Spec S_TEMPLATE_NAME = Spec.str().minLen(1).maxLen(128).nullable();
    private static final Spec S_DESCRIPTION = Spec.str().maxLen(512).nullable();
    private static final Spec S_CREDENTIAL = Spec.str().maxLen(4096).nullable();
    private static final Spec S_CLEAR_CREDENTIAL = Spec.bool();
    private static final Spec S_CONNECT_TIMEOUT_SECONDS = Spec.number().gt(0).nullable();
    private static final Spec S_SYNC_WAIT_SECONDS = Spec.number().gt(0).nullable();
    private static final Spec S_ENABLED = Spec.bool().nullable();
    private static final Spec S_DATA = Spec.dict(null).nullable();

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public A2AOutboundTemplateUpdateBody {
        modelFieldsSet = TemplateSchemaParser.copySet(modelFieldsSet, FIELDS);
    }

    /**
     * All-fields constructor (Python keyword construction passing every field).
     *
     * @param templateName Python {@code template_name}
     * @param description Python {@code description}
     * @param credential Python {@code credential}
     * @param clearCredential Python {@code clear_credential}
     * @param connectTimeoutSeconds Python {@code connect_timeout_seconds}
     * @param syncWaitSeconds Python {@code sync_wait_seconds}
     * @param enabled Python {@code enabled}
     * @param data Python {@code data}
     */
    public A2AOutboundTemplateUpdateBody(
        String templateName, String description, String credential, boolean clearCredential,
        Double connectTimeoutSeconds, Double syncWaitSeconds, Boolean enabled, Map<String, Object> data) {
        this(
            templateName, description, credential, clearCredential, connectTimeoutSeconds, syncWaitSeconds, enabled,
            data, null);
    }

    /**
     * Python {@code A2AOutboundTemplateUpdateBody.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static A2AOutboundTemplateUpdateBody modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(input, "A2AOutboundTemplateUpdateBody", FIELDS, true, true);
        String templateName = p.field("template_name", S_TEMPLATE_NAME, false, null);
        String description = p.field("description", S_DESCRIPTION, false, null);
        String credential = p.field("credential", S_CREDENTIAL, false, null);
        Boolean clearCredential = p.field("clear_credential", S_CLEAR_CREDENTIAL, false, () -> false);
        Double connectTimeoutSeconds = p.field("connect_timeout_seconds", S_CONNECT_TIMEOUT_SECONDS, false, null);
        Double syncWaitSeconds = p.field("sync_wait_seconds", S_SYNC_WAIT_SECONDS, false, null);
        Boolean enabled = p.field("enabled", S_ENABLED, false, null);
        Map<String, Object> data = p.field("data", S_DATA, false, null);
        p.finish();
        A2AOutboundTemplateUpdateBody value = new A2AOutboundTemplateUpdateBody(
            templateName, description, credential, clearCredential, connectTimeoutSeconds, syncWaitSeconds, enabled,
            data, p.fieldsSet());
        p.enforceSafeText(value);
        if (value.clearCredential() && !(value.credential() == null ? "" : value.credential()).strip().isEmpty()) {
            throw p.modelError(new IllegalArgumentException(
                "credential and clear_credential cannot be used together"));
        }
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        TemplateSchemaParser.dump(out, "template_name", templateName, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "description", description, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "credential", credential, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "clear_credential", clearCredential, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "connect_timeout_seconds", connectTimeoutSeconds, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "sync_wait_seconds", syncWaitSeconds, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "enabled", enabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "data", data, modelFieldsSet, excludeUnset, excludeNone);
        return out;
    }
}
