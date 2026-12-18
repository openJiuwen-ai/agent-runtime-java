/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Port of foundation/db/table_def.py {@code IndexDefinition} (index definition).
 *
 * @param columns indexed columns in order
 * @param unique unique index flag (Python default False)
 * @param name index name, or null for the generated {@code ix_<table>_<col1>_<col2>} (Python default None)
 * @since 2026-12-18
 */
public record IndexDefinition(List<String> columns, boolean unique, String name) {
    /**
     * Canonical constructor; copies the column list.
     *
     * @param columns indexed columns in order
     * @param unique unique index flag
     * @param name index name or null
     */
    public IndexDefinition {
        columns = List.copyOf(Objects.requireNonNull(columns, "columns"));
    }

    /**
     * Non-unique index with a generated name.
     *
     * @param columns indexed columns
     */
    public IndexDefinition(List<String> columns) {
        this(columns, false, null);
    }

    /**
     * Index with a generated name.
     *
     * @param columns indexed columns
     * @param unique unique flag
     */
    public IndexDefinition(List<String> columns, boolean unique) {
        this(columns, unique, null);
    }

    /**
     * Declared index name.
     *
     * @return name or empty
     */
    public Optional<String> getName() {
        return Optional.ofNullable(name);
    }
}
