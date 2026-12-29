/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import com.openjiuwen.runtime.foundation.db.TableDefinition;

import java.util.List;
import java.util.Set;

/**
 * Port of manager_server/core/import_export/cluster.py.
 *
 * <p>Maps one Manager table to one worksheet of the cluster workbook (Python frozen dataclass
 * {@code TableSpec}).
 *
 * @param sheet worksheet name
 * @param tableDef table definition
 * @param unique columns that identify a row (joined with {@code |} for {@code object_id})
 * @param excluded columns not exported as plain sheet columns
 */
public record TableSpec(String sheet, TableDefinition tableDef, List<String> unique, Set<String> excluded) {

    /**
     * Canonical constructor; copies the collections.
     */
    public TableSpec {
        unique = List.copyOf(unique);
        excluded = excluded == null ? Set.of() : Set.copyOf(excluded);
    }

    /**
     * Spec without excluded columns.
     *
     * @param sheet worksheet name
     * @param tableDef table definition
     * @param unique unique key columns
     */
    public TableSpec(String sheet, TableDefinition tableDef, List<String> unique) {
        this(sheet, tableDef, unique, Set.of());
    }

    /**
     * Returns the table name (Python property {@code table}).
     *
     * @return table name
     */
    public String table() {
        return tableDef.tableName();
    }
}
