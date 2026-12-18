/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Port of foundation/db/table_def.py {@code TableDefinition} (table definition).
 *
 * @param tableName table name
 * @param columns column definitions in order
 * @param indexes index definitions (Python default: empty list)
 * @since 2026-12-18
 */
public record TableDefinition(String tableName, List<ColumnDefinition> columns, List<IndexDefinition> indexes) {
    /**
     * Canonical constructor; copies the lists.
     *
     * @param tableName table name
     * @param columns columns
     * @param indexes indexes
     */
    public TableDefinition {
        Objects.requireNonNull(tableName, "tableName");
        columns = List.copyOf(Objects.requireNonNull(columns, "columns"));
        indexes = indexes == null ? List.of() : List.copyOf(indexes);
    }

    /**
     * Table without declared indexes.
     *
     * @param tableName table name
     * @param columns columns
     */
    public TableDefinition(String tableName, List<ColumnDefinition> columns) {
        this(tableName, columns, List.of());
    }

    /**
     * Returns the first primary key column name.
     *
     * @return primary key column name or empty
     */
    public Optional<String> getPrimaryKey() {
        for (ColumnDefinition col : columns) {
            if (col.isPrimaryKey()) {
                return Optional.of(col.getName());
            }
        }
        return Optional.empty();
    }

    /**
     * Returns every primary key column name (composite keys included).
     *
     * @return primary key column names in declaration order
     */
    public List<String> getPrimaryKeyColumns() {
        List<String> out = new ArrayList<>();
        for (ColumnDefinition col : columns) {
            if (col.isPrimaryKey()) {
                out.add(col.getName());
            }
        }
        return out;
    }

    /**
     * Returns all column names.
     *
     * @return column names in declaration order
     */
    public List<String> getColumnNames() {
        List<String> out = new ArrayList<>();
        for (ColumnDefinition col : columns) {
            out.add(col.getName());
        }
        return out;
    }

    /**
     * Looks up a column by name.
     *
     * @param name column name
     * @return the column or empty
     */
    public Optional<ColumnDefinition> getColumn(String name) {
        for (ColumnDefinition col : columns) {
            if (col.getName().equals(name)) {
                return Optional.of(col);
            }
        }
        return Optional.empty();
    }
}
