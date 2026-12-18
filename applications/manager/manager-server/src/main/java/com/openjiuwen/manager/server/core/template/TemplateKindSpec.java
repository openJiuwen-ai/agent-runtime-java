/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import java.util.Set;

/**
 * Port of manager_server/core/template/push_template_to_gateway.py.
 *
 * <p>Metadata of one pushable template kind: the WS config section name, the MDB table name and the
 * {@code template_ref} slot keys that reference it (Python frozen dataclass {@code TemplateKindSpec}).
 *
 * @param configSection WS config section name
 * @param tableName MDB table name
 * @param slotKeys {@code template_ref} slot keys
 * @param idField primary id column of the template table (default {@code template_id})
 * @since 2026-12-18
 */
public record TemplateKindSpec(String configSection, String tableName, Set<String> slotKeys, String idField) {
    /** Default id column name. */
    public static final String DEFAULT_ID_FIELD = "template_id";

    /**
     * Canonical constructor; copies the slot keys into an immutable set.
     */
    public TemplateKindSpec {
        slotKeys = slotKeys == null ? Set.of() : Set.copyOf(slotKeys);
        idField = idField == null ? DEFAULT_ID_FIELD : idField;
    }

    /**
     * Creates a spec using the default {@code template_id} id field.
     *
     * @param configSection WS config section name
     * @param tableName MDB table name
     * @param slotKeys {@code template_ref} slot keys
     */
    public TemplateKindSpec(String configSection, String tableName, Set<String> slotKeys) {
        this(configSection, tableName, slotKeys, DEFAULT_ID_FIELD);
    }
}
