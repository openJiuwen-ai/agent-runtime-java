/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.models;

import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import org.springframework.stereotype.Component;

/**
 * Port of identity_center/models/table_init.py.
 *
 * <p>Identity database table initialization (idempotent).
 *
 * <p>Table structure evolution is frozen: existing columns/indexes/constraints must not be changed and no
 * version-upgrade migration is provided; later changes may only enable {@code reserve*} columns or add whole new
 * tables.
 *
 * <p>Documentation sync (mandatory): when enabling a reserve column, adding a table or changing an identity
 * database {@code TableDefinition}, the enterprise database table structure document of the <b>agent-runtime</b>
 * repository ({@code docs/jiuwenswarm-ee/zh/} development docs, design docs) must be updated as well (version
 * record plus the "usage" of the affected columns; unused {@code reserve*} columns are marked "unused").
 *
 * @since 2026-12-18
 */
@Component
public class TableInit {
    /**
     * Creates every identity table (idempotent) in {@link IdentityModels#IDENTITY_TABLE_DEFINITIONS} order.
     *
     * @param handler database handler of the identity database
     */
    public void initAllTables(DbHandler handler) {
        for (TableDefinition tableDef : IdentityModels.IDENTITY_TABLE_DEFINITIONS) {
            handler.initTable(tableDef);
        }
    }
}
