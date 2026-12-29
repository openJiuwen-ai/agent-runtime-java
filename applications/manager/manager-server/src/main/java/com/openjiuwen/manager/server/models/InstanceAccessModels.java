/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.models;

import com.openjiuwen.runtime.foundation.db.ColumnDefinition;
import com.openjiuwen.runtime.foundation.db.IndexDefinition;
import com.openjiuwen.runtime.foundation.db.TableDef;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import java.util.List;

/**
 * Port of manager_server/models/instance_access_models.py.
 *
 * Instance access table definition: {@code instance_grant}.
 *
 * <p>User/organization to instance access bindings (by cluster_id); orthogonal to the "instance resource"
 * {@code instance_resource} tables.
 *
 * @since 2026-12-18
 */
public final class InstanceAccessModels {
    /**
     * User/organization to instance access binding (merges the former user_gateway + org_gateway).
     */
    public static final TableDefinition INSTANCE_GRANT_TABLE_DEF = new TableDefinition(
            "instance_grant",
            TableDef.withReserveColumns(List.of(
                ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                ColumnDefinition.of("cluster_id", "string").length(64).nullable(false),
                ColumnDefinition.of("subject_type", "string").length(16).nullable(false),
                ColumnDefinition.of("subject_id", "string").length(64).nullable(false),
                ColumnDefinition.of("granted_by", "string").length(64).nullable(true),
                ColumnDefinition.of("login_policy", "string").length(16).nullable(false).defaultValue("allow"),
                ColumnDefinition.of("expires_at", "datetime").nullable(true),
                ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                ColumnDefinition.of("created_at", "datetime").nullable(false),
                ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                // One row per subject within an instance; the leftmost prefix covers the "instance roster"
                // query (WHERE cluster_id=).
                new IndexDefinition(List.of("cluster_id", "subject_type", "subject_id"), true)));

    /**
     * All instance access tables, in creation order.
     */
    public static final List<TableDefinition> INSTANCE_ACCESS_TABLE_DEFINITIONS = List.of(
            INSTANCE_GRANT_TABLE_DEF);

    private InstanceAccessModels() {
    }
}
