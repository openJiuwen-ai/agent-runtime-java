/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.db;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Port of foundation/db/table_def.py (module-level constants and functions).
 *
 * @since 2026-12-18
 */
public final class TableDef {
    /**
     * Enterprise table structure rework: forward-compatible reserve columns (used for version upgrades).
     *
     * <p>Stable business fields should be promoted to named columns; do not rely on reserve* long term. When a
     * reserve* column gets business meaning, the enterprise database table structure design document of the
     * agent-runtime repository (under {@code docs/jiuwenswarm-ee/zh/}) must be updated in the same change (version
     * record, and the column's "usage" changed from "unused" to the concrete meaning).
     */
    public static final List<ColumnDefinition> RESERVE_COLUMN_DEFINITIONS = List.of(
            ColumnDefinition.of("reserve1", "string").length(256).nullable(true),
            ColumnDefinition.of("reserve2", "bigint").nullable(true),
            ColumnDefinition.of("reserve3", "bigint").nullable(true),
            ColumnDefinition.of("reserve4", "text").nullable(true),
            ColumnDefinition.of("reserve5", "json").nullable(true));

    private TableDef() {
    }

    /**
     * Appends reserve1..5 at the end of the column list (when not declared yet).
     *
     * <p>Enterprise table structure evolution is frozen: existing columns must not change; extensions use these
     * reserve columns first, otherwise add a whole new table. After using a reserve* column or adding a table,
     * update the enterprise database table structure document of the agent-runtime repository.
     *
     * @param columns declared columns
     * @return columns plus the missing reserve columns
     */
    public static List<ColumnDefinition> withReserveColumns(List<ColumnDefinition> columns) {
        Set<String> names = new HashSet<>();
        for (ColumnDefinition col : columns) {
            names.add(col.getName());
        }
        List<ColumnDefinition> out = new ArrayList<>(columns);
        for (ColumnDefinition col : RESERVE_COLUMN_DEFINITIONS) {
            if (!names.contains(col.getName())) {
                out.add(col);
            }
        }
        return out;
    }
}
