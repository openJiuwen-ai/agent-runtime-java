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
 * <p>Python model {@code A2ADiscoverySettingsBody(BaseModel)} with {@code model_config = ConfigDict(extra="forbid")}.
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param allowHttp Python field {@code allow_http: bool} (required).
 * @param allowPrivateNetwork Python field {@code allow_private_network: bool} (required).
 * @param allowPublicHttp Python field {@code allow_public_http: bool} (required).
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record A2ADiscoverySettingsBody(
    boolean allowHttp,
    boolean allowPrivateNetwork,
    boolean allowPublicHttp,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of("allow_http", "allow_private_network", "allow_public_http");

    private static final Spec S_ALLOW_HTTP = Spec.bool();
    private static final Spec S_ALLOW_PRIVATE_NETWORK = Spec.bool();
    private static final Spec S_ALLOW_PUBLIC_HTTP = Spec.bool();

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public A2ADiscoverySettingsBody {
        modelFieldsSet = TemplateSchemaParser.copySet(modelFieldsSet, FIELDS);
    }

    /**
     * All-fields constructor (Python keyword construction passing every field).
     *
     * @param allowHttp Python {@code allow_http}
     * @param allowPrivateNetwork Python {@code allow_private_network}
     * @param allowPublicHttp Python {@code allow_public_http}
     */
    public A2ADiscoverySettingsBody(boolean allowHttp, boolean allowPrivateNetwork, boolean allowPublicHttp) {
        this(allowHttp, allowPrivateNetwork, allowPublicHttp, null);
    }

    /**
     * Python {@code A2ADiscoverySettingsBody.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static A2ADiscoverySettingsBody modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(input, "A2ADiscoverySettingsBody", FIELDS, false, true);
        Boolean allowHttp = p.field("allow_http", S_ALLOW_HTTP, true, null);
        Boolean allowPrivateNetwork = p.field("allow_private_network", S_ALLOW_PRIVATE_NETWORK, true, null);
        Boolean allowPublicHttp = p.field("allow_public_http", S_ALLOW_PUBLIC_HTTP, true, null);
        p.finish();
        A2ADiscoverySettingsBody value = new A2ADiscoverySettingsBody(
            allowHttp, allowPrivateNetwork, allowPublicHttp, p.fieldsSet());
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        TemplateSchemaParser.dump(out, "allow_http", allowHttp, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(
            out, "allow_private_network", allowPrivateNetwork, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "allow_public_http", allowPublicHttp, modelFieldsSet, excludeUnset, excludeNone);
        return out;
    }
}
