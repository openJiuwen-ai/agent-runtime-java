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
 * <p>Python model {@code A2AOutboundDiscoveryBody(BaseModel)} with {@code model_config =
 * ConfigDict(str_strip_whitespace=True, extra="forbid")}.
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param url Python field {@code url: str} (required).
 * @param cardPath Python field {@code card_path: str | None}.
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record A2AOutboundDiscoveryBody(
    String url,
    String cardPath,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of("url", "card_path");

    private static final Spec S_URL = Spec.str().minLen(1).maxLen(2048);
    private static final Spec S_CARD_PATH = Spec.str().minLen(1).maxLen(512).nullable();

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public A2AOutboundDiscoveryBody {
        modelFieldsSet = TemplateSchemaParser.copySet(modelFieldsSet, FIELDS);
    }

    /**
     * All-fields constructor (Python keyword construction passing every field).
     *
     * @param url Python {@code url}
     * @param cardPath Python {@code card_path}
     */
    public A2AOutboundDiscoveryBody(String url, String cardPath) {
        this(url, cardPath, null);
    }

    /**
     * Python {@code A2AOutboundDiscoveryBody.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static A2AOutboundDiscoveryBody modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(input, "A2AOutboundDiscoveryBody", FIELDS, true, true);
        String url = p.field("url", S_URL, true, null);
        String cardPath = p.field("card_path", S_CARD_PATH, false, null);
        url = p.after("url", url, true, TemplateSchemas::validateHttpUrl);
        cardPath = p.after("card_path", cardPath, true, TemplateSchemas::validateA2aCardPath);
        p.finish();
        A2AOutboundDiscoveryBody value = new A2AOutboundDiscoveryBody(url, cardPath, p.fieldsSet());
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        TemplateSchemaParser.dump(out, "url", url, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "card_path", cardPath, modelFieldsSet, excludeUnset, excludeNone);
        return out;
    }
}
