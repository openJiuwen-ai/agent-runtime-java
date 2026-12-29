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
 * <p>Python model {@code SourceConfigTemplateListQuery(BaseModel)}.
 *
 * Built through {@link #modelValidate(Object)} (also the Jackson creator), which reproduces the Pydantic validation
 * and records {@code model_fields_set}; the all-fields constructor marks every field as set.
 *
 * @param page Python field {@code page: int} (default {@code 1}).
 * @param pageSize Python field {@code page_size: int} (default {@code 20}).
 * @param enabled Python field {@code enabled: bool | None}.
 * @param kind Python field {@code kind: str | None}. Filter by kind: skill / connector / plugin.
 * @param search Python field {@code search: str | None}. Fuzzy search over template_id, name, description, kind,
 *     source_id, provider_type.
 * @param sortBy Python field {@code sort_by: str | None}. Sort field: template_name, description, kind, updated_at.
 * @param sortOrder Python field {@code sort_order: str | None}. Sort direction: asc, desc.
 * @param modelFieldsSet Python {@code model_fields_set} (wire names); {@code null} means all fields
 * @since 2026-12-18
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record SourceConfigTemplateListQuery(
    int page,
    int pageSize,
    Boolean enabled,
    String kind,
    String search,
    String sortBy,
    String sortOrder,
    @JsonIgnore Set<String> modelFieldsSet) implements TemplateSchemaModel {
    /** Declared fields (Python / wire names) in declaration order. */
    public static final List<String> FIELDS = List.of(
        "page", "page_size", "enabled", "kind", "search", "sort_by", "sort_order");

    private static final Spec S_PAGE = Spec.integer().ge(1);
    private static final Spec S_PAGE_SIZE = Spec.integer().ge(1).le(200);
    private static final Spec S_ENABLED = Spec.bool().nullable();
    private static final Spec S_KIND = Spec.str().nullable();
    private static final Spec S_SEARCH = Spec.str().nullable();
    private static final Spec S_SORT_BY = Spec.str().nullable();
    private static final Spec S_SORT_ORDER = Spec.str().nullable();

    /**
     * Canonical constructor; copies {@code modelFieldsSet} ({@code null} = every field set).
     */
    public SourceConfigTemplateListQuery {
        modelFieldsSet = TemplateSchemaParser.copySet(modelFieldsSet, FIELDS);
    }

    /**
     * All-fields constructor (Python keyword construction passing every field).
     *
     * @param page Python {@code page}
     * @param pageSize Python {@code page_size}
     * @param enabled Python {@code enabled}
     * @param kind Python {@code kind}
     * @param search Python {@code search}
     * @param sortBy Python {@code sort_by}
     * @param sortOrder Python {@code sort_order}
     */
    public SourceConfigTemplateListQuery(
        int page, int pageSize, Boolean enabled, String kind, String search, String sortBy, String sortOrder) {
        this(page, pageSize, enabled, kind, search, sortBy, sortOrder, null);
    }

    /**
     * Python {@code SourceConfigTemplateListQuery.model_validate(input)}; also the Jackson delegating creator.
     *
     * @param input raw input ({@code Map} from JSON, query parameters or a DB row)
     * @return validated model
     * @throws TemplateSchemaValidationError with Pydantic-compatible error items
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static SourceConfigTemplateListQuery modelValidate(Object input) {
        TemplateSchemaParser p = TemplateSchemaParser.start(
            input, "SourceConfigTemplateListQuery", FIELDS, false, false);
        Integer page = p.field("page", S_PAGE, false, () -> 1);
        Integer pageSize = p.field("page_size", S_PAGE_SIZE, false, () -> 20);
        Boolean enabled = p.field("enabled", S_ENABLED, false, null);
        String kind = p.field("kind", S_KIND, false, null);
        String search = p.field("search", S_SEARCH, false, null);
        String sortBy = p.field("sort_by", S_SORT_BY, false, null);
        String sortOrder = p.field("sort_order", S_SORT_ORDER, false, null);
        kind = p.after("kind", kind, true, TemplateSchemas::validateSourceKindFilter);
        p.finish();
        SourceConfigTemplateListQuery value = new SourceConfigTemplateListQuery(
            page, pageSize, enabled, kind, search, sortBy, sortOrder, p.fieldsSet());
        return value;
    }

    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> out = new LinkedHashMap<>();
        TemplateSchemaParser.dump(out, "page", page, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "page_size", pageSize, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "enabled", enabled, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "kind", kind, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "search", search, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "sort_by", sortBy, modelFieldsSet, excludeUnset, excludeNone);
        TemplateSchemaParser.dump(out, "sort_order", sortOrder, modelFieldsSet, excludeUnset, excludeNone);
        return out;
    }
}
