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
 * Port of manager_server/models/instance_resource_models.py.
 *
 * Instance resource table definitions: {@code instance_agent_resource} / {@code instance_service_resource}.
 *
 * <p>Instance resource = an Agent / service resource template attached to an instance (granting is instantiation);
 * who may use it is decided by match_expr. Orthogonal to the "instance access" table {@code instance_grant}.
 *
 * @since 2026-12-18
 */
public final class InstanceResourceModels {
    /**
     * Instance Agent resource (granting is instantiation). Replaces the former bot_visibility / agent_grant /
     * instance_agent. Every addition generates its own resource_id; the same template may be instantiated several
     * times; who may use it is decided by match_expr.
     */
    public static final TableDefinition INSTANCE_AGENT_RESOURCE_TABLE_DEF = new TableDefinition(
            "instance_agent_resource",
            TableDef.withReserveColumns(List.of(
                ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                ColumnDefinition.of("cluster_id", "string").length(64).nullable(false),
                ColumnDefinition.of("resource_id", "string").length(100).nullable(false),
                ColumnDefinition.of("resource_name", "string").length(128).nullable(false),
                ColumnDefinition.of("resource_desc", "string").length(512).nullable(true),
                ColumnDefinition.of("ref_template_id", "string").length(100).nullable(false),
                ColumnDefinition.of("match_expr", "json").nullable(true),
                ColumnDefinition.of("granted_by", "string").length(64).nullable(true),
                ColumnDefinition.of("expires_at", "datetime").nullable(true),
                ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                ColumnDefinition.of("data", "json").nullable(true),
                ColumnDefinition.of("created_at", "datetime").nullable(false),
                ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                new IndexDefinition(List.of("resource_id"), true)));

    /**
     * Instance service resource (granting is instantiation). Every addition generates its own resource_id;
     * includes resource_name / resource_desc; who may use it is decided by match_expr.
     * priority has the same meaning as the Runtime routing_scope.index: ascending first-fit (smaller wins).
     */
    public static final TableDefinition INSTANCE_SERVICE_RESOURCE_TABLE_DEF = new TableDefinition(
            "instance_service_resource",
            TableDef.withReserveColumns(List.of(
                ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                ColumnDefinition.of("cluster_id", "string").length(64).nullable(false),
                ColumnDefinition.of("resource_id", "string").length(100).nullable(false),
                ColumnDefinition.of("resource_name", "string").length(128).nullable(false),
                ColumnDefinition.of("resource_desc", "string").length(512).nullable(true),
                ColumnDefinition.of("ref_template_id", "string").length(100).nullable(false),
                ColumnDefinition.of("match_expr", "json").nullable(true),
                ColumnDefinition.of("priority", "integer").nullable(false).defaultValue(0),
                ColumnDefinition.of("granted_by", "string").length(64).nullable(true),
                ColumnDefinition.of("expires_at", "datetime").nullable(true),
                ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                ColumnDefinition.of("data", "json").nullable(true),
                ColumnDefinition.of("created_at", "datetime").nullable(false),
                ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                new IndexDefinition(List.of("resource_id"), true)));

    /**
     * All instance resource tables, in creation order.
     */
    public static final List<TableDefinition> INSTANCE_RESOURCE_TABLE_DEFINITIONS = List.of(
            INSTANCE_AGENT_RESOURCE_TABLE_DEF,
            INSTANCE_SERVICE_RESOURCE_TABLE_DEF);

    private InstanceResourceModels() {
    }
}
