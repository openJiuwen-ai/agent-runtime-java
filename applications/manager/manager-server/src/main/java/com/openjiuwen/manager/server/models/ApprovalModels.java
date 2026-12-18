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
 * Port of manager_server/models/approval_models.py.
 *
 * Workspace expansion approval orders and immutable operation records.
 *
 * @since 2026-12-18
 */
public final class ApprovalModels {
    /**
     * Table {@code approval_order}: workspace expansion approval orders.
     */
    public static final TableDefinition APPROVAL_ORDER_TABLE_DEF = new TableDefinition(
            "approval_order",
            TableDef.withReserveColumns(List.of(
                ColumnDefinition.of("id", "bigint").primaryKey(true).autoincrement(true).nullable(false),
                ColumnDefinition.of("cluster_id", "string").length(64).nullable(false),
                ColumnDefinition.of("order_num", "string").length(64).nullable(false),
                ColumnDefinition.of("title", "string").length(256).nullable(false),
                ColumnDefinition.of("applicant_id", "string").length(64).nullable(false),
                ColumnDefinition.of("approver_id", "string").length(64).nullable(true),
                ColumnDefinition.of("group_id", "string").length(64).nullable(true),
                ColumnDefinition.of("bot_id", "string").length(64).nullable(false),
                ColumnDefinition.of("status", "string").length(16).nullable(false),
                ColumnDefinition.of("expires_at", "datetime3").nullable(true),
                ColumnDefinition.of("finished_at", "datetime3").nullable(true),
                ColumnDefinition.of("business_type", "string").length(64).nullable(false),
                ColumnDefinition.of("reason", "string").length(1024).nullable(false),
                ColumnDefinition.of("apply_data", "json").nullable(false),
                ColumnDefinition.of("result_data", "json").nullable(true),
                ColumnDefinition.of("data", "json").nullable(true),
                ColumnDefinition.of("created_at", "datetime3").nullable(false),
                ColumnDefinition.of("created_by", "string").length(64).nullable(true),
                ColumnDefinition.of("updated_at", "datetime3").nullable(false),
                ColumnDefinition.of("updated_by", "string").length(64).nullable(true))),
            List.of(
                new IndexDefinition(List.of("order_num"), true),
                new IndexDefinition(List.of("business_type", "status", "expires_at"), false)));

    /**
     * Table {@code approval_record}: immutable approval operation records.
     */
    public static final TableDefinition APPROVAL_RECORD_TABLE_DEF = new TableDefinition(
            "approval_record",
            TableDef.withReserveColumns(List.of(
                ColumnDefinition.of("id", "bigint").primaryKey(true).autoincrement(true).nullable(false),
                ColumnDefinition.of("record_id", "string").length(64).nullable(false),
                ColumnDefinition.of("order_num", "string").length(64).nullable(false),
                ColumnDefinition.of("operator_id", "string").length(64).nullable(false),
                ColumnDefinition.of("action", "string").length(16).nullable(false),
                ColumnDefinition.of("comment", "string").length(1024).nullable(true),
                ColumnDefinition.of("data", "json").nullable(true),
                ColumnDefinition.of("created_at", "datetime3").nullable(false),
                ColumnDefinition.of("created_by", "string").length(64).nullable(true),
                ColumnDefinition.of("updated_at", "datetime3").nullable(false),
                ColumnDefinition.of("updated_by", "string").length(64).nullable(true))),
            List.of(
                new IndexDefinition(List.of("record_id"), true)));

    /**
     * All approval tables, in creation order.
     */
    public static final List<TableDefinition> APPROVAL_TABLE_DEFINITIONS = List.of(
            APPROVAL_ORDER_TABLE_DEF,
            APPROVAL_RECORD_TABLE_DEF);

    private ApprovalModels() {
    }
}
