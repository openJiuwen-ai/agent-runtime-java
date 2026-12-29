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
 * <p>Python model {@code ExpertPackageItem(BaseModel)} with {@code model_config =
 * ConfigDict(str_strip_whitespace=True)}.
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param kind Python field {@code kind: EXPERT_PACKAGE_KIND} (required).
 * @param assetId Python field {@code asset_id: str} (required).
 * @param version Python field {@code version: str} (default {@code ''}).
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record ExpertPackageItem(
    String kind,
    String assetId,
    String version,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of("kind", "asset_id", "version");

    private static final Spec S_KIND = Spec.literal(TemplateSchemas.EXPERT_PACKAGE_KIND);
    private static final Spec S_ASSET_ID = Spec.str().minLen(1).maxLen(128);
    private static final Spec S_VERSION = Spec.str().maxLen(64);

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public ExpertPackageItem {
        modelFieldsSet = TemplateSchemaParser.copySet(modelFieldsSet, FIELDS);
    }

    /**
     * All-fields constructor (Python keyword construction passing every field).
     *
     * @param kind Python {@code kind}
     * @param assetId Python {@code asset_id}
     * @param version Python {@code version}
     */
    public ExpertPackageItem(String kind, String assetId, String version) {
        this(kind, assetId, version, null);
    }

    /**
     * Python {@code ExpertPackageItem.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ExpertPackageItem modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(input, "ExpertPackageItem", FIELDS, true, false);
        String kind = p.field("kind", S_KIND, true, null);
        String assetId = p.field("asset_id", S_ASSET_ID, true, null);
        String version = p.field("version", S_VERSION, false, () -> "");
        p.finish();
        ExpertPackageItem value = new ExpertPackageItem(kind, assetId, version, p.fieldsSet());
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        TemplateSchemaParser.dump(out, "kind", kind, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "asset_id", assetId, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "version", version, modelFieldsSet, excludeUnset, excludeNone);
        return out;
    }
}
