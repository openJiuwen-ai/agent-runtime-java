/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import java.util.Map;

/**
 * Port of manager_server/schemas/template_schemas.py (the Pydantic {@code BaseModel.model_dump} contract shared by
 * every model of that module).
 *
 * <p>Keys of the dumped maps are the Python (snake_case) field names, in declaration order; nested models are dumped
 * recursively, exactly like {@code model_dump()}.
 *
 * @since 2026-12-18
 */
public interface TemplateSchemaModel {
    /**
     * Python {@code model_dump(exclude_unset=..., exclude_none=...)}.
     *
     * @param excludeUnset drop fields that were not explicitly provided (see {@link #modelFieldsSet()})
     * @param excludeNone drop fields whose value is {@code None}
     * @return new mutable insertion-ordered map
     */
    Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone);

    /**
     * Python {@code model_fields_set}: wire names of the fields explicitly provided on input
     * (all fields for objects built with the all-fields constructor).
     *
     * @return unmodifiable insertion-ordered set
     */
    java.util.Set<String> modelFieldsSet();

    /**
     * Python {@code model_dump()}.
     *
     * @return new mutable map with every field
     */
    default Map<String, Object> modelDump() {
        return modelDump(false, false);
    }

    /**
     * Python {@code model_dump(exclude_unset=True)} (the PATCH payload of every update service).
     *
     * @return new mutable map with only the explicitly provided fields (explicit {@code null}s kept)
     */
    default Map<String, Object> modelDumpExcludeUnset() {
        return modelDump(true, false);
    }

    /**
     * Python {@code model_dump(exclude_none=True)}.
     *
     * @return new mutable map without {@code None} values
     */
    default Map<String, Object> modelDumpExcludeNone() {
        return modelDump(false, true);
    }
}
