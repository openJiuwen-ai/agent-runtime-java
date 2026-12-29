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
 * Port of manager_server/models/instance_models.py.
 *
 * Claw Manager managed-instance table: {@code instance_info}.
 *
 * @since 2026-12-18
 */
public final class InstanceModels {
    /**
     * Table {@code instance_info}.
     */
    public static final TableDefinition INSTANCE_INFO_TABLE_DEF = new TableDefinition(
            "instance_info",
            TableDef.withReserveColumns(List.of(
                ColumnDefinition.of("cluster_id", "string").length(64).primaryKey(true).nullable(false),
                ColumnDefinition.of("cluster_name", "string").length(128).nullable(false),
                ColumnDefinition.of("description", "string").length(4096).nullable(true),
                // Shared namespace
                ColumnDefinition.of("namespace", "string").length(64).nullable(false).defaultValue("default"),
                // Gateway side (host -> status -> last_alive)
                ColumnDefinition.of("gateway_host", "string").length(512).nullable(false),
                ColumnDefinition.of("gateway_status", "string").length(32).nullable(false).defaultValue("pending"),
                ColumnDefinition.of("gateway_last_alive", "datetime").nullable(true),
                // Runtime side
                ColumnDefinition.of("runtime_host", "string").length(512).nullable(false),
                ColumnDefinition.of("runtime_status", "string").length(32).nullable(false).defaultValue("pending"),
                ColumnDefinition.of("runtime_last_alive", "datetime").nullable(true),
                // User Web side columns are kept for now (the management plane no longer configures/probes them;
                // to be cleaned up after the global user plane split)
                ColumnDefinition.of("user_web_host", "string").length(512).nullable(false).defaultValue(""),
                ColumnDefinition.of("user_web_status", "string").length(32).nullable(false).defaultValue("pending"),
                ColumnDefinition.of("user_web_last_alive", "datetime").nullable(true),
                ColumnDefinition.of("space_id", "string").length(64).nullable(false).defaultValue("default"),
                // Extension JSON (historical gateway_web_* is deprecated; upstream uniformly uses gateway_host)
                ColumnDefinition.of("data", "json").nullable(true),
                ColumnDefinition.of("created_at", "datetime").nullable(false),
                ColumnDefinition.of("created_by", "string").length(64).nullable(false),
                ColumnDefinition.of("updated_at", "datetime").nullable(false),
                ColumnDefinition.of("updated_by", "string").length(64).nullable(true))),
            List.of(
                new IndexDefinition(List.of("updated_at"), false)));

    private InstanceModels() {
    }
}
