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
 * <p>Python model {@code ModelTemplateConnectionTestOut(BaseModel)}.
 *
 * Response model; built with the canonical constructor (Python keyword construction) or {@link
 * #modelValidate(Object)} (Python {@code model_validate}). Nulls are serialised.
 *
 * @param ok Python field {@code ok: bool} (required).
 * @param latencyMs Python field {@code latency_ms: int} (required).
 * @param statusCode Python field {@code status_code: int | None}.
 * @param checkedUrl Python field {@code checked_url: str} (required).
 * @param modelIdFound Python field {@code model_id_found: bool | None}.
 * @param detail Python field {@code detail: str | None}.
 * @param errorCode Python field {@code error_code: str | None}. Failure category: timeout / network / auth /
 *     balance / rate_limit / not_found / model_not_found / empty_response / target_blocked / redirect / server /
 *     http_error / unknown; None on success.
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record ModelTemplateConnectionTestOut(
    boolean ok,
    int latencyMs,
    Integer statusCode,
    String checkedUrl,
    Boolean modelIdFound,
    String detail,
    String errorCode) implements TemplateSchemaModel {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "ok", "latency_ms", "status_code", "checked_url", "model_id_found", "detail", "error_code");

    private static final Spec S_OK = Spec.bool();
    private static final Spec S_LATENCY_MS = Spec.integer();
    private static final Spec S_STATUS_CODE = Spec.integer().nullable();
    private static final Spec S_CHECKED_URL = Spec.str();
    private static final Spec S_MODEL_ID_FOUND = Spec.bool().nullable();
    private static final Spec S_DETAIL = Spec.str().nullable();
    private static final Spec S_ERROR_CODE = Spec.str().nullable();

    /**
     * Python {@code ModelTemplateConnectionTestOut.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ModelTemplateConnectionTestOut modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(
            input, "ModelTemplateConnectionTestOut", FIELDS, false, false);
        Boolean ok = p.field("ok", S_OK, true, null);
        Integer latencyMs = p.field("latency_ms", S_LATENCY_MS, true, null);
        Integer statusCode = p.field("status_code", S_STATUS_CODE, false, null);
        String checkedUrl = p.field("checked_url", S_CHECKED_URL, true, null);
        Boolean modelIdFound = p.field("model_id_found", S_MODEL_ID_FOUND, false, null);
        String detail = p.field("detail", S_DETAIL, false, null);
        String errorCode = p.field("error_code", S_ERROR_CODE, false, null);
        p.finish();
        ModelTemplateConnectionTestOut value = new ModelTemplateConnectionTestOut(
            ok, latencyMs, statusCode, checkedUrl, modelIdFound, detail, errorCode);
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        Set<String> fieldsSet = modelFieldsSet();
        TemplateSchemaParser.dump(out, "ok", ok, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "latency_ms", latencyMs, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "status_code", statusCode, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "checked_url", checkedUrl, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "model_id_found", modelIdFound, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "detail", detail, fieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "error_code", errorCode, fieldsSet, excludeUnset, excludeNone);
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
