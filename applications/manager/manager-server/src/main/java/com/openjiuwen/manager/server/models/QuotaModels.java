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
 * Port of manager_server/models/quota_models.py.
 *
 * Quota-related table definitions.
 *
 * @since 2026-12-18
 */
public final class QuotaModels {
    /**
     * Table {@code workspace_quota_policy}.
     */
    public static final TableDefinition WORKSPACE_QUOTA_POLICY_TABLE_DEF = new TableDefinition(
            "workspace_quota_policy",
            TableDef.withReserveColumns(List.of(
                ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                ColumnDefinition.of("cluster_id", "string").length(64).nullable(false),
                ColumnDefinition.of("policy_id", "string").length(64).nullable(false).unique(true),
                ColumnDefinition.of("policy_name", "string").length(128).nullable(false).defaultValue(""),
                ColumnDefinition.of("policy_desc", "string").length(512).nullable(true),
                ColumnDefinition.of("match_expr", "json").nullable(true),
                ColumnDefinition.of("priority", "integer").nullable(false).defaultValue(0),
                ColumnDefinition.of("limit_bytes", "bigint").nullable(false),
                ColumnDefinition.of("soft_percent", "integer").nullable(false).defaultValue(80),
                ColumnDefinition.of("hard_percent", "integer").nullable(false).defaultValue(100),
                ColumnDefinition.of("source", "string").length(32).nullable(false).defaultValue("manual"),
                ColumnDefinition.of("source_order_num", "string").length(64).nullable(true),
                ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                ColumnDefinition.of("created_at", "datetime").nullable(false),
                ColumnDefinition.of("created_by", "string").length(64).nullable(true),
                ColumnDefinition.of("updated_at", "datetime").nullable(false),
                ColumnDefinition.of("updated_by", "string").length(64).nullable(true))),
            List.of(
                new IndexDefinition(List.of("cluster_id"), false)));

    /**
     * Table {@code workspace_quota_usage}.
     */
    public static final TableDefinition WORKSPACE_QUOTA_USAGE_TABLE_DEF = new TableDefinition(
            "workspace_quota_usage",
            TableDef.withReserveColumns(List.of(
                ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                ColumnDefinition.of("cluster_id", "string").length(64).nullable(false),
                ColumnDefinition.of("user_id", "string").length(64).nullable(false),
                ColumnDefinition.of("group_id", "string").length(64).nullable(false),
                ColumnDefinition.of("bot_id", "string").length(64).nullable(false),
                ColumnDefinition.of("used_bytes", "bigint").nullable(false),
                ColumnDefinition.of("limit_bytes", "bigint").nullable(false),
                ColumnDefinition.of("source_policy_id", "string").length(64).nullable(false),
                ColumnDefinition.of("status", "string").length(16).nullable(false),
                ColumnDefinition.of("reported_at", "datetime").nullable(false),
                ColumnDefinition.of("created_at", "datetime").nullable(false),
                ColumnDefinition.of("created_by", "string").length(64).nullable(true),
                ColumnDefinition.of("updated_at", "datetime").nullable(false),
                ColumnDefinition.of("updated_by", "string").length(64).nullable(true))),
            List.of(
                new IndexDefinition(List.of("cluster_id", "user_id", "group_id", "bot_id"), true),
                new IndexDefinition(List.of("cluster_id", "status"), false)));

    /**
     * Table {@code team_quota_policy}.
     */
    public static final TableDefinition TEAM_QUOTA_POLICY_TABLE_DEF = new TableDefinition(
            "team_quota_policy",
            TableDef.withReserveColumns(List.of(
                ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                ColumnDefinition.of("cluster_id", "string").length(64).nullable(false),
                ColumnDefinition.of("policy_id", "string").length(64).nullable(false).unique(true),
                ColumnDefinition.of("policy_name", "string").length(128).nullable(false).defaultValue(""),
                ColumnDefinition.of("policy_desc", "string").length(512).nullable(true),
                ColumnDefinition.of("match_expr", "json").nullable(true),
                ColumnDefinition.of("priority", "integer").nullable(false).defaultValue(0),
                ColumnDefinition.of("max_teams_per_user", "integer").nullable(false).defaultValue(5),
                ColumnDefinition.of("max_teammates_per_team", "integer").nullable(false).defaultValue(5),
                ColumnDefinition.of("max_teams_per_org", "integer").nullable(false).defaultValue(0),
                ColumnDefinition.of("source", "string").length(32).nullable(false).defaultValue("manual"),
                ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                ColumnDefinition.of("created_at", "datetime").nullable(false),
                ColumnDefinition.of("created_by", "string").length(64).nullable(true),
                ColumnDefinition.of("updated_at", "datetime").nullable(false),
                ColumnDefinition.of("updated_by", "string").length(64).nullable(true))),
            List.of(
                new IndexDefinition(List.of("cluster_id"), false)));

    /**
     * Table {@code team_swarmflow_policy}.
     */
    public static final TableDefinition TEAM_SWARMFLOW_POLICY_TABLE_DEF = new TableDefinition(
            "team_swarmflow_policy",
            TableDef.withReserveColumns(List.of(
                ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                ColumnDefinition.of("cluster_id", "string").length(64).nullable(false),
                ColumnDefinition.of("policy_id", "string").length(64).nullable(false).unique(true),
                ColumnDefinition.of("policy_name", "string").length(128).nullable(false).defaultValue(""),
                ColumnDefinition.of("policy_desc", "string").length(512).nullable(true),
                ColumnDefinition.of("match_expr", "json").nullable(true),
                ColumnDefinition.of("priority", "integer").nullable(false).defaultValue(0),
                ColumnDefinition.of("swarmflow", "json").nullable(true),
                ColumnDefinition.of("source", "string").length(32).nullable(false).defaultValue("manual"),
                ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                ColumnDefinition.of("created_at", "datetime").nullable(false),
                ColumnDefinition.of("created_by", "string").length(64).nullable(true),
                ColumnDefinition.of("updated_at", "datetime").nullable(false),
                ColumnDefinition.of("updated_by", "string").length(64).nullable(true))),
            List.of(
                new IndexDefinition(List.of("cluster_id"), false),
                new IndexDefinition(List.of("enabled", "priority"), false, "idx_team_swarmflow_policy_pri")));

    /**
     * All quota tables, in creation order.
     */
    public static final List<TableDefinition> QUOTA_TABLE_DEFINITIONS = List.of(
            WORKSPACE_QUOTA_POLICY_TABLE_DEF,
            WORKSPACE_QUOTA_USAGE_TABLE_DEF,
            TEAM_QUOTA_POLICY_TABLE_DEF,
            TEAM_SWARMFLOW_POLICY_TABLE_DEF);

    private QuotaModels() {
    }
}
